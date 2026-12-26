package com.onlinereader.crawler

import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.ConcurrentHashMap

/**
 * Deduplicates concurrent identical upstream fetches so N simultaneous callers
 * trigger only 1 outbound request per key.
 *
 * Guarantees:
 * - Completed, failed, and cancelled keys are always removed before waking waiters
 *   so immediate retries start fresh and the map never leaks memory.
 * - Errors and cancellations from the leader execution propagate cleanly to waiters;
 *   cancelling a single waiter only cancels that waiter without aborting the leader.
 */
class SingleFlight<K : Any, V> {
    private val inFlight = ConcurrentHashMap<K, CompletableDeferred<V>>()

    suspend fun execute(key: K, block: suspend () -> V): V {
        val own = CompletableDeferred<V>()
        val existing = inFlight.putIfAbsent(key, own)
        if (existing != null) {
            return existing.await()
        }

        return try {
            val result = block()
            inFlight.remove(key, own)
            own.complete(result)
            result
        } catch (t: Throwable) {
            inFlight.remove(key, own)
            own.completeExceptionally(t)
            throw t
        } finally {
            inFlight.remove(key, own)
            if (!own.isCompleted) {
                own.cancel()
            }
        }
    }

    fun inFlightCount(): Int = inFlight.size

    fun isInFlight(key: K): Boolean = inFlight.containsKey(key)
}
