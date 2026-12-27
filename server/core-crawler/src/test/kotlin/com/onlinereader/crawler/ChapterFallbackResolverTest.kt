package com.onlinereader.crawler

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChapterFallbackResolverTest {
    @Test
    fun `parseChapterNumber parses Arabic and Chinese headings and rejects invalid or missing numbers`() {
        assertEquals(1L, ChapterTitleMatcher.parseChapterNumber("第一章"))
        assertEquals(12L, ChapterTitleMatcher.parseChapterNumber("第十二章"))
        assertEquals(12L, ChapterTitleMatcher.parseChapterNumber("第12章 破局"))
        assertEquals(105L, ChapterTitleMatcher.parseChapterNumber("第一百零五回"))
        assertEquals(2024L, ChapterTitleMatcher.parseChapterNumber("第两千零二十四节"))
        assertEquals(203L, ChapterTitleMatcher.parseChapterNumber("第203节"))
        assertEquals(42L, ChapterTitleMatcher.parseChapterNumber("Chapter 42"))
        assertEquals(7L, ChapterTitleMatcher.parseChapterNumber("Ch. 7"))
        assertEquals(1L, ChapterTitleMatcher.parseChapterNumber("卷二 第一章 初遇"))
        assertEquals(105L, ChapterTitleMatcher.parseChapterNumber("第一零五章"))

        assertNull(ChapterTitleMatcher.parseChapterNumber("零"))
        assertNull(ChapterTitleMatcher.parseChapterNumber("两"))
        assertNull(ChapterTitleMatcher.parseChapterNumber("第零章"))
        assertNull(ChapterTitleMatcher.parseChapterNumber("第两章"))
        assertNull(ChapterTitleMatcher.parseChapterNumber("序章"))
        assertNull(ChapterTitleMatcher.parseChapterNumber("番外 后日谈"))
        assertNull(ChapterTitleMatcher.parseChapterNumber(""))
        assertNull(ChapterTitleMatcher.parseChapterNumber("2024年 总结"))
    }

    @Test
    fun `normalizeChapterTitle normalizes fullwidth ASCII, bracketed noise, punctuation, whitespace, and case`() {
        assertEquals(
            "chapter 42 the answer",
            ChapterTitleMatcher.normalizeChapterTitle("  Ｃｈａｐｔｅｒ　４２：The   Answer!（求月票）【加更】[精校] (1/2) "),
        )
        assertEquals(
            "第十二章 破局",
            ChapterTitleMatcher.normalizeChapterTitle("第十二章：破局（求月票）"),
        )
        assertEquals(
            "精校",
            ChapterTitleMatcher.normalizeChapterTitle("[精校]"),
        )
        assertEquals("", ChapterTitleMatcher.normalizeChapterTitle("!!! ..."))
    }

    @Test
    fun `findBestMatchingChapterIndex handles exact, numeral, bracket stripping, tiebreak, volume guard, and rejection`() {
        // Exact match with bracket noise stripped
        assertEquals(
            1,
            ChapterTitleMatcher.findBestMatchingChapterIndex(
                targetTitle = "第十二章 破局（求月票）",
                targetIndex = 11,
                candidateTitles = listOf("第十一章 入局", "第12章 破局", "第十三章 出局"),
            ),
        )
        assertEquals(
            2,
            ChapterTitleMatcher.findBestMatchingChapterIndex(
                targetTitle = "第十二章 破局（1/2）【加更】",
                targetIndex = 11,
                candidateTitles = listOf("第十章 序", "第十一章 入局", "第十二章：破局[精校]"),
            ),
        )

        // Exact title tiebreak picks closest index
        assertEquals(
            2,
            ChapterTitleMatcher.findBestMatchingChapterIndex(
                targetTitle = "卷二 第一章",
                targetIndex = 50,
                candidateTitles = listOf("卷一 第一章", "卷三 第一章", "卷二 第一章"),
            ),
        )
        assertEquals(
            2,
            ChapterTitleMatcher.findBestMatchingChapterIndex(
                targetTitle = "第一章",
                targetIndex = 20,
                candidateTitles = listOf("第一章", "第一章", "第一章"),
            ),
        )
        assertEquals(
            1,
            ChapterTitleMatcher.findBestMatchingChapterIndex(
                targetTitle = "第一章",
                targetIndex = 1,
                candidateTitles = listOf("第一章", "第一章", "第一章"),
            ),
        )
        // Suffix match beats a closer index with the same chapter number but different subtitle
        assertEquals(
            1,
            ChapterTitleMatcher.findBestMatchingChapterIndex(
                targetTitle = "第十二章 破局",
                targetIndex = 11,
                candidateTitles = listOf("第12章 番外", "第12章 破局"),
            ),
        )

        // Volume conflict prevents confusing 卷二 第一章 with 卷一 第一章
        assertNull(
            ChapterTitleMatcher.findBestMatchingChapterIndex(
                targetTitle = "卷二 第一章",
                targetIndex = 50,
                candidateTitles = listOf("卷一 第一章"),
            ),
        )

        // High similarity without conflicting chapter number
        assertEquals(
            1,
            ChapterTitleMatcher.findBestMatchingChapterIndex(
                targetTitle = "序章 风暴前夜",
                targetIndex = 0,
                candidateTitles = listOf("终章 尾声", "序章 风暴前夕"),
            ),
        )

        // Rejects unrelated chapters even at the exact same numeric index
        assertNull(
            ChapterTitleMatcher.findBestMatchingChapterIndex(
                targetTitle = "第12章 破局",
                targetIndex = 0,
                candidateTitles = listOf("第99章 完全无关的终章", "序言"),
            ),
        )
    }

    @Test
    fun `SuspiciousChapterDetector flags empty, placeholder, and too-short bodies while keeping valid prose`() {
        val empty = SuspiciousChapterDetector.assess("   \n\t  ")
        assertTrue(empty.isSuspicious)
        assertEquals(SuspiciousChapterDetector.REASON_EMPTY_CONTENT, empty.reason)

        val loading = SuspiciousChapterDetector.assess("内容加载失败，请稍后刷新")
        assertTrue(loading.isSuspicious)
        assertEquals(SuspiciousChapterDetector.REASON_PLACEHOLDER_TEXT, loading.reason)

        val vipFullwidth = SuspiciousChapterDetector.assess("本章为ＶＩＰ，请登录后阅读全文。")
        assertTrue(vipFullwidth.isSuspicious)
        assertEquals(SuspiciousChapterDetector.REASON_PLACEHOLDER_TEXT, vipFullwidth.reason)

        val short = SuspiciousChapterDetector.assess("谢谢大家的月票支持，今天先更到这里。")
        assertTrue(short.isSuspicious)
        assertEquals(SuspiciousChapterDetector.REASON_TOO_SHORT, short.reason)

        // Real 600+ char prose that merely mentions "防盗" must NOT be flagged
        val validProse = buildString {
            append("夜色沉沉，城门外的护林人把防盗门栓仔细检查了两遍。")
            repeat(24) {
                append("林间风声渐紧，远处的灯塔在雨雾中忽明忽暗，众人静静等待黎明到来。")
            }
        }
        assertTrue(validProse.length > 600)
        val ok = SuspiciousChapterDetector.assess(validProse)
        assertFalse(ok.isSuspicious)
        assertNull(ok.reason)
    }

    @Test
    fun `valid primary success short-circuits with zero candidate calls`() = runBlocking {
        val resolver = ChapterFallbackResolver()
        val calls = AtomicInteger(0)
        val validContent = "这是一段足够长的正文内容。".repeat(10)

        val result = resolver.resolve(
            primarySourceId = "primary",
            primarySourceName = "Primary",
            primaryChapterUrl = "https://primary.example/ch1",
            primaryOutcome = PrimaryChapterOutcome.Success(validContent, "第1章 开始"),
            candidates = listOf(FallbackCandidateSource("cand-1", "Cand 1", payload = "c1")),
        ) {
            calls.incrementAndGet()
            FallbackChapterHit("第1章 开始", "https://c1.example/ch1", validContent)
        }

        assertNotNull(result)
        assertEquals(0, calls.get())
        assertFalse(result.fallbackUsed)
        assertEquals("primary", result.resolvedSourceId)
        assertEquals("https://primary.example/ch1", result.resolvedChapterUrl)
        assertEquals(validContent, result.content)
        assertTrue(result.attempts.isEmpty())
    }

    @Test
    fun `primary failure falls back to candidate 2 when candidate 1 fails`() = runBlocking {
        val tracker = SourceHealthTracker()
        val resolver = ChapterFallbackResolver(healthTracker = tracker)
        val cleanContent = "备用书源返回的正文内容非常完整，足以正常阅读。".repeat(6)
        val calledIds = mutableListOf<String>()

        val result = resolver.resolve(
            primarySourceId = "primary",
            primarySourceName = "Primary",
            primaryChapterUrl = "https://primary.example/ch2",
            primaryOutcome = PrimaryChapterOutcome.Failure("HTTP 502", "UPSTREAM_502"),
            candidates = listOf(
                FallbackCandidateSource("cand-low", "Low", healthScore = 40.0, payload = "low"),
                FallbackCandidateSource("cand-high", "High", healthScore = 90.0, payload = "high"),
            ),
        ) { cand ->
            calledIds.add(cand.sourceId)
            if (cand.sourceId == "cand-high") {
                throw RuntimeException("connection reset")
            }
            FallbackChapterHit("第2章 转折", "https://low.example/ch2", cleanContent)
        }

        assertNotNull(result)
        assertEquals(listOf("cand-high", "cand-low"), calledIds)
        assertTrue(result.fallbackUsed)
        assertEquals(ChapterFallbackResolver.REASON_PRIMARY_FAILED, result.reason)
        assertEquals("cand-low", result.resolvedSourceId)
        assertEquals("https://low.example/ch2", result.resolvedChapterUrl)
        assertEquals(cleanContent, result.content)
        assertEquals(2, result.attempts.size)
        assertFalse(result.attempts[0].ok)
        assertTrue(result.attempts[1].ok)
        assertEquals(1L, tracker.snapshot("cand-high").failureCount)
        assertEquals(1L, tracker.snapshot("cand-low").successCount)
    }

    @Test
    fun `primary short placeholder recovers with clean candidate content`() = runBlocking {
        val resolver = ChapterFallbackResolver()
        val cleanContent = "这是来自健康备用书源的完整章节正文，没有任何占位提示。".repeat(6)

        val result = resolver.resolve(
            primarySourceId = "primary",
            primarySourceName = "Primary",
            primaryChapterUrl = "https://primary.example/ch3",
            primaryOutcome = PrimaryChapterOutcome.Success("正在加载，请稍后刷新", "第3章 推进"),
            candidates = listOf(FallbackCandidateSource("cand-1", "Cand 1", payload = "c1")),
        ) {
            FallbackChapterHit("第3章 推进", "https://c1.example/ch3", cleanContent)
        }

        assertNotNull(result)
        assertTrue(result.fallbackUsed)
        assertEquals(SuspiciousChapterDetector.REASON_PLACEHOLDER_TEXT, result.reason)
        assertEquals("cand-1", result.resolvedSourceId)
        assertEquals(cleanContent, result.content)
    }

    @Test
    fun `primary genuine short success is preserved when all candidates fail`() = runBlocking {
        val resolver = ChapterFallbackResolver()
        val shortAuthorNote = "感谢各位书友一路陪伴，正文到此完结。"

        val result = resolver.resolve(
            primarySourceId = "primary",
            primarySourceName = "Primary",
            primaryChapterUrl = "https://primary.example/epilogue",
            primaryOutcome = PrimaryChapterOutcome.Success(shortAuthorNote, "后记"),
            candidates = listOf(
                FallbackCandidateSource("cand-1", "Cand 1", healthScore = 80.0, payload = "c1"),
                FallbackCandidateSource("cand-2", "Cand 2", healthScore = 70.0, payload = "c2"),
            ),
        ) { cand ->
            if (cand.sourceId == "cand-1") null else throw RuntimeException("timeout")
        }

        assertNotNull(result)
        assertFalse(result.fallbackUsed)
        assertEquals("primary", result.resolvedSourceId)
        assertEquals(shortAuthorNote, result.content)
        assertEquals(2, result.attempts.size)
        assertTrue(result.attempts.all { !it.ok })
    }

    @Test
    fun `primary failure returns null when all candidates fail or miss`() = runBlocking {
        val resolver = ChapterFallbackResolver()

        val result = resolver.resolve(
            primarySourceId = "primary",
            primarySourceName = "Primary",
            primaryChapterUrl = "https://primary.example/ch9",
            primaryOutcome = PrimaryChapterOutcome.Failure("HTTP 500"),
            candidates = listOf(
                FallbackCandidateSource("cand-1", "Cand 1", payload = "c1"),
                FallbackCandidateSource("cand-2", "Cand 2", payload = "c2"),
            ),
        ) { cand ->
            if (cand.sourceId == "cand-1") null else throw RuntimeException("boom")
        }

        assertNull(result)
    }

    @Test
    fun `primary failure uses longest non-empty non-placeholder short fallback when no full chapter exists`() = runBlocking {
        val resolver = ChapterFallbackResolver()

        val result = resolver.resolve(
            primarySourceId = "primary",
            primarySourceName = "Primary",
            primaryChapterUrl = "https://primary.example/ch10",
            primaryOutcome = PrimaryChapterOutcome.Failure("HTTP 503"),
            candidates = listOf(
                FallbackCandidateSource("cand-placeholder", "Placeholder", healthScore = 95.0, payload = "p"),
                FallbackCandidateSource("cand-short-1", "Short 1", healthScore = 80.0, payload = "s1"),
                FallbackCandidateSource("cand-short-2", "Short 2", healthScore = 70.0, payload = "s2"),
            ),
        ) { cand ->
            when (cand.sourceId) {
                "cand-placeholder" -> FallbackChapterHit("后记", "https://p.example/1", "内容加载失败，请稍后刷新")
                "cand-short-1" -> FallbackChapterHit("后记", "https://s1.example/1", "短后记。")
                else -> FallbackChapterHit("后记", "https://s2.example/1", "这是一段较长的简短后记，依然不足五十字。")
            }
        }

        assertNotNull(result)
        assertTrue(result.fallbackUsed)
        assertEquals("cand-short-2", result.resolvedSourceId)
        assertEquals(ChapterFallbackResolver.REASON_PRIMARY_FAILED, result.reason)
    }

    @Test
    fun `open-circuit candidates are skipped cleanly without calling candidateFetcher`() = runBlocking {
        val clock = AtomicLong(1_000L)
        val breaker = SourceCircuitBreaker(failureThreshold = 2, cooldownMs = 60_000L, clockMs = { clock.get() })
        val tracker = SourceHealthTracker(circuitBreaker = breaker, clockMs = { clock.get() })
        tracker.recordFailure("open-src", latencyMs = 100L)
        tracker.recordFailure("open-src", latencyMs = 100L)

        val resolver = ChapterFallbackResolver(healthTracker = tracker, clockMs = { clock.get() })
        val calledIds = mutableListOf<String>()
        val cleanContent = "健康备用源的正文内容。".repeat(10)

        val result = resolver.resolve(
            primarySourceId = "primary",
            primarySourceName = "Primary",
            primaryChapterUrl = null,
            primaryOutcome = PrimaryChapterOutcome.Failure("boom"),
            candidates = listOf(
                FallbackCandidateSource("open-src", "Open", healthScore = 99.0, payload = "open"),
                FallbackCandidateSource("primary", "Primary Dup", healthScore = 99.0, payload = "dup"),
                FallbackCandidateSource("healthy-src", "Healthy", healthScore = 60.0, payload = "healthy"),
            ),
        ) { cand ->
            calledIds.add(cand.sourceId)
            FallbackChapterHit("第1章", "https://h.example/1", cleanContent)
        }

        assertNotNull(result)
        assertEquals(listOf("healthy-src"), calledIds)
        assertTrue(result.fallbackUsed)
        assertEquals("healthy-src", result.resolvedSourceId)
        assertEquals(1, result.attempts.size)
        assertTrue(result.attempts[0].ok)

        // Even when the healthy candidate misses, the open-circuit candidate is skipped and logged
        calledIds.clear()
        val missResult = resolver.resolve(
            primarySourceId = "primary",
            primarySourceName = "Primary",
            primaryChapterUrl = null,
            primaryOutcome = PrimaryChapterOutcome.Failure("boom"),
            candidates = listOf(
                FallbackCandidateSource("open-src", "Open", healthScore = 99.0, payload = "open"),
                FallbackCandidateSource("healthy-miss", "Healthy Miss", healthScore = 60.0, payload = "healthy-miss"),
            ),
        ) { cand ->
            calledIds.add(cand.sourceId)
            null
        }
        assertNull(missResult)
        assertEquals(listOf("healthy-miss"), calledIds)
    }

    @Test
    fun `total timeout budget stops probing promptly`() = runBlocking {
        val resolver = ChapterFallbackResolver(
            maxFallbackSources = 3,
            perSourceTimeoutMs = 150L,
            totalTimeoutMs = 260L,
        )
        val calledIds = mutableListOf<String>()

        val result = resolver.resolve(
            primarySourceId = "primary",
            primarySourceName = "Primary",
            primaryChapterUrl = null,
            primaryOutcome = PrimaryChapterOutcome.Failure("boom"),
            candidates = listOf(
                FallbackCandidateSource("c1", "C1", healthScore = 90.0, payload = "c1"),
                FallbackCandidateSource("c2", "C2", healthScore = 80.0, payload = "c2"),
                FallbackCandidateSource("c3", "C3", healthScore = 70.0, payload = "c3"),
            ),
        ) { cand ->
            calledIds.add(cand.sourceId)
            delay(1_000L)
            FallbackChapterHit("第1章", "https://slow.example/1", "不会返回".repeat(30))
        }

        assertNull(result)
        // c1 consumes ~150ms, c2 gets remaining ~110ms, c3 is not started once budget is exhausted
        assertTrue("c3" !in calledIds, "c3 must not start after totalTimeoutMs budget expires: $calledIds")
        assertTrue(calledIds.first() == "c1" && calledIds.size in 1..2, "Unexpected calledIds: $calledIds")
    }

    @Test
    fun `outer cancellation propagates cleanly and releases HALF_OPEN probe slot`() = runBlocking {
        val clock = AtomicLong(1_000L)
        val breaker = SourceCircuitBreaker(
            failureThreshold = 1,
            cooldownMs = 5_000L,
            halfOpenMaxProbes = 1,
            clockMs = { clock.get() },
        )
        val tracker = SourceHealthTracker(circuitBreaker = breaker, clockMs = { clock.get() })
        tracker.recordFailure("half-open-src", latencyMs = 50L)
        clock.set(10_000L)
        assertEquals(CircuitState.HALF_OPEN, tracker.circuitState("half-open-src"))

        val resolver = ChapterFallbackResolver(
            healthTracker = tracker,
            perSourceTimeoutMs = 5_000L,
            totalTimeoutMs = 8_000L,
            clockMs = { clock.get() },
        )

        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        assertFailsWith<TimeoutCancellationException> {
            withTimeout(60L) {
                resolver.resolve(
                    primarySourceId = "primary",
                    primarySourceName = "Primary",
                    primaryChapterUrl = null,
                    primaryOutcome = PrimaryChapterOutcome.Failure("boom"),
                    candidates = listOf(
                        FallbackCandidateSource("half-open-src", "Half Open", payload = "ho"),
                    ),
                ) {
                    started.complete(Unit)
                    try {
                        delay(5_000L)
                        FallbackChapterHit("第1章", "https://ho.example/1", "x".repeat(100))
                    } finally {
                        cancelled.complete(Unit)
                    }
                }
            }
        }
        assertTrue(started.isCompleted)
        assertTrue(cancelled.isCompleted)
        // HALF_OPEN probe slot must have been released so a new probe can be acquired
        assertEquals(CircuitState.HALF_OPEN, tracker.circuitState("half-open-src"))
        assertTrue(tracker.tryAcquire("half-open-src"))
        tracker.releaseProbeOnCancel("half-open-src")

        // Verify explicit Job cancellation propagates CancellationException too
        val jobStarted = CompletableDeferred<Unit>()
        var caughtCancel = false
        val job = launch {
            try {
                resolver.resolve(
                    primarySourceId = "primary",
                    primarySourceName = "Primary",
                    primaryChapterUrl = null,
                    primaryOutcome = PrimaryChapterOutcome.Failure("boom"),
                    candidates = listOf(
                        FallbackCandidateSource("half-open-src", "Half Open", payload = "ho"),
                    ),
                ) {
                    jobStarted.complete(Unit)
                    delay(5_000L)
                    FallbackChapterHit("第1章", "https://ho.example/1", "x".repeat(100))
                }
            } catch (ce: CancellationException) {
                caughtCancel = true
                throw ce
            }
        }
        jobStarted.await()
        job.cancel()
        job.join()
        assertTrue(caughtCancel)
        assertTrue(tracker.tryAcquire("half-open-src"))
        tracker.releaseProbeOnCancel("half-open-src")
    }
}
