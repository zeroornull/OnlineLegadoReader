package com.onlinereader.crawler

import com.github.benmanes.caffeine.cache.Cache
import com.github.benmanes.caffeine.cache.Caffeine
import com.github.benmanes.caffeine.cache.Ticker
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.IOException
import java.time.Duration
import java.util.concurrent.ThreadLocalRandom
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

data class HostThrottleSnapshot(
    val host: String,
    val adaptiveConcurrency: Int,
    val effectiveMinIntervalMs: Long,
    val cooldownRemainingMs: Long,
    val rateLimitHits: Long,
    val circuitOpen: Boolean,
)

/**
 * Per-domain token-bucket / min-interval rate limiter combined with a global
 * concurrency [Semaphore], per-host concurrency cap, AIMD adaptive concurrency
 * tracking, and jittered Retry-After cooldown handling so parallel requests
 * cannot exhaust sockets or hammer one target domain.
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
    val initialAdaptiveConcurrency: Int = DEFAULT_INITIAL_ADAPTIVE_CONCURRENCY.coerceAtMost(maxPerHostConcurrency),
    private val rampUpSuccessThreshold: Int = DEFAULT_RAMP_UP_SUCCESS_THRESHOLD,
    private val baseCooldownMs: Long = DEFAULT_BASE_RATE_LIMIT_COOLDOWN_MS,
    private val maxWaitCooldownMs: Long = DEFAULT_MAX_WAIT_COOLDOWN_MS,
    private val healthyLatencyThresholdMs: Long = DEFAULT_HEALTHY_LATENCY_THRESHOLD_MS,
    private val jitterFactor: () -> Double = { ThreadLocalRandom.current().nextDouble(0.0, MAX_JITTER_FACTOR) },
) {
    init {
        require(minIntervalMs >= 0L) { "minIntervalMs must be >= 0" }
        require(burstCapacity >= 1) { "burstCapacity must be >= 1" }
        require(maxGlobalConcurrency >= 1) { "maxGlobalConcurrency must be >= 1" }
        require(maxPerHostConcurrency >= 1) { "maxPerHostConcurrency must be >= 1" }
        require(initialAdaptiveConcurrency >= 1) { "initialAdaptiveConcurrency must be >= 1" }
        require(rampUpSuccessThreshold >= 1) { "rampUpSuccessThreshold must be >= 1" }
        require(baseCooldownMs >= 0L) { "baseCooldownMs must be >= 0" }
        require(maxWaitCooldownMs >= 0L) { "maxWaitCooldownMs must be >= 0" }
        require(healthyLatencyThresholdMs >= 0L) { "healthyLatencyThresholdMs must be >= 0" }
    }

    private val clampedInitialAdaptiveConcurrency: Int =
        initialAdaptiveConcurrency.coerceIn(1, maxPerHostConcurrency)

    private class HostState(
        initialTokens: Double,
        initialTimeMs: Long,
        perHostConcurrency: Int,
        initialAdaptiveConcurrency: Int,
        baseMinIntervalMs: Long,
    ) {
        val lock = Any()
        var tokens: Double = initialTokens
        var lastRefillMs: Long = initialTimeMs
        val failStreak = AtomicInteger(0)
        val openUntil = AtomicLong(0L)
        val cooldownUntilMs = AtomicLong(0L)
        var adaptiveConcurrency: Int = initialAdaptiveConcurrency
        var healthyStreak: Int = 0
        var backoffIntervalMs: Long = baseMinIntervalMs
        var rateLimitStreak: Int = 0
        var rateLimitHits: Long = 0L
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
                initialAdaptiveConcurrency = clampedInitialAdaptiveConcurrency,
                baseMinIntervalMs = minIntervalMs,
            )
        }
    }

    private fun normalizeHost(host: String): String = host.lowercase().trim().trimEnd('.')

    private fun validateOverrides(minIntervalOverrideMs: Long?, burstOverride: Int?) {
        if (minIntervalOverrideMs != null) {
            require(minIntervalOverrideMs >= 0L) { "minIntervalOverrideMs must be >= 0" }
        }
        if (burstOverride != null) {
            require(burstOverride >= 1) { "burstOverride must be >= 1" }
        }
    }

    /**
     * Non-blocking token acquisition. Returns false if the host circuit is open,
     * a rate-limit cooldown is active, or no token is currently available in the host's bucket.
     */
    fun tryAcquire(host: String): Boolean {
        val now = clockMs()
        val state = getOrCreateState(host)
        if (now < state.openUntil.get() || now < state.cooldownUntilMs.get()) {
            return false
        }
        return tryConsumeToken(state, now, minIntervalOverrideMs = null, burstOverride = null) == 0L
    }

    /**
     * Suspends until any short rate-limit cooldown expires and a rate-limit token for [host]
     * is available, without blocking threads or holding concurrency permits while waiting.
     *
     * When [minIntervalOverrideMs] or [burstOverride] is supplied, the more conservative
     * (larger interval / smaller burst) setting between the global default and the override
     * is always enforced.
     */
    suspend fun acquireToken(
        host: String,
        minIntervalOverrideMs: Long? = null,
        burstOverride: Int? = null,
    ) {
        validateOverrides(minIntervalOverrideMs, burstOverride)
        val normalized = normalizeHost(host)
        acquireToken(normalized, getOrCreateState(normalized), minIntervalOverrideMs, burstOverride)
    }

    private suspend fun acquireToken(
        normalizedHost: String,
        state: HostState,
        minIntervalOverrideMs: Long?,
        burstOverride: Int?,
    ) {
        while (true) {
            awaitCooldownIfNeeded(normalizedHost, state)
            val waitMs = tryConsumeToken(state, clockMs(), minIntervalOverrideMs, burstOverride)
            if (waitMs <= 0L) {
                return
            }
            delay(waitMs)
        }
    }

    private suspend fun awaitCooldownIfNeeded(normalizedHost: String, state: HostState) {
        while (true) {
            ensureCircuitClosed(normalizedHost, state)
            val now = clockMs()
            val cooldownUntil = state.cooldownUntilMs.get()
            val remaining = cooldownUntil - now
            if (remaining <= 0L) {
                return
            }
            if (remaining > maxWaitCooldownMs) {
                throw HostCircuitOpenException(normalizedHost, cooldownUntil)
            }
            delay(remaining)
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
     * Waits out any short rate-limit cooldown, acquires a per-host rate-limit token, then
     * executes [block] bounded by both the global concurrency [Semaphore] and the per-host
     * concurrency [Semaphore]. Rejects immediately with [HostCircuitOpenException] when the
     * host circuit is open or its rate-limit cooldown exceeds `maxWaitCooldownMs`.
     *
     * When [minIntervalOverrideMs] or [burstOverride] is supplied, the more conservative
     * (larger interval / smaller burst) setting is enforced.
     */
    suspend fun <T> withPermit(
        host: String,
        minIntervalOverrideMs: Long? = null,
        burstOverride: Int? = null,
        block: suspend () -> T,
    ): T {
        validateOverrides(minIntervalOverrideMs, burstOverride)
        val normalized = normalizeHost(host)
        val state = getOrCreateState(normalized)
        while (true) {
            awaitCooldownIfNeeded(normalized, state)
            acquireToken(normalized, state, minIntervalOverrideMs, burstOverride)
            // Re-check circuit before waiting on semaphores.
            ensureCircuitClosed(normalized, state)
            globalSemaphore.acquire()
            var acquiredHost = false
            try {
                state.concurrencySemaphore.acquire()
                acquiredHost = true
                ensureCircuitClosed(normalized, state)
                val cooldownUntil = state.cooldownUntilMs.get()
                val remainingCooldown = cooldownUntil - clockMs()
                if (remainingCooldown > 0L) {
                    if (remainingCooldown > maxWaitCooldownMs) {
                        throw HostCircuitOpenException(normalized, cooldownUntil)
                    }
                    // Release both semaphores before sleeping out the newly started cooldown.
                } else {
                    return block()
                }
            } finally {
                if (acquiredHost) {
                    state.concurrencySemaphore.release()
                }
                globalSemaphore.release()
            }
        }
    }

    fun availableGlobalPermits(): Int = globalSemaphore.availablePermits

    fun activeGlobalPermits(): Int = maxGlobalConcurrency - globalSemaphore.availablePermits

    /**
     * Records a successful response for [host], resetting its failure streak and circuit breaker.
     * When no rate-limit cooldown is active, also updates AIMD healthy ramp-up progress using
     * optional [latencyMs]. Callers should pass [latencyMs] here OR call [recordHealthyLatency]
     * separately, not both for the same response.
     */
    fun recordSuccess(host: String, latencyMs: Long? = null) {
        val now = clockMs()
        val state = getOrCreateState(host)
        state.failStreak.set(0)
        state.openUntil.set(0L)
        synchronized(state.lock) {
            if (now >= state.cooldownUntilMs.get()) {
                recordHealthySampleLocked(state, latencyMs?.coerceAtLeast(0L))
            }
        }
    }

    /**
     * Records a healthy response latency sample for AIMD ramp-up and interval decay without
     * altering the host's failure-streak circuit breaker. Ignored during an active cooldown.
     */
    fun recordHealthyLatency(host: String, latencyMs: Long) {
        val now = clockMs()
        val state = getOrCreateState(host)
        val clampedLatency = latencyMs.coerceAtLeast(0L)
        synchronized(state.lock) {
            if (now >= state.cooldownUntilMs.get()) {
                recordHealthySampleLocked(state, clampedLatency)
            }
        }
    }

    private fun recordHealthySampleLocked(state: HostState, latencyMs: Long?) {
        if (latencyMs != null && latencyMs > healthyLatencyThresholdMs) {
            state.healthyStreak = 0
            return
        }
        state.healthyStreak++
        if (state.healthyStreak < rampUpSuccessThreshold) {
            return
        }
        state.healthyStreak = 0
        if (state.adaptiveConcurrency < maxPerHostConcurrency) {
            state.adaptiveConcurrency++
        }
        if (state.backoffIntervalMs > minIntervalMs) {
            val decayed = minOf(
                (state.backoffIntervalMs * BACKOFF_DECAY_FACTOR).toLong(),
                state.backoffIntervalMs - BACKOFF_DECAY_MIN_STEP_MS,
            )
            state.backoffIntervalMs = decayed.coerceAtLeast(minIntervalMs)
        }
        if (state.rateLimitStreak > 0) {
            state.rateLimitStreak--
        }
    }

    fun recordFailure(host: String) {
        val state = getOrCreateState(host)
        synchronized(state.lock) {
            state.healthyStreak = 0
        }
        val streak = state.failStreak.incrementAndGet()
        if (streak >= failThreshold) {
            state.openUntil.set(clockMs() + cooldownMs)
        }
    }

    /**
     * Records an upstream throttling signal (e.g. HTTP 429, 503, or 403).
     * Immediately drops adaptive concurrency to `1`, increases the per-host backoff interval,
     * increments [HostThrottleSnapshot.rateLimitHits], and extends the host cooldown using
     * [retryAfterMs] (or exponential backoff `baseCooldownMs * 2^min(streak-1, 4)`) clamped
     * to `1_000..120_000` ms plus `0..25%` jitter.
     */
    fun recordRateLimit(host: String, retryAfterMs: Long? = null, statusCode: Int = 429) {
        @Suppress("UNUSED_EXPRESSION")
        statusCode
        val now = clockMs()
        val state = getOrCreateState(host)
        val rawJitter = jitterFactor()
        val jitter = if (rawJitter.isNaN()) 0.0 else rawJitter.coerceIn(0.0, MAX_JITTER_FACTOR)
        synchronized(state.lock) {
            state.adaptiveConcurrency = 1
            state.healthyStreak = 0
            val streak = ++state.rateLimitStreak
            state.rateLimitHits++

            val seed = maxOf(state.backoffIntervalMs, minIntervalMs, MIN_BACKOFF_SEED_MS)
            state.backoffIntervalMs = (seed * 2L).coerceAtMost(MAX_BACKOFF_INTERVAL_MS)

            val computedBase = if (retryAfterMs != null) {
                retryAfterMs
            } else {
                val exponent = (streak - 1).coerceIn(0, MAX_BACKOFF_EXPONENT)
                val multiplier = 1L shl exponent
                if (baseCooldownMs > Long.MAX_VALUE / multiplier) {
                    MAX_COOLDOWN_MS
                } else {
                    baseCooldownMs * multiplier
                }
            }
            val clampedBase = computedBase.coerceIn(MIN_COOLDOWN_MS, MAX_COOLDOWN_MS)
            val jitterMs = (clampedBase.toDouble() * jitter).toLong()
            val candidateUntil = now + clampedBase + jitterMs
            val existingUntil = state.cooldownUntilMs.get()
            if (candidateUntil > existingUntil) {
                state.cooldownUntilMs.set(candidateUntil)
            }
        }
    }

    fun recommendedConcurrency(host: String): Int {
        val normalized = normalizeHost(host)
        val state = states.getIfPresent(normalized) ?: return clampedInitialAdaptiveConcurrency
        return synchronized(state.lock) {
            state.adaptiveConcurrency
        }
    }

    fun throttleSnapshot(host: String): HostThrottleSnapshot {
        val normalized = normalizeHost(host)
        val state = states.getIfPresent(normalized)
            ?: return HostThrottleSnapshot(
                host = normalized,
                adaptiveConcurrency = clampedInitialAdaptiveConcurrency,
                effectiveMinIntervalMs = minIntervalMs,
                cooldownRemainingMs = 0L,
                rateLimitHits = 0L,
                circuitOpen = false,
            )
        val now = clockMs()
        val openUntil = state.openUntil.get()
        val cooldownUntil = state.cooldownUntilMs.get()
        val rateLimitRemaining = (cooldownUntil - now).coerceAtLeast(0L)
        val circuitRemaining = (openUntil - now).coerceAtLeast(0L)
        val cooldownRemaining = maxOf(rateLimitRemaining, circuitRemaining)
        val circuitOpen = openUntil > now || rateLimitRemaining > maxWaitCooldownMs
        val adaptive: Int
        val effectiveMinInterval: Long
        val hits: Long
        synchronized(state.lock) {
            adaptive = state.adaptiveConcurrency
            effectiveMinInterval = maxOf(state.backoffIntervalMs, minIntervalMs)
            hits = state.rateLimitHits
        }
        return HostThrottleSnapshot(
            host = normalized,
            adaptiveConcurrency = adaptive,
            effectiveMinIntervalMs = effectiveMinInterval,
            cooldownRemainingMs = cooldownRemaining,
            rateLimitHits = hits,
            circuitOpen = circuitOpen,
        )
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
    private fun tryConsumeToken(
        state: HostState,
        now: Long,
        minIntervalOverrideMs: Long?,
        burstOverride: Int?,
    ): Long {
        val effectiveBurst = if (burstOverride != null) minOf(burstCapacity, burstOverride) else burstCapacity
        synchronized(state.lock) {
            val effectiveIntervalMs = maxOf(state.backoffIntervalMs, minIntervalMs, minIntervalOverrideMs ?: 0L)
            if (effectiveIntervalMs == 0L) return 0L
            val elapsed = (now - state.lastRefillMs).coerceAtLeast(0L)
            if (elapsed > 0L) {
                val refilled = elapsed.toDouble() / effectiveIntervalMs.toDouble()
                state.tokens = (state.tokens + refilled).coerceAtMost(effectiveBurst.toDouble())
                state.lastRefillMs = now
            } else if (state.tokens > effectiveBurst.toDouble()) {
                state.tokens = effectiveBurst.toDouble()
            }
            if (state.tokens >= 1.0) {
                state.tokens -= 1.0
                return 0L
            }
            val deficit = 1.0 - state.tokens
            return ceil(deficit * effectiveIntervalMs.toDouble()).toLong().coerceAtLeast(1L)
        }
    }

    companion object {
        const val DEFAULT_INITIAL_ADAPTIVE_CONCURRENCY: Int = 2
        const val DEFAULT_RAMP_UP_SUCCESS_THRESHOLD: Int = 8
        const val DEFAULT_BASE_RATE_LIMIT_COOLDOWN_MS: Long = 2_000L
        const val MIN_COOLDOWN_MS: Long = 1_000L
        const val MAX_COOLDOWN_MS: Long = 120_000L
        const val DEFAULT_MAX_WAIT_COOLDOWN_MS: Long = 30_000L
        const val DEFAULT_HEALTHY_LATENCY_THRESHOLD_MS: Long = 3_000L
        const val MAX_JITTER_FACTOR: Double = 0.25
        private const val MIN_BACKOFF_SEED_MS: Long = 100L
        private const val MAX_BACKOFF_INTERVAL_MS: Long = 10_000L
        private const val BACKOFF_DECAY_MIN_STEP_MS: Long = 50L
        private const val BACKOFF_DECAY_FACTOR: Double = 0.75
        private const val MAX_BACKOFF_EXPONENT: Int = 4
    }
}
