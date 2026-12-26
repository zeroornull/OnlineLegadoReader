package com.onlinereader.cache

import com.onlinereader.crawler.SingleFlight
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ChapterPrefetcherTest {
    @Test
    fun `deduplicates repeated requests, skips cached chapters, and drains on closeAndJoin`() = runBlocking {
        val dir = Files.createTempDirectory("online-reader-prefetch-test")
        try {
            val cache = TwoTierChapterCache(FileL2ChapterStore(dir))
            // Pre-populate chapter 1 in cache
            cache.put(CachedChapter("book1:1", "Ch 1", "already cached", 1_000L))

            val fetchCalls = AtomicInteger(0)
            val prefetcher = ChapterPrefetcher(
                cache = cache,
                maxConcurrency = 2,
                queueCapacity = 16,
            )

            val loader: suspend (Int) -> CachedChapter = { idx ->
                fetchCalls.incrementAndGet()
                delay(40)
                CachedChapter("book1:$idx", "Ch $idx", "content-$idx", 2_000L)
            }

            // Index 1 is cached -> skipped; index 2 repeated in same call -> queued once; 3 queued once
            val q1 = prefetcher.prefetch("book1", listOf(1, 2, 2, 3), loader)
            assertEquals(2, q1)

            // Repeated call while 2 and 3 are still queued/in-flight -> deduplicated
            val q2 = prefetcher.prefetch("book1", listOf(2, 3), loader)
            assertEquals(0, q2)

            prefetcher.closeAndJoin()
            assertEquals(2, fetchCalls.get())
            assertEquals(0, prefetcher.pendingCount())
            assertEquals("content-2", cache.get("book1:2")?.content)
            assertEquals("content-3", cache.get("book1:3")?.content)

            val stats = prefetcher.stats()
            assertEquals(2L, stats.queued)
            assertEquals(2L, stats.completed)
            assertTrue(stats.skippedCached >= 1L)
            assertEquals(2L, stats.skippedDuplicate)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `respects bounded concurrency, shares SingleFlight with foreground read, and respects prefetchNext bounds`() = runBlocking {
        val dir = Files.createTempDirectory("online-reader-prefetch-conc")
        try {
            val cache = TwoTierChapterCache(FileL2ChapterStore(dir))
            val sf = SingleFlight<String, CachedChapter>()
            val active = AtomicInteger(0)
            val maxActive = AtomicInteger(0)
            val loaderCalls = AtomicInteger(0)

            val prefetcher = ChapterPrefetcher(
                cache = cache,
                singleFlight = sf,
                maxConcurrency = 2,
                queueCapacity = 32,
                prefetchAhead = 2,
            )

            val queued = prefetcher.prefetch("bookX", (0..7).toList(), loader = { idx ->
                loaderCalls.incrementAndGet()
                val cur = active.incrementAndGet()
                maxActive.accumulateAndGet(cur, ::maxOf)
                delay(35)
                active.decrementAndGet()
                CachedChapter("bookX:$idx", "Ch $idx", "body-$idx", 1_000L)
            })
            assertEquals(8, queued)

            // prefetchNext when opening chapter 9 of a 11-chapter book -> only chapter 10 (N+1)
            val nextQueued = prefetcher.prefetchNext(
                bookKey = "bookX",
                currentChapterIndex = 9,
                totalChapters = 11,
                loader = { idx ->
                    loaderCalls.incrementAndGet()
                    delay(10)
                    CachedChapter("bookX:$idx", "Ch $idx", "body-$idx", 1_000L)
                },
            )
            assertEquals(1, nextQueued)
            prefetcher.closeAndJoin()
            assertTrue(maxActive.get() <= 2, "Observed concurrency ${maxActive.get()} exceeded 2")
            assertNotNull(cache.get("bookX:10"))

            // Shared SingleFlight prevents duplicate outbound fetch when foreground and prefetcher race
            val fgStarted = CompletableDeferred<Unit>()
            val fgRelease = CompletableDeferred<Unit>()
            val raceCalls = AtomicInteger(0)
            val racePrefetcher = ChapterPrefetcher(cache = cache, singleFlight = sf, maxConcurrency = 1)

            val fgJob = async {
                sf.execute("raceBook:5") {
                    raceCalls.incrementAndGet()
                    fgStarted.complete(Unit)
                    fgRelease.await()
                    CachedChapter("raceBook:5", "Race", "single-fetch", 3_000L)
                }
            }
            fgStarted.await()

            val raced = racePrefetcher.prefetch("raceBook", listOf(5), loader = {
                raceCalls.incrementAndGet()
                CachedChapter("raceBook:5", "Race", "duplicate-fetch", 3_000L)
            })
            assertEquals(1, raced)
            delay(25)
            fgRelease.complete(Unit)

            assertEquals("single-fetch", fgJob.await().content)
            racePrefetcher.closeAndJoin()
            assertEquals(1, raceCalls.get())
            // Even though foreground didn't write cache, prefetcher persisted the shared SingleFlight result
            assertEquals("single-fetch", cache.get("raceBook:5")?.content)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `isolates loader failures, drops without blocking when queue is full, and closes cleanly`() = runBlocking {
        val dir = Files.createTempDirectory("online-reader-prefetch-err")
        try {
            val cache = TwoTierChapterCache(FileL2ChapterStore(dir))
            val errors = AtomicInteger(0)
            val gate = CompletableDeferred<Unit>()

            val prefetcher = ChapterPrefetcher(
                cache = cache,
                maxConcurrency = 1,
                queueCapacity = 1,
                onError = { _, _ -> errors.incrementAndGet() },
            )

            // Worker picks up index 0 and blocks; index 1 fills capacity-1 channel; index 2 drops non-blocking
            val queued = prefetcher.prefetch("b", listOf(0, 1, 2), loader = { idx ->
                if (idx == 0) {
                    gate.await()
                    throw RuntimeException("boom")
                }
                CachedChapter("b:$idx", "Ch $idx", "ok-$idx", 1_000L)
            })
            delay(30)
            // After worker dequeued 0, enqueueing 3 & 4 exercises non-blocking drop on full queue
            val extraQueued = prefetcher.prefetch("b", listOf(3, 4, 5), loader = { idx ->
                CachedChapter("b:$idx", "Ch $idx", "ok-$idx", 1_000L)
            })
            assertTrue(queued + extraQueued < 6)
            gate.complete(Unit)
            prefetcher.closeAndJoin()

            assertEquals(1, errors.get())
            assertTrue(prefetcher.stats().droppedQueueFull >= 1L)
            assertTrue(prefetcher.isClosed())
            // Post-close prefetch is a no-op
            assertEquals(0, prefetcher.prefetch("b", listOf(99), loader = { CachedChapter("b:99", "x", "y", 1L) }))

            // Immediate close() cancels cleanly
            val cancelPrefetcher = ChapterPrefetcher(cache = cache, maxConcurrency = 1, queueCapacity = 4)
            cancelPrefetcher.prefetch("c", listOf(1, 2), loader = {
                delay(10_000)
                CachedChapter("c:$it", "x", "y", 1L)
            })
            cancelPrefetcher.close()
            assertTrue(cancelPrefetcher.isClosed())
            assertEquals(0, cancelPrefetcher.pendingCount())
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `avoids redundant L2 write when loader populates cache or persistResult is false`() = runBlocking {
        val dir = Files.createTempDirectory("online-reader-prefetch-single-write")
        try {
            val l2PutCount = AtomicInteger(0)
            val backingL2 = FileL2ChapterStore(dir)
            val countingL2 = object : L2ChapterStore by backingL2 {
                override fun put(cacheKey: String, compressedPayload: ByteArray) {
                    l2PutCount.incrementAndGet()
                    backingL2.put(cacheKey, compressedPayload)
                }
            }
            val cache = TwoTierChapterCache(countingL2)
            val prefetcher = ChapterPrefetcher(cache = cache, maxConcurrency = 1, queueCapacity = 8)

            // Case 1: persistResult = true, loader already populates cache -> only 1 L2 write
            prefetcher.prefetch(
                bookKey = "bookS",
                chapterIndices = listOf(1),
                loader = { idx ->
                    val ch = CachedChapter("bookS:$idx", "Ch $idx", "body-$idx", 1_000L)
                    cache.put(ch)
                    ch
                },
            )

            // Case 2: persistResult = false, loader populates cache -> only 1 L2 write
            prefetcher.prefetch(
                bookKey = "bookS",
                chapterIndices = listOf(2),
                persistResult = false,
                loader = { idx ->
                    val ch = CachedChapter("bookS:$idx", "Ch $idx", "body-$idx", 1_000L)
                    cache.put(ch)
                    ch
                },
            )

            // Case 3: persistResult = false, loader does NOT populate cache -> 0 L2 writes
            prefetcher.prefetch(
                bookKey = "bookS",
                chapterIndices = listOf(3),
                persistResult = false,
                loader = { idx -> CachedChapter("bookS:$idx", "Ch $idx", "body-$idx", 1_000L) },
            )

            prefetcher.closeAndJoin()
            assertEquals(2, l2PutCount.get(), "Expected exactly 2 L2 writes total across all three cases")
            assertEquals("body-1", cache.get("bookS:1")?.content)
            assertEquals("body-2", cache.get("bookS:2")?.content)
            assertEquals(null, cache.get("bookS:3"))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
