package com.onlinereader.crawler

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class SearchSourceTarget<S>(
    val sourceId: String,
    val sourceName: String = sourceId,
    val host: String? = null,
    val payload: S,
)

sealed interface SearchSourceEvent<out R> {
    data class Result<out R>(
        val sourceId: String,
        val sourceName: String,
        val items: List<R>,
        val latencyMs: Long,
    ) : SearchSourceEvent<R>

    data class Error(
        val sourceId: String,
        val sourceName: String,
        val message: String,
        val timedOut: Boolean = false,
        val latencyMs: Long = 0L,
    ) : SearchSourceEvent<Nothing>

    data class SkippedCircuitOpen(
        val sourceId: String,
        val sourceName: String,
        val circuitOpenUntilMs: Long,
    ) : SearchSourceEvent<Nothing>

    data class Done(
        val totalSources: Int,
        val succeededSources: Int,
        val failedSources: Int,
        val skippedSources: Int,
        val totalItems: Int,
        val elapsedMs: Long,
        val poolTotal: Int = totalSources,
        val offset: Int = 0,
        val remainingSources: Int = 0,
        val hasMore: Boolean = false,
        val nextOffset: Int? = null,
        val timedOutBudget: Boolean = false,
        val cached: Boolean = false,
    ) : SearchSourceEvent<Nothing>
}

/**
 * Fans out bounded concurrent search tasks ordered by [SourceHealthTracker] healthScore,
 * supports staged paging via [offset]/[limit] and optional [totalBudgetMs] cutoffs,
 * enforces per-source timeouts and optional per-host rate limits, skips open-circuit sources,
 * and streams each source's result immediately via Kotlin [Flow] for SSE endpoints.
 */
class SearchFanoutScheduler(
    private val healthTracker: SourceHealthTracker = SourceHealthTracker(),
    private val rateLimiter: HostRateLimiter? = null,
    private val maxConcurrency: Int = 8,
    private val perSourceTimeoutMs: Long = 4_000L,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    init {
        require(maxConcurrency >= 1) { "maxConcurrency must be >= 1" }
        require(perSourceTimeoutMs >= 1L) { "perSourceTimeoutMs must be >= 1" }
    }

    /**
     * Streams search results for the slice `[offset, offset + limit)` of [sources] sorted by
     * [SourceHealthTracker] healthScore.
     *
     * - [maxConcurrencyOverride] may be configured cleanly to higher values (e.g. 24-32) without
     *   allocating coroutines ahead of available permits.
     * - When [totalBudgetMs] elapses, no new sources are launched; in-flight sources receive a
     *   short grace period before being cancelled cooperatively with `HALF_OPEN` probes released.
     * - Outer coroutine cancellation always propagates cleanly without swallowing
     *   [CancellationException].
     */
    fun <S, R> search(
        sources: List<SearchSourceTarget<S>>,
        maxConcurrencyOverride: Int = maxConcurrency,
        perSourceTimeoutMsOverride: Long = perSourceTimeoutMs,
        offset: Int = 0,
        limit: Int? = null,
        totalBudgetMs: Long? = null,
        fetcher: suspend (SearchSourceTarget<S>) -> List<R>,
    ): Flow<SearchSourceEvent<R>> = channelFlow {
        require(maxConcurrencyOverride >= 1) { "maxConcurrencyOverride must be >= 1" }
        require(perSourceTimeoutMsOverride >= 1L) { "perSourceTimeoutMsOverride must be >= 1" }
        require(offset >= 0) { "offset must be >= 0" }
        require(limit == null || limit >= 0) { "limit must be >= 0" }
        require(totalBudgetMs == null || totalBudgetMs >= 1L) { "totalBudgetMs must be >= 1" }

        val startedAt = clockMs()
        val prioritized = healthTracker.prioritizeBy(sources) { it.sourceId }
        val poolTotal = prioritized.size
        val startIndex = offset.coerceAtMost(poolTotal)
        val endIndex = if (limit == null) {
            poolTotal
        } else {
            (startIndex.toLong() + limit.toLong()).coerceAtMost(poolTotal.toLong()).toInt()
        }
        val batch = prioritized.subList(startIndex, endIndex)
        val semaphore = Semaphore(maxConcurrencyOverride)

        val succeeded = AtomicInteger(0)
        val failed = AtomicInteger(0)
        val skipped = AtomicInteger(0)
        val totalItems = AtomicInteger(0)
        var dispatched = 0
        var timedOutBudget = false

        coroutineScope {
            val inFlight = ArrayList<Job>()
            for (target in batch) {
                val rem = remainingBudgetMs(startedAt, totalBudgetMs)
                if (rem != null && rem <= 0L) {
                    timedOutBudget = true
                    break
                }

                if (!healthTracker.tryAcquire(target.sourceId)) {
                    dispatched++
                    skipped.incrementAndGet()
                    send(
                        SearchSourceEvent.SkippedCircuitOpen(
                            sourceId = target.sourceId,
                            sourceName = target.sourceName,
                            circuitOpenUntilMs = healthTracker.circuitBreaker.openUntilMs(target.sourceId),
                        ),
                    )
                    continue
                }

                // Acquire a concurrency slot before launching so we never queue unbounded
                // coroutines past totalBudgetMs.
                val permitAcquired = try {
                    if (rem == null) {
                        semaphore.acquire()
                        true
                    } else {
                        withTimeoutOrNull(rem) {
                            semaphore.acquire()
                            true
                        } ?: false
                    }
                } catch (ce: CancellationException) {
                    healthTracker.releaseProbeOnCancel(target.sourceId)
                    throw ce
                }
                if (!permitAcquired) {
                    healthTracker.releaseProbeOnCancel(target.sourceId)
                    timedOutBudget = true
                    break
                }

                val remAfterAcquire = remainingBudgetMs(startedAt, totalBudgetMs)
                if (remAfterAcquire != null && remAfterAcquire <= 0L) {
                    healthTracker.releaseProbeOnCancel(target.sourceId)
                    semaphore.release()
                    timedOutBudget = true
                    break
                }

                dispatched++
                inFlight.removeAll { it.isCompleted }
                val outcomeRecorded = AtomicBoolean(false)
                val permitReleased = AtomicBoolean(false)
                val job = try {
                    launch {
                        try {
                            val taskStart = clockMs()
                            try {
                                val items = withTimeout(perSourceTimeoutMsOverride) {
                                    val host = target.host?.takeIf { it.isNotBlank() }
                                    if (rateLimiter != null && host != null) {
                                        rateLimiter.withPermit(host) { fetcher(target) }
                                    } else {
                                        fetcher(target)
                                    }
                                }
                                val latency = (clockMs() - taskStart).coerceAtLeast(0L)
                                healthTracker.recordSuccess(target.sourceId, latency)
                                outcomeRecorded.set(true)
                                target.host?.takeIf { it.isNotBlank() }?.let { rateLimiter?.recordSuccess(it) }
                                succeeded.incrementAndGet()
                                totalItems.addAndGet(items.size)
                                send(
                                    SearchSourceEvent.Result(
                                        sourceId = target.sourceId,
                                        sourceName = target.sourceName,
                                        items = items,
                                        latencyMs = latency,
                                    ),
                                )
                            } catch (te: TimeoutCancellationException) {
                                if (!coroutineContext.isActive) {
                                    throw te
                                }
                                val latency = (clockMs() - taskStart).coerceAtLeast(0L)
                                healthTracker.recordFailure(target.sourceId, latency, isTimeout = true)
                                outcomeRecorded.set(true)
                                target.host?.takeIf { it.isNotBlank() }?.let { rateLimiter?.recordFailure(it) }
                                failed.incrementAndGet()
                                send(
                                    SearchSourceEvent.Error(
                                        sourceId = target.sourceId,
                                        sourceName = target.sourceName,
                                        message = "Source timed out after ${perSourceTimeoutMsOverride}ms",
                                        timedOut = true,
                                        latencyMs = latency,
                                    ),
                                )
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (e: Exception) {
                                val latency = (clockMs() - taskStart).coerceAtLeast(0L)
                                healthTracker.recordFailure(target.sourceId, latency, isTimeout = false)
                                outcomeRecorded.set(true)
                                target.host?.takeIf { it.isNotBlank() }?.let { rateLimiter?.recordFailure(it) }
                                failed.incrementAndGet()
                                send(
                                    SearchSourceEvent.Error(
                                        sourceId = target.sourceId,
                                        sourceName = target.sourceName,
                                        message = e.message ?: e::class.simpleName.orEmpty(),
                                        timedOut = false,
                                        latencyMs = latency,
                                    ),
                                )
                            }
                        } finally {
                            if (outcomeRecorded.compareAndSet(false, true)) {
                                healthTracker.releaseProbeOnCancel(target.sourceId)
                            }
                            if (permitReleased.compareAndSet(false, true)) {
                                semaphore.release()
                            }
                        }
                    }
                } catch (t: Throwable) {
                    if (outcomeRecorded.compareAndSet(false, true)) {
                        healthTracker.releaseProbeOnCancel(target.sourceId)
                    }
                    if (permitReleased.compareAndSet(false, true)) {
                        semaphore.release()
                    }
                    throw t
                }
                job.invokeOnCompletion {
                    if (outcomeRecorded.compareAndSet(false, true)) {
                        healthTracker.releaseProbeOnCancel(target.sourceId)
                    }
                    if (permitReleased.compareAndSet(false, true)) {
                        semaphore.release()
                    }
                }
                inFlight.add(job)
            }

            if (!timedOutBudget && totalBudgetMs != null) {
                val active = inFlight.filter { !it.isCompleted }
                if (active.isNotEmpty()) {
                    val rem = remainingBudgetMs(startedAt, totalBudgetMs) ?: 0L
                    if (rem > 0L) {
                        val finishedInBudget = withTimeoutOrNull(rem) {
                            active.joinAll()
                            true
                        } != null
                        if (!finishedInBudget) {
                            timedOutBudget = true
                        }
                    } else {
                        timedOutBudget = true
                    }
                }
            }

            if (timedOutBudget && totalBudgetMs != null) {
                val active = inFlight.filter { !it.isCompleted }
                if (active.isNotEmpty()) {
                    val graceMs = computeBudgetGraceMs(totalBudgetMs)
                    val finishedInGrace = withTimeoutOrNull(graceMs) {
                        active.joinAll()
                        true
                    } != null
                    if (!finishedInGrace) {
                        active.forEach { it.cancel() }
                        active.joinAll()
                    }
                }
            } else {
                inFlight.joinAll()
            }
        }

        val consumedEnd = startIndex + dispatched
        val remainingSources = (poolTotal - consumedEnd).coerceAtLeast(0)
        val hasMore = remainingSources > 0
        val nextOffset = if (hasMore) consumedEnd else null

        send(
            SearchSourceEvent.Done(
                totalSources = dispatched,
                succeededSources = succeeded.get(),
                failedSources = failed.get(),
                skippedSources = skipped.get(),
                totalItems = totalItems.get(),
                elapsedMs = (clockMs() - startedAt).coerceAtLeast(0L),
                poolTotal = poolTotal,
                offset = startIndex,
                remainingSources = remainingSources,
                hasMore = hasMore,
                nextOffset = nextOffset,
                timedOutBudget = timedOutBudget,
                cached = false,
            ),
        )
    }

    private fun remainingBudgetMs(startedAtMs: Long, totalBudgetMs: Long?): Long? {
        if (totalBudgetMs == null) return null
        val elapsed = (clockMs() - startedAtMs).coerceAtLeast(0L)
        return (totalBudgetMs - elapsed).coerceAtLeast(0L)
    }

    private fun computeBudgetGraceMs(totalBudgetMs: Long): Long =
        minOf(BUDGET_GRACE_MS, maxOf(MIN_BUDGET_GRACE_MS, totalBudgetMs / 4L))

    companion object {
        const val RECOMMENDED_MAX_CONCURRENCY: Int = 32
        private const val BUDGET_GRACE_MS: Long = 250L
        private const val MIN_BUDGET_GRACE_MS: Long = 10L
    }
}
