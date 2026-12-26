package com.onlinereader.crawler

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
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
    ) : SearchSourceEvent<Nothing>
}

/**
 * Fans out bounded concurrent search tasks ordered by [SourceHealthTracker] healthScore,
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

    fun <S, R> search(
        sources: List<SearchSourceTarget<S>>,
        maxConcurrencyOverride: Int = maxConcurrency,
        perSourceTimeoutMsOverride: Long = perSourceTimeoutMs,
        fetcher: suspend (SearchSourceTarget<S>) -> List<R>,
    ): Flow<SearchSourceEvent<R>> = channelFlow {
        require(maxConcurrencyOverride >= 1) { "maxConcurrencyOverride must be >= 1" }
        require(perSourceTimeoutMsOverride >= 1L) { "perSourceTimeoutMsOverride must be >= 1" }

        val startedAt = clockMs()
        val prioritized = healthTracker.prioritizeBy(sources) { it.sourceId }
        val semaphore = Semaphore(maxConcurrencyOverride)

        val succeeded = AtomicInteger(0)
        val failed = AtomicInteger(0)
        val skipped = AtomicInteger(0)
        val totalItems = AtomicInteger(0)

        coroutineScope {
            for (target in prioritized) {
                if (!healthTracker.tryAcquire(target.sourceId)) {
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

                launch {
                    var outcomeRecorded = false
                    try {
                        semaphore.withPermit {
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
                                outcomeRecorded = true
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
                                outcomeRecorded = true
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
                                outcomeRecorded = true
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
                        }
                    } finally {
                        if (!outcomeRecorded) {
                            healthTracker.releaseProbeOnCancel(target.sourceId)
                        }
                    }
                }
            }
        }

        send(
            SearchSourceEvent.Done(
                totalSources = prioritized.size,
                succeededSources = succeeded.get(),
                failedSources = failed.get(),
                skippedSources = skipped.get(),
                totalItems = totalItems.get(),
                elapsedMs = (clockMs() - startedAt).coerceAtLeast(0L),
            ),
        )
    }
}
