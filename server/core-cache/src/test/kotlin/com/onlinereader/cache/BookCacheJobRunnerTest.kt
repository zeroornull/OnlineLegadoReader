package com.onlinereader.cache

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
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
}
