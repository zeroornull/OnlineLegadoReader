package com.onlinereader.crawler

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SearchFanoutSchedulerTest {
    @Test
    fun `pages across pool with offset and limit and emits deterministic Done metadata`() = runBlocking {
        val tracker = SourceHealthTracker()
        val scheduler = SearchFanoutScheduler(
            healthTracker = tracker,
            maxConcurrency = 4,
            perSourceTimeoutMs = 1_000L,
        )

        val targets = (1..5).map { i ->
            SearchSourceTarget("s$i", "Source $i", payload = i)
        }

        // Page 1: offset=0, limit=2
        val executed1 = CopyOnWriteArrayList<String>()
        val events1 = scheduler.search(targets, offset = 0, limit = 2) { target ->
            executed1.add(target.sourceId)
            listOf("item-${target.sourceId}")
        }.toList()
        val done1 = events1.filterIsInstance<SearchSourceEvent.Done>().single()
        assertEquals(2, executed1.size)
        assertEquals(setOf("s1", "s2"), executed1.toSet())
        assertEquals(5, done1.poolTotal)
        assertEquals(0, done1.offset)
        assertEquals(2, done1.totalSources)
        assertEquals(2, done1.succeededSources)
        assertEquals(0, done1.failedSources)
        assertEquals(0, done1.skippedSources)
        assertEquals(2, done1.totalItems)
        assertEquals(3, done1.remainingSources)
        assertTrue(done1.hasMore)
        assertEquals(2, done1.nextOffset)
        assertFalse(done1.timedOutBudget)
        assertFalse(done1.cached)

        // Page 2: offset=2, limit=2
        val executed2 = CopyOnWriteArrayList<String>()
        val events2 = scheduler.search(targets, offset = 2, limit = 2) { target ->
            executed2.add(target.sourceId)
            listOf("item-${target.sourceId}")
        }.toList()
        val done2 = events2.filterIsInstance<SearchSourceEvent.Done>().single()
        assertEquals(2, executed2.size)
        assertEquals(setOf("s3", "s4"), executed2.toSet())
        assertEquals(5, done2.poolTotal)
        assertEquals(2, done2.offset)
        assertEquals(2, done2.totalSources)
        assertEquals(1, done2.remainingSources)
        assertTrue(done2.hasMore)
        assertEquals(4, done2.nextOffset)
        assertFalse(done2.timedOutBudget)

        // Page 3: offset=4, limit=2
        val executed3 = CopyOnWriteArrayList<String>()
        val events3 = scheduler.search(targets, offset = 4, limit = 2) { target ->
            executed3.add(target.sourceId)
            listOf("item-${target.sourceId}")
        }.toList()
        val done3 = events3.filterIsInstance<SearchSourceEvent.Done>().single()
        assertEquals(listOf("s5"), executed3.toList())
        assertEquals(5, done3.poolTotal)
        assertEquals(4, done3.offset)
        assertEquals(1, done3.totalSources)
        assertEquals(0, done3.remainingSources)
        assertFalse(done3.hasMore)
        assertNull(done3.nextOffset)
        assertFalse(done3.timedOutBudget)

        // Offset past end of pool executes nothing
        val executedPast = CopyOnWriteArrayList<String>()
        val eventsPast = scheduler.search(targets, offset = 10, limit = 2) { target ->
            executedPast.add(target.sourceId)
            emptyList<String>()
        }.toList()
        val donePast = eventsPast.filterIsInstance<SearchSourceEvent.Done>().single()
        assertTrue(executedPast.isEmpty())
        assertEquals(5, donePast.poolTotal)
        assertEquals(5, donePast.offset)
        assertEquals(0, donePast.totalSources)
        assertEquals(0, donePast.remainingSources)
        assertFalse(donePast.hasMore)
        assertNull(donePast.nextOffset)
    }

    @Test
    fun `totalBudgetMs cuts off remaining slow sources without hanging and releases HALF_OPEN probes`() = runBlocking {
        val clock = AtomicLong(1_000L)
        val breaker = SourceCircuitBreaker(
            failureThreshold = 1,
            cooldownMs = 5_000L,
            halfOpenMaxProbes = 1,
            clockMs = { clock.get() },
        )
        val tracker = SourceHealthTracker(circuitBreaker = breaker, clockMs = { clock.get() })

        // Force s1 into HALF_OPEN state so we can verify its probe slot is released on budget cancel.
        tracker.recordFailure("s1", latencyMs = 50L)
        assertEquals(CircuitState.OPEN, breaker.state("s1"))
        clock.set(6_000L)
        assertEquals(CircuitState.HALF_OPEN, breaker.state("s1"))

        val scheduler = SearchFanoutScheduler(
            healthTracker = tracker,
            maxConcurrency = 2,
            perSourceTimeoutMs = 5_000L,
        )

        val launched = CopyOnWriteArrayList<String>()
        val cancelled = CopyOnWriteArrayList<String>()
        val targets = (1..6).map { i ->
            SearchSourceTarget("s$i", "Source $i", payload = i)
        }

        val wallStart = System.currentTimeMillis()
        val events = scheduler.search(
            sources = targets,
            maxConcurrencyOverride = 2,
            perSourceTimeoutMsOverride = 5_000L,
            totalBudgetMs = 150L,
        ) { target ->
            launched.add(target.sourceId)
            try {
                delay(4_000L)
                listOf("late-${target.sourceId}")
            } catch (ce: CancellationException) {
                cancelled.add(target.sourceId)
                throw ce
            }
        }.toList()
        val wallElapsed = System.currentTimeMillis() - wallStart

        assertTrue(wallElapsed < 1_500L, "Expected budget cutoff promptly, took ${wallElapsed}ms")
        assertEquals(2, launched.size, "Expected only 2 sources launched before budget expired, got $launched")
        assertEquals(2, cancelled.size, "Expected in-flight sources cancelled cleanly after grace, got $cancelled")

        val done = events.last() as SearchSourceEvent.Done
        assertTrue(done.timedOutBudget)
        assertEquals(6, done.poolTotal)
        assertEquals(2, done.totalSources)
        assertEquals(4, done.remainingSources)
        assertTrue(done.hasMore)
        assertEquals(2, done.nextOffset)
        assertEquals(0, done.succeededSources)
        assertEquals(0, done.failedSources)

        // Ensure HALF_OPEN probe slot for s1 was released cleanly and wasn't tripped back to OPEN.
        assertEquals(CircuitState.HALF_OPEN, breaker.state("s1"))
        assertTrue(breaker.tryAcquire("s1"), "HALF_OPEN probe slot should have been released on budget cancel")
        breaker.releaseProbeOnCancel("s1")
    }

    @Test
    fun `totalBudgetMs also stops waiting when all batch sources are already in flight`() = runBlocking {
        val scheduler = SearchFanoutScheduler(
            maxConcurrency = 4,
            perSourceTimeoutMs = 5_000L,
        )
        val targets = listOf(
            SearchSourceTarget("fast", "Fast", payload = 1),
            SearchSourceTarget("slow", "Slow", payload = 2),
        )
        val wallStart = System.currentTimeMillis()
        val events = scheduler.search(targets, totalBudgetMs = 150L) { target ->
            if (target.sourceId == "fast") {
                delay(15L)
                listOf("hit")
            } else {
                delay(4_000L)
                listOf("late")
            }
        }.toList()
        val wallElapsed = System.currentTimeMillis() - wallStart

        assertTrue(wallElapsed < 1_500L, "Expected cutoff promptly, took ${wallElapsed}ms")
        val done = events.filterIsInstance<SearchSourceEvent.Done>().single()
        assertTrue(done.timedOutBudget)
        assertEquals(2, done.poolTotal)
        assertEquals(2, done.totalSources)
        assertEquals(1, done.succeededSources)
        assertEquals(0, done.failedSources)
        assertEquals(1, done.totalItems)
        assertFalse(done.hasMore)
        assertNull(done.nextOffset)
    }

    @Test
    fun `supports high maxConcurrency without deadlock`() = runBlocking {
        val scheduler = SearchFanoutScheduler(
            maxConcurrency = 8,
            perSourceTimeoutMs = 2_000L,
        )
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val targets = (1..36).map { i ->
            SearchSourceTarget("s$i", "Source $i", payload = i)
        }

        val events = scheduler.search(
            sources = targets,
            maxConcurrencyOverride = 24,
            perSourceTimeoutMsOverride = 2_000L,
        ) { target ->
            val cur = active.incrementAndGet()
            peak.accumulateAndGet(cur, ::maxOf)
            try {
                delay(60L)
                listOf("book-${target.sourceId}")
            } finally {
                active.decrementAndGet()
            }
        }.toList()

        val done = events.filterIsInstance<SearchSourceEvent.Done>().single()
        assertEquals(36, done.poolTotal)
        assertEquals(36, done.totalSources)
        assertEquals(36, done.succeededSources)
        assertEquals(0, done.failedSources)
        assertEquals(36, done.totalItems)
        assertFalse(done.hasMore)
        assertNull(done.nextOffset)
        assertFalse(done.timedOutBudget)
        assertEquals(0, active.get())
        assertTrue(peak.get() in 2..24, "Expected high bounded concurrency (2..24), observed ${peak.get()}")
    }

    @Test
    fun `outer cancellation propagates cleanly and releases HALF_OPEN probe`() = runBlocking {
        val clock = AtomicLong(1_000L)
        val breaker = SourceCircuitBreaker(
            failureThreshold = 1,
            cooldownMs = 5_000L,
            halfOpenMaxProbes = 1,
            clockMs = { clock.get() },
        )
        val tracker = SourceHealthTracker(circuitBreaker = breaker, clockMs = { clock.get() })
        tracker.recordFailure("probe-src", latencyMs = 20L)
        clock.set(6_000L)
        assertEquals(CircuitState.HALF_OPEN, breaker.state("probe-src"))

        val scheduler = SearchFanoutScheduler(healthTracker = tracker, maxConcurrency = 2, perSourceTimeoutMs = 5_000L)
        val started = CompletableDeferred<Unit>()
        val sourceCancelled = CompletableDeferred<Unit>()

        val job = launch {
            scheduler.search(listOf(SearchSourceTarget("probe-src", "Probe", payload = Unit))) {
                started.complete(Unit)
                try {
                    delay(5_000L)
                    listOf("never")
                } finally {
                    sourceCancelled.complete(Unit)
                }
            }.collect { }
        }

        started.await()
        job.cancel()
        job.join()

        assertTrue(sourceCancelled.isCompleted)
        assertEquals(CircuitState.HALF_OPEN, breaker.state("probe-src"))
        assertTrue(breaker.tryAcquire("probe-src"))
        breaker.releaseProbeOnCancel("probe-src")
    }

    @Test
    fun `rejects invalid paging and budget parameters`() {
        val scheduler = SearchFanoutScheduler()
        val targets = listOf(SearchSourceTarget("s1", payload = Unit))

        assertFailsWith<IllegalArgumentException> {
            runBlocking { scheduler.search(targets, offset = -1) { emptyList<String>() }.toList() }
        }
        assertFailsWith<IllegalArgumentException> {
            runBlocking { scheduler.search(targets, limit = -1) { emptyList<String>() }.toList() }
        }
        assertFailsWith<IllegalArgumentException> {
            runBlocking { scheduler.search(targets, totalBudgetMs = 0L) { emptyList<String>() }.toList() }
        }
    }
}
