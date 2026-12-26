package com.onlinereader.crawler

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class HostHealthSnapshot(
    val host: String,
    val failStreak: Int,
    val circuitOpenUntilMs: Long,
    val healthScore: Double,
)

/**
 * Per-domain rate-limiter and simple circuit-breaker skeleton to protect upstream sites
 * and automatically cool down failing book sources.
 */
class HostRateLimiter(
    private val minIntervalMs: Long = 200L,
    private val failThreshold: Int = 5,
    private val cooldownMs: Long = 60_000L,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private class HostState {
        val lastRequestAt = AtomicLong(0L)
        val failStreak = AtomicInteger(0)
        val openUntil = AtomicLong(0L)
    }

    private val states = ConcurrentHashMap<String, HostState>()

    fun tryAcquire(host: String): Boolean {
        val now = clockMs()
        val state = states.computeIfAbsent(host.lowercase()) { HostState() }
        if (now < state.openUntil.get()) {
            return false
        }
        while (true) {
            val prev = state.lastRequestAt.get()
            if (now - prev < minIntervalMs) {
                return false
            }
            if (state.lastRequestAt.compareAndSet(prev, now)) {
                return true
            }
        }
    }

    fun recordSuccess(host: String) {
        val state = states.computeIfAbsent(host.lowercase()) { HostState() }
        state.failStreak.set(0)
        state.openUntil.set(0L)
    }

    fun recordFailure(host: String) {
        val state = states.computeIfAbsent(host.lowercase()) { HostState() }
        val streak = state.failStreak.incrementAndGet()
        if (streak >= failThreshold) {
            state.openUntil.set(clockMs() + cooldownMs)
        }
    }

    fun snapshot(host: String): HostHealthSnapshot {
        val state = states[host.lowercase()]
        val streak = state?.failStreak?.get() ?: 0
        val openUntil = state?.openUntil?.get() ?: 0L
        val score = (100.0 - streak * 15.0).coerceIn(0.0, 100.0)
        return HostHealthSnapshot(host.lowercase(), streak, openUntil, score)
    }
}
