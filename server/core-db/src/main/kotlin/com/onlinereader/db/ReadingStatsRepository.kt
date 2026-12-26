package com.onlinereader.db

import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.sql.Connection
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle

data class ReadingDailyStatRecord(
    val userId: Long,
    val statDate: String,
    val bookId: Long,
    val durationSeconds: Int,
    val chaptersRead: Int,
    val charsRead: Long,
    val updatedAt: Long,
)

data class DailyStatPoint(
    val statDate: String,
    val durationSeconds: Long,
    val chaptersRead: Long,
    val charsRead: Long,
)

data class BookStatEntry(
    val bookId: Long,
    val bookName: String,
    val author: String,
    val coverUrl: String?,
    val durationSeconds: Long,
    val chaptersRead: Long,
    val charsRead: Long,
    val lastReadDate: String,
)

data class ReadingStatsSummary(
    val totalSeconds: Long,
    val totalChapters: Long,
    val totalChars: Long,
    val streakDays: Int,
    val activeBooks: Int,
    val daily: List<DailyStatPoint>,
    val topBooks: List<BookStatEntry>,
)

/**
 * Per-user daily reading telemetry backed by [ReadingDailyStatsTable].
 *
 * Heartbeats use atomic `ON CONFLICT ... DO UPDATE` counter increments with strict
 * per-call clamping to prevent spoofed payloads from corrupting statistics.
 */
class ReadingStatsRepository(
    private val database: Database,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    fun recordHeartbeat(
        userId: Long,
        bookId: Long,
        statDate: String,
        deltaSeconds: Int,
        deltaChapters: Int = 0,
        deltaChars: Long = 0L,
        nowMs: Long = clock(),
    ): ReadingDailyStatRecord {
        val parsedDate = parseIsoDate(statDate, "statDate")
        val normalizedDate = parsedDate.format(ISO_FORMATTER)
        val clampedSeconds = deltaSeconds.coerceIn(MIN_DELTA_SECONDS, MAX_DELTA_SECONDS)
        val clampedChapters = deltaChapters.coerceIn(0, MAX_DELTA_CHAPTERS)
        val clampedChars = deltaChars.coerceIn(0L, MAX_DELTA_CHARS)

        return transaction(database) {
            val conn = connection.connection as Connection
            conn.prepareStatement(UPSERT_HEARTBEAT_SQL).use { ps ->
                ps.setLong(1, userId)
                ps.setString(2, normalizedDate)
                ps.setLong(3, bookId)
                ps.setInt(4, clampedSeconds)
                ps.setInt(5, clampedChapters)
                ps.setLong(6, clampedChars)
                ps.setLong(7, nowMs)
                ps.executeUpdate()
            }

            conn.prepareStatement(SELECT_ROW_SQL).use { ps ->
                ps.setLong(1, userId)
                ps.setString(2, normalizedDate)
                ps.setLong(3, bookId)
                ps.executeQuery().use { rs ->
                    check(rs.next()) {
                        "Failed to read reading_daily_stats row after upsert for ($userId, $normalizedDate, $bookId)."
                    }
                    ReadingDailyStatRecord(
                        userId = rs.getLong(1),
                        statDate = rs.getString(2),
                        bookId = rs.getLong(3),
                        durationSeconds = rs.getInt(4),
                        chaptersRead = rs.getInt(5),
                        charsRead = rs.getLong(6),
                        updatedAt = rs.getLong(7),
                    )
                }
            }
        }
    }

    /**
     * Returns a user-scoped reading summary covering `[todayDate - (days - 1), todayDate]`.
     *
     * [ReadingStatsSummary.daily] always contains `days` contiguous points in ascending
     * calendar order (zero-filled for inactive days). [ReadingStatsSummary.streakDays]
     * counts consecutive active days (`duration_seconds > 0`) ending on `todayDate`, or
     * on `todayDate - 1` when the user has not logged reading time yet today.
     */
    fun getSummary(
        userId: Long,
        days: Int = DEFAULT_SUMMARY_DAYS,
        todayDate: String = currentUtcDate(),
        topBooksLimit: Int = DEFAULT_TOP_BOOKS_LIMIT,
    ): ReadingStatsSummary {
        require(days > 0) { "days must be positive." }
        require(topBooksLimit > 0) { "topBooksLimit must be positive." }

        val boundedDays = days.coerceAtMost(MAX_SUMMARY_DAYS)
        val boundedTopBooks = topBooksLimit.coerceAtMost(MAX_TOP_BOOKS_LIMIT)
        val today = parseIsoDate(todayDate, "todayDate")
        val normalizedToday = today.format(ISO_FORMATTER)
        val startDate = today.minusDays((boundedDays - 1).toLong())
        val normalizedStart = startDate.format(ISO_FORMATTER)

        return transaction(database) {
            val conn = connection.connection as Connection

            val dailyMap = HashMap<String, DailyStatPoint>()
            conn.prepareStatement(SELECT_DAILY_TOTALS_SQL).use { ps ->
                ps.setLong(1, userId)
                ps.setString(2, normalizedStart)
                ps.setString(3, normalizedToday)
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        val dateStr = rs.getString(1)
                        dailyMap[dateStr] = DailyStatPoint(
                            statDate = dateStr,
                            durationSeconds = rs.getLong(2),
                            chaptersRead = rs.getLong(3),
                            charsRead = rs.getLong(4),
                        )
                    }
                }
            }

            val daily = ArrayList<DailyStatPoint>(boundedDays)
            var totalSeconds = 0L
            var totalChapters = 0L
            var totalChars = 0L
            var cursor = startDate
            for (i in 0 until boundedDays) {
                val dateStr = cursor.format(ISO_FORMATTER)
                val point = dailyMap[dateStr] ?: DailyStatPoint(
                    statDate = dateStr,
                    durationSeconds = 0L,
                    chaptersRead = 0L,
                    charsRead = 0L,
                )
                daily.add(point)
                totalSeconds += point.durationSeconds
                totalChapters += point.chaptersRead
                totalChars += point.charsRead
                cursor = cursor.plusDays(1)
            }

            val activeBooks = conn.prepareStatement(SELECT_ACTIVE_BOOKS_SQL).use { ps ->
                ps.setLong(1, userId)
                ps.setString(2, normalizedStart)
                ps.setString(3, normalizedToday)
                ps.executeQuery().use { rs ->
                    if (rs.next()) rs.getInt(1) else 0
                }
            }

            val topBooks = ArrayList<BookStatEntry>()
            conn.prepareStatement(SELECT_TOP_BOOKS_SQL).use { ps ->
                ps.setLong(1, userId)
                ps.setString(2, normalizedStart)
                ps.setString(3, normalizedToday)
                ps.setInt(4, boundedTopBooks)
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        topBooks.add(
                            BookStatEntry(
                                bookId = rs.getLong(1),
                                bookName = rs.getString(2),
                                author = rs.getString(3),
                                coverUrl = rs.getString(4),
                                durationSeconds = rs.getLong(5),
                                chaptersRead = rs.getLong(6),
                                charsRead = rs.getLong(7),
                                lastReadDate = rs.getString(8),
                            ),
                        )
                    }
                }
            }

            val streakDays = computeStreakDays(conn, userId, today, normalizedToday)

            ReadingStatsSummary(
                totalSeconds = totalSeconds,
                totalChapters = totalChapters,
                totalChars = totalChars,
                streakDays = streakDays,
                activeBooks = activeBooks,
                daily = daily,
                topBooks = topBooks,
            )
        }
    }

    private fun computeStreakDays(
        conn: Connection,
        userId: Long,
        today: LocalDate,
        normalizedToday: String,
    ): Int {
        var streak = 0
        var expectedDate: LocalDate? = null
        val yesterday = today.minusDays(1)

        conn.prepareStatement(SELECT_ACTIVE_DATES_DESC_SQL).use { ps ->
            ps.setLong(1, userId)
            ps.setString(2, normalizedToday)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val dateStr = rs.getString(1)
                    val date = try {
                        LocalDate.parse(dateStr, STRICT_ISO_FORMATTER)
                    } catch (_: DateTimeParseException) {
                        continue
                    }

                    if (expectedDate == null) {
                        if (date == today || date == yesterday) {
                            streak = 1
                            expectedDate = date.minusDays(1)
                        } else {
                            break
                        }
                    } else if (date == expectedDate) {
                        streak += 1
                        expectedDate = date.minusDays(1)
                    } else if (date.isBefore(expectedDate)) {
                        break
                    }
                }
            }
        }
        return streak
    }

    private fun currentUtcDate(): String =
        Instant.ofEpochMilli(clock()).atZone(ZoneOffset.UTC).toLocalDate().format(ISO_FORMATTER)

    private fun parseIsoDate(raw: String, fieldName: String): LocalDate {
        val cleaned = raw.trim()
        require(ISO_DATE_REGEX.matches(cleaned)) {
            "$fieldName must use YYYY-MM-DD format."
        }
        return try {
            LocalDate.parse(cleaned, STRICT_ISO_FORMATTER)
        } catch (ex: DateTimeParseException) {
            throw IllegalArgumentException("$fieldName is not a valid calendar date: '$raw'.", ex)
        }
    }

    companion object {
        const val MIN_DELTA_SECONDS: Int = 1
        const val MAX_DELTA_SECONDS: Int = 600
        const val MAX_DELTA_CHAPTERS: Int = 20
        const val MAX_DELTA_CHARS: Long = 500_000L
        const val DEFAULT_SUMMARY_DAYS: Int = 30
        const val MAX_SUMMARY_DAYS: Int = 365
        const val DEFAULT_TOP_BOOKS_LIMIT: Int = 10
        const val MAX_TOP_BOOKS_LIMIT: Int = 100

        private val ISO_DATE_REGEX = Regex("^\\d{4}-\\d{2}-\\d{2}$")
        private val ISO_FORMATTER: DateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE
        private val STRICT_ISO_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("uuuu-MM-dd").withResolverStyle(ResolverStyle.STRICT)

        private val UPSERT_HEARTBEAT_SQL: String =
            """
            INSERT INTO reading_daily_stats (
                user_id,
                stat_date,
                book_id,
                duration_seconds,
                chapters_read,
                chars_read,
                updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (user_id, stat_date, book_id) DO UPDATE SET
                duration_seconds = reading_daily_stats.duration_seconds + excluded.duration_seconds,
                chapters_read = reading_daily_stats.chapters_read + excluded.chapters_read,
                chars_read = reading_daily_stats.chars_read + excluded.chars_read,
                updated_at = CASE
                    WHEN excluded.updated_at > reading_daily_stats.updated_at THEN excluded.updated_at
                    ELSE reading_daily_stats.updated_at
                END
            """.trimIndent()

        private val SELECT_ROW_SQL: String =
            """
            SELECT user_id, stat_date, book_id, duration_seconds, chapters_read, chars_read, updated_at
            FROM reading_daily_stats
            WHERE user_id = ? AND stat_date = ? AND book_id = ?
            """.trimIndent()

        private val SELECT_DAILY_TOTALS_SQL: String =
            """
            SELECT
                stat_date,
                SUM(duration_seconds) AS total_duration,
                SUM(chapters_read) AS total_chapters,
                SUM(chars_read) AS total_chars
            FROM reading_daily_stats
            WHERE user_id = ?
              AND stat_date >= ?
              AND stat_date <= ?
            GROUP BY stat_date
            ORDER BY stat_date ASC
            """.trimIndent()

        private val SELECT_ACTIVE_BOOKS_SQL: String =
            """
            SELECT COUNT(DISTINCT book_id)
            FROM reading_daily_stats
            WHERE user_id = ?
              AND stat_date >= ?
              AND stat_date <= ?
              AND duration_seconds > 0
            """.trimIndent()

        private val SELECT_TOP_BOOKS_SQL: String =
            """
            SELECT
                rs.book_id,
                COALESCE(b.name, ''),
                COALESCE(b.author, ''),
                b.cover_url,
                SUM(rs.duration_seconds) AS total_duration,
                SUM(rs.chapters_read) AS total_chapters,
                SUM(rs.chars_read) AS total_chars,
                MAX(rs.stat_date) AS last_read_date
            FROM reading_daily_stats rs
            LEFT JOIN books b ON b.id = rs.book_id
            WHERE rs.user_id = ?
              AND rs.stat_date >= ?
              AND rs.stat_date <= ?
            GROUP BY rs.book_id, b.name, b.author, b.cover_url
            ORDER BY total_duration DESC, total_chars DESC, rs.book_id ASC
            LIMIT ?
            """.trimIndent()

        private val SELECT_ACTIVE_DATES_DESC_SQL: String =
            """
            SELECT DISTINCT stat_date
            FROM reading_daily_stats
            WHERE user_id = ?
              AND stat_date <= ?
              AND duration_seconds > 0
            ORDER BY stat_date DESC
            """.trimIndent()
    }
}
