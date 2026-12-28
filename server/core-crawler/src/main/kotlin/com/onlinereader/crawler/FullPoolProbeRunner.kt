package com.onlinereader.crawler

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

data class ChunkProbeCounts(
    val ok: Int = 0,
    val empty: Int = 0,
    val timeout: Int = 0,
    val ssrfBlocked: Int = 0,
    val error: Int = 0,
    val autoDisabledCount: Int = 0,
) {
    init {
        require(ok >= 0) { "ok must be >= 0" }
        require(empty >= 0) { "empty must be >= 0" }
        require(timeout >= 0) { "timeout must be >= 0" }
        require(ssrfBlocked >= 0) { "ssrfBlocked must be >= 0" }
        require(error >= 0) { "error must be >= 0" }
        require(autoDisabledCount >= 0) { "autoDisabledCount must be >= 0" }
    }
}

data class FullPoolProbeStatus(
    val scopeKey: String,
    val jobId: String,
    val running: Boolean,
    val cancelled: Boolean,
    val total: Int,
    val processed: Int,
    val ok: Int,
    val empty: Int,
    val timeout: Int,
    val ssrfBlocked: Int,
    val error: Int,
    val autoDisabledCount: Int,
    val startedAt: Long,
    val finishedAt: Long?,
    val errorMessage: String?,
)

/**
 * Runs background full-pool health sweeps across bounded source ID chunks (default 50)
 * so callers only materialize payloads for one chunk at a time.
 *
 * - Strictly one active job per `scopeKey` (e.g. `"PUBLIC"` or `"PRIVATE:$userId"`).
 * - Preserves the most recent status snapshot per scope after completion or cancellation.
 * - Propagates [CancellationException] without swallowing it and supports graceful shutdown
 *   via [closeAndJoin] / [close].
 */
class FullPoolProbeRunner(
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) : AutoCloseable {

    private class ActiveScopeState(
        val lock: Any = Any(),
        @Volatile var status: FullPoolProbeStatus,
        @Volatile var job: Job? = null,
    )

    private val supervisor = SupervisorJob()
    private val scope = CoroutineScope(supervisor + dispatcher)
    private val closed = AtomicBoolean(false)
    private val scopes = ConcurrentHashMap<String, ActiveScopeState>()

    /**
     * Starts a chunked probe job for [scopeKey] over distinct source IDs.
     *
     * When [targetSourceIds] is non-null, probes `targetSourceIds.distinct()` directly
     * (ignoring [sourceIds]; an empty [targetSourceIds] probes 0 sources). Otherwise probes
     * `sourceIds.distinct()`. Returns `null` if the runner is closed or if a job is already
     * active for [scopeKey].
     */
    fun start(
        scopeKey: String,
        sourceIds: List<Long>,
        chunkSize: Int = DEFAULT_CHUNK_SIZE,
        targetSourceIds: List<Long>? = null,
        chunkRunner: suspend (chunkIds: List<Long>) -> ChunkProbeCounts,
    ): FullPoolProbeStatus? {
        require(scopeKey.isNotBlank()) { "scopeKey must not be blank" }
        require(chunkSize >= 1) { "chunkSize must be >= 1" }
        if (closed.get()) return null

        val dedupedIds = (targetSourceIds ?: sourceIds).distinct()
        val jobId = UUID.randomUUID().toString()
        val startedAt = clockMs()
        val initialStatus = FullPoolProbeStatus(
            scopeKey = scopeKey,
            jobId = jobId,
            running = true,
            cancelled = false,
            total = dedupedIds.size,
            processed = 0,
            ok = 0,
            empty = 0,
            timeout = 0,
            ssrfBlocked = 0,
            error = 0,
            autoDisabledCount = 0,
            startedAt = startedAt,
            finishedAt = null,
            errorMessage = null,
        )

        val state = ActiveScopeState(status = initialStatus)
        var accepted = false
        scopes.compute(scopeKey) { _, existing ->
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
        pruneFinishedScopesIfNeeded(protectedScopeKey = scopeKey)

        if (closed.get()) {
            synchronized(state.lock) {
                state.status = state.status.copy(
                    running = false,
                    cancelled = true,
                    finishedAt = clockMs(),
                )
            }
            return null
        }

        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                for (chunk in dedupedIds.chunked(chunkSize)) {
                    ensureActive()
                    val counts = chunkRunner(chunk)
                    ensureActive()
                    synchronized(state.lock) {
                        if (state.status.cancelled) {
                            return@launch
                        }
                        val cur = state.status
                        state.status = cur.copy(
                            processed = cur.processed + chunk.size,
                            ok = cur.ok + counts.ok,
                            empty = cur.empty + counts.empty,
                            timeout = cur.timeout + counts.timeout,
                            ssrfBlocked = cur.ssrfBlocked + counts.ssrfBlocked,
                            error = cur.error + counts.error,
                            autoDisabledCount = cur.autoDisabledCount + counts.autoDisabledCount,
                        )
                    }
                }
                synchronized(state.lock) {
                    if (!state.status.cancelled) {
                        state.status = state.status.copy(
                            running = false,
                            finishedAt = clockMs(),
                        )
                    }
                }
            } catch (ce: CancellationException) {
                synchronized(state.lock) {
                    if (state.status.running || !state.status.cancelled) {
                        state.status = state.status.copy(
                            running = false,
                            cancelled = true,
                            finishedAt = state.status.finishedAt ?: clockMs(),
                        )
                    }
                }
                throw ce
            } catch (e: Exception) {
                synchronized(state.lock) {
                    if (!state.status.cancelled) {
                        val raw = e.message?.takeIf { it.isNotBlank() } ?: e::class.simpleName
                        state.status = state.status.copy(
                            running = false,
                            finishedAt = clockMs(),
                            errorMessage = raw?.take(MAX_ERROR_LENGTH),
                        )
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
                    )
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
                        )
                    }
                }
            }
            job.start()
        } else {
            job.cancel()
        }

        return initialStatus
    }

    /**
     * Resolves target source IDs for a chunked probe run. When [targetSourceIds] is
     * non-null, returns its distinct IDs without invoking [loadTargetSourceIds] (an empty
     * list stays empty). Otherwise invokes [loadTargetSourceIds] and returns its distinct IDs.
     */
    suspend fun resolveTargetSourceIds(
        targetSourceIds: List<Long>? = null,
        loadTargetSourceIds: suspend () -> List<Long>,
    ): List<Long> = (targetSourceIds ?: loadTargetSourceIds()).distinct()

    /**
     * Resolves target IDs via [resolveTargetSourceIds] and launches [start], skipping
     * [loadTargetSourceIds] when the runner is closed, a job is already active for
     * [scopeKey], or [targetSourceIds] is explicitly provided.
     */
    suspend fun startWithLoader(
        scopeKey: String,
        targetSourceIds: List<Long>? = null,
        chunkSize: Int = DEFAULT_CHUNK_SIZE,
        loadTargetSourceIds: suspend () -> List<Long>,
        chunkRunner: suspend (chunkIds: List<Long>) -> ChunkProbeCounts,
    ): FullPoolProbeStatus? {
        require(scopeKey.isNotBlank()) { "scopeKey must not be blank" }
        require(chunkSize >= 1) { "chunkSize must be >= 1" }
        if (closed.get() || isScopeBusy(scopeKey)) return null
        val resolvedIds = resolveTargetSourceIds(targetSourceIds, loadTargetSourceIds)
        return start(
            scopeKey = scopeKey,
            sourceIds = resolvedIds,
            chunkSize = chunkSize,
            chunkRunner = chunkRunner,
        )
    }

    private fun isScopeBusy(scopeKey: String): Boolean {
        val existing = scopes[scopeKey] ?: return false
        return synchronized(existing.lock) {
            existing.status.running || existing.job?.isActive == true
        }
    }

    fun status(scopeKey: String): FullPoolProbeStatus? = scopes[scopeKey]?.status

    /**
     * Requests cancellation of the active job for [scopeKey].
     * Returns `true` if a running job was cancelled, or `false` if none was running.
     */
    fun cancel(scopeKey: String): Boolean {
        val state = scopes[scopeKey] ?: return false
        val jobToCancel: Job?
        synchronized(state.lock) {
            if (!state.status.running) {
                return false
            }
            state.status = state.status.copy(
                running = false,
                cancelled = true,
                finishedAt = clockMs(),
            )
            jobToCancel = state.job
        }
        jobToCancel?.cancel()
        return true
    }

    /**
     * Marks the runner closed, cancels all active probe jobs, and waits until every
     * managed coroutine has exited cleanly.
     */
    suspend fun closeAndJoin() {
        closed.set(true)
        val jobs = ArrayList<Job>()
        for (state in scopes.values) {
            synchronized(state.lock) {
                if (state.status.running) {
                    state.status = state.status.copy(
                        running = false,
                        cancelled = true,
                        finishedAt = clockMs(),
                    )
                }
                state.job?.let { jobs.add(it) }
            }
        }
        jobs.forEach { it.cancel() }
        supervisor.cancelAndJoin()
        scope.cancel()
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            for (state in scopes.values) {
                synchronized(state.lock) {
                    if (state.status.running) {
                        state.status = state.status.copy(
                            running = false,
                            cancelled = true,
                            finishedAt = clockMs(),
                        )
                    }
                    state.job?.cancel()
                }
            }
            scope.cancel()
        }
    }

    private fun pruneFinishedScopesIfNeeded(protectedScopeKey: String) {
        if (scopes.size <= MAX_RETAINED_SCOPES) return
        val excess = scopes.size - MAX_RETAINED_SCOPES
        val victims = scopes.entries
            .asSequence()
            .filter { it.key != protectedScopeKey }
            .mapNotNull { (key, state) ->
                val snap = state.status
                if (snap.running) null else key to (snap.finishedAt ?: snap.startedAt)
            }
            .sortedBy { it.second }
            .take(excess)
            .map { it.first }
            .toList()
        for (key in victims) {
            scopes.computeIfPresent(key) { _, state ->
                if (state.status.running) state else null
            }
        }
    }

    companion object {
        const val DEFAULT_CHUNK_SIZE: Int = 50
        const val MAX_ERROR_LENGTH: Int = 400
        const val MAX_RETAINED_SCOPES: Int = 512
    }
}
