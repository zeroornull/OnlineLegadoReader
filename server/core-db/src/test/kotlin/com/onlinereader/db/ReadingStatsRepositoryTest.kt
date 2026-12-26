package com.onlinereader.db

import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ReadingStatsRepositoryTest {
    private data class Fixture(
        val tempDir: Path,
        val handle: DatabaseHandle,
        val userA: Long,
        val userB: Long,
        val book1: Long,
        val book2: Long,
        val book3: Long,
    ) : AutoCloseable {
        override fun close() {
            handle.close()
            tempDir.toFile().deleteRecursively()
        }
    }

    private fun createFixture(): Fixture {
        val tempDir = Files.createTempDirectory("online-reader-stats-test")
        val handle = DatabaseFactory.init(
            DatabaseConfig(type = DbType.SQLITE, sqlitePath = tempDir.resolve("stats.db").toString()),
        )
        val now = 1_700_000_000_000L
        var userA = 0L
        var userB = 0L
        var book1 = 0L
        var book2 = 0L
        var book3 = 0L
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
                it[type] = "ONLINE"
                it[name] = "Dune"
                it[author] = "Frank Herbert"
                it[coverUrl] = "https://example.com/dune.jpg"
                it[updatedAt] = now
            }[BooksTable.id]
            book2 = BooksTable.insert {
                it[type] = "LOCAL_EPUB"
                it[ownerId] = userA
                it[name] = "Foundation"
                it[author] = "Isaac Asimov"
                it[updatedAt] = now
            }[BooksTable.id]
            book3 = BooksTable.insert {
                it[type] = "LOCAL_TXT"
                it[ownerId] = userB
                it[name] = "Bob Book"
                it[author] = "Author B"
                it[updatedAt] = now
            }[BooksTable.id]
        }
        return Fixture(tempDir, handle, userA, userB, book1, book2, book3)
    }

    @Test
    fun `atomically accumulates heartbeats and clamps spoofed deltas`() {
        createFixture().use { fx ->
            val repo = ReadingStatsRepository(fx.handle.database)

            val first = repo.recordHeartbeat(
                userId = fx.userA,
                bookId = fx.book1,
                statDate = "2026-12-26",
                deltaSeconds = 45,
                deltaChapters = 1,
                deltaChars = 3_500L,
                nowMs = 10_000L,
            )
            assertEquals(45, first.durationSeconds)
            assertEquals(1, first.chaptersRead)
            assertEquals(3_500L, first.charsRead)
            assertEquals(10_000L, first.updatedAt)

            // Huge spoofed values clamp to (600, 20, 500_000).
            val clampedHigh = repo.recordHeartbeat(
                userId = fx.userA,
                bookId = fx.book1,
                statDate = "2026-12-26",
                deltaSeconds = 999_999,
                deltaChapters = 500,
                deltaChars = 99_999_999L,
                nowMs = 20_000L,
            )
            assertEquals(645, clampedHigh.durationSeconds)
            assertEquals(21, clampedHigh.chaptersRead)
            assertEquals(503_500L, clampedHigh.charsRead)
            assertEquals(20_000L, clampedHigh.updatedAt)

            // Negative/zero values clamp to (1, 0, 0), and stale nowMs never moves updatedAt backwards.
            val clampedLow = repo.recordHeartbeat(
                userId = fx.userA,
                bookId = fx.book1,
                statDate = "2026-12-26",
                deltaSeconds = -50,
                deltaChapters = -3,
                deltaChars = -1_000L,
                nowMs = 5_000L,
            )
            assertEquals(646, clampedLow.durationSeconds)
            assertEquals(21, clampedLow.chaptersRead)
            assertEquals(503_500L, clampedLow.charsRead)
            assertEquals(20_000L, clampedLow.updatedAt)
        }
    }

    @Test
    fun `computes 7 and 30 day summaries top books and streaks with strict user isolation`() {
        createFixture().use { fx ->
            val repo = ReadingStatsRepository(fx.handle.database)
            val today = LocalDate.of(2026, 12, 26)

            // Alice reads 9 consecutive days ending on today so streak exceeds a 7-day window.
            for (offset in 0..8) {
                val dateStr = today.minusDays(offset.toLong()).toString()
                repo.recordHeartbeat(
                    userId = fx.userA,
                    bookId = fx.book1,
                    statDate = dateStr,
                    deltaSeconds = 120,
                    deltaChapters = 1,
                    deltaChars = 2_000L,
                    nowMs = 1_000L + offset,
                )
            }
            // Add book2 inside 7-day window with more duration on today than book1 total? No, 100s on today + 100s yesterday.
            repo.recordHeartbeat(fx.userA, fx.book2, today.toString(), deltaSeconds = 300, deltaChapters = 2, deltaChars = 5_000L, nowMs = 2_000L)
            repo.recordHeartbeat(fx.userA, fx.book2, today.minusDays(1).toString(), deltaSeconds = 600, deltaChapters = 3, deltaChars = 9_000L, nowMs = 2_100L)

            // Future record for Alice should be ignored by summary ending on today.
            repo.recordHeartbeat(fx.userA, fx.book2, today.plusDays(1).toString(), deltaSeconds = 600, deltaChapters = 5, deltaChars = 10_000L, nowMs = 3_000L)

            // Bob logs heavy reading that must NOT leak into Alice's summary.
            repo.recordHeartbeat(fx.userB, fx.book3, today.toString(), deltaSeconds = 600, deltaChapters = 10, deltaChars = 100_000L, nowMs = 4_000L)

            val summary7 = repo.getSummary(fx.userA, days = 7, todayDate = today.toString())
            assertEquals(7, summary7.daily.size)
            assertEquals(today.minusDays(6).toString(), summary7.daily.first().statDate)
            assertEquals(today.toString(), summary7.daily.last().statDate)
            assertEquals(7L * 120L + 900L, summary7.totalSeconds)
            assertEquals(7L + 5L, summary7.totalChapters)
            assertEquals(7L * 2_000L + 14_000L, summary7.totalChars)
            assertEquals(2, summary7.activeBooks)
            assertEquals(9, summary7.streakDays)
            assertEquals(listOf(fx.book2, fx.book1), summary7.topBooks.map { it.bookId })
            assertEquals("Foundation", summary7.topBooks[0].bookName)
            assertEquals("Dune", summary7.topBooks[1].bookName)
            assertEquals("https://example.com/dune.jpg", summary7.topBooks[1].coverUrl)

            val summary30 = repo.getSummary(fx.userA, days = 30, todayDate = today.toString())
            assertEquals(30, summary30.daily.size)
            assertEquals(9L * 120L + 900L, summary30.totalSeconds)
            assertEquals(9L + 5L, summary30.totalChapters)
            assertEquals(9L * 2_000L + 14_000L, summary30.totalChars)
            assertEquals(9, summary30.streakDays)
            // Across 30 days book1 has 1080s vs book2 900s, so book1 ranks first.
            assertEquals(listOf(fx.book1, fx.book2), summary30.topBooks.map { it.bookId })
            assertTrue(summary30.daily.take(21).all { it.durationSeconds == 0L })

            // Bob sees only his own reading.
            val bobSummary = repo.getSummary(fx.userB, days = 7, todayDate = today.toString())
            assertEquals(600L, bobSummary.totalSeconds)
            assertEquals(1, bobSummary.activeBooks)
            assertEquals(1, bobSummary.streakDays)
            assertEquals(listOf(fx.book3), bobSummary.topBooks.map { it.bookId })
        }
    }

    @Test
    fun `handles yesterday-only streak broken streak and date validation`() {
        createFixture().use { fx ->
            val repo = ReadingStatsRepository(fx.handle.database)
            val today = LocalDate.of(2026, 12, 26)

            // Active yesterday and 2 days ago (not yet today) -> streak = 2.
            repo.recordHeartbeat(fx.userA, fx.book1, today.minusDays(1).toString(), deltaSeconds = 60, nowMs = 1L)
            repo.recordHeartbeat(fx.userA, fx.book1, today.minusDays(2).toString(), deltaSeconds = 60, nowMs = 2L)
            assertEquals(2, repo.getSummary(fx.userA, days = 7, todayDate = today.toString()).streakDays)

            // Querying 2 days later (missed yesterday & today) -> streak = 0.
            assertEquals(0, repo.getSummary(fx.userA, days = 7, todayDate = today.plusDays(2).toString()).streakDays)

            // Reading today with a gap on yesterday -> streak = 1 (checked on userB).
            repo.recordHeartbeat(fx.userB, fx.book3, today.toString(), deltaSeconds = 60, nowMs = 3L)
            repo.recordHeartbeat(fx.userB, fx.book3, today.minusDays(2).toString(), deltaSeconds = 60, nowMs = 4L)
            assertEquals(1, repo.getSummary(fx.userB, days = 7, todayDate = today.toString()).streakDays)

            assertFailsWith<IllegalArgumentException> {
                repo.recordHeartbeat(fx.userA, fx.book1, "2026-02-30", deltaSeconds = 30)
            }
            assertFailsWith<IllegalArgumentException> {
                repo.recordHeartbeat(fx.userA, fx.book1, "2026-1-5", deltaSeconds = 30)
            }
            assertFailsWith<IllegalArgumentException> {
                repo.getSummary(fx.userA, days = 0, todayDate = today.toString())
            }
            assertFailsWith<IllegalArgumentException> {
                repo.getSummary(fx.userA, days = 7, todayDate = "not-a-date")
            }
            assertFailsWith<IllegalArgumentException> {
                repo.getSummary(fx.userA, days = 7, todayDate = today.toString(), topBooksLimit = 0)
            }
        }
    }
}
