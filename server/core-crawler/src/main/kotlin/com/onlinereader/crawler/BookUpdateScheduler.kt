package com.onlinereader.crawler

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

data class UpdateCheckTarget(
    val bookKey: String,
    val sourceId: String,
    val host: String? = null,
    val currentLatestTitle: String? = null,
    val currentChapterCount: Int? = null,
)

data class UpdateCheckSnapshot(
    val latestTitle: String? = null,
    val chapterCount: Int? = null,
)

enum class UpdateCheckStatus {
    UPDATED,
    UNCHANGED,
    SKIPPED_CIRCUIT_OPEN,
    ERROR,
}

data class UpdateCheckResult(
    val bookKey: String,
    val sourceId: String,
    val status: UpdateCheckStatus,
    val latestTitle: String? = null,
    val chapterCount: Int? = null,
    val previousLatestTitle: String? = null,
    val previousChapterCount: Int? = null,
    val newChapterCountDelta: Int? = null,
    val latencyMs: Long = 0L,
    val timedOut: Boolean = false,
    val errorMessage: String? = null,
    val circuitOpenUntilMs: Long = 0L,
)

/**
 * Bounded coroutine scheduler that checks online books for new chapters.
 *
 * - Respects [SourceHealthTracker] / [SourceCircuitBreaker] (skips open-circuit sources cleanly
 *   and releases HALF_OPEN probes on cancellation).
 * - Optionally enforces per-host [HostRateLimiter] permits (pass `null` when the fetcher itself
 *   already acquires host permits to avoid nested permit deadlocks).
 * - Enforces bounded concurrency and per-book timeouts.
 * - Supports one-shot [checkBatch] calls and a single graceful periodic loop via [startPeriodic],
 *   cleaned up by [close] (immediate cancel) or [closeAndJoin] (cancel and await exit).
 */
class BookUpdateScheduler(
    private val healthTracker: SourceHealthTracker = SourceHealthTracker(),
    private val rateLimiter: HostRateLimiter? = null,
    private val maxConcurrency: Int = 4,
    private val perBookTimeoutMs: Long = 8_000L,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = System::currentTimeMillis,
) : AutoCloseable {

    init {
        require(maxConcurrency >= 1) { "maxConcurrency must be >= 1" }
        require(perBookTimeoutMs >= 1L) { "perBookTimeoutMs must be >= 1" }
    }

    private val supervisor = SupervisorJob()
    private val scope = CoroutineScope(supervisor + dispatcher)
    private val closed = AtomicBoolean(false)
    private val periodicJobRef = AtomicReference<Job?>(null)

    /**
     * Checks a batch of [targets] once with bounded concurrency and per-book timeout.
     * Results are returned in deterministic prioritized order.
     */
    suspend fun checkBatch(
        targets: List<UpdateCheckTarget>,
        maxConcurrencyOverride: Int = maxConcurrency,
        perBookTimeoutMsOverride: Long = perBookTimeoutMs,
        onResult: (suspend (UpdateCheckResult) -> Unit)? = null,
        fetcher: suspend (UpdateCheckTarget) -> UpdateCheckSnapshot,
    ): List<UpdateCheckResult> {
        require(maxConcurrencyOverride >= 1) { "maxConcurrencyOverride must be >= 1" }
        require(perBookTimeoutMsOverride >= 1L) { "perBookTimeoutMsOverride must be >= 1" }
        if (closed.get() || targets.isEmpty()) {
            return emptyList()
        }

        val prioritized = healthTracker.prioritizeBy(targets) { it.sourceId }
        val results = arrayOfNulls<UpdateCheckResult>(prioritized.size)
        val semaphore = Semaphore(maxConcurrencyOverride)
        val callbackMutex = if (onResult != null) Mutex() else null

        coroutineScope {
            for ((idx, target) in prioritized.withIndex()) {
                if (!healthTracker.tryAcquire(target.sourceId)) {
                    val skipped = UpdateCheckResult(
                        bookKey = target.bookKey,
                        sourceId = target.sourceId,
                        status = UpdateCheckStatus.SKIPPED_CIRCUIT_OPEN,
                        previousLatestTitle = target.currentLatestTitle,
                        previousChapterCount = target.currentChapterCount,
                        circuitOpenUntilMs = healthTracker.circuitBreaker.openUntilMs(target.sourceId),
                    )
                    results[idx] = skipped
                    if (onResult != null && callbackMutex != null) {
                        callbackMutex.withLock { onResult(skipped) }
                    }
                    continue
                }

                launch {
                    var outcomeRecorded = false
                    val result = try {
                        semaphore.withPermit {
                            val taskStart = clockMs()
                            val host = target.host?.takeIf { it.isNotBlank() }
                            try {
                                val snapshot = withTimeout(perBookTimeoutMsOverride) {
                                    if (rateLimiter != null && host != null) {
                                        rateLimiter.withPermit(host) { fetcher(target) }
                                    } else {
                                        fetcher(target)
                                    }
                                }
                                val latency = (clockMs() - taskStart).coerceAtLeast(0L)
                                healthTracker.recordSuccess(target.sourceId, latency)
                                outcomeRecorded = true
                                if (host != null) {
                                    rateLimiter?.recordSuccess(host)
                                }
                                evaluateUpdate(target, snapshot, latency)
                            } catch (hce: HostCircuitOpenException) {
                                val latency = (clockMs() - taskStart).coerceAtLeast(0L)
                                healthTracker.releaseProbeOnCancel(target.sourceId)
                                outcomeRecorded = true
                                UpdateCheckResult(
                                    bookKey = target.bookKey,
                                    sourceId = target.sourceId,
                                    status = UpdateCheckStatus.SKIPPED_CIRCUIT_OPEN,
                                    previousLatestTitle = target.currentLatestTitle,
                                    previousChapterCount = target.currentChapterCount,
                                    latencyMs = latency,
                                    errorMessage = hce.message,
                                    circuitOpenUntilMs = hce.openUntilMs,
                                )
                            } catch (te: TimeoutCancellationException) {
                                if (!coroutineContext.isActive) {
                                    throw te
                                }
                                val latency = (clockMs() - taskStart).coerceAtLeast(0L)
                                healthTracker.recordFailure(target.sourceId, latency, isTimeout = true)
                                outcomeRecorded = true
                                if (host != null) {
                                    rateLimiter?.recordFailure(host)
                                }
                                UpdateCheckResult(
                                    bookKey = target.bookKey,
                                    sourceId = target.sourceId,
                                    status = UpdateCheckStatus.ERROR,
                                    previousLatestTitle = target.currentLatestTitle,
                                    previousChapterCount = target.currentChapterCount,
                                    latencyMs = latency,
                                    timedOut = true,
                                    errorMessage = "Update check timed out after ${perBookTimeoutMsOverride}ms",
                                )
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (e: Exception) {
                                val latency = (clockMs() - taskStart).coerceAtLeast(0L)
                                healthTracker.recordFailure(target.sourceId, latency, isTimeout = false)
                                outcomeRecorded = true
                                if (host != null) {
                                    rateLimiter?.recordFailure(host)
                                }
                                UpdateCheckResult(
                                    bookKey = target.bookKey,
                                    sourceId = target.sourceId,
                                    status = UpdateCheckStatus.ERROR,
                                    previousLatestTitle = target.currentLatestTitle,
                                    previousChapterCount = target.currentChapterCount,
                                    latencyMs = latency,
                                    timedOut = false,
                                    errorMessage = e.message ?: e::class.simpleName.orEmpty(),
                                )
                            }
                        }
                    } finally {
                        if (!outcomeRecorded) {
                            healthTracker.releaseProbeOnCancel(target.sourceId)
                        }
                    }
                    results[idx] = result
                    if (onResult != null && callbackMutex != null) {
                        callbackMutex.withLock { onResult(result) }
                    }
                }
            }
        }

        return results.filterNotNull()
    }

    /**
     * Starts a periodic update-check loop on this scheduler's managed scope.
     * Throws [IllegalStateException] if the scheduler is closed or a periodic loop is already active.
     */
    fun startPeriodic(
        intervalMs: Long,
        initialDelayMs: Long = intervalMs,
        maxConcurrencyOverride: Int = maxConcurrency,
        perBookTimeoutMsOverride: Long = perBookTimeoutMs,
        targetsProvider: suspend () -> List<UpdateCheckTarget>,
        fetcher: suspend (UpdateCheckTarget) -> UpdateCheckSnapshot,
        onBatchComplete: (suspend (List<UpdateCheckResult>) -> Unit)? = null,
        onError: ((Throwable) -> Unit)? = null,
    ): Job {
        require(intervalMs >= 1L) { "intervalMs must be >= 1" }
        require(initialDelayMs >= 0L) { "initialDelayMs must be >= 0" }
        require(maxConcurrencyOverride >= 1) { "maxConcurrencyOverride must be >= 1" }
        require(perBookTimeoutMsOverride >= 1L) { "perBookTimeoutMsOverride must be >= 1" }
        check(!closed.get()) { "BookUpdateScheduler is closed" }

        val job = scope.launch(start = CoroutineStart.LAZY) {
            if (initialDelayMs > 0L) {
                delay(initialDelayMs)
            }
            while (isActive && !closed.get()) {
                try {
                    val targets = targetsProvider()
                    if (targets.isNotEmpty()) {
                        val batchResults = checkBatch(
                            targets = targets,
                            maxConcurrencyOverride = maxConcurrencyOverride,
                            perBookTimeoutMsOverride = perBookTimeoutMsOverride,
                            fetcher = fetcher,
                        )
                        if (isActive && !closed.get()) {
                            onBatchComplete?.invoke(batchResults)
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    onError?.invoke(e)
                }
                delay(intervalMs)
            }
        }

        if (!periodicJobRef.compareAndSet(null, job)) {
            job.cancel()
            throw IllegalStateException("Periodic update loop is already running")
        }
        job.invokeOnCompletion {
            periodicJobRef.compareAndSet(job, null)
        }
        if (closed.get()) {
            job.cancel()
            periodicJobRef.compareAndSet(job, null)
            throw IllegalStateException("BookUpdateScheduler is closed")
        }
        job.start()
        return job
    }

    fun isClosed(): Boolean = closed.get()

    fun isPeriodicRunning(): Boolean = periodicJobRef.get()?.isActive == true

    /**
     * Marks the scheduler closed, cancels any active periodic loop, and waits until
     * all managed coroutines have exited cleanly.
     */
    suspend fun closeAndJoin() {
        closed.set(true)
        val periodic = periodicJobRef.getAndSet(null)
        periodic?.cancel()
        supervisor.cancelAndJoin()
        scope.cancel()
    }

    /**
     * Immediately marks the scheduler closed and cancels any active periodic loop.
     */
    override fun close() {
        if (closed.compareAndSet(false, true)) {
            periodicJobRef.getAndSet(null)?.cancel()
            scope.cancel()
        }
    }

    companion object {
        private val whitespaceRegex = Regex("""\s+""")

        /**
         * Normalizes a latest chapter title deterministically using NFKC (converting fullwidth
         * ASCII/punctuation/spaces to halfwidth), whitespace collapse, trim, and root lowercasing.
         */
        fun normalizeChapterTitle(title: String?): String {
            if (title.isNullOrBlank()) return ""
            return Normalizer.normalize(title, Normalizer.Form.NFKC)
                .replace(whitespaceRegex, " ")
                .trim()
                .lowercase(Locale.ROOT)
        }

        /**
         * Deterministically compares [snapshot] against [target]:
         * - `UPDATED` if both counts are known and `snapshot.chapterCount > target.currentChapterCount`.
         * - `UPDATED` if counts are equal or either count is unknown, and both normalized latest titles
         *   are non-empty and differ.
         * - `UNCHANGED` otherwise (including when chapter count regresses).
         */
        fun evaluateUpdate(
            target: UpdateCheckTarget,
            snapshot: UpdateCheckSnapshot,
            latencyMs: Long = 0L,
        ): UpdateCheckResult {
            val prevCount = target.currentChapterCount
            val nextCount = snapshot.chapterCount
            val normPrevTitle = normalizeChapterTitle(target.currentLatestTitle)
            val normNextTitle = normalizeChapterTitle(snapshot.latestTitle)

            val (updated, delta) = when {
                prevCount != null && nextCount != null -> {
                    when {
                        nextCount > prevCount -> true to (nextCount - prevCount)
                        nextCount == prevCount -> {
                            val titleChanged = normPrevTitle.isNotEmpty() &&
                                normNextTitle.isNotEmpty() &&
                                normNextTitle != normPrevTitle
                            titleChanged to 0
                        }
                        else -> false to null
                    }
                }
                else -> {
                    val titleChanged = normPrevTitle.isNotEmpty() &&
                        normNextTitle.isNotEmpty() &&
                        normNextTitle != normPrevTitle
                    titleChanged to null
                }
            }

            return UpdateCheckResult(
                bookKey = target.bookKey,
                sourceId = target.sourceId,
                status = if (updated) UpdateCheckStatus.UPDATED else UpdateCheckStatus.UNCHANGED,
                latestTitle = snapshot.latestTitle,
                chapterCount = nextCount,
                previousLatestTitle = target.currentLatestTitle,
                previousChapterCount = prevCount,
                newChapterCountDelta = delta,
                latencyMs = latencyMs,
            )
        }
    }
}
