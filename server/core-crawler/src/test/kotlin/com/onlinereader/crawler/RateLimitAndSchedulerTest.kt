package com.onlinereader.crawler

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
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
}
