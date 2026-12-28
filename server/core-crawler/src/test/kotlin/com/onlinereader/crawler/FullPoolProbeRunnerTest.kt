package com.onlinereader.crawler

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FullPoolProbeRunnerTest {
    private suspend fun awaitFinished(runner: FullPoolProbeRunner, scopeKey: String): FullPoolProbeStatus {
        return withTimeout(5_000L) {
            while (true) {
                val snap = runner.status(scopeKey)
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
    fun `processes 130 IDs in chunks of 50, 50, 30 and records exact totals`() = runBlocking {
        val clock = AtomicLong(1_000L)
        val runner = FullPoolProbeRunner(clockMs = { clock.get() })
        try {
            val chunkSizes = CopyOnWriteArrayList<Int>()
            val firstChunkEntered = CompletableDeferred<Unit>()
            val releaseChunks = CompletableDeferred<Unit>()
            val ids = (1L..130L).toList()

            val started = runner.start("PUBLIC", ids, chunkSize = 50) { chunk ->
                chunkSizes.add(chunk.size)
                if (chunkSizes.size == 1) {
                    firstChunkEntered.complete(Unit)
                    releaseChunks.await()
                }
                clock.addAndGet(100L)
                ChunkProbeCounts(
                    ok = chunk.size - 3,
                    empty = 1,
                    timeout = 1,
                    ssrfBlocked = 0,
                    error = 1,
                    autoDisabledCount = if (chunk.size == 50) 2 else 1,
                )
            }

            assertNotNull(started)
            assertEquals("PUBLIC", started.scopeKey)
            assertTrue(started.running)
            assertFalse(started.cancelled)
            assertEquals(130, started.total)
            assertEquals(0, started.processed)

            firstChunkEntered.await()
            val mid = runner.status("PUBLIC")
            assertNotNull(mid)
            assertTrue(mid.running)

            releaseChunks.complete(Unit)
            val done = awaitFinished(runner, "PUBLIC")

            assertEquals(listOf(50, 50, 30), chunkSizes.toList())
            assertFalse(done.running)
            assertFalse(done.cancelled)
            assertEquals(130, done.total)
            assertEquals(130, done.processed)
            assertEquals(121, done.ok)
            assertEquals(3, done.empty)
            assertEquals(3, done.timeout)
            assertEquals(0, done.ssrfBlocked)
            assertEquals(3, done.error)
            assertEquals(5, done.autoDisabledCount)
            assertNotNull(done.finishedAt)
            assertNull(done.errorMessage)
        } finally {
            runner.closeAndJoin()
        }
    }

    @Test
    fun `rejects duplicate active job for same scopeKey while allowing distinct scopes concurrently`() = runBlocking {
        val runner = FullPoolProbeRunner()
        try {
            val publicEntered = CompletableDeferred<Unit>()
            val privateEntered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()

            val publicJob = runner.start("PUBLIC", (1L..10L).toList(), chunkSize = 5) {
                publicEntered.complete(Unit)
                gate.await()
                ChunkProbeCounts(ok = it.size)
            }
            assertNotNull(publicJob)
            publicEntered.await()

            // Duplicate active PUBLIC job must return null cleanly.
            val duplicate = runner.start("PUBLIC", (1L..10L).toList(), chunkSize = 5) {
                ChunkProbeCounts(ok = it.size)
            }
            assertNull(duplicate)

            // Distinct scope runs concurrently without blocking.
            val privateJob = runner.start("PRIVATE:42", (101L..105L).toList(), chunkSize = 5) {
                privateEntered.complete(Unit)
                gate.await()
                ChunkProbeCounts(ok = it.size)
            }
            assertNotNull(privateJob)
            privateEntered.await()

            gate.complete(Unit)
            val pubDone = awaitFinished(runner, "PUBLIC")
            val privDone = awaitFinished(runner, "PRIVATE:42")
            assertEquals(10, pubDone.ok)
            assertEquals(5, privDone.ok)

            // After completion, a new job for PUBLIC is permitted.
            val rerun = runner.start("PUBLIC", listOf(1L, 2L), chunkSize = 50) {
                ChunkProbeCounts(ok = it.size)
            }
            assertNotNull(rerun)
            val rerunDone = awaitFinished(runner, "PUBLIC")
            assertEquals(2, rerunDone.total)
            assertEquals(2, rerunDone.ok)
        } finally {
            runner.closeAndJoin()
        }
    }

    @Test
    fun `cancel stops active job promptly and marks cancelled true and running false`() = runBlocking {
        val runner = FullPoolProbeRunner()
        try {
            val chunk1Done = CompletableDeferred<Unit>()
            val chunk2Entered = CompletableDeferred<Unit>()
            val chunk2Cancelled = CompletableDeferred<Unit>()
            val chunkCalls = CopyOnWriteArrayList<Int>()

            val started = runner.start("PRIVATE:7", (1L..150L).toList(), chunkSize = 50) { chunk ->
                chunkCalls.add(chunk.size)
                if (chunkCalls.size == 1) {
                    chunk1Done.complete(Unit)
                    ChunkProbeCounts(ok = chunk.size)
                } else {
                    chunk2Entered.complete(Unit)
                    try {
                        delay(10_000L)
                        ChunkProbeCounts(ok = chunk.size)
                    } finally {
                        chunk2Cancelled.complete(Unit)
                    }
                }
            }
            assertNotNull(started)
            chunk1Done.await()
            chunk2Entered.await()

            assertTrue(runner.cancel("PRIVATE:7"))
            assertFalse(runner.cancel("PRIVATE:7"))
            assertFalse(runner.cancel("UNKNOWN"))

            val afterCancel = runner.status("PRIVATE:7")
            assertNotNull(afterCancel)
            assertTrue(afterCancel.cancelled)
            assertFalse(afterCancel.running)
            assertNotNull(afterCancel.finishedAt)
            assertEquals(50, afterCancel.processed)

            withTimeout(2_000L) { chunk2Cancelled.await() }
            assertEquals(listOf(50, 50), chunkCalls.toList())
        } finally {
            runner.closeAndJoin()
        }
    }

    @Test
    fun `captures non-cancellation chunk failure in errorMessage without crashing runner`(): Unit = runBlocking {
        val runner = FullPoolProbeRunner()
        try {
            val started = runner.start("PUBLIC", (1L..100L).toList(), chunkSize = 50) {
                throw IllegalStateException("database unavailable")
            }
            assertNotNull(started)

            val done = awaitFinished(runner, "PUBLIC")
            assertFalse(done.running)
            assertFalse(done.cancelled)
            assertEquals(0, done.processed)
            assertEquals("database unavailable", done.errorMessage)
            assertNotNull(done.finishedAt)
        } finally {
            runner.closeAndJoin()
        }
    }

    @Test
    fun `start with targetSourceIds probes only distinct targeted IDs including empty list`() = runBlocking {
        val runner = FullPoolProbeRunner()
        try {
            val seenIds = CopyOnWriteArrayList<Long>()
            val targeted = runner.start(
                scopeKey = "PUBLIC",
                sourceIds = listOf(1L, 2L, 3L, 4L),
                chunkSize = 2,
                targetSourceIds = listOf(10L, 20L, 10L, 30L),
            ) { chunk ->
                seenIds.addAll(chunk)
                ChunkProbeCounts(ok = chunk.size)
            }
            assertNotNull(targeted)
            assertEquals(3, targeted.total)
            val targetedDone = awaitFinished(runner, "PUBLIC")
            assertEquals(listOf(10L, 20L, 30L), seenIds.toList())
            assertEquals(3, targetedDone.processed)
            assertEquals(3, targetedDone.ok)

            // Explicitly empty targetSourceIds must probe 0 sources instead of falling back to sourceIds.
            var chunkInvoked = false
            val emptyRun = runner.start(
                scopeKey = "PUBLIC",
                sourceIds = listOf(1L, 2L, 3L),
                chunkSize = 2,
                targetSourceIds = emptyList(),
            ) {
                chunkInvoked = true
                ChunkProbeCounts(ok = it.size)
            }
            assertNotNull(emptyRun)
            assertEquals(0, emptyRun.total)
            val emptyDone = awaitFinished(runner, "PUBLIC")
            assertFalse(chunkInvoked)
            assertEquals(0, emptyDone.processed)
            assertFalse(emptyDone.running)
        } finally {
            runner.closeAndJoin()
        }
    }

    @Test
    fun `startWithLoader skips loader when targetSourceIds provided or scope is busy`() = runBlocking {
        val runner = FullPoolProbeRunner()
        try {
            var loaderCalls = 0
            val targetedIds = CopyOnWriteArrayList<Long>()

            // Explicit targetSourceIds bypasses loadTargetSourceIds.
            val targeted = runner.startWithLoader(
                scopeKey = "PUBLIC",
                targetSourceIds = listOf(9L, 9L, 12L),
                chunkSize = 10,
                loadTargetSourceIds = {
                    loaderCalls++
                    listOf(1L, 2L, 3L)
                },
            ) { chunk ->
                targetedIds.addAll(chunk)
                ChunkProbeCounts(ok = chunk.size)
            }
            assertNotNull(targeted)
            val targetedDone = awaitFinished(runner, "PUBLIC")
            assertEquals(0, loaderCalls)
            assertEquals(listOf(9L, 12L), targetedIds.toList())
            assertEquals(2, targetedDone.ok)

            // Null targetSourceIds invokes loadTargetSourceIds.
            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val loadedIds = CopyOnWriteArrayList<Long>()
            val loaded = runner.startWithLoader(
                scopeKey = "PUBLIC",
                targetSourceIds = null,
                chunkSize = 2,
                loadTargetSourceIds = {
                    loaderCalls++
                    listOf(5L, 6L, 5L)
                },
            ) { chunk ->
                loadedIds.addAll(chunk)
                entered.complete(Unit)
                gate.await()
                ChunkProbeCounts(ok = chunk.size)
            }
            assertNotNull(loaded)
            entered.await()
            assertEquals(1, loaderCalls)

            // Busy scope returns null without invoking loadTargetSourceIds again.
            val busy = runner.startWithLoader(
                scopeKey = "PUBLIC",
                targetSourceIds = null,
                chunkSize = 2,
                loadTargetSourceIds = {
                    loaderCalls++
                    listOf(99L)
                },
            ) {
                ChunkProbeCounts(ok = it.size)
            }
            assertNull(busy)
            assertEquals(1, loaderCalls)

            gate.complete(Unit)
            val loadedDone = awaitFinished(runner, "PUBLIC")
            assertEquals(listOf(5L, 6L), loadedIds.toList())
            assertEquals(2, loadedDone.ok)
        } finally {
            runner.closeAndJoin()
        }
    }
}
