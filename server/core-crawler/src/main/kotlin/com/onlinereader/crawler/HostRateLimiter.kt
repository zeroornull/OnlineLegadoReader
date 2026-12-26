package com.onlinereader.crawler

import com.github.benmanes.caffeine.cache.Cache
import com.github.benmanes.caffeine.cache.Caffeine
import com.github.benmanes.caffeine.cache.Ticker
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.IOException
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil

class HostCircuitOpenException(
    val host: String,
    val openUntilMs: Long,
) : IOException("Circuit breaker is open for host '$host' until $openUntilMs")

data class HostHealthSnapshot(
    val host: String,
    val failStreak: Int,
    val circuitOpenUntilMs: Long,
    val healthScore: Double,
)

/**
 * Per-domain token-bucket / min-interval rate limiter combined with a global
 * concurrency [Semaphore] and per-host concurrency cap so parallel search cannot
 * exhaust sockets or hammer one target domain.
 */
class HostRateLimiter(
    private val minIntervalMs: Long = 200L,
    private val failThreshold: Int = 5,
    private val cooldownMs: Long = 60_000L,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val burstCapacity: Int = 1,
    val maxGlobalConcurrency: Int = 32,
    val maxPerHostConcurrency: Int = 4,
    maxTrackedHosts: Long = 10_000L,
) {
    init {
        require(minIntervalMs >= 0L) { "minIntervalMs must be >= 0" }
        require(burstCapacity >= 1) { "burstCapacity must be >= 1" }
        require(maxGlobalConcurrency >= 1) { "maxGlobalConcurrency must be >= 1" }
        require(maxPerHostConcurrency >= 1) { "maxPerHostConcurrency must be >= 1" }
    }

    private class HostState(
        initialTokens: Double,
        initialTimeMs: Long,
        perHostConcurrency: Int,
    ) {
        val lock = Any()
        var tokens: Double = initialTokens
        var lastRefillMs: Long = initialTimeMs
        val failStreak = AtomicInteger(0)
        val openUntil = AtomicLong(0L)
        val concurrencySemaphore = Semaphore(perHostConcurrency)
    }

    private val globalSemaphore = Semaphore(maxGlobalConcurrency)

    private val states: Cache<String, HostState> = Caffeine.newBuilder()
        .maximumSize(maxTrackedHosts)
        .expireAfterAccess(Duration.ofHours(6))
        .ticker(Ticker { clockMs() * 1_000_000L })
        .build()

    private fun getOrCreateState(host: String): HostState {
        val normalized = normalizeHost(host)
        return states.get(normalized) {
            HostState(
                initialTokens = burstCapacity.toDouble(),
                initialTimeMs = clockMs(),
                perHostConcurrency = maxPerHostConcurrency,
            )
        }
    }

    private fun normalizeHost(host: String): String = host.lowercase().trim().trimEnd('.')

    /**
     * Non-blocking token acquisition. Returns false if the host circuit is open
     * or no token is currently available in the host's bucket.
     */
    fun tryAcquire(host: String): Boolean {
        val now = clockMs()
        val state = getOrCreateState(host)
        if (now < state.openUntil.get()) {
            return false
        }
        return tryConsumeToken(state, now) == 0L
    }

    /**
     * Suspends until a rate-limit token for [host] is available, without blocking threads
     * or holding concurrency permits while waiting.
     */
    suspend fun acquireToken(host: String) {
        acquireToken(getOrCreateState(host))
    }

    private suspend fun acquireToken(state: HostState) {
        while (true) {
            val waitMs = tryConsumeToken(state, clockMs())
            if (waitMs <= 0L) {
                return
            }
            delay(waitMs)
        }
    }

    /**
     * Throws [HostCircuitOpenException] if the circuit breaker for [host] is currently open.
     */
    fun ensureCircuitClosed(host: String) {
        val normalized = normalizeHost(host)
        val state = states.getIfPresent(normalized) ?: return
        ensureCircuitClosed(normalized, state)
    }

    private fun ensureCircuitClosed(normalizedHost: String, state: HostState) {
        val openUntil = state.openUntil.get()
        if (clockMs() < openUntil) {
            throw HostCircuitOpenException(normalizedHost, openUntil)
        }
    }

    /**
     * Acquires a per-host rate-limit token, then executes [block] bounded by both
     * the global concurrency [Semaphore] and the per-host concurrency [Semaphore].
     * Rejects immediately with [HostCircuitOpenException] when the host circuit is open.
     */
    suspend fun <T> withPermit(host: String, block: suspend () -> T): T {
        val normalized = normalizeHost(host)
        val state = getOrCreateState(normalized)
        ensureCircuitClosed(normalized, state)
        acquireToken(state)
        // Re-check after awaiting a token and concurrency permits in case the circuit opened meanwhile.
        ensureCircuitClosed(normalized, state)
        return globalSemaphore.withPermit {
            state.concurrencySemaphore.withPermit {
                ensureCircuitClosed(normalized, state)
                block()
            }
        }
    }

    fun availableGlobalPermits(): Int = globalSemaphore.availablePermits

    fun activeGlobalPermits(): Int = maxGlobalConcurrency - globalSemaphore.availablePermits

    fun recordSuccess(host: String) {
        val state = getOrCreateState(host)
        state.failStreak.set(0)
        state.openUntil.set(0L)
    }

    fun recordFailure(host: String) {
        val state = getOrCreateState(host)
        val streak = state.failStreak.incrementAndGet()
        if (streak >= failThreshold) {
            state.openUntil.set(clockMs() + cooldownMs)
        }
    }

    fun snapshot(host: String): HostHealthSnapshot {
        val normalized = normalizeHost(host)
        val state = states.getIfPresent(normalized)
        val streak = state?.failStreak?.get() ?: 0
        val openUntil = state?.openUntil?.get() ?: 0L
        val score = (100.0 - streak * 15.0).coerceIn(0.0, 100.0)
        return HostHealthSnapshot(normalized, streak, openUntil, score)
    }

    /**
     * Returns 0 if a token was consumed, or the positive delay in ms until the next token.
     */
    private fun tryConsumeToken(state: HostState, now: Long): Long {
        if (minIntervalMs == 0L) return 0L
        synchronized(state.lock) {
            val elapsed = (now - state.lastRefillMs).coerceAtLeast(0L)
            if (elapsed > 0L) {
                val refilled = elapsed.toDouble() / minIntervalMs.toDouble()
                state.tokens = (state.tokens + refilled).coerceAtMost(burstCapacity.toDouble())
                state.lastRefillMs = now
            }
            if (state.tokens >= 1.0) {
                state.tokens -= 1.0
                return 0L
            }
            val deficit = 1.0 - state.tokens
            return ceil(deficit * minIntervalMs.toDouble()).toLong().coerceAtLeast(1L)
        }
    }
}
