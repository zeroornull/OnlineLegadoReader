package com.onlinereader.crawler

import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SourceFallbackSelectorTest {
    @Test
    fun `normalizes fullwidth ASCII, bracketed editions, punctuation, whitespace, and case`() {
        assertEquals(
            "thelordofthemyth",
            SourceFallbackSelector.normalizeTitle("  Ｔｈｅ　Ｌｏｒｄ　ｏｆ　ｔｈｅ　Ｍｙｔｈ（精校版）[完结]！ "),
        )
        assertEquals(
            "诡秘之主",
            SourceFallbackSelector.normalizeTitle("《诡秘之主》【全本】(修订版)"),
        )
        assertEquals(
            "爱潜水的乌贼",
            SourceFallbackSelector.normalizeAuthor("　爱潜水的乌贼（著）[白金] "),
        )
        // Only-bracketed title retains inner content rather than collapsing to empty string
        assertEquals("无名", SourceFallbackSelector.normalizeTitle("[无名]"))
        assertEquals("", SourceFallbackSelector.normalizeTitle("!!!..."))
    }

    @Test
    fun `ranks exact title+author over exact title over similar title+author over similar title`() {
        val tracker = SourceHealthTracker()
        val selector = SourceFallbackSelector(healthTracker = tracker)

        val query = FallbackQuery(title = "《诡秘之主》（精校版）", author = "爱潜水的乌贼")
        val candidates = listOf(
            FallbackCandidate("s-sim", bookUrl = "https://sim.example/1", title = "诡秘之主续", author = "其他作者"),
            FallbackCandidate("s-sim-auth", bookUrl = "https://simauth.example/1", title = "诡秘之主外传", author = "爱潜水的乌贼（著）"),
            FallbackCandidate("s-exact", bookUrl = "https://exact.example/1", title = "诡秘之主", author = "未知作者"),
            FallbackCandidate("s-exact-auth", bookUrl = "https://exactauth.example/1", title = "诡秘之主【完结】", author = "爱潜水的乌贼"),
            FallbackCandidate("s-unrelated", bookUrl = "https://other.example/1", title = "斗破苍穹", author = "天蚕土豆"),
        )

        val ranked = selector.select(query, candidates)
        assertEquals(
            listOf("s-exact-auth", "s-exact", "s-sim-auth", "s-sim"),
            ranked.map { it.candidate.sourceId },
        )
        assertEquals(FallbackMatchKind.EXACT_TITLE_AND_AUTHOR, ranked[0].matchKind)
        assertTrue(ranked[0].authorMatched)
        assertEquals(FallbackMatchKind.EXACT_TITLE, ranked[1].matchKind)
        assertFalse(ranked[1].authorMatched)
        assertEquals(FallbackMatchKind.SIMILAR_TITLE_AND_AUTHOR, ranked[2].matchKind)
        assertEquals(FallbackMatchKind.SIMILAR_TITLE, ranked[3].matchKind)
    }

    @Test
    fun `deprioritizes or filters open-circuit sources and prefers healthier then faster sources`() {
        val clock = AtomicLong(1_000L)
        val breaker = SourceCircuitBreaker(failureThreshold = 2, cooldownMs = 60_000L, clockMs = { clock.get() })
        val tracker = SourceHealthTracker(circuitBreaker = breaker)

        // Open-circuit source
        tracker.recordFailure("s-open", latencyMs = 50L)
        tracker.recordFailure("s-open", latencyMs = 50L)
        // Degraded healthy source (lower healthScore)
        tracker.recordSuccess("s-degraded", latencyMs = 1_500L)
        tracker.recordFailure("s-degraded", latencyMs = 1_500L, isTimeout = true)
        // Healthy fast and slow sources with identical healthScore (both fast < 300ms? set explicit candidate latencies)
        tracker.recordSuccess("s-fast", latencyMs = 80L)
        tracker.recordSuccess("s-slow", latencyMs = 200L)

        val selector = SourceFallbackSelector(healthTracker = tracker)
        val query = FallbackQuery(title = "Dune", author = "Frank Herbert")
        val candidates = listOf(
            FallbackCandidate("s-open", bookUrl = "https://open.example/dune", title = "Dune", author = "Frank Herbert", latencyMs = 10L),
            FallbackCandidate("s-degraded", bookUrl = "https://deg.example/dune", title = "Dune", author = "Frank Herbert", latencyMs = 20L),
            FallbackCandidate("s-slow", bookUrl = "https://slow.example/dune", title = "Dune", author = "Frank Herbert", latencyMs = 250L),
            FallbackCandidate("s-fast", bookUrl = "https://fast.example/dune", title = "Dune", author = "Frank Herbert", latencyMs = 40L),
        )

        val withOpen = selector.select(query, candidates, includeOpenCircuit = true)
        assertEquals(
            listOf("s-fast", "s-slow", "s-degraded", "s-open"),
            withOpen.map { it.candidate.sourceId },
        )
        assertEquals(CircuitState.OPEN, withOpen.last().circuitState)
        assertTrue(withOpen.first().rankScore > withOpen[1].rankScore)
        assertTrue(withOpen[1].rankScore > withOpen[2].rankScore)
        assertTrue(withOpen[2].rankScore > withOpen.last().rankScore)

        val withoutOpen = selector.select(query, candidates, includeOpenCircuit = false)
        assertEquals(
            listOf("s-fast", "s-slow", "s-degraded"),
            withoutOpen.map { it.candidate.sourceId },
        )
    }

    @Test
    fun `deduplicates by sourceId and bookUrl, respects exclude filters, and caps maxResults`() {
        val selector = SourceFallbackSelector()
        val query = FallbackQuery(
            title = "三体",
            author = "刘慈欣",
            excludeSourceId = "s-current",
            excludeBookUrl = "https://cur.example/3body",
        )
        val candidates = listOf(
            FallbackCandidate("s-current", bookUrl = "https://cur.example/3body", title = "三体", author = "刘慈欣"),
            FallbackCandidate("s-current", bookUrl = "https://cur.example/3body-alt", title = "三体", author = "刘慈欣"),
            FallbackCandidate("s-1", bookUrl = "https://s1.example/b", title = "三体", author = null, latencyMs = 300L),
            FallbackCandidate("s-1", bookUrl = "https://s1.example/b", title = "三体", author = "刘慈欣", latencyMs = 100L),
            FallbackCandidate("s-2", bookUrl = "https://s2.example/b", title = "三体", author = "刘慈欣", latencyMs = 120L),
            FallbackCandidate("s-3", bookUrl = "https://s3.example/b", title = "三体", author = "刘慈欣", latencyMs = 150L),
        )

        val ranked = selector.select(query, candidates, maxResults = 2)
        assertEquals(2, ranked.size)
        // Duplicate kept the better entry (with matching author & lower latency)
        assertEquals("s-1", ranked[0].candidate.sourceId)
        assertTrue(ranked[0].authorMatched)
        assertEquals(100.0, ranked[0].effectiveLatencyMs)
        assertEquals("s-2", ranked[1].candidate.sourceId)

        // Excluding only sourceId removes every candidate from that source
        val excludeSourceOnly = selector.select(
            query.copy(excludeBookUrl = null),
            candidates,
            maxResults = 10,
        )
        assertTrue(excludeSourceOnly.none { it.candidate.sourceId == "s-current" })
    }
}
