package com.onlinereader.crawler

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RateLimitAndSchedulerTest {
    @Test
    fun `HostRateLimiter enforces token bucket burst, min interval, and global and per-host concurrency`() = runBlocking {
        val clock = AtomicLong(1_000L)
        val limiter = HostRateLimiter(
            minIntervalMs = 200L,
            burstCapacity = 2,
            maxGlobalConcurrency = 3,
            maxPerHostConcurrency = 2,
            clockMs = { clock.get() },
        )

        assertTrue(limiter.tryAcquire("Example.COM."))
        assertTrue(limiter.tryAcquire("example.com"))
        assertFalse(limiter.tryAcquire("example.com"))

        // Advance half an interval -> still no token
        clock.addAndGet(100L)
        assertFalse(limiter.tryAcquire("example.com"))

        // Advance full interval -> 1 token refilled
        clock.addAndGet(100L)
        assertTrue(limiter.tryAcquire("example.com"))

        // Concurrency caps: global=3, per-host=2
        val concurrencyLimiter = HostRateLimiter(
            minIntervalMs = 0L,
            maxGlobalConcurrency = 3,
            maxPerHostConcurrency = 2,
        )
        val activeGlobal = AtomicInteger(0)
        val maxObservedGlobal = AtomicInteger(0)
        val activeHostA = AtomicInteger(0)
        val maxObservedHostA = AtomicInteger(0)

        (1..12).map { idx ->
            val host = if (idx <= 8) "host-a.example" else "host-b.example"
            async {
                concurrencyLimiter.withPermit(host) {
                    val g = activeGlobal.incrementAndGet()
                    maxObservedGlobal.accumulateAndGet(g, ::maxOf)
                    if (host == "host-a.example") {
                        val h = activeHostA.incrementAndGet()
                        maxObservedHostA.accumulateAndGet(h, ::maxOf)
                        delay(35)
                        activeHostA.decrementAndGet()
                    } else {
                        delay(35)
                    }
                    activeGlobal.decrementAndGet()
                }
            }
        }.awaitAll()

        assertTrue(maxObservedGlobal.get() <= 3, "global concurrency exceeded: ${maxObservedGlobal.get()}")
        assertTrue(maxObservedHostA.get() <= 2, "per-host concurrency exceeded: ${maxObservedHostA.get()}")
        assertEquals(3, concurrencyLimiter.availableGlobalPermits())
    }

    @Test
    fun `HostRateLimiter withPermit rejects requests while host circuit is open and recovers after cooldown`() = runBlocking {
        val clock = AtomicLong(5_000L)
        val limiter = HostRateLimiter(
            minIntervalMs = 0L,
            failThreshold = 2,
            cooldownMs = 10_000L,
            clockMs = { clock.get() },
        )

        limiter.recordFailure("Flaky.Example.")
        limiter.recordFailure("flaky.example")

        var executed = false
        val ex = assertFailsWith<HostCircuitOpenException> {
            limiter.withPermit("flaky.example") {
                executed = true
                "should-not-run"
            }
        }
        assertFalse(executed)
        assertEquals("flaky.example", ex.host)
        assertEquals(15_000L, ex.openUntilMs)

        assertFailsWith<HostCircuitOpenException> {
            limiter.ensureCircuitClosed("FLAKY.EXAMPLE")
        }

        clock.set(15_000L)
        val recovered = limiter.withPermit("flaky.example") { "ok" }
        assertEquals("ok", recovered)
        limiter.recordSuccess("flaky.example")
        assertEquals(0, limiter.snapshot("flaky.example").failStreak)
    }

    @Test
    fun `SourceCircuitBreaker transitions CLOSED to OPEN to HALF_OPEN to OPEN and back to CLOSED`() {
        val clock = AtomicLong(10_000L)
        val breaker = SourceCircuitBreaker(
            failureThreshold = 3,
            cooldownMs = 5_000L,
            halfOpenMaxProbes = 1,
            halfOpenSuccessThreshold = 1,
            clockMs = { clock.get() },
        )

        assertEquals(CircuitState.CLOSED, breaker.state("s1"))
        assertTrue(breaker.tryAcquire("s1"))

        breaker.recordFailure("s1")
        breaker.recordFailure("s1")
        assertEquals(CircuitState.CLOSED, breaker.state("s1"))

        breaker.recordFailure("s1")
        assertEquals(CircuitState.OPEN, breaker.state("s1"))
        assertFalse(breaker.tryAcquire("s1"))
        assertEquals(15_000L, breaker.openUntilMs("s1"))

        // Cooldown expires -> HALF_OPEN allows exactly one probe
        clock.set(15_000L)
        assertEquals(CircuitState.HALF_OPEN, breaker.state("s1"))
        assertTrue(breaker.tryAcquire("s1"))
        assertFalse(breaker.tryAcquire("s1"))

        // External cancel releases probe slot without tripping OPEN
        breaker.releaseProbeOnCancel("s1")
        assertTrue(breaker.tryAcquire("s1"))

        // Probe failure re-opens circuit
        breaker.recordFailure("s1")
        assertEquals(CircuitState.OPEN, breaker.state("s1"))
        assertEquals(20_000L, breaker.openUntilMs("s1"))
        assertFalse(breaker.tryAcquire("s1"))

        // Second cooldown expires -> probe success closes circuit
        clock.set(20_000L)
        assertTrue(breaker.tryAcquire("s1"))
        breaker.recordSuccess("s1")
        assertEquals(CircuitState.CLOSED, breaker.state("s1"))
        assertEquals(0, breaker.failStreak("s1"))
        assertTrue(breaker.tryAcquire("s1"))
    }

    @Test
    fun `SourceHealthTracker computes EMA, P50, P95, and prioritizes healthier faster sources`() {
        val clock = AtomicLong(0L)
        val breaker = SourceCircuitBreaker(failureThreshold = 2, cooldownMs = 30_000L, clockMs = { clock.get() })
        val tracker = SourceHealthTracker(circuitBreaker = breaker, emaAlpha = 0.5, latencyWindowSize = 20)

        // Fast healthy source
        listOf(80L, 100L, 120L, 90L, 110L).forEach { tracker.recordSuccess("fast", it) }
        val fastSnap = tracker.snapshot("fast")
        assertEquals(5L, fastSnap.successCount)
        assertEquals(100L, fastSnap.p50LatencyMs)
        assertEquals(120L, fastSnap.p95LatencyMs)
        assertTrue(fastSnap.avgLatencyMs in 90.0..120.0)
        assertTrue(fastSnap.healthScore > 95.0)

        // Slow healthy source
        listOf(1800L, 2000L, 2200L, 1900L, 2100L).forEach { tracker.recordSuccess("slow", it) }
        val slowSnap = tracker.snapshot("slow")
        assertTrue(slowSnap.healthScore < fastSnap.healthScore)

        // Dead source (circuit OPEN)
        tracker.recordFailure("dead", latencyMs = 4000L, isTimeout = true)
        tracker.recordFailure("dead", latencyMs = 4000L, isTimeout = true)
        val deadSnap = tracker.snapshot("dead")
        assertEquals(CircuitState.OPEN, deadSnap.circuitState)
        assertEquals(0.0, deadSnap.healthScore)
        assertEquals(2L, deadSnap.timeoutCount)

        // Untested sits between slow (or high) and degraded/dead
        val ordered = tracker.prioritize(listOf("dead", "slow", "untested", "fast"))
        assertEquals("fast", ordered.first())
        assertEquals("dead", ordered.last())
        assertTrue(tracker.snapshot("untested").healthScore > deadSnap.healthScore)
    }

    @Test
    fun `SearchFanoutScheduler streams fast results immediately, times out slow sources, and skips open circuits`() = runBlocking {
        val clock = AtomicLong(1_000L)
        val breaker = SourceCircuitBreaker(failureThreshold = 2, cooldownMs = 60_000L, clockMs = { clock.get() })
        val tracker = SourceHealthTracker(circuitBreaker = breaker)
        tracker.recordFailure("open-src", latencyMs = 100L)
        tracker.recordFailure("open-src", latencyMs = 100L)

        val scheduler = SearchFanoutScheduler(
            healthTracker = tracker,
            maxConcurrency = 3,
            perSourceTimeoutMs = 150L,
        )

        val targets = listOf(
            SearchSourceTarget("open-src", "Open Source", payload = "q"),
            SearchSourceTarget("slow-src", "Slow Source", payload = "q"),
            SearchSourceTarget("fast-src", "Fast Source", payload = "q"),
            SearchSourceTarget("err-src", "Error Source", payload = "q"),
        )

        val emissionOrder = mutableListOf<String>()
        val events = scheduler.search(targets) { target ->
            when (target.sourceId) {
                "fast-src" -> {
                    delay(20)
                    listOf("book-from-fast")
                }
                "err-src" -> {
                    delay(35)
                    throw RuntimeException("parse failed")
                }
                "slow-src" -> {
                    delay(1_000)
                    listOf("should-timeout")
                }
                else -> error("open-src must never execute")
            }
        }.toList()

        events.forEach { ev ->
            when (ev) {
                is SearchSourceEvent.SkippedCircuitOpen -> emissionOrder.add("skip:${ev.sourceId}")
                is SearchSourceEvent.Result -> emissionOrder.add("res:${ev.sourceId}")
                is SearchSourceEvent.Error -> emissionOrder.add("err:${ev.sourceId}")
                is SearchSourceEvent.Done -> emissionOrder.add("done")
            }
        }

        // Fast result and skip arrive BEFORE slow timeout; Done is always last
        assertTrue(emissionOrder.contains("skip:open-src"))
        assertTrue(emissionOrder.indexOf("res:fast-src") < emissionOrder.indexOf("err:slow-src"))
        assertTrue(emissionOrder.indexOf("err:err-src") < emissionOrder.indexOf("err:slow-src"))
        assertEquals("done", emissionOrder.last())

        val slowError = events.filterIsInstance<SearchSourceEvent.Error>().single { it.sourceId == "slow-src" }
        assertTrue(slowError.timedOut)

        val done = events.filterIsInstance<SearchSourceEvent.Done>().single()
        assertEquals(4, done.totalSources)
        assertEquals(1, done.succeededSources)
        assertEquals(2, done.failedSources)
        assertEquals(1, done.skippedSources)
        assertEquals(1, done.totalItems)

        assertEquals(1L, tracker.snapshot("slow-src").timeoutCount)
    }

    @Test
    fun `HostRateLimiter per-source overrides always enforce the more conservative interval and burst`() = runBlocking {
        val limiter = HostRateLimiter(
            minIntervalMs = 200L,
            burstCapacity = 2,
        )

        // Aggressive overrides (50ms < 200ms, burst 5 > 2) must NOT weaken global limits.
        val t0 = System.nanoTime()
        limiter.acquireToken("aggressive.example", minIntervalOverrideMs = 50L, burstOverride = 5)
        limiter.acquireToken("aggressive.example", minIntervalOverrideMs = 50L, burstOverride = 5)
        val afterBurstMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue(afterBurstMs < 120L, "Expected global burst=2 to pass immediately, took ${afterBurstMs}ms")

        val t1 = System.nanoTime()
        limiter.acquireToken("aggressive.example", minIntervalOverrideMs = 50L, burstOverride = 5)
        val thirdElapsedMs = (System.nanoTime() - t1) / 1_000_000L
        assertTrue(thirdElapsedMs >= 150L, "Expected global minIntervalMs=200 to apply, took ${thirdElapsedMs}ms")

        // Conservative overrides (450ms > 200ms, burst 1 < 2) must tighten both burst and interval.
        limiter.acquireToken("strict.example", minIntervalOverrideMs = 450L, burstOverride = 1)
        val t2 = System.nanoTime()
        limiter.acquireToken("strict.example", minIntervalOverrideMs = 450L, burstOverride = 1)
        val strictElapsedMs = (System.nanoTime() - t2) / 1_000_000L
        assertTrue(strictElapsedMs >= 380L, "Expected conservative override=450ms and burst=1, took ${strictElapsedMs}ms")

        assertFailsWith<IllegalArgumentException> {
            limiter.acquireToken("bad.example", minIntervalOverrideMs = -1L)
        }
        assertFailsWith<IllegalArgumentException> {
            limiter.acquireToken("bad.example", burstOverride = 0)
        }
    }

    @Test
    fun `HostRateLimiter AIMD ramps adaptiveConcurrency from 2 to 4 and respects healthy latency threshold`() {
        val clock = AtomicLong(1_000L)
        val limiter = HostRateLimiter(
            minIntervalMs = 200L,
            maxPerHostConcurrency = 4,
            healthyLatencyThresholdMs = 1_000L,
            clockMs = { clock.get() },
        )

        assertEquals(2, limiter.recommendedConcurrency("ramp.example"))
        assertEquals(2, limiter.throttleSnapshot("ramp.example").adaptiveConcurrency)

        // 7 healthy successes are not yet enough to ramp.
        repeat(7) { limiter.recordSuccess("ramp.example", latencyMs = 120L) }
        assertEquals(2, limiter.recommendedConcurrency("ramp.example"))

        // 8th healthy success ramps 2 -> 3.
        limiter.recordSuccess("ramp.example", latencyMs = 120L)
        assertEquals(3, limiter.recommendedConcurrency("ramp.example"))

        // A slow response resets the healthy streak.
        repeat(7) { limiter.recordSuccess("ramp.example", latencyMs = 120L) }
        limiter.recordSuccess("ramp.example", latencyMs = 1_500L)
        repeat(7) { limiter.recordSuccess("ramp.example", latencyMs = 120L) }
        assertEquals(3, limiter.recommendedConcurrency("ramp.example"))

        // 8th consecutive healthy success after reset ramps 3 -> 4, never exceeding 4.
        limiter.recordSuccess("ramp.example", latencyMs = 120L)
        assertEquals(4, limiter.recommendedConcurrency("ramp.example"))
        repeat(20) { limiter.recordSuccess("ramp.example", latencyMs = 80L) }
        assertEquals(4, limiter.recommendedConcurrency("ramp.example"))

        // 1-arg recordSuccess remains backwards-compatible and ramps too.
        repeat(8) { limiter.recordSuccess("onearg.example") }
        assertEquals(3, limiter.recommendedConcurrency("onearg.example"))

        // recordHealthyLatency independently drives ramp-up without altering circuit state.
        repeat(8) { limiter.recordHealthyLatency("latency.example", latencyMs = 90L) }
        assertEquals(3, limiter.recommendedConcurrency("latency.example"))

        // recordFailure breaks the consecutive healthy streak.
        repeat(7) { limiter.recordSuccess("break.example", latencyMs = 90L) }
        limiter.recordFailure("break.example")
        repeat(7) { limiter.recordSuccess("break.example", latencyMs = 90L) }
        assertEquals(2, limiter.recommendedConcurrency("break.example"))
    }

    @Test
    fun `HostRateLimiter recordRateLimit drops concurrency to 1, applies deterministic jittered backoff, and decays on recovery`() = runBlocking {
        val clock = AtomicLong(10_000L)
        val limiter = HostRateLimiter(
            minIntervalMs = 200L,
            burstCapacity = 2,
            maxPerHostConcurrency = 4,
            baseCooldownMs = 2_000L,
            maxWaitCooldownMs = 30_000L,
            jitterFactor = { 0.2 },
            clockMs = { clock.get() },
        )

        // Ramp hostA up to 4 first.
        repeat(16) { limiter.recordSuccess("host-a.example", latencyMs = 100L) }
        assertEquals(4, limiter.recommendedConcurrency("host-a.example"))

        // Explicit Retry-After with deterministic +20% jitter: 10_000 + 2_000 = 12_000ms.
        limiter.recordRateLimit("host-a.example", retryAfterMs = 10_000L, statusCode = 429)
        val snap1 = limiter.throttleSnapshot("host-a.example")
        assertEquals(1, snap1.adaptiveConcurrency)
        assertEquals(400L, snap1.effectiveMinIntervalMs)
        assertEquals(12_000L, snap1.cooldownRemainingMs)
        assertEquals(1L, snap1.rateLimitHits)
        assertFalse(snap1.circuitOpen)
        assertFalse(limiter.tryAcquire("host-a.example"))

        // Another host is completely unaffected by hostA's cooldown.
        assertTrue(limiter.tryAcquire("host-b.example"))
        assertEquals("ok", withTimeout(1_000L) { limiter.withPermit("host-b.example") { "ok" } })
        val snapB = limiter.throttleSnapshot("host-b.example")
        assertEquals(2, snapB.adaptiveConcurrency)
        assertEquals(0L, snapB.cooldownRemainingMs)
        assertEquals(0L, snapB.rateLimitHits)
        assertFalse(snapB.circuitOpen)

        // A shorter Retry-After must never shrink an existing longer cooldown.
        limiter.recordRateLimit("host-a.example", retryAfterMs = 1_000L, statusCode = 503)
        val snapAfterShorter = limiter.throttleSnapshot("host-a.example")
        assertEquals(12_000L, snapAfterShorter.cooldownRemainingMs)
        assertEquals(2L, snapAfterShorter.rateLimitHits)

        // Healthy responses during active cooldown do NOT ramp concurrency or decay backoff.
        repeat(16) { limiter.recordSuccess("host-a.example", latencyMs = 50L) }
        assertEquals(1, limiter.recommendedConcurrency("host-a.example"))
        assertEquals(800L, limiter.throttleSnapshot("host-a.example").effectiveMinIntervalMs)

        // Advance past cooldown and verify ramp-up + interval decay back to baseline 200ms.
        clock.addAndGet(12_000L)
        assertEquals(0L, limiter.throttleSnapshot("host-a.example").cooldownRemainingMs)
        repeat(8) { limiter.recordSuccess("host-a.example", latencyMs = 50L) }
        val recovered = limiter.throttleSnapshot("host-a.example")
        assertEquals(2, recovered.adaptiveConcurrency)
        assertTrue(recovered.effectiveMinIntervalMs in 201L until 800L, "Expected decayed interval, got ${recovered.effectiveMinIntervalMs}")

        repeat(64) { limiter.recordSuccess("host-a.example", latencyMs = 50L) }
        assertEquals(200L, limiter.throttleSnapshot("host-a.example").effectiveMinIntervalMs)
        assertEquals(4, limiter.recommendedConcurrency("host-a.example"))

        // Exponential backoff without Retry-After, capped at exponent 4 (2_000 * 16 = 32_000 + 20% = 38_400).
        val expHost = "exp.example"
        val expectedCooldowns = listOf(2_400L, 4_800L, 9_600L, 19_200L, 38_400L, 38_400L)
        expectedCooldowns.forEachIndexed { idx, expected ->
            limiter.recordRateLimit(expHost, retryAfterMs = null, statusCode = 403)
            val snap = limiter.throttleSnapshot(expHost)
            assertEquals(expected, snap.cooldownRemainingMs, "Unexpected cooldown at hit ${idx + 1}")
            assertEquals((idx + 1).toLong(), snap.rateLimitHits)
            assertEquals(expected > 30_000L, snap.circuitOpen)
        }
        // Cooldown exceeding maxWaitCooldownMs throws HostCircuitOpenException immediately.
        assertFailsWith<HostCircuitOpenException> {
            limiter.withPermit(expHost) { "never" }
        }

        // Clamping: below 1_000ms clamps up to 1_000ms (+20% = 1_200); above 120_000ms clamps to 120_000ms (+20% = 144_000).
        limiter.recordRateLimit("clamp-low.example", retryAfterMs = 200L)
        assertEquals(1_200L, limiter.throttleSnapshot("clamp-low.example").cooldownRemainingMs)
        limiter.recordRateLimit("clamp-high.example", retryAfterMs = 500_000L)
        assertEquals(144_000L, limiter.throttleSnapshot("clamp-high.example").cooldownRemainingMs)
    }

    @Test
    fun `HostRateLimiter short cooldown waits cleanly without hanging and never stalls another host`() = runBlocking {
        val limiter = HostRateLimiter(
            minIntervalMs = 0L,
            maxWaitCooldownMs = 30_000L,
            jitterFactor = { 0.0 },
        )
        // Minimum clamped cooldown is 1_000ms.
        limiter.recordRateLimit("cool.example", retryAfterMs = 1_000L, statusCode = 429)

        val startNs = System.nanoTime()
        val waitingJob = async {
            withTimeout(3_000L) {
                limiter.withPermit("cool.example") {
                    "recovered"
                }
            }
        }

        // Another host must acquire and finish immediately while cool.example waits out 1s cooldown.
        val fastResult = withTimeout(500L) {
            limiter.withPermit("fast.example") { "instant" }
        }
        val fastElapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        assertEquals("instant", fastResult)
        assertTrue(fastElapsedMs < 500L, "Other host stalled for ${fastElapsedMs}ms")

        val coolResult = waitingJob.await()
        val coolElapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        assertEquals("recovered", coolResult)
        assertTrue(coolElapsedMs >= 850L, "Expected cooldown wait close to 1000ms, got ${coolElapsedMs}ms")
        assertEquals(0L, limiter.throttleSnapshot("cool.example").cooldownRemainingMs)
        assertEquals(1L, limiter.throttleSnapshot("cool.example").rateLimitHits)
    }
}
