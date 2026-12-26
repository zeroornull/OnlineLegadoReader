package com.onlinereader.crawler

import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.ConcurrentHashMap

/**
 * Deduplicates concurrent identical upstream fetches so N simultaneous readers
 * trigger only 1 outbound request per cache key.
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
            own.complete(result)
            result
        } catch (t: Throwable) {
            own.completeExceptionally(t)
            throw t
        } finally {
            inFlight.remove(key, own)
        }
    }
}
