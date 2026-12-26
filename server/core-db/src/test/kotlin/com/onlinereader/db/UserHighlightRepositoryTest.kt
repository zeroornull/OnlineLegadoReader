package com.onlinereader.db

import org.jetbrains.exposed.v1.jdbc.insert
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

class UserHighlightRepositoryTest {
    private data class Fixture(
        val tempDir: Path,
        val handle: DatabaseHandle,
        val userA: Long,
        val userB: Long,
        val book1: Long,
        val book2: Long,
    ) : AutoCloseable {
        override fun close() {
            handle.close()
            tempDir.toFile().deleteRecursively()
        }
    }

    private fun createFixture(): Fixture {
        val tempDir = Files.createTempDirectory("online-reader-highlight-test")
        val handle = DatabaseFactory.init(
            DatabaseConfig(type = DbType.SQLITE, sqlitePath = tempDir.resolve("highlights.db").toString()),
        )
        val now = 1_700_000_000_000L
        var userA = 0L
        var userB = 0L
        var book1 = 0L
        var book2 = 0L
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
            book1 = BooksTable.insert {
                it[type] = "LOCAL_TXT"
                it[ownerId] = userA
                it[name] = "Book One"
                it[author] = "Author A"
                it[updatedAt] = now
            }[BooksTable.id]
            book2 = BooksTable.insert {
                it[type] = "LOCAL_TXT"
                it[ownerId] = userA
                it[name] = "Book Two"
                it[author] = "Author B"
                it[updatedAt] = now
            }[BooksTable.id]
        }
        return Fixture(tempDir, handle, userA, userB, book1, book2)
    }

    @Test
    fun `supports full highlight CRUD with normalized defaults and ordering`() {
        createFixture().use { fx ->
            var now = 1_700_000_000_000L
            val repo = UserHighlightRepository(fx.handle.database, clock = { now })

            val h1 = repo.create(
                userId = fx.userA,
                bookId = fx.book1,
                chapterIdx = 2,
                startLocator = "  p:10  ",
                endLocator = "   ",
                excerpt = "  Second chapter quote  ",
                note = "   ",
            )
            assertEquals("p:10", h1.startLocator)
            assertNull(h1.endLocator)
            assertEquals("Second chapter quote", h1.excerpt)
            assertNull(h1.note)
            assertEquals("amber", h1.color)
            assertEquals(now, h1.createdAt)
            assertEquals(now, h1.updatedAt)

            now += 1_000L
            val h2 = repo.create(
                userId = fx.userA,
                bookId = fx.book1,
                chapterIdx = 0,
                startLocator = "p:1",
                endLocator = "p:2",
                excerpt = "Opening line",
                note = "Great intro",
                color = "  GREEN ",
            )
            assertEquals("green", h2.color)
            assertEquals("p:2", h2.endLocator)

            now += 1_000L
            val h3 = repo.create(
                userId = fx.userA,
                bookId = fx.book2,
                chapterIdx = 1,
                startLocator = "cfi:/6/2",
                excerpt = "Another book excerpt",
                color = "purple",
            )

            // listForBook orders by chapterIdx ASC, createdAt ASC, id ASC.
            val book1List = repo.listForBook(fx.userA, fx.book1)
            assertEquals(listOf(h2.id, h1.id), book1List.map { it.id })

            // listAllForUser orders by updatedAt DESC, id DESC.
            val allList = repo.listAllForUser(fx.userA)
            assertEquals(listOf(h3.id, h2.id, h1.id), allList.map { it.id })
            assertEquals(listOf(h3.id), repo.listAllForUser(fx.userA, limit = 1).map { it.id })

            // Update note while keeping existing color when color is null.
            now += 5_000L
            val updatedNoteOnly = repo.update(fx.userA, h1.id, note = "  Added note  ", color = null)
            assertNotNull(updatedNoteOnly)
            assertEquals("Added note", updatedNoteOnly.note)
            assertEquals("amber", updatedNoteOnly.color)
            assertEquals(h1.createdAt, updatedNoteOnly.createdAt)
            assertEquals(now, updatedNoteOnly.updatedAt)

            // Recently updated h1 now leads listAllForUser.
            assertEquals(listOf(h1.id, h3.id, h2.id), repo.listAllForUser(fx.userA).map { it.id })

            // Clear note with blank string and switch color.
            now += 1_000L
            val cleared = repo.update(fx.userA, h1.id, note = "   ", color = "BLUE")
            assertNotNull(cleared)
            assertNull(cleared.note)
            assertEquals("blue", cleared.color)

            // Delete removes highlight once.
            assertTrue(repo.delete(fx.userA, h1.id))
            assertFalse(repo.delete(fx.userA, h1.id))
            assertEquals(listOf(h2.id), repo.listForBook(fx.userA, fx.book1).map { it.id })
        }
    }

    @Test
    fun `enforces strict cross-user isolation across read update and delete`() {
        createFixture().use { fx ->
            val repo = UserHighlightRepository(fx.handle.database)
            val aliceHighlight = repo.create(
                userId = fx.userA,
                bookId = fx.book1,
                chapterIdx = 1,
                startLocator = "p:4",
                excerpt = "Alice private highlight",
                note = "Alice note",
                color = "pink",
            )
            val bobHighlight = repo.create(
                userId = fx.userB,
                bookId = fx.book1,
                chapterIdx = 1,
                startLocator = "p:4",
                excerpt = "Bob highlight",
                color = "blue",
            )

            assertEquals(listOf(aliceHighlight.id), repo.listForBook(fx.userA, fx.book1).map { it.id })
            assertEquals(listOf(bobHighlight.id), repo.listForBook(fx.userB, fx.book1).map { it.id })
            assertEquals(listOf(bobHighlight.id), repo.listAllForUser(fx.userB).map { it.id })

            // Bob cannot update or delete Alice's highlight.
            assertNull(repo.update(fx.userB, aliceHighlight.id, note = "tampered", color = "amber"))
            assertFalse(repo.delete(fx.userB, aliceHighlight.id))

            // Alice's row remains intact.
            val reloaded = repo.listForBook(fx.userA, fx.book1).single()
            assertEquals("Alice note", reloaded.note)
            assertEquals("pink", reloaded.color)
        }
    }

    @Test
    fun `enforces color allowlist and input length bounds`() {
        createFixture().use { fx ->
            val repo = UserHighlightRepository(fx.handle.database)

            // Every allowlisted color succeeds.
            for (color in listOf("amber", "green", "blue", "pink", "purple")) {
                repo.create(
                    userId = fx.userA,
                    bookId = fx.book1,
                    chapterIdx = 0,
                    startLocator = "p:$color",
                    excerpt = "x".repeat(UserHighlightRepository.MAX_EXCERPT_LENGTH),
                    note = "n".repeat(UserHighlightRepository.MAX_NOTE_LENGTH),
                    color = color,
                )
            }

            val created = repo.listForBook(fx.userA, fx.book1).first()

            assertFailsWith<IllegalArgumentException> {
                repo.create(fx.userA, fx.book1, -1, "p:1", excerpt = "ok")
            }
            assertFailsWith<IllegalArgumentException> {
                repo.create(fx.userA, fx.book1, 0, "   ", excerpt = "ok")
            }
            assertFailsWith<IllegalArgumentException> {
                repo.create(fx.userA, fx.book1, 0, "p".repeat(513), excerpt = "ok")
            }
            assertFailsWith<IllegalArgumentException> {
                repo.create(fx.userA, fx.book1, 0, "p:1", endLocator = "e".repeat(513), excerpt = "ok")
            }
            assertFailsWith<IllegalArgumentException> {
                repo.create(fx.userA, fx.book1, 0, "p:1", excerpt = "   ")
            }
            assertFailsWith<IllegalArgumentException> {
                repo.create(fx.userA, fx.book1, 0, "p:1", excerpt = "x".repeat(4001))
            }
            assertFailsWith<IllegalArgumentException> {
                repo.create(fx.userA, fx.book1, 0, "p:1", excerpt = "ok", note = "n".repeat(4001))
            }
            assertFailsWith<IllegalArgumentException> {
                repo.create(fx.userA, fx.book1, 0, "p:1", excerpt = "ok", color = "red")
            }
            assertFailsWith<IllegalArgumentException> {
                repo.update(fx.userA, created.id, note = "ok", color = "yellow")
            }
            assertFailsWith<IllegalArgumentException> {
                repo.update(fx.userA, created.id, note = "n".repeat(4001), color = null)
            }
            assertFailsWith<IllegalArgumentException> {
                repo.listAllForUser(fx.userA, limit = 0)
            }
        }
    }
}
