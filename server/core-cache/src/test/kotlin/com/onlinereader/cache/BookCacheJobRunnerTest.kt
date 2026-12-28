package com.onlinereader.cache

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BookCacheJobRunnerTest {
    private suspend fun awaitFinished(runner: BookCacheJobRunner, jobKey: String): BookCacheJobStatus {
        return withTimeout(5_000L) {
            while (true) {
                val snap = runner.status(jobKey)
                if (snap != null && !snap.running) {
                    return@withTimeout snap
                }
                delay(10L)
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }
    }

    @Test
    fun `bounds concurrency to 1 through 4 and records exact cached, skipped, and failed totals`() = runBlocking {
        val clock = AtomicLong(1_000L)
        val runner = BookCacheJobRunner(clockMs = { clock.get() })
        try {
            val active = AtomicInteger(0)
            val maxActive = AtomicInteger(0)
            val items = (0 until 12).toList()

            // Requesting concurrency=16 must be clamped to 4
            val started = runner.start("u:1:b:10", items, concurrency = 16) { idx ->
                val cur = active.incrementAndGet()
                maxActive.accumulateAndGet(cur, ::maxOf)
                try {
                    delay(25L)
                    when {
                        idx % 4 == 0 -> BookCacheOutcome.SKIPPED
                        idx % 4 == 1 -> throw IllegalStateException("upstream 502")
                        idx % 4 == 2 -> BookCacheOutcome.FAILED
                        else -> BookCacheOutcome.CACHED
                    }
                } finally {
                    active.decrementAndGet()
                }
            }

            assertNotNull(started)
            assertEquals("u:1:b:10", started.jobKey)
            assertTrue(started.running)
            assertFalse(started.cancelled)
            assertEquals(12, started.total)
            assertEquals(0, started.processed)

            clock.set(2_500L)
            val done = awaitFinished(runner, "u:1:b:10")
            assertFalse(done.running)
            assertFalse(done.cancelled)
            assertEquals(12, done.total)
            assertEquals(12, done.processed)
            assertEquals(3, done.cached)
            assertEquals(3, done.skipped)
            assertEquals(6, done.failed) // 3 explicit FAILED + 3 non-cancellation exceptions
            assertEquals(2_500L, done.finishedAt)
            assertNull(done.errorMessage)
            assertTrue(maxActive.get() in 1..4, "Expected bounded concurrency in 1..4, saw ${maxActive.get()}")

            // Requesting concurrency=0 must be clamped to 1 (strictly sequential)
            val seqActive = AtomicInteger(0)
            val seqMax = AtomicInteger(0)
            val seqStarted = runner.start("u:1:b:10", listOf(1, 2, 3), concurrency = 0) {
                val cur = seqActive.incrementAndGet()
                seqMax.accumulateAndGet(cur, ::maxOf)
                try {
                    delay(15L)
                    BookCacheOutcome.CACHED
                } finally {
                    seqActive.decrementAndGet()
                }
            }
            assertNotNull(seqStarted)
            val seqDone = awaitFinished(runner, "u:1:b:10")
            assertEquals(1, seqMax.get())
            assertEquals(3, seqDone.cached)
        } finally {
            runner.closeAndJoin()
        }
    }

    @Test
    fun `rejects duplicate active job for same jobKey while allowing distinct jobKeys concurrently`() = runBlocking {
        val runner = BookCacheJobRunner()
        try {
            val job1Entered = CompletableDeferred<Unit>()
            val job2Entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()

            val first = runner.start("u:1:b:1", listOf(1, 2), concurrency = 1) {
                job1Entered.complete(Unit)
                gate.await()
                BookCacheOutcome.CACHED
            }
            assertNotNull(first)
            job1Entered.await()

            assertNull(
                runner.start("u:1:b:1", listOf(3), concurrency = 1) {
                    BookCacheOutcome.CACHED
                },
            )

            val second = runner.start("u:2:b:1", listOf(1), concurrency = 1) {
                job2Entered.complete(Unit)
                gate.await()
                BookCacheOutcome.SKIPPED
            }
            assertNotNull(second)
            job2Entered.await()

            gate.complete(Unit)
            val done1 = awaitFinished(runner, "u:1:b:1")
            val done2 = awaitFinished(runner, "u:2:b:1")
            assertEquals(2, done1.cached)
            assertEquals(1, done2.skipped)

            // Empty list finishes cleanly with 0 counts
            val emptyJob = runner.start("u:1:b:2", emptyList<Int>()) { BookCacheOutcome.CACHED }
            assertNotNull(emptyJob)
            val emptyDone = awaitFinished(runner, "u:1:b:2")
            assertEquals(0, emptyDone.total)
            assertEquals(0, emptyDone.processed)
            assertFalse(emptyDone.running)
        } finally {
            runner.closeAndJoin()
        }
    }

    @Test
    fun `cancel propagates coroutine cancellation promptly and marks cancelled status`() = runBlocking {
        val runner = BookCacheJobRunner()
        try {
            val firstCompleted = CompletableDeferred<Unit>()
            val secondEntered = CompletableDeferred<Unit>()
            val secondCancelled = CompletableDeferred<Unit>()

            val started = runner.start("u:9:b:7", listOf(1, 2, 3), concurrency = 1) { idx ->
                if (idx == 1) {
                    firstCompleted.complete(Unit)
                    BookCacheOutcome.CACHED
                } else {
                    secondEntered.complete(Unit)
                    try {
                        delay(10_000L)
                        BookCacheOutcome.CACHED
                    } finally {
                        secondCancelled.complete(Unit)
                    }
                }
            }
            assertNotNull(started)
            firstCompleted.await()
            secondEntered.await()

            assertTrue(runner.cancel("u:9:b:7"))
            assertFalse(runner.cancel("u:9:b:7"))
            assertFalse(runner.cancel("missing"))

            val afterCancel = runner.status("u:9:b:7")
            assertNotNull(afterCancel)
            assertFalse(afterCancel.running)
            assertTrue(afterCancel.cancelled)
            assertNotNull(afterCancel.finishedAt)

            withTimeout(2_000L) { secondCancelled.await() }
            assertEquals(1, afterCancel.cached)
            assertEquals(1, afterCancel.processed)
        } finally {
            runner.closeAndJoin()
        }
    }

    @Test
    fun `retains bounded completed job statuses oldest-first and rejects new jobs after closeAndJoin`() = runBlocking {
        val clock = AtomicLong(1_000L)
        val runner = BookCacheJobRunner(
            clockMs = { clock.get() },
            maxCompletedJobs = 3,
        )

        for (idx in 1..5) {
            clock.set(idx * 100L)
            val key = "u:1:b:$idx"
            assertNotNull(runner.start(key, listOf(idx)) { BookCacheOutcome.CACHED })
            val done = awaitFinished(runner, key)
            assertEquals(1, done.cached)
        }

        // Oldest 2 completed entries evicted; newest 3 retained
        assertNull(runner.status("u:1:b:1"))
        assertNull(runner.status("u:1:b:2"))
        assertNotNull(runner.status("u:1:b:3"))
        assertNotNull(runner.status("u:1:b:4"))
        assertNotNull(runner.status("u:1:b:5"))

        val inFlightEntered = CompletableDeferred<Unit>()
        val inFlightCancelled = CompletableDeferred<Unit>()
        assertNotNull(
            runner.start("u:1:b:active", listOf(1), concurrency = 1) {
                inFlightEntered.complete(Unit)
                try {
                    delay(10_000L)
                    BookCacheOutcome.CACHED
                } finally {
                    inFlightCancelled.complete(Unit)
                }
            },
        )
        inFlightEntered.await()

        runner.closeAndJoin()
        withTimeout(2_000L) { inFlightCancelled.await() }
        assertNull(runner.start("u:1:b:after-close", listOf(1)) { BookCacheOutcome.CACHED })
    }

    @Test
    fun `dynamic maxConcurrencyProvider enforces live drop from 4 to 1 and ramp back up to 4`() = runBlocking {
        val runner = BookCacheJobRunner()
        try {
            val dynamicLimit = AtomicInteger(99) // Clamped to MAX_CONCURRENCY (4)
            val active = AtomicInteger(0)
            val phase1AllEntered = CompletableDeferred<Unit>()
            val phase1Release = CompletableDeferred<Unit>()
            val phase2Entered = AtomicInteger(0)
            val phase2MaxActive = AtomicInteger(0)
            val phase3Item6Entered = CompletableDeferred<Unit>()
            val phase3FourConcurrent = CompletableDeferred<Unit>()
            val phase3Release = CompletableDeferred<Unit>()

            val items = (0 until 10).toList()
            val started = runner.start(
                jobKey = "u:1:b:dyn",
                items = items,
                concurrency = 4,
                maxConcurrencyProvider = { dynamicLimit.get() },
            ) { idx ->
                val cur = active.incrementAndGet()
                try {
                    when (idx) {
                        in 0..3 -> {
                            if (cur == 4) {
                                phase1AllEntered.complete(Unit)
                            }
                            phase1Release.await()
                        }
                        in 4..5 -> {
                            phase2MaxActive.accumulateAndGet(cur, ::maxOf)
                            phase2Entered.incrementAndGet()
                            delay(80L)
                        }
                        6 -> {
                            phase3Item6Entered.complete(Unit)
                            phase3Release.await()
                        }
                        else -> {
                            if (cur == 4) {
                                phase3FourConcurrent.complete(Unit)
                            }
                            phase3Release.await()
                        }
                    }
                    BookCacheOutcome.CACHED
                } finally {
                    active.decrementAndGet()
                }
            }
            assertNotNull(started)
            assertEquals(4, started.currentConcurrency)

            // Phase 1: 4 items run concurrently while limit=99 (clamped to 4).
            withTimeout(2_000L) { phase1AllEntered.await() }
            assertEquals(4, runner.status("u:1:b:dyn")?.currentConcurrency)

            // Drop limit to 0 (clamped to 1) while items 0..3 are still running.
            dynamicLimit.set(0)
            assertEquals(1, runner.status("u:1:b:dyn")?.currentConcurrency)
            phase1Release.complete(Unit)

            // Phase 2: items 4 and 5 must execute strictly sequentially (maxActive == 1).
            withTimeout(2_000L) { phase3Item6Entered.await() }
            assertEquals(2, phase2Entered.get())
            assertEquals(1, phase2MaxActive.get())

            // Phase 3: ramp back up from 1 -> 4 while item 6 is still blocked; items 7..9 must join concurrently.
            dynamicLimit.set(4)
            assertEquals(4, runner.status("u:1:b:dyn")?.currentConcurrency)
            withTimeout(2_000L) { phase3FourConcurrent.await() }
            phase3Release.complete(Unit)

            val done = awaitFinished(runner, "u:1:b:dyn")
            assertEquals(10, done.processed)
            assertEquals(10, done.cached)
            assertEquals(0, done.currentConcurrency)
        } finally {
            runner.closeAndJoin()
        }
    }

    @Test
    fun `captures exact failedIndices capped at 200 without duplicates`() = runBlocking {
        val runner = BookCacheJobRunner()
        try {
            // Exact indices + exception failures + duplicate index dedup.
            val smallItems = listOf(10, 12, 12, 15, 18, 22)
            assertNotNull(
                runner.start(
                    jobKey = "u:1:b:fail-small",
                    items = smallItems,
                    concurrency = 1,
                    itemIndexExtractor = { it },
                ) { idx ->
                    when (idx) {
                        12 -> BookCacheOutcome.FAILED
                        15 -> BookCacheOutcome.SKIPPED
                        18 -> throw IllegalStateException("upstream error")
                        else -> BookCacheOutcome.CACHED
                    }
                },
            )
            val smallDone = awaitFinished(runner, "u:1:b:fail-small")
            assertEquals(3, smallDone.failed)
            assertEquals(1, smallDone.skipped)
            assertEquals(2, smallDone.cached)
            assertEquals(listOf(12, 18), smallDone.failedIndices)

            // Cap at 200 when more than 200 distinct items fail.
            val manyItems = (0 until 260).toList()
            assertNotNull(
                runner.start(
                    jobKey = "u:1:b:fail-many",
                    items = manyItems,
                    concurrency = 4,
                    itemIndexExtractor = { it },
                ) { BookCacheOutcome.FAILED },
            )
            val manyDone = awaitFinished(runner, "u:1:b:fail-many")
            assertEquals(260, manyDone.failed)
            assertEquals(BookCacheJobRunner.MAX_FAILED_INDICES, manyDone.failedIndices.size)
            assertEquals(manyDone.failedIndices.size, manyDone.failedIndices.toSet().size)
            assertTrue(manyDone.failedIndices.all { it in 0 until 260 })
        } finally {
            runner.closeAndJoin()
        }
    }

    @Test
    fun `throttleStatusProvider surfaces rateLimited and clamped cooldownRemainingMs while running`() = runBlocking {
        val runner = BookCacheJobRunner()
        try {
            val throttle = AtomicReference(false to 0L)
            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()

            val started = runner.start(
                jobKey = "u:1:b:throttle",
                items = listOf(1),
                concurrency = 1,
                throttleStatusProvider = { throttle.get() },
            ) {
                entered.complete(Unit)
                gate.await()
                BookCacheOutcome.CACHED
            }
            assertNotNull(started)
            assertFalse(started.rateLimited)
            assertEquals(0L, started.cooldownRemainingMs)

            withTimeout(2_000L) { entered.await() }
            throttle.set(true to 4_200L)
            val midStatus = runner.status("u:1:b:throttle")
            assertNotNull(midStatus)
            assertTrue(midStatus.rateLimited)
            assertEquals(4_200L, midStatus.cooldownRemainingMs)

            throttle.set(true to -50L)
            val clampedStatus = runner.status("u:1:b:throttle")
            assertNotNull(clampedStatus)
            assertTrue(clampedStatus.rateLimited)
            assertEquals(0L, clampedStatus.cooldownRemainingMs)

            gate.complete(Unit)
            val done = awaitFinished(runner, "u:1:b:throttle")
            assertFalse(done.rateLimited)
            assertEquals(0L, done.cooldownRemainingMs)
            assertEquals(0, done.currentConcurrency)
        } finally {
            runner.closeAndJoin()
        }
    }
}
