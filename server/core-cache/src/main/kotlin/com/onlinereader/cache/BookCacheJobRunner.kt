package com.onlinereader.cache

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class BookCacheJobStatus(
    val jobKey: String,
    val jobId: String,
    val running: Boolean,
    val cancelled: Boolean,
    val total: Int,
    val processed: Int,
    val cached: Int,
    val skipped: Int,
    val failed: Int,
    val startedAt: Long,
    val finishedAt: Long?,
    val errorMessage: String?,
    val currentConcurrency: Int = 0,
    val rateLimited: Boolean = false,
    val cooldownRemainingMs: Long = 0L,
    val failedIndices: List<Int> = emptyList(),
)

enum class BookCacheOutcome {
    CACHED,
    SKIPPED,
    FAILED,
}

/**
 * Thread-safe, coroutine-based cancellable runner for whole-book offline cache jobs.
 *
 * - Strictly one active job per `jobKey` (e.g. `"u:${userId}:b:${bookId}"`).
 * - Bounds concurrent item execution dynamically (`1..4`) before launching child coroutines
 *   so large books never materialize thousands of waiting coroutines and AIMD drops/ramps
 *   take effect live during an active job.
 * - Captures up to [MAX_FAILED_INDICES] distinct failed item indices when `itemIndexExtractor`
 *   is provided, and surfaces live throttle state via `throttleStatusProvider`.
 * - Retains at most [maxCompletedJobs] finished job snapshots (evicting oldest-first) so
 *   clients can poll final counts without unbounded memory growth.
 * - Propagates [CancellationException] cleanly and supports graceful shutdown via
 *   [closeAndJoin] / [close].
 */
class BookCacheJobRunner(
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val maxCompletedJobs: Int = DEFAULT_MAX_COMPLETED_JOBS,
) : AutoCloseable {

    init {
        require(maxCompletedJobs >= 0) { "maxCompletedJobs must be >= 0" }
    }

    private class JobState(
        val lock: Any = Any(),
        @Volatile var status: BookCacheJobStatus,
        @Volatile var job: Job? = null,
        @Volatile var completedSeq: Long = 0L,
        val failedIndices: MutableList<Int> = ArrayList(),
        val maxConcurrencyProvider: (() -> Int)? = null,
        val throttleStatusProvider: (() -> Pair<Boolean, Long>)? = null,
    )

    private val supervisor = SupervisorJob()
    private val scope = CoroutineScope(supervisor + dispatcher)
    private val closed = AtomicBoolean(false)
    private val completionSeq = AtomicLong(0L)
    private val jobs = ConcurrentHashMap<String, JobState>()

    /**
     * Launches a cancellable background cache job for [jobKey] over [items].
     *
     * Returns `null` if the runner is closed or if a job is already active for [jobKey].
     * Effective concurrency is clamped to `1..4`. When [maxConcurrencyProvider] is provided,
     * it is polled before launching each item slot so live concurrency drops and ramp-ups take
     * effect without restarting the job. When [itemIndexExtractor] is provided, up to
     * [MAX_FAILED_INDICES] distinct failed indices are recorded in
     * [BookCacheJobStatus.failedIndices]. When [throttleStatusProvider] is provided, [status]
     * populates [BookCacheJobStatus.rateLimited] and [BookCacheJobStatus.cooldownRemainingMs]
     * while the job is running. Non-cancellation exceptions thrown by [itemRunner] are recorded
     * as [BookCacheOutcome.FAILED] so remaining items continue.
     */
    fun <T> start(
        jobKey: String,
        items: List<T>,
        concurrency: Int = DEFAULT_CONCURRENCY,
        maxConcurrencyProvider: (() -> Int)? = null,
        itemIndexExtractor: ((T) -> Int)? = null,
        throttleStatusProvider: (() -> Pair<Boolean, Long>)? = null,
        itemRunner: suspend (T) -> BookCacheOutcome,
    ): BookCacheJobStatus? {
        require(jobKey.isNotBlank()) { "jobKey must not be blank" }
        if (closed.get()) return null

        val workItems = items.toList()
        val boundedConcurrency = concurrency.coerceIn(MIN_CONCURRENCY, MAX_CONCURRENCY)
        val effectiveConcurrencyProvider: () -> Int = if (maxConcurrencyProvider != null) {
            { maxConcurrencyProvider().coerceIn(MIN_CONCURRENCY, MAX_CONCURRENCY) }
        } else {
            { boundedConcurrency }
        }
        val initialConcurrency = effectiveConcurrencyProvider()
        val initialThrottle = throttleStatusProvider?.invoke()
        val initialStatus = BookCacheJobStatus(
            jobKey = jobKey,
            jobId = UUID.randomUUID().toString(),
            running = true,
            cancelled = false,
            total = workItems.size,
            processed = 0,
            cached = 0,
            skipped = 0,
            failed = 0,
            startedAt = clockMs(),
            finishedAt = null,
            errorMessage = null,
            currentConcurrency = initialConcurrency,
            rateLimited = initialThrottle?.first ?: false,
            cooldownRemainingMs = (initialThrottle?.second ?: 0L).coerceAtLeast(0L),
            failedIndices = emptyList(),
        )

        val state = JobState(
            status = initialStatus,
            maxConcurrencyProvider = maxConcurrencyProvider,
            throttleStatusProvider = throttleStatusProvider,
        )
        var accepted = false
        jobs.compute(jobKey) { _, existing ->
            val existingBusy = existing != null && synchronized(existing.lock) {
                existing.status.running || existing.job?.isActive == true
            }
            if (existingBusy) {
                existing
            } else {
                accepted = true
                state
            }
        }
        if (!accepted) {
            return null
        }
        pruneCompletedJobsIfNeeded(protectedJobKey = jobKey)

        if (closed.get()) {
            markCancelledLocked(state)
            pruneCompletedJobsIfNeeded(protectedJobKey = null)
            return null
        }

        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (workItems.isNotEmpty()) {
                    val inFlight = AtomicInteger(0)
                    val slotFreed = Channel<Unit>(Channel.CONFLATED)

                    suspend fun acquireDynamicSlot(): Int {
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val limit = effectiveConcurrencyProvider()
                            val cur = inFlight.get()
                            if (cur < limit) {
                                if (inFlight.compareAndSet(cur, cur + 1)) {
                                    return limit
                                }
                                continue
                            }
                            withTimeoutOrNull(CONCURRENCY_POLL_INTERVAL_MS) {
                                slotFreed.receive()
                            }
                        }
                    }

                    fun releaseDynamicSlot() {
                        inFlight.decrementAndGet()
                        slotFreed.trySend(Unit)
                    }

                    coroutineScope {
                        for (item in workItems) {
                            ensureActive()
                            val activeLimit = acquireDynamicSlot()
                            synchronized(state.lock) {
                                if (!state.status.cancelled && state.status.currentConcurrency != activeLimit) {
                                    state.status = state.status.copy(currentConcurrency = activeLimit)
                                }
                            }
                            val child = try {
                                launch {
                                    ensureActive()
                                    val outcome = try {
                                        itemRunner(item)
                                    } catch (ce: CancellationException) {
                                        throw ce
                                    } catch (_: Exception) {
                                        BookCacheOutcome.FAILED
                                    }
                                    ensureActive()
                                    val failedIdx = if (outcome == BookCacheOutcome.FAILED && itemIndexExtractor != null) {
                                        try {
                                            itemIndexExtractor(item)
                                        } catch (ce: CancellationException) {
                                            throw ce
                                        } catch (_: Exception) {
                                            null
                                        }
                                    } else {
                                        null
                                    }
                                    synchronized(state.lock) {
                                        if (state.status.cancelled) return@launch
                                        val cur = state.status
                                        val nextFailedIndices = if (
                                            failedIdx != null &&
                                            state.failedIndices.size < MAX_FAILED_INDICES &&
                                            !state.failedIndices.contains(failedIdx)
                                        ) {
                                            state.failedIndices.add(failedIdx)
                                            state.failedIndices.toList()
                                        } else {
                                            cur.failedIndices
                                        }
                                        state.status = cur.copy(
                                            processed = cur.processed + 1,
                                            cached = cur.cached + if (outcome == BookCacheOutcome.CACHED) 1 else 0,
                                            skipped = cur.skipped + if (outcome == BookCacheOutcome.SKIPPED) 1 else 0,
                                            failed = cur.failed + if (outcome == BookCacheOutcome.FAILED) 1 else 0,
                                            failedIndices = nextFailedIndices,
                                        )
                                    }
                                }
                            } catch (t: Throwable) {
                                releaseDynamicSlot()
                                throw t
                            }
                            child.invokeOnCompletion { releaseDynamicSlot() }
                        }
                    }
                }
                synchronized(state.lock) {
                    if (!state.status.cancelled) {
                        state.status = state.status.copy(
                            running = false,
                            finishedAt = clockMs(),
                            currentConcurrency = 0,
                            rateLimited = false,
                            cooldownRemainingMs = 0L,
                        )
                        if (state.completedSeq == 0L) {
                            state.completedSeq = completionSeq.incrementAndGet()
                        }
                    }
                }
            } catch (ce: CancellationException) {
                markCancelledLocked(state)
                throw ce
            } catch (e: Exception) {
                synchronized(state.lock) {
                    if (!state.status.cancelled) {
                        val raw = e.message?.takeIf { it.isNotBlank() } ?: e::class.simpleName
                        state.status = state.status.copy(
                            running = false,
                            finishedAt = clockMs(),
                            errorMessage = raw?.take(MAX_ERROR_LENGTH),
                            currentConcurrency = 0,
                            rateLimited = false,
                            cooldownRemainingMs = 0L,
                        )
                        if (state.completedSeq == 0L) {
                            state.completedSeq = completionSeq.incrementAndGet()
                        }
                    }
                }
            }
        }

        val shouldStart = synchronized(state.lock) {
            if (state.status.cancelled || closed.get()) {
                if (state.status.running) {
                    state.status = state.status.copy(
                        running = false,
                        cancelled = true,
                        finishedAt = state.status.finishedAt ?: clockMs(),
                        currentConcurrency = 0,
                        rateLimited = false,
                        cooldownRemainingMs = 0L,
                    )
                    if (state.completedSeq == 0L) {
                        state.completedSeq = completionSeq.incrementAndGet()
                    }
                }
                false
            } else {
                state.job = job
                true
            }
        }

        if (shouldStart) {
            job.invokeOnCompletion {
                synchronized(state.lock) {
                    if (state.status.running) {
                        state.status = state.status.copy(
                            running = false,
                            cancelled = job.isCancelled || state.status.cancelled,
                            finishedAt = state.status.finishedAt ?: clockMs(),
                            currentConcurrency = 0,
                            rateLimited = false,
                            cooldownRemainingMs = 0L,
                        )
                        if (state.completedSeq == 0L) {
                            state.completedSeq = completionSeq.incrementAndGet()
                        }
                    }
                }
                pruneCompletedJobsIfNeeded(protectedJobKey = null)
            }
            job.start()
        } else {
            job.cancel()
            pruneCompletedJobsIfNeeded(protectedJobKey = null)
        }

        return initialStatus
    }

    fun status(jobKey: String): BookCacheJobStatus? {
        val state = jobs[jobKey] ?: return null
        val snap = state.status
        if (!snap.running) {
            return snap
        }
        val liveConcurrency = state.maxConcurrencyProvider
            ?.invoke()
            ?.coerceIn(MIN_CONCURRENCY, MAX_CONCURRENCY)
            ?: snap.currentConcurrency
        val throttle = state.throttleStatusProvider?.invoke()
        val liveRateLimited = throttle?.first ?: false
        val liveCooldownRemainingMs = (throttle?.second ?: 0L).coerceAtLeast(0L)
        return snap.copy(
            currentConcurrency = liveConcurrency,
            rateLimited = liveRateLimited,
            cooldownRemainingMs = liveCooldownRemainingMs,
        )
    }

    /**
     * Requests cancellation of the active job for [jobKey].
     * Returns `true` if a running job was cancelled, or `false` if none was running.
     */
    fun cancel(jobKey: String): Boolean {
        val state = jobs[jobKey] ?: return false
        val jobToCancel: Job?
        synchronized(state.lock) {
            if (!state.status.running) {
                return false
            }
            state.status = state.status.copy(
                running = false,
                cancelled = true,
                finishedAt = clockMs(),
                currentConcurrency = 0,
                rateLimited = false,
                cooldownRemainingMs = 0L,
            )
            if (state.completedSeq == 0L) {
                state.completedSeq = completionSeq.incrementAndGet()
            }
            jobToCancel = state.job
        }
        jobToCancel?.cancel()
        pruneCompletedJobsIfNeeded(protectedJobKey = jobKey)
        return true
    }

    /**
     * Marks the runner closed, cancels all active jobs, and waits until every managed
     * coroutine has exited cleanly.
     */
    suspend fun closeAndJoin() {
        closed.set(true)
        val activeJobs = ArrayList<Job>()
        for (state in jobs.values) {
            synchronized(state.lock) {
                if (state.status.running) {
                    state.status = state.status.copy(
                        running = false,
                        cancelled = true,
                        finishedAt = clockMs(),
                        currentConcurrency = 0,
                        rateLimited = false,
                        cooldownRemainingMs = 0L,
                    )
                    if (state.completedSeq == 0L) {
                        state.completedSeq = completionSeq.incrementAndGet()
                    }
                }
                state.job?.let { activeJobs.add(it) }
            }
        }
        activeJobs.forEach { it.cancel() }
        supervisor.cancelAndJoin()
        scope.cancel()
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            for (state in jobs.values) {
                synchronized(state.lock) {
                    if (state.status.running) {
                        state.status = state.status.copy(
                            running = false,
                            cancelled = true,
                            finishedAt = clockMs(),
                            currentConcurrency = 0,
                            rateLimited = false,
                            cooldownRemainingMs = 0L,
                        )
                        if (state.completedSeq == 0L) {
                            state.completedSeq = completionSeq.incrementAndGet()
                        }
                    }
                    state.job?.cancel()
                }
            }
            scope.cancel()
        }
    }

    private fun markCancelledLocked(state: JobState) {
        synchronized(state.lock) {
            if (state.status.running || !state.status.cancelled) {
                state.status = state.status.copy(
                    running = false,
                    cancelled = true,
                    finishedAt = state.status.finishedAt ?: clockMs(),
                    currentConcurrency = 0,
                    rateLimited = false,
                    cooldownRemainingMs = 0L,
                )
                if (state.completedSeq == 0L) {
                    state.completedSeq = completionSeq.incrementAndGet()
                }
            }
        }
    }

    private fun pruneCompletedJobsIfNeeded(protectedJobKey: String?) {
        val completed = ArrayList<Triple<String, JobState, Pair<Long, Long>>>()
        for ((key, state) in jobs) {
            if (key == protectedJobKey) continue
            val snap = state.status
            if (!snap.running && state.job?.isActive != true) {
                completed.add(Triple(key, state, (snap.finishedAt ?: snap.startedAt) to state.completedSeq))
            }
        }
        if (completed.size <= maxCompletedJobs) return
        val excess = completed.size - maxCompletedJobs
        completed.sortWith(
            compareBy<Triple<String, JobState, Pair<Long, Long>>> { it.third.first }
                .thenBy { it.third.second },
        )
        for (i in 0 until excess) {
            val (victimKey, victimState, _) = completed[i]
            jobs.computeIfPresent(victimKey) { _, current ->
                if (current === victimState && !current.status.running && current.job?.isActive != true) {
                    null
                } else {
                    current
                }
            }
        }
    }

    companion object {
        const val MIN_CONCURRENCY: Int = 1
        const val MAX_CONCURRENCY: Int = 4
        const val DEFAULT_CONCURRENCY: Int = 2
        const val MAX_ERROR_LENGTH: Int = 400
        const val MAX_FAILED_INDICES: Int = 200
        const val DEFAULT_MAX_COMPLETED_JOBS: Int = 200
        private const val CONCURRENCY_POLL_INTERVAL_MS: Long = 50L
    }
}
