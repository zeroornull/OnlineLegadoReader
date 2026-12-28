package com.onlinereader.source.http

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RetryAfterTest {
    private val fixedNowMs = 1_767_000_000_000L

    private fun rfc1123(epochMs: Long): String =
        DateTimeFormatter.RFC_1123_DATE_TIME
            .withZone(ZoneOffset.UTC)
            .format(Instant.ofEpochMilli(epochMs))

    @Test
    fun `parses delta seconds with safe clamping`() {
        assertEquals(1_000L, parseRetryAfterMs("1", fixedNowMs))
        assertEquals(5_000L, parseRetryAfterMs("5", fixedNowMs))
        assertEquals(5_000L, parseRetryAfterMs("  5  ", fixedNowMs))
        assertEquals(120_000L, parseRetryAfterMs("120", fixedNowMs))
        assertEquals(120_000L, parseRetryAfterMs("999", fixedNowMs))
    }

    @Test
    fun `parses RFC-1123 HTTP dates with safe clamping and rejects past dates`() {
        // RFC-1123 has 1-second resolution; 1s ahead of .600 yields a 400ms delta clamped to 1_000ms.
        assertEquals(1_000L, parseRetryAfterMs(rfc1123(fixedNowMs + 1_000L), fixedNowMs + 600L))
        assertEquals(30_000L, parseRetryAfterMs(rfc1123(fixedNowMs + 30_000L), fixedNowMs))
        assertEquals(120_000L, parseRetryAfterMs(rfc1123(fixedNowMs + 600_000L), fixedNowMs))
        assertNull(parseRetryAfterMs(rfc1123(fixedNowMs), fixedNowMs))
        assertNull(parseRetryAfterMs(rfc1123(fixedNowMs - 10_000L), fixedNowMs))
    }

    @Test
    fun `returns null for blank zero negative malformed and overflowing inputs`() {
        val invalid = listOf(
            null,
            "",
            "   ",
            "0",
            "-5",
            "abc",
            "2026-12-28T10:00:00Z",
            "99999999999999999999999",
        )
        for (raw in invalid) {
            assertNull(parseRetryAfterMs(raw, fixedNowMs), "Expected null for Retry-After='$raw'")
        }
    }

    @Test
    fun `looks up Retry-After header case-insensitively on HttpResponseData`() {
        val lower = HttpResponseData(
            finalUrl = "https://example.test",
            statusCode = 429,
            headers = mapOf("retry-after" to listOf("7")),
        )
        assertEquals(7_000L, lower.retryAfterMs)
        assertEquals(7_000L, lower.retryAfterMs(fixedNowMs))

        val mixedWithBlank = HttpResponseData(
            finalUrl = "https://example.test",
            statusCode = 503,
            headers = mapOf("RETRY-AFTER" to listOf("", rfc1123(fixedNowMs + 12_000L))),
        )
        assertEquals(12_000L, mixedWithBlank.retryAfterMs(fixedNowMs))

        val absent = HttpResponseData(finalUrl = "https://example.test", statusCode = 403)
        assertNull(absent.retryAfterMs)
    }
}
