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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

data class SubscriptionSyncBatchResult(
    val dueCount: Int,
    val executed: Int,
    val skippedInFlight: Int,
    val failed: Int,
    val elapsedMs: Long,
)

/**
 * Lightweight periodic scheduler for syncing due book-source subscriptions.
 *
 * - Wakes every `checkIntervalMs` (default 5 minutes), loads a bounded batch of due
 *   subscription IDs from [dueLoader], and invokes [syncOne] with bounded concurrency.
 * - Shares a per-subscription in-flight deduplication set across scheduled runs and
 *   manual callers via [tryRunSingle] so the same `subscriptionId` never overlaps.
 * - Reports non-cancellation errors via [onError] (`subscriptionId = null` for loader
 *   failures) without swallowing [CancellationException].
 */
class SubscriptionSyncScheduler(
    private val dueLoader: suspend () -> List<String>,
    private val syncOne: suspend (String) -> Unit,
    private val maxConcurrency: Int = 2,
    private val maxBatchSize: Int = DEFAULT_MAX_BATCH_SIZE,
    private val onError: ((subscriptionId: String?, error: Throwable) -> Unit)? = null,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) : AutoCloseable {

    init {
        require(maxConcurrency >= 1) { "maxConcurrency must be >= 1" }
        require(maxBatchSize >= 1) { "maxBatchSize must be >= 1" }
    }

    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val supervisor = SupervisorJob()
    private val scope = CoroutineScope(supervisor + dispatcher)
    private val closed = AtomicBoolean(false)
    private val periodicJobRef = AtomicReference<Job?>(null)

    /**
     * Executes [block] only if [subscriptionId] is not currently syncing.
     * Returns `null` immediately when another sync for the same ID is in flight,
     * allowing manual and periodic syncs to share a single non-overlapping lock.
     */
    suspend fun <T> tryRunSingle(
        subscriptionId: String,
        block: suspend () -> T,
    ): T? {
        if (!inFlight.add(subscriptionId)) {
            return null
        }
        return try {
            block()
        } finally {
            inFlight.remove(subscriptionId)
        }
    }

    /**
     * Loads up to [maxBatchSize] distinct due subscription IDs and syncs them with
     * bounded concurrency and per-subscription in-flight deduplication.
     */
    suspend fun runDueNow(): SubscriptionSyncBatchResult {
        if (closed.get()) {
            return SubscriptionSyncBatchResult(
                dueCount = 0,
                executed = 0,
                skippedInFlight = 0,
                failed = 0,
                elapsedMs = 0L,
            )
        }

        val startedAt = clockMs()
        val rawDue = try {
            dueLoader()
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            onError?.invoke(null, e)
            return SubscriptionSyncBatchResult(
                dueCount = 0,
                executed = 0,
                skippedInFlight = 0,
                failed = 1,
                elapsedMs = (clockMs() - startedAt).coerceAtLeast(0L),
            )
        }

        val batch = rawDue
            .asSequence()
            .filter { it.isNotBlank() }
            .distinct()
            .take(maxBatchSize)
            .toList()
        if (batch.isEmpty()) {
            return SubscriptionSyncBatchResult(
                dueCount = 0,
                executed = 0,
                skippedInFlight = 0,
                failed = 0,
                elapsedMs = (clockMs() - startedAt).coerceAtLeast(0L),
            )
        }

        val executed = AtomicInteger(0)
        val skipped = AtomicInteger(0)
        val failed = AtomicInteger(0)
        val semaphore = Semaphore(maxConcurrency)

        withContext(dispatcher) {
            coroutineScope {
                for (subscriptionId in batch) {
                    launch {
                        semaphore.withPermit {
                            if (closed.get()) {
                                return@withPermit
                            }
                            try {
                                val ran = tryRunSingle(subscriptionId) {
                                    syncOne(subscriptionId)
                                } != null
                                if (ran) {
                                    executed.incrementAndGet()
                                } else {
                                    skipped.incrementAndGet()
                                }
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (e: Exception) {
                                failed.incrementAndGet()
                                onError?.invoke(subscriptionId, e)
                            }
                        }
                    }
                }
            }
        }

        return SubscriptionSyncBatchResult(
            dueCount = batch.size,
            executed = executed.get(),
            skippedInFlight = skipped.get(),
            failed = failed.get(),
            elapsedMs = (clockMs() - startedAt).coerceAtLeast(0L),
        )
    }

    /**
     * Starts a single sequential periodic sync loop on this scheduler's managed scope.
     * Throws [IllegalStateException] if the scheduler is closed or a loop is already active.
     */
    fun startPeriodic(
        checkIntervalMs: Long = DEFAULT_CHECK_INTERVAL_MS,
        initialDelayMs: Long = checkIntervalMs,
    ): Job {
        require(checkIntervalMs >= 1L) { "checkIntervalMs must be >= 1" }
        require(initialDelayMs >= 0L) { "initialDelayMs must be >= 0" }
        check(!closed.get()) { "SubscriptionSyncScheduler is closed" }

        val job = scope.launch(start = CoroutineStart.LAZY) {
            if (initialDelayMs > 0L) {
                delay(initialDelayMs)
            }
            while (isActive && !closed.get()) {
                try {
                    runDueNow()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    onError?.invoke(null, e)
                }
                if (isActive && !closed.get()) {
                    delay(checkIntervalMs)
                }
            }
        }

        if (!periodicJobRef.compareAndSet(null, job)) {
            job.cancel()
            throw IllegalStateException("Periodic subscription sync loop is already running")
        }
        job.invokeOnCompletion {
            periodicJobRef.compareAndSet(job, null)
        }
        if (closed.get()) {
            job.cancel()
            periodicJobRef.compareAndSet(job, null)
            throw IllegalStateException("SubscriptionSyncScheduler is closed")
        }
        job.start()
        return job
    }

    fun isInFlight(subscriptionId: String): Boolean = inFlight.contains(subscriptionId)

    fun inFlightCount(): Int = inFlight.size

    fun isClosed(): Boolean = closed.get()

    fun isPeriodicRunning(): Boolean = periodicJobRef.get()?.isActive == true

    /**
     * Marks the scheduler closed, cancels any active periodic loop, and waits until
     * all managed coroutines have exited cleanly.
     */
    suspend fun closeAndJoin() {
        closed.set(true)
        periodicJobRef.getAndSet(null)?.cancel()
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
        const val DEFAULT_CHECK_INTERVAL_MS: Long = 5 * 60 * 1000L
        const val DEFAULT_MAX_BATCH_SIZE: Int = 50
    }
}
