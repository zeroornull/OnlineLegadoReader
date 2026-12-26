package com.onlinereader.db

import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.sql.Connection

data class LegacyVariablesMigrationResult(
    val migratedCount: Int,
    val remainingCount: Int,
)

data class AnnotationMigrationResult(
    val bookmarksMoved: Int,
    val highlightsMoved: Int,
)

/**
 * Operational maintenance helpers for orphan online-book garbage collection,
 * legacy plaintext `variables_json` encryption backfill, and user-scoped annotation
 * transfer on source switching.
 */
class MaintenanceRepository(
    private val database: Database,
) {
    /**
     * Counts `ONLINE` books whose `source_id` is `NULL`, `updated_at < olderThanEpochMs`,
     * and which are not referenced by `bookshelf_items`, `user_bookmarks`,
     * `user_highlights`, or `reading_daily_stats`.
     */
    fun countOrphanOnlineBooks(olderThanEpochMs: Long): Long =
        transaction(database) {
            val conn = connection.connection as Connection
            conn.prepareStatement(COUNT_ORPHAN_ONLINE_BOOKS_SQL).use { ps ->
                ps.setLong(1, olderThanEpochMs)
                ps.executeQuery().use { rs ->
                    if (rs.next()) rs.getLong(1) else 0L
                }
            }
        }

    /**
     * Safely deletes up to [limit] unreferenced orphan `ONLINE` books older than
     * [olderThanEpochMs] inside a single transaction. Local books (`LOCAL_TXT`,
     * `LOCAL_EPUB`), books with a non-null `source_id`, recent books, and any book
     * referenced by shelf items, bookmarks, highlights, or reading stats are never deleted.
     */
    fun deleteOrphanOnlineBooks(
        olderThanEpochMs: Long,
        limit: Int = DEFAULT_ORPHAN_DELETE_LIMIT,
    ): Int {
        require(limit > 0) { "limit must be positive." }
        val boundedLimit = limit.coerceAtMost(MAX_ORPHAN_DELETE_LIMIT)

        return transaction(database) {
            val conn = connection.connection as Connection
            val candidateIds = ArrayList<Long>()
            conn.prepareStatement(SELECT_ORPHAN_ONLINE_BOOK_IDS_SQL).use { ps ->
                ps.setLong(1, olderThanEpochMs)
                ps.setInt(2, boundedLimit)
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        candidateIds.add(rs.getLong(1))
                    }
                }
            }
            if (candidateIds.isEmpty()) {
                return@transaction 0
            }

            var deleted = 0
            for (chunk in candidateIds.chunked(DELETE_CHUNK_SIZE)) {
                val placeholders = chunk.joinToString(",") { "?" }
                val sql = buildDeleteOrphanChunkSql(placeholders)
                conn.prepareStatement(sql).use { ps ->
                    var idx = 1
                    for (id in chunk) {
                        ps.setLong(idx++, id)
                    }
                    ps.setLong(idx, olderThanEpochMs)
                    deleted += ps.executeUpdate()
                }
            }
            deleted
        }
    }

    /**
     * Backfills up to [batchLimit] `user_source_state` rows where `variables_json IS NOT NULL`
     * and `variables_enc IS NULL`, encrypting each payload with [stateRepo]'s [SecretCipher]
     * using AAD `userId:sourceId:variables` and clearing the legacy plaintext column.
     *
     * Idempotent: running again after `remainingCount == 0` returns `(0, 0)`.
     * Fails closed with [SecretKeyConfigurationException] if legacy rows exist and
     * [stateRepo] has no encryption key configured.
     */
    fun migrateLegacyVariablesJsonToEncrypted(
        stateRepo: UserSourceStateRepository,
        batchLimit: Int = DEFAULT_MIGRATION_BATCH_LIMIT,
    ): LegacyVariablesMigrationResult {
        require(batchLimit > 0) { "batchLimit must be positive." }
        val boundedLimit = batchLimit.coerceAtMost(MAX_MIGRATION_BATCH_LIMIT)

        return transaction(database) {
            val conn = connection.connection as Connection
            val candidates = ArrayList<LegacyVariablesRow>()
            conn.prepareStatement(SELECT_LEGACY_VARIABLES_SQL).use { ps ->
                ps.setInt(1, boundedLimit)
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        candidates.add(
                            LegacyVariablesRow(
                                userId = rs.getLong(1),
                                sourceId = rs.getLong(2),
                                variablesJson = rs.getString(3),
                            ),
                        )
                    }
                }
            }

            var migratedCount = 0
            if (candidates.isNotEmpty()) {
                conn.prepareStatement(UPDATE_LEGACY_VARIABLES_SQL).use { ps ->
                    for (row in candidates) {
                        val encrypted = stateRepo.encryptVariables(
                            userId = row.userId,
                            sourceId = row.sourceId,
                            variablesJson = row.variablesJson,
                        )
                        ps.setString(1, encrypted)
                        ps.setLong(2, row.userId)
                        ps.setLong(3, row.sourceId)
                        ps.setString(4, row.variablesJson)
                        migratedCount += ps.executeUpdate()
                    }
                }
            }

            val remainingCount = conn.createStatement().use { stmt ->
                stmt.executeQuery(COUNT_LEGACY_VARIABLES_SQL).use { rs ->
                    if (rs.next()) rs.getInt(1) else 0
                }
            }

            LegacyVariablesMigrationResult(
                migratedCount = migratedCount,
                remainingCount = remainingCount,
            )
        }
    }

    /**
     * Atomically re-points the caller's own `user_bookmarks` and `user_highlights` from
     * [oldBookId] to [newBookId] within a single transaction.
     *
     * Never touches another user's annotations. Exact duplicates already present on
     * [newBookId] (or repeated within [oldBookId]) are skipped and left untouched rather
     * than creating duplicate entries on [newBookId].
     */
    fun migrateUserAnnotationsOnSwitchSource(
        userId: Long,
        oldBookId: Long,
        newBookId: Long,
    ): AnnotationMigrationResult {
        if (oldBookId == newBookId) {
            return AnnotationMigrationResult(bookmarksMoved = 0, highlightsMoved = 0)
        }

        return transaction(database) {
            val conn = connection.connection as Connection
            val bookmarksMoved = moveBookmarks(conn, userId, oldBookId, newBookId)
            val highlightsMoved = moveHighlights(conn, userId, oldBookId, newBookId)
            AnnotationMigrationResult(
                bookmarksMoved = bookmarksMoved,
                highlightsMoved = highlightsMoved,
            )
        }
    }

    private fun moveBookmarks(
        conn: Connection,
        userId: Long,
        oldBookId: Long,
        newBookId: Long,
    ): Int {
        val existingKeys = HashSet<BookmarkKey>()
        conn.prepareStatement(SELECT_BOOKMARKS_FOR_USER_BOOK_SQL).use { ps ->
            ps.setLong(1, userId)
            ps.setLong(2, newBookId)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    existingKeys.add(
                        BookmarkKey(
                            chapterIdx = rs.getInt(2),
                            locator = rs.getString(3),
                            excerpt = rs.getString(4),
                            note = rs.getString(5),
                        ),
                    )
                }
            }
        }

        val toMoveIds = ArrayList<Long>()
        conn.prepareStatement(SELECT_BOOKMARKS_FOR_USER_BOOK_SQL).use { ps ->
            ps.setLong(1, userId)
            ps.setLong(2, oldBookId)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val id = rs.getLong(1)
                    val key = BookmarkKey(
                        chapterIdx = rs.getInt(2),
                        locator = rs.getString(3),
                        excerpt = rs.getString(4),
                        note = rs.getString(5),
                    )
                    if (existingKeys.add(key)) {
                        toMoveIds.add(id)
                    }
                }
            }
        }

        if (toMoveIds.isEmpty()) return 0

        var moved = 0
        conn.prepareStatement(UPDATE_BOOKMARK_BOOK_SQL).use { ps ->
            for (id in toMoveIds) {
                ps.setLong(1, newBookId)
                ps.setLong(2, id)
                ps.setLong(3, userId)
                moved += ps.executeUpdate()
            }
        }
        return moved
    }

    private fun moveHighlights(
        conn: Connection,
        userId: Long,
        oldBookId: Long,
        newBookId: Long,
    ): Int {
        val existingKeys = HashSet<HighlightKey>()
        conn.prepareStatement(SELECT_HIGHLIGHTS_FOR_USER_BOOK_SQL).use { ps ->
            ps.setLong(1, userId)
            ps.setLong(2, newBookId)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    existingKeys.add(
                        HighlightKey(
                            chapterIdx = rs.getInt(2),
                            startLocator = rs.getString(3),
                            endLocator = rs.getString(4),
                            excerpt = rs.getString(5),
                            note = rs.getString(6),
                            color = rs.getString(7),
                        ),
                    )
                }
            }
        }

        val toMoveIds = ArrayList<Long>()
        conn.prepareStatement(SELECT_HIGHLIGHTS_FOR_USER_BOOK_SQL).use { ps ->
            ps.setLong(1, userId)
            ps.setLong(2, oldBookId)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val id = rs.getLong(1)
                    val key = HighlightKey(
                        chapterIdx = rs.getInt(2),
                        startLocator = rs.getString(3),
                        endLocator = rs.getString(4),
                        excerpt = rs.getString(5),
                        note = rs.getString(6),
                        color = rs.getString(7),
                    )
                    if (existingKeys.add(key)) {
                        toMoveIds.add(id)
                    }
                }
            }
        }

        if (toMoveIds.isEmpty()) return 0

        var moved = 0
        conn.prepareStatement(UPDATE_HIGHLIGHT_BOOK_SQL).use { ps ->
            for (id in toMoveIds) {
                ps.setLong(1, newBookId)
                ps.setLong(2, id)
                ps.setLong(3, userId)
                moved += ps.executeUpdate()
            }
        }
        return moved
    }

    private data class LegacyVariablesRow(
        val userId: Long,
        val sourceId: Long,
        val variablesJson: String,
    )

    private data class BookmarkKey(
        val chapterIdx: Int,
        val locator: String,
        val excerpt: String?,
        val note: String?,
    )

    private data class HighlightKey(
        val chapterIdx: Int,
        val startLocator: String,
        val endLocator: String?,
        val excerpt: String,
        val note: String?,
        val color: String,
    )

    companion object {
        const val DEFAULT_ORPHAN_DELETE_LIMIT: Int = 500
        const val MAX_ORPHAN_DELETE_LIMIT: Int = 5000
        const val DEFAULT_MIGRATION_BATCH_LIMIT: Int = 200
        const val MAX_MIGRATION_BATCH_LIMIT: Int = 1000

        private const val DELETE_CHUNK_SIZE: Int = 500

        private const val ORPHAN_ONLINE_BOOKS_PREDICATE: String =
            "type = 'ONLINE' " +
                "AND source_id IS NULL " +
                "AND updated_at < ? " +
                "AND NOT EXISTS (SELECT 1 FROM bookshelf_items bs WHERE bs.book_id = books.id) " +
                "AND NOT EXISTS (SELECT 1 FROM user_bookmarks bm WHERE bm.book_id = books.id) " +
                "AND NOT EXISTS (SELECT 1 FROM user_highlights hl WHERE hl.book_id = books.id) " +
                "AND NOT EXISTS (SELECT 1 FROM reading_daily_stats rs WHERE rs.book_id = books.id)"

        private const val COUNT_ORPHAN_ONLINE_BOOKS_SQL: String =
            "SELECT COUNT(*) FROM books WHERE $ORPHAN_ONLINE_BOOKS_PREDICATE"

        private const val SELECT_ORPHAN_ONLINE_BOOK_IDS_SQL: String =
            "SELECT id FROM books WHERE $ORPHAN_ONLINE_BOOKS_PREDICATE " +
                "ORDER BY updated_at ASC, id ASC LIMIT ?"

        private fun buildDeleteOrphanChunkSql(placeholders: String): String =
            "DELETE FROM books WHERE id IN ($placeholders) AND $ORPHAN_ONLINE_BOOKS_PREDICATE"

        private const val SELECT_LEGACY_VARIABLES_SQL: String =
            "SELECT user_id, source_id, variables_json " +
                "FROM user_source_state " +
                "WHERE variables_json IS NOT NULL AND variables_enc IS NULL " +
                "ORDER BY user_id ASC, source_id ASC " +
                "LIMIT ?"

        private const val UPDATE_LEGACY_VARIABLES_SQL: String =
            "UPDATE user_source_state " +
                "SET variables_enc = ?, variables_json = NULL " +
                "WHERE user_id = ? " +
                "AND source_id = ? " +
                "AND variables_json IS NOT NULL " +
                "AND variables_enc IS NULL " +
                "AND variables_json = ?"

        private const val COUNT_LEGACY_VARIABLES_SQL: String =
            "SELECT COUNT(*) FROM user_source_state " +
                "WHERE variables_json IS NOT NULL AND variables_enc IS NULL"

        private const val SELECT_BOOKMARKS_FOR_USER_BOOK_SQL: String =
            "SELECT id, chapter_idx, locator, excerpt, note " +
                "FROM user_bookmarks " +
                "WHERE user_id = ? AND book_id = ? " +
                "ORDER BY id ASC"

        private const val UPDATE_BOOKMARK_BOOK_SQL: String =
            "UPDATE user_bookmarks SET book_id = ? WHERE id = ? AND user_id = ?"

        private const val SELECT_HIGHLIGHTS_FOR_USER_BOOK_SQL: String =
            "SELECT id, chapter_idx, start_locator, end_locator, excerpt, note, color " +
                "FROM user_highlights " +
                "WHERE user_id = ? AND book_id = ? " +
                "ORDER BY id ASC"

        private const val UPDATE_HIGHLIGHT_BOOK_SQL: String =
            "UPDATE user_highlights SET book_id = ? WHERE id = ? AND user_id = ?"
    }
}
