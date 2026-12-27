package com.onlinereader.crawler

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SubscriptionSyncSchedulerTest {
    @Test
    fun `deduplicates concurrent calls for same subscriptionId while allowing different IDs concurrently`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val subAEntered = CompletableDeferred<Unit>()
        val subBEntered = CompletableDeferred<Unit>()
        val subACount = AtomicInteger(0)
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)

        val scheduler = SubscriptionSyncScheduler(
            dueLoader = { listOf("sub-a", "sub-a", "sub-b", "sub-c") },
            syncOne = { id ->
                val cur = active.incrementAndGet()
                peak.accumulateAndGet(cur, ::maxOf)
                try {
                    when (id) {
                        "sub-a" -> {
                            subACount.incrementAndGet()
                            delay(50L)
                        }
                        "sub-b" -> {
                            subBEntered.complete(Unit)
                            delay(50L)
                        }
                        else -> delay(20L)
                    }
                } finally {
                    active.decrementAndGet()
                }
            },
            maxConcurrency = 2,
        )
        try {
            // Hold sub-a via manual tryRunSingle
            val manualA = async {
                scheduler.tryRunSingle("sub-a") {
                    subACount.incrementAndGet()
                    subAEntered.complete(Unit)
                    gate.await()
                    "manual-ok"
                }
            }
            subAEntered.await()
            assertTrue(scheduler.isInFlight("sub-a"))

            // Concurrent manual tryRunSingle on same ID must immediately return null
            val duplicateManual = scheduler.tryRunSingle("sub-a") { "should-not-run" }
            assertNull(duplicateManual)

            // Different ID can run manually at the exact same time
            val manualB = async {
                scheduler.tryRunSingle("sub-b") {
                    "manual-b-ok"
                }
            }
            assertEquals("manual-b-ok", manualB.await())

            // runDueNow skips sub-a (still in flight), runs sub-b and sub-c (deduplicates duplicate sub-a in list)
            val batch = scheduler.runDueNow()
            assertEquals(3, batch.dueCount)
            assertEquals(2, batch.executed)
            assertEquals(1, batch.skippedInFlight)
            assertEquals(0, batch.failed)
            assertTrue(subBEntered.isCompleted)
            assertEquals(1, subACount.get())

            gate.complete(Unit)
            assertEquals("manual-ok", manualA.await())
            assertFalse(scheduler.isInFlight("sub-a"))
            assertEquals(0, scheduler.inFlightCount())
            assertTrue(peak.get() <= 2, "Observed peak concurrency ${peak.get()} exceeded 2")

            // After release, sub-a can run again
            val retryA = scheduler.tryRunSingle("sub-a") { "retry-ok" }
            assertEquals("retry-ok", retryA)
        } finally {
            scheduler.closeAndJoin()
        }
    }

    @Test
    fun `runDueNow enforces bounded concurrency and releases inFlight lock on failure`() = runBlocking {
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val errors = CopyOnWriteArrayList<Pair<String?, String>>()
        val due = (1..6).map { "sub-$it" }

        val scheduler = SubscriptionSyncScheduler(
            dueLoader = { due },
            syncOne = { id ->
                val cur = active.incrementAndGet()
                peak.accumulateAndGet(cur, ::maxOf)
                try {
                    delay(35L)
                    if (id == "sub-3") {
                        throw RuntimeException("sync boom")
                    }
                } finally {
                    active.decrementAndGet()
                }
            },
            maxConcurrency = 2,
            maxBatchSize = 4,
            onError = { id, err -> errors.add(id to (err.message ?: err::class.simpleName.orEmpty())) },
        )
        try {
            val batch = scheduler.runDueNow()
            assertEquals(4, batch.dueCount)
            assertEquals(3, batch.executed)
            assertEquals(0, batch.skippedInFlight)
            assertEquals(1, batch.failed)
            assertTrue(peak.get() <= 2, "Observed peak concurrency ${peak.get()} exceeded 2")
            assertEquals(0, scheduler.inFlightCount())
            assertEquals(listOf("sub-3" to "sync boom"), errors.toList())

            // Concurrent runDueNow calls do not overlap on any ID
            val synced = CopyOnWriteArrayList<String>()
            val dedupScheduler = SubscriptionSyncScheduler(
                dueLoader = { listOf("x", "y") },
                syncOne = { id ->
                    delay(40L)
                    synced.add(id)
                },
                maxConcurrency = 2,
            )
            try {
                val results = listOf(
                    async { dedupScheduler.runDueNow() },
                    async { dedupScheduler.runDueNow() },
                ).awaitAll()
                assertEquals(2, results.sumOf { it.executed })
                assertEquals(2, results.sumOf { it.skippedInFlight })
                assertEquals(setOf("x", "y"), synced.toSet())
                assertEquals(2, synced.size)
            } finally {
                dedupScheduler.closeAndJoin()
            }
        } finally {
            scheduler.closeAndJoin()
        }
    }

    @Test
    fun `startPeriodic runs due batches, survives transient errors, and stops cleanly on closeAndJoin`() = runBlocking {
        val tick = AtomicInteger(0)
        val loaderCalls = AtomicInteger(0)
        val errors = CopyOnWriteArrayList<Pair<String?, String>>()
        val thirdTickEntered = CompletableDeferred<Unit>()
        val thirdTickCancelled = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()

        val scheduler = SubscriptionSyncScheduler(
            dueLoader = {
                val n = loaderCalls.incrementAndGet()
                when (n) {
                    1 -> throw RuntimeException("loader hiccup")
                    2 -> listOf("sub-ok", "sub-err")
                    else -> listOf("sub-wait")
                }
            },
            syncOne = { id ->
                tick.incrementAndGet()
                when (id) {
                    "sub-err" -> throw RuntimeException("item hiccup")
                    "sub-wait" -> {
                        thirdTickEntered.complete(Unit)
                        try {
                            gate.await()
                        } finally {
                            thirdTickCancelled.complete(Unit)
                        }
                    }
                    else -> delay(10L)
                }
            },
            maxConcurrency = 2,
            onError = { id, err -> errors.add(id to (err.message ?: err::class.simpleName.orEmpty())) },
        )

        val job = scheduler.startPeriodic(checkIntervalMs = 15L, initialDelayMs = 0L)
        assertTrue(scheduler.isPeriodicRunning())
        assertFailsWith<IllegalStateException> {
            scheduler.startPeriodic(checkIntervalMs = 50L)
        }

        thirdTickEntered.await()
        assertTrue(errors.any { it.first == null && it.second == "loader hiccup" })
        assertTrue(errors.any { it.first == "sub-err" && it.second == "item hiccup" })

        scheduler.closeAndJoin()
        assertTrue(scheduler.isClosed())
        assertFalse(scheduler.isPeriodicRunning())
        assertTrue(job.isCompleted)
        assertTrue(thirdTickCancelled.isCompleted)
        assertEquals(0, scheduler.inFlightCount())

        val callsAtClose = loaderCalls.get()
        delay(50L)
        assertEquals(callsAtClose, loaderCalls.get())
    }
}
