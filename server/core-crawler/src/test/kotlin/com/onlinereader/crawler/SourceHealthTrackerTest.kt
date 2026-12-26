package com.onlinereader.crawler

import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SourceHealthTrackerTest {
    @Test
    fun `evictStale removes idle sources without evicting active ones and allSnapshots does not refresh idle time`() {
        val clock = AtomicLong(1_000L)
        val breaker = SourceCircuitBreaker(failureThreshold = 2, cooldownMs = 60_000L, clockMs = { clock.get() })
        val tracker = SourceHealthTracker(circuitBreaker = breaker)

        tracker.recordSuccess("idle-src", latencyMs = 100L)
        tracker.tryAcquire("probe-only-idle")

        clock.set(8_000L)
        tracker.recordSuccess("active-src", latencyMs = 80L)

        // Reading snapshots at t=11_000 must NOT refresh lastActivityMs
        clock.set(11_000L)
        val before = tracker.allSnapshots()
        assertEquals(3, before.size)
        assertEquals("active-src", before.first().sourceId)

        val evicted = tracker.evictStale(maxIdleMs = 10_000L)
        assertEquals(2, evicted)
        assertEquals(1, tracker.trackedCount())
        assertEquals(listOf("active-src"), tracker.allSnapshots().map { it.sourceId })
        assertEquals(1, breaker.trackedCount())
    }

    @Test
    fun `enforces maxTrackedSources by evicting oldest idle entries first`() {
        val clock = AtomicLong(1_000L)
        val breaker = SourceCircuitBreaker(clockMs = { clock.get() })
        val tracker = SourceHealthTracker(circuitBreaker = breaker, maxTrackedSources = 3)

        tracker.recordSuccess("s1", latencyMs = 100L)
        clock.set(2_000L)
        tracker.recordSuccess("s2", latencyMs = 100L)
        clock.set(3_000L)
        tracker.recordSuccess("s3", latencyMs = 100L)
        assertEquals(3, tracker.trackedCount())

        // Touch s1 at t=4_000 so s2 becomes the oldest idle source
        clock.set(4_000L)
        tracker.recordSuccess("s1", latencyMs = 90L)

        clock.set(5_000L)
        tracker.recordSuccess("s4", latencyMs = 110L)

        assertEquals(3, tracker.trackedCount())
        val ids = tracker.allSnapshots().map { it.sourceId }.toSet()
        assertEquals(setOf("s1", "s3", "s4"), ids)
        assertFalse(ids.contains("s2"))

        // tryAcquire on a brand-new source also respects maxTrackedSources (s3 is now oldest)
        clock.set(6_000L)
        assertTrue(tracker.tryAcquire("s5"))
        assertEquals(3, tracker.trackedCount())
        val afterAcquireIds = tracker.allSnapshots().map { it.sourceId }.toSet()
        assertEquals(setOf("s1", "s4", "s5"), afterAcquireIds)
    }

    @Test
    fun `SourceCircuitBreaker evictStale cleans only idle entries`() {
        val clock = AtomicLong(0L)
        val breaker = SourceCircuitBreaker(failureThreshold = 1, cooldownMs = 60_000L, clockMs = { clock.get() })

        breaker.recordFailure("old-open")
        clock.set(5_000L)
        breaker.recordSuccess("recent-closed")

        clock.set(10_000L)
        val evicted = breaker.evictStale(maxIdleMs = 10_000L)
        assertEquals(1, evicted)
        assertEquals(1, breaker.trackedCount())
        assertEquals(CircuitState.CLOSED, breaker.state("old-open"))
    }
}
