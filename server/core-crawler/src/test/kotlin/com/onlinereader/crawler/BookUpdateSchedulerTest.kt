package com.onlinereader.crawler

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BookUpdateSchedulerTest {
    @Test
    fun `detects new chapter count, changed normalized latest title, and unchanged or regressed snapshots`() = runBlocking {
        val scheduler = BookUpdateScheduler(maxConcurrency = 4, perBookTimeoutMs = 2_000L)
        try {
            val targets = listOf(
                UpdateCheckTarget("b-count", "s1", currentLatestTitle = "第10章", currentChapterCount = 10),
                UpdateCheckTarget("b-title-same-count", "s1", currentLatestTitle = "第10章", currentChapterCount = 10),
                UpdateCheckTarget("b-title-unknown-count", "s1", currentLatestTitle = "Ch. 5", currentChapterCount = null),
                UpdateCheckTarget("b-same-normalized", "s1", currentLatestTitle = "Chapter 10：开始", currentChapterCount = 10),
                UpdateCheckTarget("b-regressed", "s1", currentLatestTitle = "第10章", currentChapterCount = 10),
                UpdateCheckTarget("b-missing-title", "s1", currentLatestTitle = "第10章", currentChapterCount = 10),
                UpdateCheckTarget("b-initial-unknown", "s1", currentLatestTitle = null, currentChapterCount = null),
            )

            val results = scheduler.checkBatch(targets) { target ->
                when (target.bookKey) {
                    "b-count" -> UpdateCheckSnapshot(latestTitle = "第13章", chapterCount = 13)
                    "b-title-same-count" -> UpdateCheckSnapshot(latestTitle = "第10章 番外", chapterCount = 10)
                    "b-title-unknown-count" -> UpdateCheckSnapshot(latestTitle = "Ch. 6", chapterCount = null)
                    "b-same-normalized" -> UpdateCheckSnapshot(latestTitle = "chapter　１０:开始", chapterCount = 10)
                    "b-regressed" -> UpdateCheckSnapshot(latestTitle = "第9章", chapterCount = 9)
                    "b-missing-title" -> UpdateCheckSnapshot(latestTitle = "   ", chapterCount = 10)
                    "b-initial-unknown" -> UpdateCheckSnapshot(latestTitle = "第1章", chapterCount = null)
                    else -> error("unexpected book ${target.bookKey}")
                }
            }.associateBy { it.bookKey }

            val countRes = results.getValue("b-count")
            assertEquals(UpdateCheckStatus.UPDATED, countRes.status)
            assertEquals(3, countRes.newChapterCountDelta)

            val titleSameCount = results.getValue("b-title-same-count")
            assertEquals(UpdateCheckStatus.UPDATED, titleSameCount.status)
            assertEquals(0, titleSameCount.newChapterCountDelta)

            val titleUnknownCount = results.getValue("b-title-unknown-count")
            assertEquals(UpdateCheckStatus.UPDATED, titleUnknownCount.status)
            assertNull(titleUnknownCount.newChapterCountDelta)

            assertEquals(UpdateCheckStatus.UNCHANGED, results.getValue("b-same-normalized").status)
            assertEquals(UpdateCheckStatus.UNCHANGED, results.getValue("b-regressed").status)
            assertEquals(UpdateCheckStatus.UNCHANGED, results.getValue("b-missing-title").status)
            assertEquals(UpdateCheckStatus.UNCHANGED, results.getValue("b-initial-unknown").status)
        } finally {
            scheduler.closeAndJoin()
        }
    }

    @Test
    fun `skips open-circuit sources and open-circuit hosts without invoking fetcher`() = runBlocking {
        val clock = AtomicLong(1_000L)
        val breaker = SourceCircuitBreaker(failureThreshold = 2, cooldownMs = 60_000L, clockMs = { clock.get() })
        val tracker = SourceHealthTracker(circuitBreaker = breaker)
        val limiter = HostRateLimiter(minIntervalMs = 0L, failThreshold = 1, cooldownMs = 30_000L, clockMs = { clock.get() })

        tracker.recordFailure("open-src", latencyMs = 50L)
        tracker.recordFailure("open-src", latencyMs = 50L)
        limiter.recordFailure("blocked.example")

        val calledBooks = mutableListOf<String>()
        val scheduler = BookUpdateScheduler(
            healthTracker = tracker,
            rateLimiter = limiter,
            maxConcurrency = 2,
            perBookTimeoutMs = 1_000L,
            clockMs = { clock.get() },
        )
        try {
            val targets = listOf(
                UpdateCheckTarget("b-open-src", "open-src", host = "ok.example", currentChapterCount = 5),
                UpdateCheckTarget("b-open-host", "healthy-src", host = "blocked.example", currentChapterCount = 5),
                UpdateCheckTarget("b-ok", "healthy-src", host = "ok.example", currentChapterCount = 5),
            )
            val results = scheduler.checkBatch(targets) { target ->
                synchronized(calledBooks) { calledBooks.add(target.bookKey) }
                UpdateCheckSnapshot(latestTitle = "Ch 6", chapterCount = 6)
            }.associateBy { it.bookKey }

            assertEquals(listOf("b-ok"), calledBooks)

            val skipSrc = results.getValue("b-open-src")
            assertEquals(UpdateCheckStatus.SKIPPED_CIRCUIT_OPEN, skipSrc.status)
            assertEquals(61_000L, skipSrc.circuitOpenUntilMs)

            val skipHost = results.getValue("b-open-host")
            assertEquals(UpdateCheckStatus.SKIPPED_CIRCUIT_OPEN, skipHost.status)
            assertEquals(31_000L, skipHost.circuitOpenUntilMs)
            // Host circuit skip must not penalize the healthy source
            assertEquals(0L, tracker.snapshot("healthy-src").failureCount)

            assertEquals(UpdateCheckStatus.UPDATED, results.getValue("b-ok").status)
        } finally {
            scheduler.closeAndJoin()
        }
    }

    @Test
    fun `enforces bounded concurrency, per-book timeouts, and error isolation`() = runBlocking {
        val tracker = SourceHealthTracker()
        val scheduler = BookUpdateScheduler(
            healthTracker = tracker,
            maxConcurrency = 2,
            perBookTimeoutMs = 120L,
        )
        try {
            val active = AtomicInteger(0)
            val maxObserved = AtomicInteger(0)
            val targets = (1..6).map { idx ->
                val book = if (idx == 5) "slow" else if (idx == 6) "boom" else "fast-$idx"
                val src = if (idx == 5) "s-slow" else if (idx == 6) "s-boom" else "s-fast"
                UpdateCheckTarget(book, src, currentChapterCount = 1)
            }
            val callbackResults = mutableListOf<UpdateCheckResult>()

            val results = scheduler.checkBatch(
                targets = targets,
                onResult = { callbackResults.add(it) },
            ) { target ->
                val cur = active.incrementAndGet()
                maxObserved.accumulateAndGet(cur, ::maxOf)
                try {
                    when (target.bookKey) {
                        "slow" -> {
                            delay(1_000)
                            UpdateCheckSnapshot("late", 2)
                        }
                        "boom" -> {
                            delay(20)
                            throw RuntimeException("parse boom")
                        }
                        else -> {
                            delay(35)
                            UpdateCheckSnapshot("Ch 2", 2)
                        }
                    }
                } finally {
                    active.decrementAndGet()
                }
            }.associateBy { it.bookKey }

            assertTrue(maxObserved.get() <= 2, "Observed concurrency ${maxObserved.get()} exceeded 2")
            assertEquals(6, callbackResults.size)

            val slow = results.getValue("slow")
            assertEquals(UpdateCheckStatus.ERROR, slow.status)
            assertTrue(slow.timedOut)
            assertEquals(1L, tracker.snapshot("s-slow").timeoutCount)

            val boom = results.getValue("boom")
            assertEquals(UpdateCheckStatus.ERROR, boom.status)
            assertFalse(boom.timedOut)
            assertEquals("parse boom", boom.errorMessage)
            assertEquals(1L, tracker.snapshot("s-boom").failureCount)

            assertEquals(UpdateCheckStatus.UPDATED, results.getValue("fast-1").status)
        } finally {
            scheduler.closeAndJoin()
        }
    }

    @Test
    fun `startPeriodic runs batches, rejects duplicate start, and cleans up on closeAndJoin`() = runBlocking {
        val scheduler = BookUpdateScheduler(maxConcurrency = 2, perBookTimeoutMs = 1_000L)
        val firstRunCompleted = CompletableDeferred<Unit>()
        val runs = AtomicInteger(0)
        val cancelledDuringRun = CompletableDeferred<Unit>()
        val blockSecondRun = CompletableDeferred<Unit>()

        val job = scheduler.startPeriodic(
            intervalMs = 20L,
            initialDelayMs = 0L,
            targetsProvider = {
                listOf(UpdateCheckTarget("book-1", "src-1", currentChapterCount = 3))
            },
            fetcher = {
                val n = runs.incrementAndGet()
                if (n == 1) {
                    UpdateCheckSnapshot("Ch 4", 4)
                } else {
                    try {
                        blockSecondRun.await()
                        UpdateCheckSnapshot("Ch 5", 5)
                    } finally {
                        cancelledDuringRun.complete(Unit)
                    }
                }
            },
            onBatchComplete = { results ->
                if (results.singleOrNull()?.status == UpdateCheckStatus.UPDATED) {
                    firstRunCompleted.complete(Unit)
                }
            },
        )

        assertTrue(scheduler.isPeriodicRunning())
        assertFailsWith<IllegalStateException> {
            scheduler.startPeriodic(
                intervalMs = 100L,
                targetsProvider = { emptyList() },
                fetcher = { UpdateCheckSnapshot() },
            )
        }

        firstRunCompleted.await()
        // Wait until the second run enters the fetcher so closeAndJoin verifies active cancellation
        while (runs.get() < 2) {
            delay(5)
        }

        scheduler.closeAndJoin()
        assertTrue(scheduler.isClosed())
        assertFalse(scheduler.isPeriodicRunning())
        assertTrue(job.isCompleted)
        assertTrue(cancelledDuringRun.isCompleted)

        val runsAfterClose = runs.get()
        delay(50)
        assertEquals(runsAfterClose, runs.get())
        assertTrue(scheduler.checkBatch(listOf(UpdateCheckTarget("b", "s"))) { UpdateCheckSnapshot() }.isEmpty())
    }
}
