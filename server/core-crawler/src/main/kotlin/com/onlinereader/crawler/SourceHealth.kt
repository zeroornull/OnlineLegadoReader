package com.onlinereader.crawler

import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ceil

enum class CircuitState {
    CLOSED,
    OPEN,
    HALF_OPEN,
}

/**
 * Per-source circuit breaker with CLOSED -> OPEN -> HALF_OPEN -> CLOSED transitions
 * and cooldown TTL.
 */
class SourceCircuitBreaker(
    private val failureThreshold: Int = 5,
    private val cooldownMs: Long = 60_000L,
    private val halfOpenMaxProbes: Int = 1,
    private val halfOpenSuccessThreshold: Int = 1,
    internal val clockMs: () -> Long = System::currentTimeMillis,
) {
    init {
        require(failureThreshold >= 1) { "failureThreshold must be >= 1" }
        require(cooldownMs >= 0L) { "cooldownMs must be >= 0" }
        require(halfOpenMaxProbes >= 1) { "halfOpenMaxProbes must be >= 1" }
        require(halfOpenSuccessThreshold >= 1) { "halfOpenSuccessThreshold must be >= 1" }
    }

    private class Entry(initialActivityMs: Long) {
        val lock = Any()
        var state: CircuitState = CircuitState.CLOSED
        var failStreak: Int = 0
        var openUntilMs: Long = 0L
        var halfOpenInFlight: Int = 0
        var halfOpenSuccesses: Int = 0
        var lastActivityMs: Long = initialActivityMs
    }

    private val entries = ConcurrentHashMap<String, Entry>()

    private fun entry(sourceId: String, now: Long = clockMs()): Entry =
        entries.computeIfAbsent(sourceId) { Entry(now) }

    fun state(sourceId: String): CircuitState {
        val e = entries[sourceId] ?: return CircuitState.CLOSED
        val now = clockMs()
        synchronized(e.lock) {
            return effectiveStateLocked(e, now)
        }
    }

    fun openUntilMs(sourceId: String): Long {
        val e = entries[sourceId] ?: return 0L
        synchronized(e.lock) {
            return if (effectiveStateLocked(e, clockMs()) == CircuitState.OPEN) e.openUntilMs else 0L
        }
    }

    fun failStreak(sourceId: String): Int {
        val e = entries[sourceId] ?: return 0
        synchronized(e.lock) {
            return e.failStreak
        }
    }

    /**
     * Attempts to admit a request for [sourceId].
     * - CLOSED: always admitted.
     * - OPEN (cooldown active): rejected.
     * - OPEN (cooldown expired): transitions to HALF_OPEN and admits up to [halfOpenMaxProbes].
     * - HALF_OPEN: admits while in-flight probes < [halfOpenMaxProbes].
     */
    fun tryAcquire(sourceId: String): Boolean {
        val now = clockMs()
        val e = entry(sourceId, now)
        synchronized(e.lock) {
            e.lastActivityMs = now
            return when (effectiveStateLocked(e, now)) {
                CircuitState.CLOSED -> true
                CircuitState.OPEN -> false
                CircuitState.HALF_OPEN -> {
                    if (e.state == CircuitState.OPEN) {
                        e.state = CircuitState.HALF_OPEN
                        e.halfOpenInFlight = 0
                        e.halfOpenSuccesses = 0
                    }
                    if (e.halfOpenInFlight < halfOpenMaxProbes) {
                        e.halfOpenInFlight++
                        true
                    } else {
                        false
                    }
                }
            }
        }
    }

    fun recordSuccess(sourceId: String) {
        val now = clockMs()
        val e = entry(sourceId, now)
        synchronized(e.lock) {
            e.lastActivityMs = now
            when (e.state) {
                CircuitState.CLOSED -> {
                    e.failStreak = 0
                    e.openUntilMs = 0L
                }
                CircuitState.HALF_OPEN -> {
                    e.halfOpenInFlight = (e.halfOpenInFlight - 1).coerceAtLeast(0)
                    e.halfOpenSuccesses++
                    if (e.halfOpenSuccesses >= halfOpenSuccessThreshold) {
                        e.state = CircuitState.CLOSED
                        e.failStreak = 0
                        e.openUntilMs = 0L
                        e.halfOpenInFlight = 0
                        e.halfOpenSuccesses = 0
                    }
                }
                CircuitState.OPEN -> {
                    // Explicit external success resets the circuit.
                    e.state = CircuitState.CLOSED
                    e.failStreak = 0
                    e.openUntilMs = 0L
                    e.halfOpenInFlight = 0
                    e.halfOpenSuccesses = 0
                }
            }
        }
    }

    fun recordFailure(sourceId: String) {
        val now = clockMs()
        val e = entry(sourceId, now)
        synchronized(e.lock) {
            e.lastActivityMs = now
            e.failStreak++
            when (e.state) {
                CircuitState.CLOSED -> {
                    if (e.failStreak >= failureThreshold) {
                        tripOpenLocked(e, now)
                    }
                }
                CircuitState.HALF_OPEN -> {
                    tripOpenLocked(e, now)
                }
                CircuitState.OPEN -> {
                    tripOpenLocked(e, now)
                }
            }
        }
    }

    /**
     * Releases an acquired HALF_OPEN probe slot if the caller was cancelled externally
     * before observing either success or failure.
     */
    fun releaseProbeOnCancel(sourceId: String) {
        val e = entries[sourceId] ?: return
        synchronized(e.lock) {
            if (e.state == CircuitState.HALF_OPEN && e.halfOpenInFlight > 0) {
                e.halfOpenInFlight--
            }
        }
    }

    fun reset(sourceId: String) {
        entries.remove(sourceId)
    }

    fun trackedCount(): Int = entries.size

    fun evictStale(maxIdleMs: Long, nowMs: Long = clockMs()): Int {
        require(maxIdleMs >= 0L) { "maxIdleMs must be >= 0" }
        var evicted = 0
        for (sourceId in entries.keys.toList()) {
            if (removeIfIdle(sourceId, maxIdleMs, nowMs)) {
                evicted++
            }
        }
        return evicted
    }

    internal fun contains(sourceId: String): Boolean = entries.containsKey(sourceId)

    internal fun trackedIds(): Set<String> = entries.keys.toHashSet()

    internal fun lastActivityMs(sourceId: String): Long? {
        val e = entries[sourceId] ?: return null
        synchronized(e.lock) {
            return e.lastActivityMs
        }
    }

    internal fun removeIfIdle(sourceId: String, maxIdleMs: Long, nowMs: Long): Boolean {
        val e = entries[sourceId] ?: return false
        synchronized(e.lock) {
            return if (nowMs - e.lastActivityMs >= maxIdleMs) {
                entries.remove(sourceId, e)
            } else {
                false
            }
        }
    }

    private fun effectiveStateLocked(e: Entry, now: Long): CircuitState {
        if (e.state == CircuitState.OPEN && now >= e.openUntilMs) {
            return CircuitState.HALF_OPEN
        }
        return e.state
    }

    private fun tripOpenLocked(e: Entry, now: Long) {
        e.state = CircuitState.OPEN
        e.openUntilMs = now + cooldownMs
        e.halfOpenInFlight = 0
        e.halfOpenSuccesses = 0
    }
}

data class SourceHealthSnapshot(
    val sourceId: String,
    val successCount: Long,
    val failureCount: Long,
    val failStreak: Int,
    val timeoutCount: Long,
    val avgLatencyMs: Double,
    val p50LatencyMs: Long,
    val p95LatencyMs: Long,
    val healthScore: Double,
    val circuitState: CircuitState,
    val circuitOpenUntilMs: Long,
)

/**
 * Tracks rolling per-source reliability, EMA latency, P50/P95 latency window,
 * composite healthScore (0..100), and circuit-breaker state so slow or failing
 * sources are automatically deprioritized and cooled down.
 */
class SourceHealthTracker(
    val circuitBreaker: SourceCircuitBreaker = SourceCircuitBreaker(),
    private val emaAlpha: Double = 0.25,
    private val latencyWindowSize: Int = 64,
    val maxTrackedSources: Int = DEFAULT_MAX_TRACKED_SOURCES,
    private val clockMs: () -> Long = circuitBreaker.clockMs,
) {
    init {
        require(emaAlpha > 0.0 && emaAlpha <= 1.0) { "emaAlpha must be in (0, 1]" }
        require(latencyWindowSize >= 1) { "latencyWindowSize must be >= 1" }
        require(maxTrackedSources >= 1) { "maxTrackedSources must be >= 1" }
    }

    private class SourceMetrics(windowSize: Int, initialActivityMs: Long) {
        val lock = Any()
        var successCount: Long = 0L
        var failureCount: Long = 0L
        var timeoutCount: Long = 0L
        var avgLatencyMs: Double = 0.0
        var hasLatencySample: Boolean = false
        val latencyRing = LongArray(windowSize)
        var ringWriteIdx: Int = 0
        var ringCount: Int = 0
        var lastActivityMs: Long = initialActivityMs
    }

    private val metrics = ConcurrentHashMap<String, SourceMetrics>()
    private val evictionLock = Any()

    private fun metricsFor(sourceId: String, nowMs: Long): Pair<SourceMetrics, Boolean> {
        var created = false
        val m = metrics.computeIfAbsent(sourceId) {
            created = true
            SourceMetrics(latencyWindowSize, nowMs)
        }
        return m to created
    }

    fun tryAcquire(sourceId: String): Boolean {
        val isNewInBreaker = !circuitBreaker.contains(sourceId)
        val acquired = circuitBreaker.tryAcquire(sourceId)
        if (isNewInBreaker) {
            enforceMaxTracked(protectedSourceId = sourceId)
        }
        return acquired
    }

    fun releaseProbeOnCancel(sourceId: String) = circuitBreaker.releaseProbeOnCancel(sourceId)

    fun circuitState(sourceId: String): CircuitState = circuitBreaker.state(sourceId)

    fun recordSuccess(sourceId: String, latencyMs: Long) {
        val now = clockMs()
        val clampedLatency = latencyMs.coerceAtLeast(0L)
        val (m, created) = metricsFor(sourceId, now)
        synchronized(m.lock) {
            m.lastActivityMs = now
            m.successCount++
            recordLatencyLocked(m, clampedLatency)
        }
        circuitBreaker.recordSuccess(sourceId)
        if (created) {
            enforceMaxTracked(protectedSourceId = sourceId)
        }
    }

    fun recordFailure(sourceId: String, latencyMs: Long? = null, isTimeout: Boolean = false) {
        val now = clockMs()
        val (m, created) = metricsFor(sourceId, now)
        synchronized(m.lock) {
            m.lastActivityMs = now
            m.failureCount++
            if (isTimeout) {
                m.timeoutCount++
            }
            if (latencyMs != null) {
                recordLatencyLocked(m, latencyMs.coerceAtLeast(0L))
            }
        }
        circuitBreaker.recordFailure(sourceId)
        if (created) {
            enforceMaxTracked(protectedSourceId = sourceId)
        }
    }

    fun snapshot(sourceId: String): SourceHealthSnapshot {
        val circuitState = circuitBreaker.state(sourceId)
        val openUntil = circuitBreaker.openUntilMs(sourceId)
        val failStreak = circuitBreaker.failStreak(sourceId)
        val m = metrics[sourceId]
        if (m == null) {
            val score = when (circuitState) {
                CircuitState.OPEN -> 0.0
                CircuitState.HALF_OPEN -> 35.0
                CircuitState.CLOSED -> DEFAULT_UNTESTED_SCORE
            }
            return SourceHealthSnapshot(
                sourceId = sourceId,
                successCount = 0L,
                failureCount = 0L,
                failStreak = failStreak,
                timeoutCount = 0L,
                avgLatencyMs = 0.0,
                p50LatencyMs = 0L,
                p95LatencyMs = 0L,
                healthScore = score,
                circuitState = circuitState,
                circuitOpenUntilMs = openUntil,
            )
        }

        val success: Long
        val failure: Long
        val timeouts: Long
        val avgLat: Double
        val p50: Long
        val p95: Long
        synchronized(m.lock) {
            success = m.successCount
            failure = m.failureCount
            timeouts = m.timeoutCount
            avgLat = m.avgLatencyMs
            if (m.ringCount == 0) {
                p50 = 0L
                p95 = 0L
            } else {
                val sorted = LongArray(m.ringCount)
                for (i in 0 until m.ringCount) {
                    sorted[i] = m.latencyRing[i]
                }
                sorted.sort()
                p50 = percentile(sorted, 0.50)
                p95 = percentile(sorted, 0.95)
            }
        }

        val score = computeHealthScore(
            successCount = success,
            failureCount = failure,
            failStreak = failStreak,
            timeoutCount = timeouts,
            avgLatencyMs = avgLat,
            p95LatencyMs = p95,
            circuitState = circuitState,
        )

        return SourceHealthSnapshot(
            sourceId = sourceId,
            successCount = success,
            failureCount = failure,
            failStreak = failStreak,
            timeoutCount = timeouts,
            avgLatencyMs = avgLat,
            p50LatencyMs = p50,
            p95LatencyMs = p95,
            healthScore = score,
            circuitState = circuitState,
            circuitOpenUntilMs = openUntil,
        )
    }

    fun prioritize(sourceIds: Collection<String>): List<String> =
        prioritizeBy(sourceIds.toList()) { it }

    fun <T> prioritizeBy(items: List<T>, sourceIdSelector: (T) -> String): List<T> {
        if (items.size <= 1) return items
        val snapshots = items.associate { item ->
            val id = sourceIdSelector(item)
            id to snapshot(id)
        }
        return items.withIndex()
            .sortedWith(
                compareByDescending<IndexedValue<T>> { snapshots.getValue(sourceIdSelector(it.value)).healthScore }
                    .thenBy { snapshots.getValue(sourceIdSelector(it.value)).avgLatencyMs }
                    .thenBy { it.index },
            )
            .map { it.value }
    }

    fun reset(sourceId: String) {
        metrics.remove(sourceId)
        circuitBreaker.reset(sourceId)
    }

    fun trackedCount(): Int = allTrackedIds().size

    /**
     * Returns snapshots for all currently tracked sources ordered by descending
     * [SourceHealthSnapshot.healthScore], ascending [SourceHealthSnapshot.avgLatencyMs],
     * then ascending [SourceHealthSnapshot.sourceId].
     */
    fun allSnapshots(): List<SourceHealthSnapshot> =
        allTrackedIds()
            .map { snapshot(it) }
            .sortedWith(
                compareByDescending<SourceHealthSnapshot> { it.healthScore }
                    .thenBy { it.avgLatencyMs }
                    .thenBy { it.sourceId },
            )

    /**
     * Evicts tracked sources (from both metrics and circuit breaker) that have been idle
     * for at least [maxIdleMs] milliseconds relative to [nowMs]. Returns the number of evicted sources.
     */
    fun evictStale(maxIdleMs: Long, nowMs: Long = clockMs()): Int {
        require(maxIdleMs >= 0L) { "maxIdleMs must be >= 0" }
        var evicted = 0
        synchronized(evictionLock) {
            for (sourceId in allTrackedIds()) {
                val lastActive = lastActivityMs(sourceId) ?: continue
                if (nowMs - lastActive < maxIdleMs) {
                    continue
                }
                var removedAny = false
                val m = metrics[sourceId]
                if (m != null) {
                    val cbLast = circuitBreaker.lastActivityMs(sourceId)
                    val mIdle = synchronized(m.lock) {
                        val combined = if (cbLast != null) maxOf(m.lastActivityMs, cbLast) else m.lastActivityMs
                        if (nowMs - combined >= maxIdleMs) {
                            metrics.remove(sourceId, m)
                        } else {
                            false
                        }
                    }
                    if (mIdle) {
                        removedAny = true
                    }
                }
                if (circuitBreaker.removeIfIdle(sourceId, maxIdleMs, nowMs)) {
                    removedAny = true
                }
                if (removedAny) {
                    evicted++
                }
            }
        }
        return evicted
    }

    private fun allTrackedIds(): Set<String> {
        val ids = LinkedHashSet<String>(metrics.keys)
        ids.addAll(circuitBreaker.trackedIds())
        return ids
    }

    private fun lastActivityMs(sourceId: String): Long? {
        val mLast = metrics[sourceId]?.let { m ->
            synchronized(m.lock) { m.lastActivityMs }
        }
        val cbLast = circuitBreaker.lastActivityMs(sourceId)
        return when {
            mLast != null && cbLast != null -> maxOf(mLast, cbLast)
            mLast != null -> mLast
            else -> cbLast
        }
    }

    private fun enforceMaxTracked(protectedSourceId: String) {
        if (metrics.size <= maxTrackedSources && circuitBreaker.trackedCount() <= maxTrackedSources) {
            if (metrics.size + circuitBreaker.trackedCount() <= maxTrackedSources) {
                return
            }
        }
        synchronized(evictionLock) {
            val allIds = allTrackedIds()
            val excess = allIds.size - maxTrackedSources
            if (excess <= 0) return

            val victims = allIds
                .asSequence()
                .filter { it != protectedSourceId }
                .map { id -> id to (lastActivityMs(id) ?: Long.MIN_VALUE) }
                .sortedWith(compareBy<Pair<String, Long>> { it.second }.thenBy { it.first })
                .take(excess)
                .map { it.first }
                .toList()

            for (id in victims) {
                reset(id)
            }
        }
    }

    private fun recordLatencyLocked(m: SourceMetrics, latencyMs: Long) {
        m.avgLatencyMs = if (!m.hasLatencySample) {
            m.hasLatencySample = true
            latencyMs.toDouble()
        } else {
            emaAlpha * latencyMs.toDouble() + (1.0 - emaAlpha) * m.avgLatencyMs
        }
        m.latencyRing[m.ringWriteIdx] = latencyMs
        m.ringWriteIdx = (m.ringWriteIdx + 1) % m.latencyRing.size
        if (m.ringCount < m.latencyRing.size) {
            m.ringCount++
        }
    }

    private fun percentile(sorted: LongArray, p: Double): Long {
        if (sorted.isEmpty()) return 0L
        val rank = ceil(p * sorted.size).toInt().coerceIn(1, sorted.size)
        return sorted[rank - 1]
    }

    private fun computeHealthScore(
        successCount: Long,
        failureCount: Long,
        failStreak: Int,
        timeoutCount: Long,
        avgLatencyMs: Double,
        p95LatencyMs: Long,
        circuitState: CircuitState,
    ): Double {
        if (circuitState == CircuitState.OPEN) {
            return 0.0
        }
        val total = successCount + failureCount
        if (total == 0L) {
            return if (circuitState == CircuitState.HALF_OPEN) 35.0 else DEFAULT_UNTESTED_SCORE
        }

        val smoothedSuccessRate = (successCount + 1.0) / (total + 1.0)
        val baseScore = smoothedSuccessRate * 100.0
        val effectiveLatency = if (p95LatencyMs > 0L) {
            0.7 * avgLatencyMs + 0.3 * p95LatencyMs.toDouble()
        } else {
            avgLatencyMs
        }
        val latencyPenalty = ((effectiveLatency - 300.0).coerceAtLeast(0.0) / 150.0).coerceAtMost(30.0)
        val streakPenalty = failStreak * 12.0
        val timeoutPenalty = (timeoutCount.toDouble() / total.toDouble()) * 15.0

        val raw = (baseScore - latencyPenalty - streakPenalty - timeoutPenalty).coerceIn(0.0, 100.0)
        return if (circuitState == CircuitState.HALF_OPEN) {
            minOf(raw, 35.0)
        } else {
            raw
        }
    }

    companion object {
        const val DEFAULT_UNTESTED_SCORE: Double = 75.0
        const val DEFAULT_MAX_TRACKED_SOURCES: Int = 2_000
    }
}
