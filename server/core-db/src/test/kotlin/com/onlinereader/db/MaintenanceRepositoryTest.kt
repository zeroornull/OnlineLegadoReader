package com.onlinereader.db

import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MaintenanceRepositoryTest {
    private data class Fixture(
        val tempDir: Path,
        val handle: DatabaseHandle,
        val userA: Long,
        val userB: Long,
        val source1: Long,
        val source2: Long,
        val source3: Long,
    ) : AutoCloseable {
        override fun close() {
            handle.close()
            tempDir.toFile().deleteRecursively()
        }
    }

    private fun createFixture(): Fixture {
        val tempDir = Files.createTempDirectory("online-reader-maintenance-test")
        val handle = DatabaseFactory.init(
            DatabaseConfig(type = DbType.SQLITE, sqlitePath = tempDir.resolve("maintenance.db").toString()),
        )
        val now = 1_700_000_000_000L
        var userA = 0L
        var userB = 0L
        var source1 = 0L
        var source2 = 0L
        var source3 = 0L
        transaction(handle.database) {
            userA = UsersTable.insert {
                it[username] = "alice"
                it[passwordHash] = "hash"
                it[role] = "USER"
                it[createdAt] = now
            }[UsersTable.id]
            userB = UsersTable.insert {
                it[username] = "bob"
                it[passwordHash] = "hash"
                it[role] = "USER"
                it[createdAt] = now
            }[UsersTable.id]
            source1 = BookSourcesTable.insert {
                it[scope] = "PUBLIC"
                it[sourceUrl] = "https://src1.example.com"
                it[name] = "Source 1"
                it[rawJson] = "{}"
                it[sourceHash] = "h1"
                it[updatedAt] = now
            }[BookSourcesTable.id]
            source2 = BookSourcesTable.insert {
                it[scope] = "PUBLIC"
                it[sourceUrl] = "https://src2.example.com"
                it[name] = "Source 2"
                it[rawJson] = "{}"
                it[sourceHash] = "h2"
                it[updatedAt] = now
            }[BookSourcesTable.id]
            source3 = BookSourcesTable.insert {
                it[scope] = "PUBLIC"
                it[sourceUrl] = "https://src3.example.com"
                it[name] = "Source 3"
                it[rawJson] = "{}"
                it[sourceHash] = "h3"
                it[updatedAt] = now
            }[BookSourcesTable.id]
        }
        return Fixture(tempDir, handle, userA, userB, source1, source2, source3)
    }

    @Test
    fun `orphan online book GC deletes only unreferenced old ONLINE rows with null source_id`() {
        createFixture().use { fx ->
            val cutoff = 5_000L
            val maint = MaintenanceRepository(fx.handle.database)

            val orphanIds = mutableListOf<Long>()
            val keptIds = mutableMapOf<String, Long>()

            transaction(fx.handle.database) {
                fun insertBook(type: String, sourceId: Long?, name: String, updatedAt: Long, ownerId: Long? = null): Long =
                    BooksTable.insert {
                        it[BooksTable.type] = type
                        it[BooksTable.ownerId] = ownerId
                        it[BooksTable.sourceId] = sourceId
                        it[BooksTable.name] = name
                        it[BooksTable.updatedAt] = updatedAt
                    }[BooksTable.id]

                // 3 deletable old orphans
                orphanIds.add(insertBook("ONLINE", null, "Orphan 1", 1_000L))
                orphanIds.add(insertBook("ONLINE", null, "Orphan 2", 2_000L))
                orphanIds.add(insertBook("ONLINE", null, "Orphan 3", 4_999L))

                // Must keep: recent orphan, sourced online book, local txt, local epub
                keptIds["recent"] = insertBook("ONLINE", null, "Recent Orphan", cutoff)
                keptIds["sourced"] = insertBook("ONLINE", fx.source1, "Sourced Online", 1_000L)
                keptIds["localTxt"] = insertBook("LOCAL_TXT", null, "Local TXT", 1_000L, ownerId = fx.userA)
                keptIds["localEpub"] = insertBook("LOCAL_EPUB", null, "Local EPUB", 1_000L, ownerId = fx.userA)

                // Must keep: referenced by bookshelf_items
                val refShelf = insertBook("ONLINE", null, "On Shelf", 1_000L)
                keptIds["shelf"] = refShelf
                BookshelfItemsTable.insert {
                    it[userId] = fx.userA
                    it[bookId] = refShelf
                    it[lastReadAt] = 1_500L
                }

                // Must keep: referenced by user_bookmarks
                val refBookmark = insertBook("ONLINE", null, "Bookmarked", 1_000L)
                keptIds["bookmark"] = refBookmark
                UserBookmarksTable.insert {
                    it[userId] = fx.userA
                    it[bookId] = refBookmark
                    it[chapterIdx] = 0
                    it[locator] = "p:1"
                    it[createdAt] = 1_500L
                }

                // Must keep: referenced by user_highlights
                val refHighlight = insertBook("ONLINE", null, "Highlighted", 1_000L)
                keptIds["highlight"] = refHighlight
                UserHighlightsTable.insert {
                    it[userId] = fx.userA
                    it[bookId] = refHighlight
                    it[chapterIdx] = 0
                    it[startLocator] = "p:1"
                    it[excerpt] = "Keep me"
                    it[createdAt] = 1_500L
                    it[updatedAt] = 1_500L
                }

                // Must keep: referenced by reading_daily_stats
                val refStats = insertBook("ONLINE", null, "Has Stats", 1_000L)
                keptIds["stats"] = refStats
                ReadingDailyStatsTable.insert {
                    it[userId] = fx.userA
                    it[statDate] = "2026-12-26"
                    it[bookId] = refStats
                    it[durationSeconds] = 30
                    it[updatedAt] = 1_500L
                }
            }

            assertFailsWith<IllegalArgumentException> {
                maint.deleteOrphanOnlineBooks(cutoff, limit = 0)
            }

            assertEquals(3L, maint.countOrphanOnlineBooks(cutoff))

            // Respect batch limit = 2 (deletes oldest 2 first).
            assertEquals(2, maint.deleteOrphanOnlineBooks(cutoff, limit = 2))
            assertEquals(1L, maint.countOrphanOnlineBooks(cutoff))

            // Second run deletes the remaining orphan; third run is a no-op.
            assertEquals(1, maint.deleteOrphanOnlineBooks(cutoff, limit = 10))
            assertEquals(0L, maint.countOrphanOnlineBooks(cutoff))
            assertEquals(0, maint.deleteOrphanOnlineBooks(cutoff, limit = 10))

            val survivingIds = transaction(fx.handle.database) {
                BooksTable.selectAll().map { it[BooksTable.id] }.toSet()
            }
            for (orphanId in orphanIds) {
                assertFalse(orphanId in survivingIds, "Expected orphan $orphanId to be deleted")
            }
            assertEquals(keptIds.values.toSet(), survivingIds)
        }
    }

    @Test
    fun `migrates legacy plaintext variables_json to encrypted variables_enc idempotently`() {
        createFixture().use { fx ->
            val cipher = SecretCipher.fromEncodedKey(SecretCipher.generateKeyBase64())
            val stateRepo = UserSourceStateRepository(fx.handle.database, cipher)
            val unconfiguredRepo = UserSourceStateRepository(fx.handle.database, cipher = null)
            val maint = MaintenanceRepository(fx.handle.database)

            // When no legacy rows exist, migration is a no-op even without a cipher.
            assertEquals(
                LegacyVariablesMigrationResult(migratedCount = 0, remainingCount = 0),
                maint.migrateLegacyVariablesJsonToEncrypted(unconfiguredRepo),
            )

            // Insert 3 legacy plaintext rows and 1 already-encrypted row.
            fx.handle.dataSource.connection.use { conn ->
                conn.prepareStatement(
                    "INSERT INTO user_source_state (user_id, source_id, variables_json, updated_at) VALUES (?, ?, ?, ?)",
                ).use { ps ->
                    ps.setLong(1, fx.userA)
                    ps.setLong(2, fx.source1)
                    ps.setString(3, """{"token":"alice-secret-1"}""")
                    ps.setLong(4, 1_100L)
                    ps.executeUpdate()

                    ps.setLong(1, fx.userA)
                    ps.setLong(2, fx.source2)
                    ps.setString(3, "")
                    ps.setLong(4, 1_200L)
                    ps.executeUpdate()

                    ps.setLong(1, fx.userB)
                    ps.setLong(2, fx.source1)
                    ps.setString(3, """{"token":"bob-secret-1"}""")
                    ps.setLong(4, 1_300L)
                    ps.executeUpdate()
                }
                conn.commit()
            }
            stateRepo.upsert(fx.userB, fx.source2, UserSourceStateInput(variablesJson = """{"already":"enc"}"""))

            // Fails closed without encryption key when legacy rows exist.
            assertFailsWith<SecretKeyConfigurationException> {
                maint.migrateLegacyVariablesJsonToEncrypted(unconfiguredRepo)
            }
            // Nothing was mutated on failure.
            assertFailsWith<IllegalArgumentException> {
                maint.migrateLegacyVariablesJsonToEncrypted(stateRepo, batchLimit = 0)
            }

            // First batch of 2 migrates 2 rows, leaving 1.
            val firstBatch = maint.migrateLegacyVariablesJsonToEncrypted(stateRepo, batchLimit = 2)
            assertEquals(LegacyVariablesMigrationResult(migratedCount = 2, remainingCount = 1), firstBatch)

            // Second batch migrates the final row.
            val secondBatch = maint.migrateLegacyVariablesJsonToEncrypted(stateRepo, batchLimit = 2)
            assertEquals(LegacyVariablesMigrationResult(migratedCount = 1, remainingCount = 0), secondBatch)

            // Third run is strictly idempotent.
            val thirdBatch = maint.migrateLegacyVariablesJsonToEncrypted(stateRepo, batchLimit = 2)
            assertEquals(LegacyVariablesMigrationResult(migratedCount = 0, remainingCount = 0), thirdBatch)

            // Verify plaintext column is cleared and encrypted envelopes decrypt via proper AAD.
            fx.handle.dataSource.connection.use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.executeQuery(
                        "SELECT user_id, source_id, variables_json, variables_enc, updated_at " +
                            "FROM user_source_state ORDER BY user_id, source_id",
                    ).use { rs ->
                        while (rs.next()) {
                            assertNull(rs.getString(3), "variables_json must be cleared")
                            val enc = rs.getString(4)
                            assertNotNull(enc)
                            assertTrue(SecretCipher.isEncryptedEnvelope(enc))
                            assertFalse(enc.contains("alice-secret-1"))
                            assertFalse(enc.contains("bob-secret-1"))
                        }
                    }
                }
            }

            assertEquals("""{"token":"alice-secret-1"}""", stateRepo.get(fx.userA, fx.source1)?.variablesJson)
            assertEquals(1_100L, stateRepo.get(fx.userA, fx.source1)?.updatedAt)
            assertEquals("", stateRepo.get(fx.userA, fx.source2)?.variablesJson)
            assertEquals("""{"token":"bob-secret-1"}""", stateRepo.get(fx.userB, fx.source1)?.variablesJson)
            assertEquals("""{"already":"enc"}""", stateRepo.get(fx.userB, fx.source2)?.variablesJson)

            // Confirm AAD strictly binds (userId:sourceId:variables) by verifying direct decryption fails for wrong user.
            var aliceEnc = ""
            fx.handle.dataSource.connection.use { conn ->
                conn.prepareStatement(
                    "SELECT variables_enc FROM user_source_state WHERE user_id = ? AND source_id = ?",
                ).use { ps ->
                    ps.setLong(1, fx.userA)
                    ps.setLong(2, fx.source1)
                    ps.executeQuery().use { rs ->
                        assertTrue(rs.next())
                        aliceEnc = rs.getString(1)
                    }
                }
            }
            assertFailsWith<SecretDecryptionException> {
                cipher.decrypt(aliceEnc, SecretCipher.buildStateAad(fx.userB, fx.source1, "variables"))
            }
            assertEquals(
                """{"token":"alice-secret-1"}""",
                cipher.decrypt(aliceEnc, SecretCipher.buildStateAad(fx.userA, fx.source1, "variables")),
            )
        }
    }

    @Test
    fun `migrates only caller annotations on switch-source while skipping exact duplicates`() {
        createFixture().use { fx ->
            val maint = MaintenanceRepository(fx.handle.database)
            val highlightRepo = UserHighlightRepository(fx.handle.database)
            var oldBookId = 0L
            var newBookId = 0L

            transaction(fx.handle.database) {
                oldBookId = BooksTable.insert {
                    it[type] = "ONLINE"
                    it[sourceId] = fx.source1
                    it[name] = "Shared Book Old"
                    it[updatedAt] = 1_000L
                }[BooksTable.id]
                newBookId = BooksTable.insert {
                    it[type] = "ONLINE"
                    it[sourceId] = fx.source2
                    it[name] = "Shared Book New"
                    it[updatedAt] = 1_000L
                }[BooksTable.id]

                // Alice bookmarks on oldBook: 1 unique, 1 exact duplicate of newBook, 1 same locator with different note.
                UserBookmarksTable.insert {
                    it[userId] = fx.userA
                    it[bookId] = oldBookId
                    it[chapterIdx] = 1
                    it[locator] = "p:1"
                    it[excerpt] = "Unique bm"
                    it[note] = "keep"
                    it[createdAt] = 100L
                }
                UserBookmarksTable.insert {
                    it[userId] = fx.userA
                    it[bookId] = oldBookId
                    it[chapterIdx] = 2
                    it[locator] = "p:2"
                    it[excerpt] = "Dup bm"
                    it[note] = "same"
                    it[createdAt] = 110L
                }
                UserBookmarksTable.insert {
                    it[userId] = fx.userA
                    it[bookId] = newBookId
                    it[chapterIdx] = 2
                    it[locator] = "p:2"
                    it[excerpt] = "Dup bm"
                    it[note] = "same"
                    it[createdAt] = 120L
                }
                UserBookmarksTable.insert {
                    it[userId] = fx.userA
                    it[bookId] = oldBookId
                    it[chapterIdx] = 2
                    it[locator] = "p:2"
                    it[excerpt] = "Dup bm"
                    it[note] = "different note"
                    it[createdAt] = 130L
                }

                // Bob bookmark on oldBook must stay untouched.
                UserBookmarksTable.insert {
                    it[userId] = fx.userB
                    it[bookId] = oldBookId
                    it[chapterIdx] = 1
                    it[locator] = "p:1"
                    it[excerpt] = "Bob bm"
                    it[createdAt] = 140L
                }
            }

            // Alice highlights: 1 unique, 1 exact dup of newBook, 1 duplicate pair inside oldBook (only first moves).
            highlightRepo.create(fx.userA, oldBookId, 3, "p:3", excerpt = "Unique hl", note = "n1", color = "amber")
            highlightRepo.create(fx.userA, oldBookId, 4, "p:4", excerpt = "Dup hl", note = "same", color = "green")
            highlightRepo.create(fx.userA, newBookId, 4, "p:4", excerpt = "Dup hl", note = "same", color = "green")
            highlightRepo.create(fx.userA, oldBookId, 5, "p:5", excerpt = "Intra dup", note = null, color = "blue")
            highlightRepo.create(fx.userA, oldBookId, 5, "p:5", excerpt = "Intra dup", note = null, color = "blue")
            // Bob highlight on oldBook must stay untouched.
            highlightRepo.create(fx.userB, oldBookId, 3, "p:3", excerpt = "Bob hl", color = "pink")

            // Same-book switch is a no-op.
            assertEquals(
                AnnotationMigrationResult(bookmarksMoved = 0, highlightsMoved = 0),
                maint.migrateUserAnnotationsOnSwitchSource(fx.userA, oldBookId, oldBookId),
            )

            val result = maint.migrateUserAnnotationsOnSwitchSource(fx.userA, oldBookId, newBookId)
            assertEquals(AnnotationMigrationResult(bookmarksMoved = 2, highlightsMoved = 2), result)

            // Running again moves nothing.
            assertEquals(
                AnnotationMigrationResult(bookmarksMoved = 0, highlightsMoved = 0),
                maint.migrateUserAnnotationsOnSwitchSource(fx.userA, oldBookId, newBookId),
            )

            // Alice has 3 bookmarks on newBook (pre-existing dup + unique + different-note) and 1 skipped dup left on oldBook.
            val aliceNewBookmarks = transaction(fx.handle.database) {
                UserBookmarksTable.selectAll()
                    .where { UserBookmarksTable.userId eq fx.userA }
                    .toList()
            }
            assertEquals(3, aliceNewBookmarks.count { it[UserBookmarksTable.bookId] == newBookId })
            assertEquals(1, aliceNewBookmarks.count { it[UserBookmarksTable.bookId] == oldBookId })

            // Bob's bookmark stayed on oldBook.
            val bobBookmarks = transaction(fx.handle.database) {
                UserBookmarksTable.selectAll()
                    .where { UserBookmarksTable.userId eq fx.userB }
                    .toList()
            }
            assertEquals(1, bobBookmarks.size)
            assertEquals(oldBookId, bobBookmarks.single()[UserBookmarksTable.bookId])

            // Alice has 3 highlights on newBook (pre-existing dup + unique + one copy of intra dup) and 2 skipped dups left on oldBook.
            assertEquals(3, highlightRepo.listForBook(fx.userA, newBookId).size)
            assertEquals(2, highlightRepo.listForBook(fx.userA, oldBookId).size)
            // Bob's highlight stayed on oldBook.
            assertEquals(1, highlightRepo.listForBook(fx.userB, oldBookId).size)
            assertEquals(0, highlightRepo.listForBook(fx.userB, newBookId).size)
        }
    }
}
