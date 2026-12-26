package com.onlinereader.db

import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update

data class UserHighlightRecord(
    val id: Long,
    val userId: Long,
    val bookId: Long,
    val chapterIdx: Int,
    val startLocator: String,
    val endLocator: String?,
    val excerpt: String,
    val note: String?,
    val color: String,
    val createdAt: Long,
    val updatedAt: Long,
)

/**
 * Per-user passage highlights and notes backed by [UserHighlightsTable].
 *
 * Every read, update, and delete operation is strictly scoped to the caller's `userId`.
 */
class UserHighlightRepository(
    private val database: Database,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    fun listForBook(userId: Long, bookId: Long): List<UserHighlightRecord> =
        transaction(database) {
            UserHighlightsTable
                .selectAll()
                .where {
                    (UserHighlightsTable.userId eq userId) and
                        (UserHighlightsTable.bookId eq bookId)
                }
                .orderBy(
                    UserHighlightsTable.chapterIdx to SortOrder.ASC,
                    UserHighlightsTable.createdAt to SortOrder.ASC,
                    UserHighlightsTable.id to SortOrder.ASC,
                )
                .map(::toRecord)
        }

    fun listAllForUser(userId: Long, limit: Int = DEFAULT_LIST_LIMIT): List<UserHighlightRecord> {
        require(limit > 0) { "limit must be positive." }
        val boundedLimit = limit.coerceAtMost(MAX_LIST_LIMIT)
        return transaction(database) {
            UserHighlightsTable
                .selectAll()
                .where { UserHighlightsTable.userId eq userId }
                .orderBy(
                    UserHighlightsTable.updatedAt to SortOrder.DESC,
                    UserHighlightsTable.id to SortOrder.DESC,
                )
                .limit(boundedLimit)
                .map(::toRecord)
        }
    }

    fun create(
        userId: Long,
        bookId: Long,
        chapterIdx: Int,
        startLocator: String,
        endLocator: String? = null,
        excerpt: String,
        note: String? = null,
        color: String = DEFAULT_COLOR,
    ): UserHighlightRecord {
        require(chapterIdx >= 0) { "chapterIdx must be non-negative." }
        val cleanStartLocator = normalizeRequiredLocator(startLocator, "startLocator")
        val cleanEndLocator = normalizeOptionalLocator(endLocator, "endLocator")
        val cleanExcerpt = normalizeExcerpt(excerpt)
        val cleanNote = normalizeNote(note)
        val cleanColor = normalizeColor(color)
        val now = clock()

        val insertedId = transaction(database) {
            UserHighlightsTable.insert {
                it[UserHighlightsTable.userId] = userId
                it[UserHighlightsTable.bookId] = bookId
                it[UserHighlightsTable.chapterIdx] = chapterIdx
                it[UserHighlightsTable.startLocator] = cleanStartLocator
                it[UserHighlightsTable.endLocator] = cleanEndLocator
                it[UserHighlightsTable.excerpt] = cleanExcerpt
                it[UserHighlightsTable.note] = cleanNote
                it[UserHighlightsTable.color] = cleanColor
                it[UserHighlightsTable.createdAt] = now
                it[UserHighlightsTable.updatedAt] = now
            }[UserHighlightsTable.id]
        }

        return UserHighlightRecord(
            id = insertedId,
            userId = userId,
            bookId = bookId,
            chapterIdx = chapterIdx,
            startLocator = cleanStartLocator,
            endLocator = cleanEndLocator,
            excerpt = cleanExcerpt,
            note = cleanNote,
            color = cleanColor,
            createdAt = now,
            updatedAt = now,
        )
    }

    /**
     * Updates the caller's highlight note and optionally its color.
     *
     * Passing `note = null` or a blank string clears the note; passing `color = null`
     * leaves the existing highlight color unchanged. Returns `null` when the highlight
     * does not exist or belongs to another user.
     */
    fun update(
        userId: Long,
        highlightId: Long,
        note: String?,
        color: String? = null,
    ): UserHighlightRecord? {
        val cleanNote = normalizeNote(note)
        val cleanColor = color?.let(::normalizeColor)
        val now = clock()

        return transaction(database) {
            val updatedRows = UserHighlightsTable.update({
                (UserHighlightsTable.id eq highlightId) and
                    (UserHighlightsTable.userId eq userId)
            }) {
                it[UserHighlightsTable.note] = cleanNote
                if (cleanColor != null) {
                    it[UserHighlightsTable.color] = cleanColor
                }
                it[UserHighlightsTable.updatedAt] = now
            }
            if (updatedRows == 0) {
                return@transaction null
            }

            UserHighlightsTable
                .selectAll()
                .where {
                    (UserHighlightsTable.id eq highlightId) and
                        (UserHighlightsTable.userId eq userId)
                }
                .singleOrNull()
                ?.let(::toRecord)
        }
    }

    fun delete(userId: Long, highlightId: Long): Boolean =
        transaction(database) {
            UserHighlightsTable.deleteWhere {
                (UserHighlightsTable.id eq highlightId) and
                    (UserHighlightsTable.userId eq userId)
            } > 0
        }

    private fun toRecord(row: ResultRow): UserHighlightRecord =
        UserHighlightRecord(
            id = row[UserHighlightsTable.id],
            userId = row[UserHighlightsTable.userId],
            bookId = row[UserHighlightsTable.bookId],
            chapterIdx = row[UserHighlightsTable.chapterIdx],
            startLocator = row[UserHighlightsTable.startLocator],
            endLocator = row[UserHighlightsTable.endLocator],
            excerpt = row[UserHighlightsTable.excerpt],
            note = row[UserHighlightsTable.note],
            color = row[UserHighlightsTable.color],
            createdAt = row[UserHighlightsTable.createdAt],
            updatedAt = row[UserHighlightsTable.updatedAt],
        )

    private fun normalizeRequiredLocator(raw: String, fieldName: String): String {
        val cleaned = raw.trim()
        require(cleaned.isNotEmpty()) { "$fieldName must not be blank." }
        require(cleaned.length <= MAX_LOCATOR_LENGTH) {
            "$fieldName must not exceed $MAX_LOCATOR_LENGTH characters."
        }
        return cleaned
    }

    private fun normalizeOptionalLocator(raw: String?, fieldName: String): String? {
        val cleaned = raw?.trim().orEmpty()
        if (cleaned.isEmpty()) return null
        require(cleaned.length <= MAX_LOCATOR_LENGTH) {
            "$fieldName must not exceed $MAX_LOCATOR_LENGTH characters."
        }
        return cleaned
    }

    private fun normalizeExcerpt(raw: String): String {
        val cleaned = raw.trim()
        require(cleaned.isNotEmpty()) { "excerpt must not be blank." }
        require(cleaned.length <= MAX_EXCERPT_LENGTH) {
            "excerpt must not exceed $MAX_EXCERPT_LENGTH characters."
        }
        return cleaned
    }

    private fun normalizeNote(raw: String?): String? {
        val cleaned = raw?.trim().orEmpty()
        if (cleaned.isEmpty()) return null
        require(cleaned.length <= MAX_NOTE_LENGTH) {
            "note must not exceed $MAX_NOTE_LENGTH characters."
        }
        return cleaned
    }

    private fun normalizeColor(raw: String): String {
        val cleaned = raw.trim().lowercase()
        require(cleaned in ALLOWED_COLORS) {
            "Invalid highlight color '$raw'. Allowed colors: ${ALLOWED_COLORS.joinToString(", ")}."
        }
        return cleaned
    }

    companion object {
        const val DEFAULT_COLOR: String = "amber"
        const val DEFAULT_LIST_LIMIT: Int = 500
        const val MAX_LIST_LIMIT: Int = 2000
        const val MAX_LOCATOR_LENGTH: Int = 512
        const val MAX_EXCERPT_LENGTH: Int = 4000
        const val MAX_NOTE_LENGTH: Int = 4000

        val ALLOWED_COLORS: Set<String> = setOf("amber", "green", "blue", "pink", "purple")
    }
}
