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
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.coroutineContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

enum class ProbeOutcomeKind {
    OK,
    EMPTY,
    ERROR,
    TIMEOUT,
    SSRF_BLOCKED,
}

data class SourceProbeTarget<S>(
    val sourceId: String,
    val sourceName: String,
    val host: String?,
    val keyword: String,
    val payload: S,
)

data class SourceProbeExecution(
    val kind: ProbeOutcomeKind,
    val matchedCount: Int = 0,
    val error: String? = null,
)

data class SourceProbeItemResult(
    val sourceId: String,
    val sourceName: String,
    val kind: ProbeOutcomeKind,
    val matchedCount: Int,
    val latencyMs: Long,
    val error: String?,
)

data class SourceProbeBatchResult(
    val total: Int,
    val ok: Int,
    val empty: Int,
    val timeout: Int,
    val ssrfBlocked: Int,
    val error: Int,
    val elapsedMs: Long,
    val items: List<SourceProbeItemResult>,
)

/**
 * Bounded coroutine scheduler that actively probes book sources and feeds outcomes
 * into [SourceHealthTracker].
 *
 * - Runs up to [maxConcurrency] probes concurrently via [Semaphore].
 * - Enforces [perSourceTimeoutMs] per target while letting caller cancellations propagate.
 * - Unwraps nested [SsrfBlockedException]s via [SsrfGuard.unwrapSsrfException] into
 *   [ProbeOutcomeKind.SSRF_BLOCKED] with a clean message (no `"canceled due to ..."` prefix).
 * - Leaves [ProbeOutcomeKind.EMPTY] unpenalized by default ([penalizeEmpty] = `false`) so
 *   an obscure keyword returning zero hits does not trip circuit breakers.
 * - Supports a single non-overlapping periodic loop via [startPeriodic] and an optional
 *   low-frequency recovery loop via [startRecoveryPeriodic] + [runRecoveryBatch] (disabled
 *   by default with [recoveryEnabled] = `false`), cleaned up by [close] or [closeAndJoin].
 */
class SourceProbeScheduler(
    private val healthTracker: SourceHealthTracker = SourceHealthTracker(),
    private val maxConcurrency: Int = 4,
    private val perSourceTimeoutMs: Long = 6_000L,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val penalizeEmpty: Boolean = false,
    private val recoveryEnabled: Boolean = false,
    private val recoveryBatchSize: Int = DEFAULT_RECOVERY_BATCH_SIZE,
    private val loadAutoDisabledSourceIds: (suspend (limit: Int) -> List<Long>)? = null,
) : AutoCloseable {

    init {
        require(maxConcurrency >= 1) { "maxConcurrency must be >= 1" }
        require(perSourceTimeoutMs >= 1L) { "perSourceTimeoutMs must be >= 1" }
        require(recoveryBatchSize >= 1) { "recoveryBatchSize must be >= 1" }
    }

    private val supervisor = SupervisorJob()
    private val scope = CoroutineScope(supervisor + dispatcher)
    private val closed = AtomicBoolean(false)
    private val periodicJobRef = AtomicReference<Job?>(null)
    private val recoveryJobRef = AtomicReference<Job?>(null)
    private val recoveryInFlight = AtomicBoolean(false)

    /**
     * Probes every target in [targets] once with bounded concurrency and per-source timeouts.
     * Results are returned in input order inside [SourceProbeBatchResult.items].
     */
    suspend fun <S> probeBatch(
        targets: List<SourceProbeTarget<S>>,
        probeFn: suspend (SourceProbeTarget<S>) -> SourceProbeExecution,
    ): SourceProbeBatchResult {
        if (closed.get() || targets.isEmpty()) {
            return emptyBatchResult()
        }

        val startedAt = clockMs()
        val semaphore = Semaphore(maxConcurrency)
        val results = arrayOfNulls<SourceProbeItemResult>(targets.size)

        withContext(dispatcher) {
            coroutineScope {
                for ((idx, target) in targets.withIndex()) {
                    launch {
                        results[idx] = semaphore.withPermit {
                            executeSingle(target, probeFn)
                        }
                    }
                }
            }
        }

        val items = results.filterNotNull()
        var ok = 0
        var empty = 0
        var timeout = 0
        var ssrfBlocked = 0
        var error = 0
        for (item in items) {
            when (item.kind) {
                ProbeOutcomeKind.OK -> ok++
                ProbeOutcomeKind.EMPTY -> empty++
                ProbeOutcomeKind.TIMEOUT -> timeout++
                ProbeOutcomeKind.SSRF_BLOCKED -> ssrfBlocked++
                ProbeOutcomeKind.ERROR -> error++
            }
        }

        return SourceProbeBatchResult(
            total = items.size,
            ok = ok,
            empty = empty,
            timeout = timeout,
            ssrfBlocked = ssrfBlocked,
            error = error,
            elapsedMs = (clockMs() - startedAt).coerceAtLeast(0L),
            items = items,
        )
    }

    private suspend fun <S> executeSingle(
        target: SourceProbeTarget<S>,
        probeFn: suspend (SourceProbeTarget<S>) -> SourceProbeExecution,
    ): SourceProbeItemResult {
        val taskStart = clockMs()
        return try {
            val execution = withTimeout(perSourceTimeoutMs) {
                probeFn(target)
            }
            val latency = (clockMs() - taskStart).coerceAtLeast(0L)
            recordOutcome(target.sourceId, execution.kind, latency)
            val normalizedError = when (execution.kind) {
                ProbeOutcomeKind.SSRF_BLOCKED -> cleanSsrfMessage(execution.error)
                else -> truncateError(execution.error)
            }
            SourceProbeItemResult(
                sourceId = target.sourceId,
                sourceName = target.sourceName,
                kind = execution.kind,
                matchedCount = execution.matchedCount.coerceAtLeast(0),
                latencyMs = latency,
                error = normalizedError,
            )
        } catch (te: TimeoutCancellationException) {
            if (!coroutineContext.isActive) {
                throw te
            }
            val latency = (clockMs() - taskStart).coerceAtLeast(0L)
            healthTracker.recordFailure(target.sourceId, latency, isTimeout = true)
            SourceProbeItemResult(
                sourceId = target.sourceId,
                sourceName = target.sourceName,
                kind = ProbeOutcomeKind.TIMEOUT,
                matchedCount = 0,
                latencyMs = latency,
                error = truncateError("Source probe timed out after ${perSourceTimeoutMs}ms"),
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            val latency = (clockMs() - taskStart).coerceAtLeast(0L)
            val ssrf = SsrfGuard.unwrapSsrfException(e)
            if (ssrf != null) {
                healthTracker.recordFailure(target.sourceId, latency, isTimeout = false)
                SourceProbeItemResult(
                    sourceId = target.sourceId,
                    sourceName = target.sourceName,
                    kind = ProbeOutcomeKind.SSRF_BLOCKED,
                    matchedCount = 0,
                    latencyMs = latency,
                    error = cleanSsrfMessage(ssrf.message),
                )
            } else {
                healthTracker.recordFailure(target.sourceId, latency, isTimeout = false)
                val raw = e.message?.takeIf { it.isNotBlank() } ?: e::class.simpleName.orEmpty()
                SourceProbeItemResult(
                    sourceId = target.sourceId,
                    sourceName = target.sourceName,
                    kind = ProbeOutcomeKind.ERROR,
                    matchedCount = 0,
                    latencyMs = latency,
                    error = truncateError(raw),
                )
            }
        }
    }

    private fun recordOutcome(sourceId: String, kind: ProbeOutcomeKind, latencyMs: Long) {
        when (kind) {
            ProbeOutcomeKind.OK -> healthTracker.recordSuccess(sourceId, latencyMs)
            ProbeOutcomeKind.EMPTY -> {
                if (penalizeEmpty) {
                    healthTracker.recordFailure(sourceId, latencyMs, isTimeout = false)
                }
            }
            ProbeOutcomeKind.TIMEOUT -> healthTracker.recordFailure(sourceId, latencyMs, isTimeout = true)
            ProbeOutcomeKind.SSRF_BLOCKED,
            ProbeOutcomeKind.ERROR,
            -> healthTracker.recordFailure(sourceId, latencyMs, isTimeout = false)
        }
    }

    /**
     * Loads up to [limit] auto-disabled source IDs via [loadAutoDisabledSourceIds] and
     * invokes [runner] with the distinct candidate IDs.
     *
     * Returns `null` if [recoveryEnabled] is `false`, the scheduler is closed, no
     * [loadAutoDisabledSourceIds] callback is configured, or another recovery batch is
     * currently in flight. Returns an empty [SourceProbeBatchResult] without invoking
     * [runner] when [limit] `<= 0` or the loader returns no IDs.
     */
    suspend fun runRecoveryBatch(
        limit: Int = recoveryBatchSize,
        runner: suspend (sourceIds: List<Long>) -> SourceProbeBatchResult,
    ): SourceProbeBatchResult? {
        if (!recoveryEnabled || closed.get()) return null
        val loader = loadAutoDisabledSourceIds ?: return null
        if (limit <= 0) return emptyBatchResult()
        if (!recoveryInFlight.compareAndSet(false, true)) return null
        return try {
            val candidateIds = loader(limit).distinct().take(limit)
            if (candidateIds.isEmpty() || closed.get()) {
                emptyBatchResult()
            } else {
                runner(candidateIds)
            }
        } finally {
            recoveryInFlight.set(false)
        }
    }

    /**
     * Convenience overload of [runRecoveryBatch] that resolves candidate auto-disabled
     * IDs into targets with [resolveTargets] and probes them through [probeBatch].
     */
    suspend fun <S> runRecoveryBatch(
        limit: Int = recoveryBatchSize,
        resolveTargets: suspend (sourceIds: List<Long>) -> List<SourceProbeTarget<S>>,
        probeFn: suspend (SourceProbeTarget<S>) -> SourceProbeExecution,
    ): SourceProbeBatchResult? = runRecoveryBatch(limit = limit) { candidateIds ->
        probeBatch(resolveTargets(candidateIds), probeFn)
    }

    /**
     * Starts a single sequential periodic probe loop on this scheduler's managed scope.
     * Throws [IllegalStateException] if the scheduler is closed or a loop is already active.
     */
    fun startPeriodic(
        intervalMs: Long,
        initialDelayMs: Long = intervalMs,
        runOnce: suspend () -> Unit,
        onError: ((Throwable) -> Unit)? = null,
    ): Job = startManagedPeriodicLoop(
        jobRef = periodicJobRef,
        alreadyRunningMessage = "Periodic probe loop is already running",
        intervalMs = intervalMs,
        initialDelayMs = initialDelayMs,
        runOnce = runOnce,
        onError = onError,
    )

    /**
     * Starts a single sequential low-frequency recovery loop independent of [startPeriodic].
     * Throws [IllegalStateException] if the scheduler is closed or a recovery loop is already active.
     */
    fun startRecoveryPeriodic(
        intervalMs: Long,
        initialDelayMs: Long = intervalMs,
        runOnce: suspend () -> Unit,
        onError: ((Throwable) -> Unit)? = null,
    ): Job = startManagedPeriodicLoop(
        jobRef = recoveryJobRef,
        alreadyRunningMessage = "Recovery probe loop is already running",
        intervalMs = intervalMs,
        initialDelayMs = initialDelayMs,
        runOnce = runOnce,
        onError = onError,
    )

    private fun startManagedPeriodicLoop(
        jobRef: AtomicReference<Job?>,
        alreadyRunningMessage: String,
        intervalMs: Long,
        initialDelayMs: Long,
        runOnce: suspend () -> Unit,
        onError: ((Throwable) -> Unit)?,
    ): Job {
        require(intervalMs >= 1L) { "intervalMs must be >= 1" }
        require(initialDelayMs >= 0L) { "initialDelayMs must be >= 0" }
        check(!closed.get()) { "SourceProbeScheduler is closed" }

        val job = scope.launch(start = CoroutineStart.LAZY) {
            if (initialDelayMs > 0L) {
                delay(initialDelayMs)
            }
            while (isActive && !closed.get()) {
                try {
                    runOnce()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    onError?.invoke(e)
                }
                if (isActive && !closed.get()) {
                    delay(intervalMs)
                }
            }
        }

        if (!jobRef.compareAndSet(null, job)) {
            job.cancel()
            throw IllegalStateException(alreadyRunningMessage)
        }
        job.invokeOnCompletion {
            jobRef.compareAndSet(job, null)
        }
        if (closed.get()) {
            job.cancel()
            jobRef.compareAndSet(job, null)
            throw IllegalStateException("SourceProbeScheduler is closed")
        }
        job.start()
        return job
    }

    fun isClosed(): Boolean = closed.get()

    fun isPeriodicRunning(): Boolean = periodicJobRef.get()?.isActive == true

    fun isRecoveryPeriodicRunning(): Boolean = recoveryJobRef.get()?.isActive == true

    /**
     * Marks the scheduler closed, cancels any active periodic or recovery loops, and waits
     * until all managed coroutines have exited cleanly.
     */
    suspend fun closeAndJoin() {
        closed.set(true)
        periodicJobRef.getAndSet(null)?.cancel()
        recoveryJobRef.getAndSet(null)?.cancel()
        supervisor.cancelAndJoin()
        scope.cancel()
    }

    /**
     * Immediately marks the scheduler closed and cancels any active periodic or recovery loops.
     */
    override fun close() {
        if (closed.compareAndSet(false, true)) {
            periodicJobRef.getAndSet(null)?.cancel()
            recoveryJobRef.getAndSet(null)?.cancel()
            scope.cancel()
        }
    }

    companion object {
        const val MAX_ERROR_LENGTH: Int = 400
        const val DEFAULT_RECOVERY_BATCH_SIZE: Int = 10
        private const val DEFAULT_SSRF_MESSAGE: String = "Blocked by SSRF guard"
        private const val OKHTTP_CANCEL_PREFIX: String = "canceled due to "

        private fun emptyBatchResult(): SourceProbeBatchResult = SourceProbeBatchResult(
            total = 0,
            ok = 0,
            empty = 0,
            timeout = 0,
            ssrfBlocked = 0,
            error = 0,
            elapsedMs = 0L,
            items = emptyList(),
        )

        private fun truncateError(message: String?): String? {
            val trimmed = message?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return if (trimmed.length <= MAX_ERROR_LENGTH) {
                trimmed
            } else {
                trimmed.substring(0, MAX_ERROR_LENGTH)
            }
        }

        private fun cleanSsrfMessage(message: String?): String {
            var cleaned = message?.trim().orEmpty()
            if (cleaned.startsWith(OKHTTP_CANCEL_PREFIX, ignoreCase = true)) {
                val marker = "SsrfBlockedException:"
                val idx = cleaned.indexOf(marker)
                cleaned = if (idx >= 0) {
                    cleaned.substring(idx + marker.length).trim()
                } else {
                    cleaned.substring(OKHTTP_CANCEL_PREFIX.length).trim()
                }
            }
            return truncateError(cleaned) ?: DEFAULT_SSRF_MESSAGE
        }
    }
}
