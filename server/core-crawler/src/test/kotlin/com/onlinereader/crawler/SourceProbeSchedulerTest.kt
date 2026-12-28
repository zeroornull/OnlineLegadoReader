package com.onlinereader.crawler

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SourceProbeSchedulerTest {
    @Test
    fun `classifies OK, EMPTY, ERROR, TIMEOUT, wrapped SSRF, truncates errors, and updates healthTracker`() = runBlocking {
        val clock = AtomicLong(1_000L)
        val tracker = SourceHealthTracker(
            circuitBreaker = SourceCircuitBreaker(failureThreshold = 5, cooldownMs = 30_000L, clockMs = { clock.get() }),
            clockMs = { clock.get() },
        )
        val scheduler = SourceProbeScheduler(
            healthTracker = tracker,
            maxConcurrency = 5,
            perSourceTimeoutMs = 120L,
            clockMs = { clock.get() },
        )
        try {
            val longError = "x".repeat(650)
            val targets = listOf(
                SourceProbeTarget("s-ok", "OK Source", "ok.example", "斗破", "ok"),
                SourceProbeTarget("s-empty", "Empty Source", "empty.example", "稀缺词", "empty"),
                SourceProbeTarget("s-err", "Error Source", "err.example", "斗破", "err"),
                SourceProbeTarget("s-timeout", "Timeout Source", "slow.example", "斗破", "timeout"),
                SourceProbeTarget("s-ssrf-wrapped", "Wrapped SSRF", "ssrf.example", "斗破", "ssrf-wrapped"),
                SourceProbeTarget("s-ssrf-returned", "Returned SSRF", "ssrf2.example", "斗破", "ssrf-returned"),
            )

            val batch = scheduler.probeBatch(targets) { target ->
                when (target.payload) {
                    "ok" -> SourceProbeExecution(ProbeOutcomeKind.OK, matchedCount = 7)
                    "empty" -> SourceProbeExecution(ProbeOutcomeKind.EMPTY, matchedCount = 0)
                    "err" -> throw RuntimeException(longError)
                    "timeout" -> {
                        delay(1_000L)
                        SourceProbeExecution(ProbeOutcomeKind.OK, matchedCount = 1)
                    }
                    "ssrf-wrapped" -> {
                        val root = SsrfBlockedException("Blocked non-public address 198.18.0.1 for host ssrf.example")
                        throw IOException("canceled due to $root", root)
                    }
                    "ssrf-returned" -> SourceProbeExecution(
                        kind = ProbeOutcomeKind.SSRF_BLOCKED,
                        matchedCount = 0,
                        error = "canceled due to com.onlinereader.crawler.SsrfBlockedException: Blocked loopback 127.0.0.1",
                    )
                    else -> error("unexpected payload")
                }
            }

            assertEquals(6, batch.total)
            assertEquals(1, batch.ok)
            assertEquals(1, batch.empty)
            assertEquals(1, batch.error)
            assertEquals(1, batch.timeout)
            assertEquals(2, batch.ssrfBlocked)

            val byId = batch.items.associateBy { it.sourceId }
            assertEquals(listOf("s-ok", "s-empty", "s-err", "s-timeout", "s-ssrf-wrapped", "s-ssrf-returned"), batch.items.map { it.sourceId })

            val ok = byId.getValue("s-ok")
            assertEquals(ProbeOutcomeKind.OK, ok.kind)
            assertEquals(7, ok.matchedCount)
            assertNull(ok.error)
            assertEquals(1L, tracker.snapshot("s-ok").successCount)

            val empty = byId.getValue("s-empty")
            assertEquals(ProbeOutcomeKind.EMPTY, empty.kind)
            assertEquals(0, empty.matchedCount)
            assertEquals(0L, tracker.snapshot("s-empty").failureCount)
            assertEquals(0L, tracker.snapshot("s-empty").successCount)

            val err = byId.getValue("s-err")
            assertEquals(ProbeOutcomeKind.ERROR, err.kind)
            assertEquals(SourceProbeScheduler.MAX_ERROR_LENGTH, err.error?.length)
            assertEquals(1L, tracker.snapshot("s-err").failureCount)
            assertEquals(0L, tracker.snapshot("s-err").timeoutCount)

            val timeout = byId.getValue("s-timeout")
            assertEquals(ProbeOutcomeKind.TIMEOUT, timeout.kind)
            assertTrue(timeout.error.orEmpty().contains("timed out"))
            assertEquals(1L, tracker.snapshot("s-timeout").failureCount)
            assertEquals(1L, tracker.snapshot("s-timeout").timeoutCount)

            val ssrfWrapped = byId.getValue("s-ssrf-wrapped")
            assertEquals(ProbeOutcomeKind.SSRF_BLOCKED, ssrfWrapped.kind)
            assertEquals("Blocked non-public address 198.18.0.1 for host ssrf.example", ssrfWrapped.error)
            assertFalse(ssrfWrapped.error.orEmpty().contains("canceled due to"))
            assertEquals(1L, tracker.snapshot("s-ssrf-wrapped").failureCount)

            val ssrfReturned = byId.getValue("s-ssrf-returned")
            assertEquals(ProbeOutcomeKind.SSRF_BLOCKED, ssrfReturned.kind)
            assertEquals("Blocked loopback 127.0.0.1", ssrfReturned.error)
            assertFalse(ssrfReturned.error.orEmpty().contains("canceled due to"))
            assertEquals(1L, tracker.snapshot("s-ssrf-returned").failureCount)
        } finally {
            scheduler.closeAndJoin()
        }
    }

    @Test
    fun `penalizeEmpty records failure when enabled`() = runBlocking {
        val tracker = SourceHealthTracker()
        val scheduler = SourceProbeScheduler(
            healthTracker = tracker,
            penalizeEmpty = true,
        )
        try {
            val batch = scheduler.probeBatch(
                listOf(SourceProbeTarget("s-empty", "Empty", "empty.example", "q", Unit)),
            ) {
                SourceProbeExecution(ProbeOutcomeKind.EMPTY, matchedCount = 0)
            }
            assertEquals(1, batch.empty)
            assertEquals(1L, tracker.snapshot("s-empty").failureCount)
            assertEquals(0L, tracker.snapshot("s-empty").timeoutCount)
        } finally {
            scheduler.closeAndJoin()
        }
    }

    @Test
    fun `enforces maxConcurrency bound across probeBatch`() = runBlocking {
        val scheduler = SourceProbeScheduler(
            maxConcurrency = 2,
            perSourceTimeoutMs = 2_000L,
        )
        try {
            val active = AtomicInteger(0)
            val peak = AtomicInteger(0)
            val targets = (1..8).map { i ->
                SourceProbeTarget("s-$i", "Source $i", "h$i.example", "q", i)
            }

            val batch = scheduler.probeBatch(targets) {
                val cur = active.incrementAndGet()
                peak.accumulateAndGet(cur, ::maxOf)
                try {
                    delay(40L)
                    SourceProbeExecution(ProbeOutcomeKind.OK, matchedCount = 2)
                } finally {
                    active.decrementAndGet()
                }
            }

            assertEquals(8, batch.ok)
            assertTrue(peak.get() <= 2, "Observed peak concurrency ${peak.get()} exceeded 2")
            assertEquals(0, active.get())
        } finally {
            scheduler.closeAndJoin()
        }
    }

    @Test
    fun `propagates outer cancellation without misclassifying as TIMEOUT or recording failure`() = runBlocking {
        val tracker = SourceHealthTracker()
        val scheduler = SourceProbeScheduler(
            healthTracker = tracker,
            maxConcurrency = 2,
            perSourceTimeoutMs = 5_000L,
        )
        try {
            val started = CompletableDeferred<Unit>()
            val probeCancelled = CompletableDeferred<Unit>()

            assertFailsWith<TimeoutCancellationException> {
                withTimeout(60L) {
                    scheduler.probeBatch(
                        listOf(SourceProbeTarget("s-cancel", "Cancel", "c.example", "q", Unit)),
                    ) {
                        started.complete(Unit)
                        try {
                            delay(5_000L)
                            SourceProbeExecution(ProbeOutcomeKind.OK, matchedCount = 1)
                        } finally {
                            probeCancelled.complete(Unit)
                        }
                    }
                }
            }

            assertTrue(started.isCompleted)
            assertTrue(probeCancelled.isCompleted)
            assertEquals(0L, tracker.snapshot("s-cancel").timeoutCount)
            assertEquals(0L, tracker.snapshot("s-cancel").failureCount)

            val jobStarted = CompletableDeferred<Unit>()
            val jobCancelled = CompletableDeferred<Unit>()
            val job = launch {
                scheduler.probeBatch(
                    listOf(SourceProbeTarget("s-job-cancel", "JobCancel", "jc.example", "q", Unit)),
                ) {
                    jobStarted.complete(Unit)
                    try {
                        delay(5_000L)
                        SourceProbeExecution(ProbeOutcomeKind.OK, matchedCount = 1)
                    } finally {
                        jobCancelled.complete(Unit)
                    }
                }
            }
            jobStarted.await()
            job.cancel()
            job.join()

            assertTrue(jobCancelled.isCompleted)
            assertEquals(0L, tracker.snapshot("s-job-cancel").timeoutCount)
            assertEquals(0L, tracker.snapshot("s-job-cancel").failureCount)
        } finally {
            scheduler.closeAndJoin()
        }
    }

    @Test
    fun `startPeriodic rejects duplicate loops, survives errors, and stops cleanly on closeAndJoin`() = runBlocking {
        val scheduler = SourceProbeScheduler()
        val runs = AtomicInteger(0)
        val errors = AtomicInteger(0)
        val secondRunEntered = CompletableDeferred<Unit>()
        val secondRunCancelled = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()

        val job = scheduler.startPeriodic(
            intervalMs = 15L,
            initialDelayMs = 0L,
            runOnce = {
                val n = runs.incrementAndGet()
                if (n == 1) {
                    throw RuntimeException("transient failure")
                } else {
                    secondRunEntered.complete(Unit)
                    try {
                        gate.await()
                    } finally {
                        secondRunCancelled.complete(Unit)
                    }
                }
            },
            onError = { errors.incrementAndGet() },
        )

        assertTrue(scheduler.isPeriodicRunning())
        assertFailsWith<IllegalStateException> {
            scheduler.startPeriodic(intervalMs = 50L, runOnce = {})
        }

        secondRunEntered.await()
        assertEquals(1, errors.get())

        scheduler.closeAndJoin()
        assertTrue(scheduler.isClosed())
        assertFalse(scheduler.isPeriodicRunning())
        assertTrue(job.isCompleted)
        assertTrue(secondRunCancelled.isCompleted)

        val runsAtClose = runs.get()
        delay(45L)
        assertEquals(runsAtClose, runs.get())
    }

    @Test
    fun `runRecoveryBatch is disabled by default and requires loader`() = runBlocking {
        var loaderCalled = false
        val disabledScheduler = SourceProbeScheduler(
            recoveryEnabled = false,
            loadAutoDisabledSourceIds = {
                loaderCalled = true
                listOf(1L, 2L)
            },
        )
        val noLoaderScheduler = SourceProbeScheduler(
            recoveryEnabled = true,
            loadAutoDisabledSourceIds = null,
        )
        try {
            assertNull(disabledScheduler.runRecoveryBatch { error("must not run") })
            assertFalse(loaderCalled)
            assertNull(noLoaderScheduler.runRecoveryBatch { error("must not run") })
        } finally {
            disabledScheduler.closeAndJoin()
            noLoaderScheduler.closeAndJoin()
        }
    }

    @Test
    fun `runRecoveryBatch deduplicates, caps limit, skips empty loads, resets circuit on OK, and prevents overlap`() = runBlocking {
        val tracker = SourceHealthTracker(
            circuitBreaker = SourceCircuitBreaker(failureThreshold = 1, cooldownMs = 60_000L),
        )
        tracker.recordFailure("10", latencyMs = 100L)
        assertEquals(CircuitState.OPEN, tracker.circuitState("10"))

        val requestedLimits = mutableListOf<Int>()
        val nextIds = AtomicInteger(0)
        val scheduler = SourceProbeScheduler(
            healthTracker = tracker,
            recoveryEnabled = true,
            recoveryBatchSize = 2,
            loadAutoDisabledSourceIds = { limit ->
                requestedLimits.add(limit)
                when (nextIds.getAndIncrement()) {
                    0 -> emptyList()
                    else -> listOf(10L, 10L, 20L, 30L)
                }
            },
        )
        try {
            // Empty loader result returns empty batch without invoking runner.
            var runnerInvoked = false
            val emptyRes = scheduler.runRecoveryBatch {
                runnerInvoked = true
                error("should not be called")
            }
            assertEquals(0, emptyRes?.total)
            assertFalse(runnerInvoked)

            // Zero limit returns empty batch without calling loader or runner.
            val zeroRes = scheduler.runRecoveryBatch(limit = 0) {
                error("should not be called")
            }
            assertEquals(0, zeroRes?.total)
            assertEquals(listOf(2), requestedLimits)

            // Non-empty loader result deduplicates and caps to limit=2, resets OPEN circuit on OK.
            val batch = scheduler.runRecoveryBatch(
                resolveTargets = { ids ->
                    assertEquals(listOf(10L, 20L), ids)
                    ids.map { id -> SourceProbeTarget(id.toString(), "Source $id", "h$id.example", "剑", id) }
                },
                probeFn = { target ->
                    if (target.payload == 10L) {
                        SourceProbeExecution(ProbeOutcomeKind.OK, matchedCount = 3)
                    } else {
                        SourceProbeExecution(ProbeOutcomeKind.TIMEOUT, error = "still down")
                    }
                },
            )
            assertEquals(2, batch?.total)
            assertEquals(1, batch?.ok)
            assertEquals(1, batch?.timeout)
            assertEquals(CircuitState.CLOSED, tracker.circuitState("10"))
            assertEquals(0, tracker.snapshot("10").failStreak)
            assertEquals(CircuitState.OPEN, tracker.circuitState("20"))

            // Overlapping concurrent recovery batch returns null cleanly.
            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val first = launch {
                scheduler.runRecoveryBatch {
                    entered.complete(Unit)
                    gate.await()
                    SourceProbeBatchResult(0, 0, 0, 0, 0, 0, 0L, emptyList())
                }
            }
            entered.await()
            assertNull(scheduler.runRecoveryBatch { error("must skip overlap") })
            gate.complete(Unit)
            first.join()

            // After completion, a subsequent recovery batch runs normally.
            val after = scheduler.runRecoveryBatch { ids ->
                SourceProbeBatchResult(ids.size, 0, ids.size, 0, 0, 0, 0L, emptyList())
            }
            assertEquals(2, after?.total)
        } finally {
            scheduler.closeAndJoin()
        }
    }

    @Test
    fun `startRecoveryPeriodic runs independently alongside startPeriodic and stops on closeAndJoin`() = runBlocking {
        val scheduler = SourceProbeScheduler()
        val regularRan = CompletableDeferred<Unit>()
        val recoveryEntered = CompletableDeferred<Unit>()
        val recoveryCancelled = CompletableDeferred<Unit>()
        val recoveryRuns = AtomicInteger(0)
        val recoveryErrors = AtomicInteger(0)
        val gate = CompletableDeferred<Unit>()

        val regularJob = scheduler.startPeriodic(
            intervalMs = 20L,
            initialDelayMs = 0L,
            runOnce = {
                regularRan.complete(Unit)
                delay(100L)
            },
        )
        val recoveryJob = scheduler.startRecoveryPeriodic(
            intervalMs = 15L,
            initialDelayMs = 0L,
            runOnce = {
                if (recoveryRuns.incrementAndGet() == 1) {
                    throw RuntimeException("transient recovery error")
                } else {
                    recoveryEntered.complete(Unit)
                    try {
                        gate.await()
                    } finally {
                        recoveryCancelled.complete(Unit)
                    }
                }
            },
            onError = { recoveryErrors.incrementAndGet() },
        )

        assertTrue(scheduler.isPeriodicRunning())
        assertTrue(scheduler.isRecoveryPeriodicRunning())
        assertFailsWith<IllegalStateException> {
            scheduler.startRecoveryPeriodic(intervalMs = 50L, runOnce = {})
        }

        regularRan.await()
        recoveryEntered.await()
        assertEquals(1, recoveryErrors.get())

        scheduler.closeAndJoin()
        assertFalse(scheduler.isPeriodicRunning())
        assertFalse(scheduler.isRecoveryPeriodicRunning())
        assertTrue(regularJob.isCompleted)
        assertTrue(recoveryJob.isCompleted)
        assertTrue(recoveryCancelled.isCompleted)
    }
}
