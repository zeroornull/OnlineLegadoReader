package com.onlinereader.cache

import com.onlinereader.crawler.SingleFlight
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class PrefetchStats(
    val queued: Long,
    val completed: Long,
    val skippedCached: Long,
    val skippedDuplicate: Long,
    val droppedQueueFull: Long,
    val failed: Long,
)

/**
 * Low-priority bounded background chapter prefetcher (`N+1`, `N+2`, ...).
 *
 * - Uses a bounded [Channel] and fixed worker count (`maxConcurrency`) so foreground
 *   reading is never starved or blocked.
 * - Checks L1/L2 cache before enqueueing and again before fetching.
 * - Deduplicates repeated in-queue/in-flight requests and shares [SingleFlight]
 *   with foreground reads to prevent duplicate outbound fetches.
 * - Shuts down cleanly via [close] (immediate cancel) or [closeAndJoin] (drain queue).
 */
class ChapterPrefetcher(
    private val cache: ChapterCache,
    private val singleFlight: SingleFlight<String, CachedChapter> = SingleFlight(),
    private val maxConcurrency: Int = 2,
    queueCapacity: Int = 128,
    private val prefetchAhead: Int = 2,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val onError: ((cacheKey: String, error: Throwable) -> Unit)? = null,
) : AutoCloseable {

    init {
        require(maxConcurrency >= 1) { "maxConcurrency must be >= 1" }
        require(queueCapacity >= 1) { "queueCapacity must be >= 1" }
        require(prefetchAhead >= 0) { "prefetchAhead must be >= 0" }
    }

    private data class PrefetchTask(
        val cacheKey: String,
        val chapterIndex: Int,
        val loader: suspend (chapterIndex: Int) -> CachedChapter,
        val persistResult: Boolean,
    )

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val channel = Channel<PrefetchTask>(capacity = queueCapacity)
    private val pendingKeys = ConcurrentHashMap.newKeySet<String>()
    private val closed = AtomicBoolean(false)

    private val queuedCount = AtomicLong(0L)
    private val completedCount = AtomicLong(0L)
    private val skippedCachedCount = AtomicLong(0L)
    private val skippedDuplicateCount = AtomicLong(0L)
    private val droppedQueueFullCount = AtomicLong(0L)
    private val failedCount = AtomicLong(0L)

    private val workers: List<Job> = List(maxConcurrency) {
        scope.launch {
            for (task in channel) {
                processTask(task)
            }
        }
    }

    /**
     * Enqueues prefetch requests for explicit [chapterIndices] of [bookKey].
     * Returns the number of newly queued tasks (excluding cached, duplicate, or dropped).
     *
     * Set [persistResult] to `false` when [loader] already writes the loaded chapter to [cache]
     * so redundant L2 writes (and post-load cache checks) are skipped.
     */
    fun prefetch(
        bookKey: String,
        chapterIndices: Collection<Int>,
        loader: suspend (chapterIndex: Int) -> CachedChapter,
        keyBuilder: (bookKey: String, chapterIndex: Int) -> String = { b, idx -> "$b:$idx" },
        persistResult: Boolean = true,
    ): Int {
        if (closed.get() || chapterIndices.isEmpty()) return 0
        require(bookKey.isNotBlank()) { "bookKey must not be blank" }

        var newlyQueued = 0
        val seenInCall = HashSet<Int>()
        for (index in chapterIndices) {
            if (index < 0 || !seenInCall.add(index)) continue
            if (closed.get()) break

            val cacheKey = keyBuilder(bookKey, index)
            if (cache.contains(cacheKey)) {
                skippedCachedCount.incrementAndGet()
                continue
            }
            if (!pendingKeys.add(cacheKey)) {
                skippedDuplicateCount.incrementAndGet()
                continue
            }

            val sendResult = channel.trySend(PrefetchTask(cacheKey, index, loader, persistResult))
            if (sendResult.isSuccess) {
                queuedCount.incrementAndGet()
                newlyQueued++
            } else {
                pendingKeys.remove(cacheKey)
                if (!closed.get()) {
                    droppedQueueFullCount.incrementAndGet()
                }
            }
        }
        return newlyQueued
    }

    /**
     * Convenience helper triggered when a user opens [currentChapterIndex]:
     * prefetches the next [count] chapters (default `N+1`..`N+prefetchAhead`).
     */
    fun prefetchNext(
        bookKey: String,
        currentChapterIndex: Int,
        totalChapters: Int? = null,
        count: Int = prefetchAhead,
        loader: suspend (chapterIndex: Int) -> CachedChapter,
        keyBuilder: (bookKey: String, chapterIndex: Int) -> String = { b, idx -> "$b:$idx" },
        persistResult: Boolean = true,
    ): Int {
        if (count <= 0 || currentChapterIndex < 0) return 0
        val upperExclusive = totalChapters ?: (currentChapterIndex + 1 + count)
        val start = currentChapterIndex + 1
        val endInclusive = minOf(currentChapterIndex + count, upperExclusive - 1)
        if (start > endInclusive) return 0
        return prefetch(
            bookKey = bookKey,
            chapterIndices = (start..endInclusive).toList(),
            loader = loader,
            keyBuilder = keyBuilder,
            persistResult = persistResult,
        )
    }

    fun pendingCount(): Int = pendingKeys.size

    fun isClosed(): Boolean = closed.get()

    fun stats(): PrefetchStats = PrefetchStats(
        queued = queuedCount.get(),
        completed = completedCount.get(),
        skippedCached = skippedCachedCount.get(),
        skippedDuplicate = skippedDuplicateCount.get(),
        droppedQueueFull = droppedQueueFullCount.get(),
        failed = failedCount.get(),
    )

    /**
     * Stops accepting new tasks, lets queued tasks complete, and awaits worker shutdown.
     */
    suspend fun closeAndJoin() {
        if (closed.compareAndSet(false, true)) {
            channel.close()
        }
        workers.joinAll()
        pendingKeys.clear()
        scope.cancel()
    }

    /**
     * Immediately stops accepting new tasks and cancels pending/running workers.
     */
    override fun close() {
        if (closed.compareAndSet(false, true)) {
            channel.close()
            scope.cancel()
            pendingKeys.clear()
        }
    }

    private suspend fun processTask(task: PrefetchTask) {
        try {
            if (cache.contains(task.cacheKey)) {
                skippedCachedCount.incrementAndGet()
                return
            }
            val loaded = singleFlight.execute(task.cacheKey) {
                cache.get(task.cacheKey)?.let { return@execute it }
                val fetched = task.loader(task.chapterIndex)
                val normalized = if (fetched.cacheKey == task.cacheKey) {
                    fetched
                } else {
                    fetched.copy(cacheKey = task.cacheKey)
                }
                if (task.persistResult && !cache.contains(task.cacheKey)) {
                    cache.put(normalized)
                }
                normalized
            }
            // Ensure chapter is cached even when an external SingleFlight leader fetched it without caching.
            if (task.persistResult && !cache.contains(task.cacheKey)) {
                val normalized = if (loaded.cacheKey == task.cacheKey) {
                    loaded
                } else {
                    loaded.copy(cacheKey = task.cacheKey)
                }
                cache.put(normalized)
            }
            completedCount.incrementAndGet()
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            failedCount.incrementAndGet()
            onError?.invoke(task.cacheKey, e)
        } finally {
            pendingKeys.remove(task.cacheKey)
        }
    }
}
