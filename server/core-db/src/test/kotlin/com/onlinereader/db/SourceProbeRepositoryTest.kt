package com.onlinereader.db

import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SourceProbeRepositoryTest {
    private data class Fixture(
        val tempDir: Path,
        val handle: DatabaseHandle,
        val userA: Long,
        val userB: Long,
    ) : AutoCloseable {
        val repo = SourceProbeRepository(handle.database)

        fun insertSource(
            scope: String = "PUBLIC",
            ownerId: Long? = null,
            url: String,
            name: String = url,
            enabled: Boolean = true,
            avgLatencyMs: Int = 0,
            failStreak: Int = 0,
            healthScore: Double = 100.0,
            lastCheckedAt: Long? = null,
            lastCheckStatus: String? = null,
            lastCheckLatencyMs: Int? = null,
            consecutiveCheckFailures: Int = 0,
            autoDisabledAt: Long? = null,
        ): Long =
            transaction(handle.database) {
                BookSourcesTable.insert {
                    it[BookSourcesTable.scope] = scope
                    it[BookSourcesTable.ownerId] = ownerId
                    it[BookSourcesTable.sourceUrl] = url
                    it[BookSourcesTable.name] = name
                    it[BookSourcesTable.rawJson] = "{}"
                    it[BookSourcesTable.sourceHash] = "hash-${url.hashCode()}"
                    it[BookSourcesTable.enabled] = enabled
                    it[BookSourcesTable.avgLatencyMs] = avgLatencyMs
                    it[BookSourcesTable.failStreak] = failStreak
                    it[BookSourcesTable.healthScore] = healthScore
                    it[BookSourcesTable.lastCheckedAt] = lastCheckedAt
                    it[BookSourcesTable.lastCheckStatus] = lastCheckStatus
                    it[BookSourcesTable.lastCheckLatencyMs] = lastCheckLatencyMs
                    it[BookSourcesTable.consecutiveCheckFailures] = consecutiveCheckFailures
                    it[BookSourcesTable.autoDisabledAt] = autoDisabledAt
                    it[BookSourcesTable.updatedAt] = 1_000L
                }[BookSourcesTable.id]
            }

        fun insertSubscription(
            scope: String = "PUBLIC",
            ownerId: Long? = null,
            name: String,
            url: String,
            enabled: Boolean = true,
            syncIntervalMinutes: Int = 60,
            lastSyncedAt: Long? = null,
        ): Long =
            transaction(handle.database) {
                SourceSubscriptionsTable.insert {
                    it[SourceSubscriptionsTable.scope] = scope
                    it[SourceSubscriptionsTable.ownerId] = ownerId
                    it[SourceSubscriptionsTable.name] = name
                    it[SourceSubscriptionsTable.subscriptionUrl] = url
                    it[SourceSubscriptionsTable.enabled] = enabled
                    it[SourceSubscriptionsTable.syncIntervalMinutes] = syncIntervalMinutes
                    it[SourceSubscriptionsTable.lastSyncedAt] = lastSyncedAt
                    it[SourceSubscriptionsTable.createdAt] = 1_000L
                    it[SourceSubscriptionsTable.updatedAt] = 1_000L
                }[SourceSubscriptionsTable.id]
            }

        fun readSourceRow(sourceId: Long) =
            transaction(handle.database) {
                BookSourcesTable.selectAll().where { BookSourcesTable.id eq sourceId }.single()
            }

        override fun close() {
            handle.close()
            tempDir.toFile().deleteRecursively()
        }
    }

    private fun createFixture(): Fixture {
        val tempDir = Files.createTempDirectory("online-reader-source-probe-test")
        val handle = DatabaseFactory.init(
            DatabaseConfig(type = DbType.SQLITE, sqlitePath = tempDir.resolve("probe.db").toString()),
        )
        var userA = 0L
        var userB = 0L
        transaction(handle.database) {
            userA = UsersTable.insert {
                it[username] = "alice"
                it[passwordHash] = "hash"
                it[role] = "USER"
                it[createdAt] = 1_000L
            }[UsersTable.id]
            userB = UsersTable.insert {
                it[username] = "bob"
                it[passwordHash] = "hash"
                it[role] = "USER"
                it[createdAt] = 1_000L
            }[UsersTable.id]
        }
        return Fixture(tempDir, handle, userA, userB)
    }

    @Test
    fun `returns null when recording probe result for unknown source id`() {
        createFixture().use { fx ->
            assertNull(
                fx.repo.recordProbeResult(
                    sourceId = 999_999L,
                    status = SourceProbeStatus.OK,
                    latencyMs = 42,
                    error = null,
                    nowMs = 10_000L,
                ),
            )
            assertFalse(fx.repo.resetProbeStateOnManualEnable(999_999L))
        }
    }

    @Test
    fun `OK auto-reenables auto-disabled source and keeps manually disabled source disabled`() {
        createFixture().use { fx ->
            val sourceId = fx.insertSource(
                url = "https://disabled-after-fail.example.com",
                enabled = true,
                avgLatencyMs = 180,
                failStreak = 4,
                healthScore = 62.5,
            )

            // Reach auto-disable threshold of 2.
            val f1 = fx.repo.recordProbeResult(
                sourceId = sourceId,
                status = SourceProbeStatus.ERROR,
                latencyMs = 500,
                error = "500 Internal Server Error",
                nowMs = 1_000L,
                autoDisableThreshold = 2,
            )
            assertNotNull(f1)
            assertEquals(1, f1.consecutiveFailures)
            assertFalse(f1.autoDisabled)
            assertFalse(f1.autoReenabled)
            assertTrue(f1.enabled)
            assertNull(f1.autoDisabledAt)

            val f2 = fx.repo.recordProbeResult(
                sourceId = sourceId,
                status = SourceProbeStatus.TIMEOUT,
                latencyMs = 3_000,
                error = "x".repeat(800),
                nowMs = 2_000L,
                autoDisableThreshold = 2,
            )
            assertNotNull(f2)
            assertEquals(2, f2.consecutiveFailures)
            assertTrue(f2.autoDisabled)
            assertFalse(f2.autoReenabled)
            assertFalse(f2.enabled)
            assertEquals(2_000L, f2.autoDisabledAt)

            val rowAfterDisable = fx.readSourceRow(sourceId)
            assertEquals(SourceProbeRepository.MAX_ERROR_LENGTH, rowAfterDisable[BookSourcesTable.lastCheckError]?.length)

            // Probing OK on an auto-disabled source resurrects it and resets consecutiveCheckFailures & failStreak.
            val ok = fx.repo.recordProbeResult(
                sourceId = sourceId,
                status = SourceProbeStatus.OK,
                latencyMs = 95,
                error = "ignored error text on OK",
                nowMs = 3_000L,
            )
            assertNotNull(ok)
            assertEquals(SourceProbeStatus.OK, ok.status)
            assertEquals(95, ok.latencyMs)
            assertEquals(0, ok.consecutiveFailures)
            assertFalse(ok.autoDisabled)
            assertTrue(ok.autoReenabled)
            assertTrue(ok.enabled)
            assertEquals(3_000L, ok.lastCheckedAt)
            assertNull(ok.autoDisabledAt)

            val rowAfterOk = fx.readSourceRow(sourceId)
            assertEquals("OK", rowAfterOk[BookSourcesTable.lastCheckStatus])
            assertNull(rowAfterOk[BookSourcesTable.lastCheckError])
            assertEquals(95, rowAfterOk[BookSourcesTable.lastCheckLatencyMs])
            assertEquals(0, rowAfterOk[BookSourcesTable.consecutiveCheckFailures])
            assertEquals(0, rowAfterOk[BookSourcesTable.failStreak])
            assertTrue(rowAfterOk[BookSourcesTable.enabled])
            assertNull(rowAfterOk[BookSourcesTable.autoDisabledAt])
            // Other runtime tracker columns remain untouched.
            assertEquals(180, rowAfterOk[BookSourcesTable.avgLatencyMs])
            assertEquals(62.5, rowAfterOk[BookSourcesTable.healthScore])

            // OK on an already-enabled source preserves runtime failStreak and returns autoReenabled = false.
            val alreadyEnabledId = fx.insertSource(
                url = "https://already-enabled.example.com",
                enabled = true,
                avgLatencyMs = 120,
                failStreak = 3,
                healthScore = 70.0,
            )
            val enabledOk = fx.repo.recordProbeResult(
                sourceId = alreadyEnabledId,
                status = SourceProbeStatus.OK,
                latencyMs = 60,
                error = null,
                nowMs = 3_500L,
            )
            assertNotNull(enabledOk)
            assertTrue(enabledOk.enabled)
            assertFalse(enabledOk.autoReenabled)
            val enabledRow = fx.readSourceRow(alreadyEnabledId)
            assertEquals(3, enabledRow[BookSourcesTable.failStreak])
            assertEquals(120, enabledRow[BookSourcesTable.avgLatencyMs])
            assertEquals(70.0, enabledRow[BookSourcesTable.healthScore])

            // Manually disabled source (autoDisabledAt == null) must stay disabled on OK.
            val manualDisabledId = fx.insertSource(
                url = "https://manual-disabled.example.com",
                enabled = false,
                failStreak = 2,
                autoDisabledAt = null,
            )
            val manualOk = fx.repo.recordProbeResult(
                sourceId = manualDisabledId,
                status = SourceProbeStatus.OK,
                latencyMs = 40,
                error = null,
                nowMs = 4_000L,
            )
            assertNotNull(manualOk)
            assertFalse(manualOk.enabled)
            assertFalse(manualOk.autoReenabled)
            assertEquals(0, manualOk.consecutiveFailures)
            assertNull(manualOk.autoDisabledAt)
            assertEquals(2, fx.readSourceRow(manualDisabledId)[BookSourcesTable.failStreak])
        }
    }

    @Test
    fun `EMPTY does not increment consecutive failures or auto-disable by default`() {
        createFixture().use { fx ->
            val sourceId = fx.insertSource(url = "https://niche-empty.example.com", enabled = true)

            // Record one real error first so we verify EMPTY preserves existing failure count and clears stale error on null.
            val errRes = fx.repo.recordProbeResult(
                sourceId = sourceId,
                status = SourceProbeStatus.ERROR,
                latencyMs = 400,
                error = "502 Bad Gateway",
                nowMs = 1_000L,
                autoDisableThreshold = 2,
            )!!
            assertEquals(1, errRes.consecutiveFailures)
            assertTrue(errRes.enabled)

            for (attempt in 1..5) {
                val res = fx.repo.recordProbeResult(
                    sourceId = sourceId,
                    status = SourceProbeStatus.EMPTY,
                    latencyMs = 100 + attempt,
                    error = if (attempt == 1) null else "no hits for keyword",
                    nowMs = 1_000L + attempt * 1_000L,
                    autoDisableThreshold = 2,
                )!!
                assertEquals(1, res.consecutiveFailures)
                assertFalse(res.autoDisabled)
                assertFalse(res.autoReenabled)
                assertTrue(res.enabled)
                assertNull(res.autoDisabledAt)
                assertEquals(100 + attempt, res.latencyMs)
                assertEquals(1_000L + attempt * 1_000L, res.lastCheckedAt)
                if (attempt == 1) {
                    assertNull(fx.readSourceRow(sourceId)[BookSourcesTable.lastCheckError])
                }
            }

            val row = fx.readSourceRow(sourceId)
            assertTrue(row[BookSourcesTable.enabled])
            assertEquals("EMPTY", row[BookSourcesTable.lastCheckStatus])
            assertEquals(105, row[BookSourcesTable.lastCheckLatencyMs])
            assertEquals(6_000L, row[BookSourcesTable.lastCheckedAt])
            assertEquals(1, row[BookSourcesTable.consecutiveCheckFailures])
            assertNull(row[BookSourcesTable.autoDisabledAt])

            // Even if consecutiveCheckFailures is already at or above threshold, EMPTY must not auto-disable.
            val alreadyAtThreshold = fx.insertSource(
                url = "https://empty-at-threshold.example.com",
                enabled = true,
                consecutiveCheckFailures = 3,
            )
            val emptyAtThreshold = fx.repo.recordProbeResult(
                sourceId = alreadyAtThreshold,
                status = SourceProbeStatus.EMPTY,
                latencyMs = 80,
                error = null,
                nowMs = 7_000L,
                autoDisableThreshold = 3,
            )!!
            assertTrue(emptyAtThreshold.enabled)
            assertFalse(emptyAtThreshold.autoDisabled)
            assertEquals(3, emptyAtThreshold.consecutiveFailures)
            assertNull(emptyAtThreshold.autoDisabledAt)
        }
    }

    @Test
    fun `consecutive TIMEOUT, ERROR, and SSRF_BLOCKED failures auto-disable at threshold by default`() {
        createFixture().use { fx ->
            val sourceId = fx.insertSource(url = "https://genuinely-failing.example.com", enabled = true)

            val r1 = fx.repo.recordProbeResult(
                sourceId = sourceId,
                status = SourceProbeStatus.TIMEOUT,
                latencyMs = 4_000,
                error = "read timeout",
                nowMs = 1_000L,
                autoDisableThreshold = 3,
            )!!
            assertEquals(1, r1.consecutiveFailures)
            assertFalse(r1.autoDisabled)
            assertTrue(r1.enabled)

            val r2 = fx.repo.recordProbeResult(
                sourceId = sourceId,
                status = SourceProbeStatus.ERROR,
                latencyMs = 300,
                error = "503 unavailable",
                nowMs = 2_000L,
                autoDisableThreshold = 3,
            )!!
            assertEquals(2, r2.consecutiveFailures)
            assertFalse(r2.autoDisabled)
            assertTrue(r2.enabled)

            val r3 = fx.repo.recordProbeResult(
                sourceId = sourceId,
                status = SourceProbeStatus.SSRF_BLOCKED,
                latencyMs = 5,
                error = "blocked private ip",
                nowMs = 3_000L,
                autoDisableThreshold = 3,
            )!!
            assertEquals(3, r3.consecutiveFailures)
            assertTrue(r3.autoDisabled)
            assertFalse(r3.enabled)
            assertEquals(3_000L, r3.autoDisabledAt)
        }
    }

    @Test
    fun `legacy autoDisableOnEmpty true counts EMPTY toward consecutive failures and auto-disable`() {
        createFixture().use { fx ->
            val sourceId = fx.insertSource(url = "https://flaky.example.com", enabled = true)

            val statuses = listOf(
                SourceProbeStatus.EMPTY,
                SourceProbeStatus.ERROR,
                SourceProbeStatus.TIMEOUT,
                SourceProbeStatus.SSRF_BLOCKED,
            )

            val r1 = fx.repo.recordProbeResult(
                sourceId = sourceId,
                status = statuses[0],
                latencyMs = 120,
                error = "empty catalog",
                nowMs = 10_000L,
                autoDisableThreshold = 3,
                autoDisableOnEmpty = true,
            )!!
            assertEquals(1, r1.consecutiveFailures)
            assertFalse(r1.autoDisabled)
            assertTrue(r1.enabled)
            assertNull(r1.autoDisabledAt)

            val r2 = fx.repo.recordProbeResult(
                sourceId = sourceId,
                status = statuses[1],
                latencyMs = -15,
                error = "bad gateway",
                nowMs = 20_000L,
                autoDisableThreshold = 3,
                autoDisableOnEmpty = true,
            )!!
            assertEquals(2, r2.consecutiveFailures)
            assertEquals(0, r2.latencyMs)
            assertFalse(r2.autoDisabled)
            assertTrue(r2.enabled)
            assertNull(r2.autoDisabledAt)

            val r3 = fx.repo.recordProbeResult(
                sourceId = sourceId,
                status = statuses[2],
                latencyMs = 5_000,
                error = "connect timeout",
                nowMs = 30_000L,
                autoDisableThreshold = 3,
                autoDisableOnEmpty = true,
            )!!
            assertEquals(3, r3.consecutiveFailures)
            assertTrue(r3.autoDisabled)
            assertFalse(r3.enabled)
            assertEquals(30_000L, r3.autoDisabledAt)

            // Subsequent failure keeps incrementing streak but does not re-trigger autoDisabled or overwrite timestamp.
            val r4 = fx.repo.recordProbeResult(
                sourceId = sourceId,
                status = statuses[3],
                latencyMs = null,
                error = "blocked private address",
                nowMs = 40_000L,
                autoDisableThreshold = 3,
                autoDisableOnEmpty = true,
            )!!
            assertEquals(4, r4.consecutiveFailures)
            assertFalse(r4.autoDisabled)
            assertFalse(r4.enabled)
            assertEquals(30_000L, r4.autoDisabledAt)
            assertNull(r4.latencyMs)

            val row = fx.readSourceRow(sourceId)
            assertEquals("SSRF_BLOCKED", row[BookSourcesTable.lastCheckStatus])
            assertEquals("blocked private address", row[BookSourcesTable.lastCheckError])
            assertNull(row[BookSourcesTable.lastCheckLatencyMs])
            assertEquals(4, row[BookSourcesTable.consecutiveCheckFailures])
            assertEquals(30_000L, row[BookSourcesTable.autoDisabledAt])
            assertFalse(row[BookSourcesTable.enabled])
        }
    }

    @Test
    fun `autoDisableEnabled false tracks consecutive failures without disabling`() {
        createFixture().use { fx ->
            val sourceId = fx.insertSource(url = "https://no-auto-disable.example.com", enabled = true)

            for (attempt in 1..4) {
                val res = fx.repo.recordProbeResult(
                    sourceId = sourceId,
                    status = SourceProbeStatus.ERROR,
                    latencyMs = 200,
                    error = "err-$attempt",
                    nowMs = attempt * 1_000L,
                    autoDisableEnabled = false,
                    autoDisableThreshold = 2,
                )!!
                assertEquals(attempt, res.consecutiveFailures)
                assertFalse(res.autoDisabled)
                assertTrue(res.enabled)
                assertNull(res.autoDisabledAt)
            }

            val row = fx.readSourceRow(sourceId)
            assertTrue(row[BookSourcesTable.enabled])
            assertEquals(4, row[BookSourcesTable.consecutiveCheckFailures])
            assertNull(row[BookSourcesTable.autoDisabledAt])
            assertEquals("err-4", row[BookSourcesTable.lastCheckError])
        }
    }

    @Test
    fun `autoDisableThreshold below 1 is coerced to 1`() {
        createFixture().use { fx ->
            val sourceId = fx.insertSource(url = "https://threshold-zero.example.com", enabled = true)
            val res = fx.repo.recordProbeResult(
                sourceId = sourceId,
                status = SourceProbeStatus.ERROR,
                latencyMs = 100,
                error = "boom",
                nowMs = 5_000L,
                autoDisableThreshold = 0,
            )!!
            assertEquals(1, res.consecutiveFailures)
            assertTrue(res.autoDisabled)
            assertFalse(res.enabled)
            assertEquals(5_000L, res.autoDisabledAt)
        }
    }

    @Test
    fun `resetProbeStateOnManualEnable clears failure counter, autoDisabledAt, and lastCheckError`() {
        createFixture().use { fx ->
            val sourceId = fx.insertSource(url = "https://re-enabled.example.com", enabled = true)
            fx.repo.recordProbeResult(
                sourceId = sourceId,
                status = SourceProbeStatus.ERROR,
                latencyMs = 300,
                error = "down",
                nowMs = 1_000L,
                autoDisableThreshold = 1,
            )

            assertTrue(fx.repo.resetProbeStateOnManualEnable(sourceId))
            val row = fx.readSourceRow(sourceId)
            assertEquals(0, row[BookSourcesTable.consecutiveCheckFailures])
            assertNull(row[BookSourcesTable.autoDisabledAt])
            assertNull(row[BookSourcesTable.lastCheckError])
            // Historical check timestamp/status/latency remain preserved.
            assertEquals(1_000L, row[BookSourcesTable.lastCheckedAt])
            assertEquals("ERROR", row[BookSourcesTable.lastCheckStatus])
            assertEquals(300, row[BookSourcesTable.lastCheckLatencyMs])
        }
    }

    @Test
    fun `listProbeSummary aggregates accurately and strictly isolates PRIVATE scope by ownerId`() {
        createFixture().use { fx ->
            // Empty scopes return zeroes.
            assertEquals(
                SourceProbeSummary(0, 0, 0, 0, 0, 0),
                fx.repo.listProbeSummary("PUBLIC", ownerId = null),
            )
            assertEquals(
                SourceProbeSummary(0, 0, 0, 0, 0, 0),
                fx.repo.listProbeSummary("PRIVATE", ownerId = fx.userA),
            )

            // PRIVATE without ownerId or unknown scope must fail fast.
            assertFailsWith<IllegalArgumentException> {
                fx.repo.listProbeSummary("PRIVATE", ownerId = null)
            }
            assertFailsWith<IllegalArgumentException> {
                fx.repo.listProbeSummary("GLOBAL", ownerId = null)
            }

            // PUBLIC pool: 1 healthy enabled, 1 auto-disabled failing, 1 manually disabled never-checked, 1 failing enabled.
            val pubHealthy = fx.insertSource(scope = "PUBLIC", url = "https://pub-1.example.com", enabled = true)
            val pubAutoDisabled = fx.insertSource(scope = "PUBLIC", url = "https://pub-2.example.com", enabled = true)
            fx.insertSource(scope = "PUBLIC", url = "https://pub-3.example.com", enabled = false)
            val pubFailing = fx.insertSource(scope = "PUBLIC", url = "https://pub-4.example.com", enabled = true)

            fx.repo.recordProbeResult(pubHealthy, SourceProbeStatus.OK, 50, null, nowMs = 1_000L)
            fx.repo.recordProbeResult(pubAutoDisabled, SourceProbeStatus.TIMEOUT, 3_000, "timeout", nowMs = 1_000L, autoDisableThreshold = 1)
            fx.repo.recordProbeResult(pubFailing, SourceProbeStatus.EMPTY, 120, "empty", nowMs = 1_000L, autoDisableEnabled = false)

            // User A PRIVATE pool: 2 healthy enabled, 1 never-checked enabled.
            val a1 = fx.insertSource(scope = "PRIVATE", ownerId = fx.userA, url = "https://a-1.example.com", enabled = true)
            val a2 = fx.insertSource(scope = "PRIVATE", ownerId = fx.userA, url = "https://a-2.example.com", enabled = true)
            fx.insertSource(scope = "PRIVATE", ownerId = fx.userA, url = "https://a-3.example.com", enabled = true)
            fx.repo.recordProbeResult(a1, SourceProbeStatus.OK, 30, null, nowMs = 1_000L)
            fx.repo.recordProbeResult(a2, SourceProbeStatus.OK, 40, null, nowMs = 1_000L)

            // User B PRIVATE pool: 1 auto-disabled SSRF_BLOCKED, 1 manually disabled healthy.
            val b1 = fx.insertSource(scope = "PRIVATE", ownerId = fx.userB, url = "https://b-1.example.com", enabled = true)
            val b2 = fx.insertSource(scope = "PRIVATE", ownerId = fx.userB, url = "https://b-2.example.com", enabled = false)
            fx.repo.recordProbeResult(b1, SourceProbeStatus.SSRF_BLOCKED, 10, "blocked", nowMs = 1_000L, autoDisableThreshold = 1)
            fx.repo.recordProbeResult(b2, SourceProbeStatus.OK, 20, null, nowMs = 1_000L)

            assertEquals(
                SourceProbeSummary(
                    total = 4,
                    enabled = 2,
                    autoDisabled = 1,
                    healthy = 1,
                    failing = 2,
                    neverChecked = 1,
                ),
                fx.repo.listProbeSummary("PUBLIC", ownerId = fx.userA),
            )
            assertEquals(
                SourceProbeSummary(
                    total = 3,
                    enabled = 3,
                    autoDisabled = 0,
                    healthy = 2,
                    failing = 0,
                    neverChecked = 1,
                ),
                fx.repo.listProbeSummary("PRIVATE", ownerId = fx.userA),
            )
            assertEquals(
                SourceProbeSummary(
                    total = 2,
                    enabled = 0,
                    autoDisabled = 1,
                    healthy = 1,
                    failing = 1,
                    neverChecked = 0,
                ),
                fx.repo.listProbeSummary("private", ownerId = fx.userB),
            )
        }
    }

    @Test
    fun `listDueSubscriptions respects enabled, manual-only, minIntervalMinutes floor, nulls-first order, and limit`() {
        createFixture().use { fx ->
            val minuteMs = 60_000L
            val nowMs = 1_000_000_000L

            // Excluded: disabled
            fx.insertSubscription(
                name = "Disabled",
                url = "https://sub-disabled.example.com",
                enabled = false,
                syncIntervalMinutes = 30,
                lastSyncedAt = null,
            )
            // Excluded: manual only (syncIntervalMinutes = 0)
            fx.insertSubscription(
                name = "Manual Only",
                url = "https://sub-manual.example.com",
                enabled = true,
                syncIntervalMinutes = 0,
                lastSyncedAt = null,
            )
            // Excluded: syncIntervalMinutes = 5, but minIntervalMinutes floor = 15 (only 14m elapsed)
            fx.insertSubscription(
                name = "Floored Not Due",
                url = "https://sub-floored-wait.example.com",
                enabled = true,
                syncIntervalMinutes = 5,
                lastSyncedAt = nowMs - 14L * minuteMs,
            )
            // Excluded: 60m interval, only 59m elapsed
            fx.insertSubscription(
                name = "Interval Not Due",
                url = "https://sub-not-due.example.com",
                enabled = true,
                syncIntervalMinutes = 60,
                lastSyncedAt = nowMs - 59L * minuteMs,
            )

            // Due subscriptions in expected order: null (oldest id first), then oldest lastSyncedAt first.
            val nullFirst = fx.insertSubscription(
                scope = "PUBLIC",
                ownerId = null,
                name = "Null First",
                url = "https://sub-null-1.example.com",
                enabled = true,
                syncIntervalMinutes = 30,
                lastSyncedAt = null,
            )
            val nullSecond = fx.insertSubscription(
                scope = "PRIVATE",
                ownerId = fx.userA,
                name = "Null Second",
                url = "https://sub-null-2.example.com",
                enabled = true,
                syncIntervalMinutes = 10,
                lastSyncedAt = null,
            )
            val oldestSynced = fx.insertSubscription(
                scope = "PUBLIC",
                ownerId = null,
                name = "Oldest Synced",
                url = "https://sub-old.example.com",
                enabled = true,
                syncIntervalMinutes = 30,
                lastSyncedAt = nowMs - 120L * minuteMs,
            )
            val flooredDue = fx.insertSubscription(
                scope = "PRIVATE",
                ownerId = fx.userB,
                name = "Floored Exact Due",
                url = "https://sub-floored-due.example.com",
                enabled = true,
                syncIntervalMinutes = 5,
                lastSyncedAt = nowMs - 15L * minuteMs,
            )

            val allDue = fx.repo.listDueSubscriptions(
                nowMs = nowMs,
                minIntervalMinutes = 15,
                limit = 20,
            )
            assertEquals(
                listOf(nullFirst, nullSecond, oldestSynced, flooredDue),
                allDue.map { it.id },
            )
            assertEquals("PUBLIC", allDue[0].scope)
            assertNull(allDue[0].ownerId)
            assertNull(allDue[0].lastSyncedAt)
            assertEquals("PRIVATE", allDue[1].scope)
            assertEquals(fx.userA, allDue[1].ownerId)
            assertEquals(nowMs - 120L * minuteMs, allDue[2].lastSyncedAt)
            assertEquals(fx.userB, allDue[3].ownerId)
            assertEquals(5, allDue[3].syncIntervalMinutes)

            // Limit restricts output to the first N ordered records.
            val limited = fx.repo.listDueSubscriptions(
                nowMs = nowMs,
                minIntervalMinutes = 15,
                limit = 2,
            )
            assertEquals(listOf(nullFirst, nullSecond), limited.map { it.id })

            // Limit <= 0 is coerced to 1.
            val coercedMinLimit = fx.repo.listDueSubscriptions(
                nowMs = nowMs,
                minIntervalMinutes = 15,
                limit = 0,
            )
            assertEquals(listOf(nullFirst), coercedMinLimit.map { it.id })
        }
    }

    @Test
    fun `listPrioritizedEnabledSourceIds ranks fast OK ahead of slow OK, unchecked, EMPTY, and ERROR with strict isolation`() {
        createFixture().use { fx ->
            // Excluded: disabled even though fast OK.
            fx.insertSource(
                scope = "PUBLIC",
                url = "https://disabled-fast.example.com",
                enabled = false,
                healthScore = 100.0,
                lastCheckStatus = "OK",
                lastCheckLatencyMs = 10,
            )

            // Tier 4: failing statuses (inserted first to verify ordering is not insertion order).
            val timeoutTwoFailuresHighHealth = fx.insertSource(
                scope = "PUBLIC",
                url = "https://timeout-2.example.com",
                healthScore = 95.0,
                lastCheckStatus = "TIMEOUT",
                lastCheckLatencyMs = 20,
                consecutiveCheckFailures = 2,
            )
            val ssrfTwoFailuresLowHealth = fx.insertSource(
                scope = "PUBLIC",
                url = "https://ssrf-2.example.com",
                healthScore = 40.0,
                lastCheckStatus = "SSRF_BLOCKED",
                lastCheckLatencyMs = 5,
                consecutiveCheckFailures = 2,
            )
            val errorOneFailure = fx.insertSource(
                scope = "PUBLIC",
                url = "https://error-1.example.com",
                healthScore = 10.0,
                lastCheckStatus = "ERROR",
                lastCheckLatencyMs = 500,
                consecutiveCheckFailures = 1,
            )

            // Tier 3: EMPTY ordered by lastCheckLatencyMs ASC NULLS LAST, healthScore DESC.
            val emptyNullLatency = fx.insertSource(
                scope = "PUBLIC",
                url = "https://empty-null.example.com",
                healthScore = 100.0,
                lastCheckStatus = "EMPTY",
                lastCheckLatencyMs = null,
            )
            val emptySlow = fx.insertSource(
                scope = "PUBLIC",
                url = "https://empty-slow.example.com",
                healthScore = 90.0,
                lastCheckStatus = "EMPTY",
                lastCheckLatencyMs = 250,
            )
            val emptyFast = fx.insertSource(
                scope = "PUBLIC",
                url = "https://empty-fast.example.com",
                healthScore = 20.0,
                lastCheckStatus = "EMPTY",
                lastCheckLatencyMs = 40,
            )

            // Tier 2: unchecked (lastCheckStatus == null) ordered by healthScore DESC, avgLatencyMs ASC, id ASC.
            // Give uncheckedLowHealth consecutiveCheckFailures = 0 and uncheckedHighHealthSlow a non-zero value
            // to ensure consecutiveCheckFailures never overrides healthScore for unchecked rows.
            val uncheckedLowHealth = fx.insertSource(
                scope = "PUBLIC",
                url = "https://unchecked-low.example.com",
                healthScore = 50.0,
                avgLatencyMs = 10,
                lastCheckStatus = null,
                consecutiveCheckFailures = 0,
            )
            val uncheckedHighSlow = fx.insertSource(
                scope = "PUBLIC",
                url = "https://unchecked-high-slow.example.com",
                healthScore = 90.0,
                avgLatencyMs = 400,
                lastCheckStatus = null,
                consecutiveCheckFailures = 5,
            )
            val uncheckedHighFastFirst = fx.insertSource(
                scope = "PUBLIC",
                url = "https://unchecked-high-fast-1.example.com",
                healthScore = 90.0,
                avgLatencyMs = 100,
                lastCheckStatus = null,
            )
            val uncheckedHighFastSecond = fx.insertSource(
                scope = "PUBLIC",
                url = "https://unchecked-high-fast-2.example.com",
                healthScore = 90.0,
                avgLatencyMs = 100,
                lastCheckStatus = null,
            )

            // Tier 1: OK ordered by lastCheckLatencyMs ASC NULLS LAST, healthScore DESC, avgLatencyMs ASC.
            val okNullLatency = fx.insertSource(
                scope = "PUBLIC",
                url = "https://ok-null.example.com",
                healthScore = 100.0,
                avgLatencyMs = 50,
                lastCheckStatus = "OK",
                lastCheckLatencyMs = null,
            )
            val ok300LowHealth = fx.insertSource(
                scope = "PUBLIC",
                url = "https://ok-300-low.example.com",
                healthScore = 75.0,
                avgLatencyMs = 20,
                lastCheckStatus = "OK",
                lastCheckLatencyMs = 300,
            )
            val ok300HighHealthSlowAvg = fx.insertSource(
                scope = "PUBLIC",
                url = "https://ok-300-high-slow.example.com",
                healthScore = 95.0,
                avgLatencyMs = 500,
                lastCheckStatus = "OK",
                lastCheckLatencyMs = 300,
            )
            val ok300HighHealthFastAvg = fx.insertSource(
                scope = "PUBLIC",
                url = "https://ok-300-high-fast.example.com",
                healthScore = 95.0,
                avgLatencyMs = 120,
                lastCheckStatus = "OK",
                lastCheckLatencyMs = 300,
            )
            val ok50Fast = fx.insertSource(
                scope = "PUBLIC",
                url = "https://ok-50.example.com",
                healthScore = 60.0,
                avgLatencyMs = 999,
                lastCheckStatus = "OK",
                lastCheckLatencyMs = 50,
            )

            // Private sources for User A and User B.
            val userAPrivateFastOk = fx.insertSource(
                scope = "PRIVATE",
                ownerId = fx.userA,
                url = "https://user-a-fast.example.com",
                healthScore = 80.0,
                lastCheckStatus = "OK",
                lastCheckLatencyMs = 25,
            )
            fx.insertSource(
                scope = "PRIVATE",
                ownerId = fx.userA,
                url = "https://user-a-disabled.example.com",
                enabled = false,
                lastCheckStatus = "OK",
                lastCheckLatencyMs = 1,
            )
            val userBPrivateFastOk = fx.insertSource(
                scope = "PRIVATE",
                ownerId = fx.userB,
                url = "https://user-b-fast.example.com",
                healthScore = 100.0,
                lastCheckStatus = "OK",
                lastCheckLatencyMs = 5,
            )

            val expectedPublicOrder = listOf(
                ok50Fast,
                ok300HighHealthFastAvg,
                ok300HighHealthSlowAvg,
                ok300LowHealth,
                okNullLatency,
                uncheckedHighFastFirst,
                uncheckedHighFastSecond,
                uncheckedHighSlow,
                uncheckedLowHealth,
                emptyFast,
                emptySlow,
                emptyNullLatency,
                errorOneFailure,
                timeoutTwoFailuresHighHealth,
                ssrfTwoFailuresLowHealth,
            )

            assertEquals(
                listOf(userAPrivateFastOk) + expectedPublicOrder,
                fx.repo.listPrioritizedEnabledSourceIds(fx.userA),
            )
            assertEquals(
                listOf(userBPrivateFastOk) + expectedPublicOrder,
                fx.repo.listPrioritizedEnabledSourceIds(fx.userB),
            )
            assertEquals(
                expectedPublicOrder,
                fx.repo.listPrioritizedEnabledSourceIds(fx.userA, includePublic = true, includePrivate = false),
            )
            assertEquals(
                listOf(userAPrivateFastOk),
                fx.repo.listPrioritizedEnabledSourceIds(fx.userA, includePublic = false, includePrivate = true),
            )
            assertEquals(
                emptyList(),
                fx.repo.listPrioritizedEnabledSourceIds(fx.userA, includePublic = false, includePrivate = false),
            )
        }
    }

    @Test
    fun `listEnabledSourceIdsForFullProbe scopes strictly, excludes disabled, and puts null lastCheckedAt first`() {
        createFixture().use { fx ->
            assertFailsWith<IllegalArgumentException> {
                fx.repo.listEnabledSourceIdsForFullProbe("PRIVATE", ownerId = null)
            }
            assertFailsWith<IllegalArgumentException> {
                fx.repo.listEnabledSourceIdsForFullProbe("GLOBAL", ownerId = null)
            }

            // PUBLIC pool
            val pubRecent = fx.insertSource(
                scope = "PUBLIC",
                url = "https://probe-recent.example.com",
                lastCheckedAt = 5_000L,
            )
            fx.insertSource(
                scope = "PUBLIC",
                url = "https://probe-disabled.example.com",
                enabled = false,
                lastCheckedAt = null,
            )
            val pubUncheckedFirst = fx.insertSource(
                scope = "PUBLIC",
                url = "https://probe-null-1.example.com",
                lastCheckedAt = null,
            )
            val pubOldest = fx.insertSource(
                scope = "PUBLIC",
                url = "https://probe-oldest.example.com",
                lastCheckedAt = 1_000L,
            )
            val pubUncheckedSecond = fx.insertSource(
                scope = "PUBLIC",
                url = "https://probe-null-2.example.com",
                lastCheckedAt = null,
            )
            val pubMiddle = fx.insertSource(
                scope = "PUBLIC",
                url = "https://probe-middle.example.com",
                lastCheckedAt = 3_000L,
            )

            // User A PRIVATE pool
            val userAChecked = fx.insertSource(
                scope = "PRIVATE",
                ownerId = fx.userA,
                url = "https://a-probe-checked.example.com",
                lastCheckedAt = 2_000L,
            )
            val userAUnchecked = fx.insertSource(
                scope = "PRIVATE",
                ownerId = fx.userA,
                url = "https://a-probe-null.example.com",
                lastCheckedAt = null,
            )
            fx.insertSource(
                scope = "PRIVATE",
                ownerId = fx.userA,
                url = "https://a-probe-disabled.example.com",
                enabled = false,
                lastCheckedAt = null,
            )

            // User B PRIVATE pool
            val userBUnchecked = fx.insertSource(
                scope = "PRIVATE",
                ownerId = fx.userB,
                url = "https://b-probe-null.example.com",
                lastCheckedAt = null,
            )

            assertEquals(
                listOf(pubUncheckedFirst, pubUncheckedSecond, pubOldest, pubMiddle, pubRecent),
                fx.repo.listEnabledSourceIdsForFullProbe("PUBLIC", ownerId = fx.userA, onlyUncheckedFirst = true),
            )
            assertEquals(
                listOf(pubRecent, pubUncheckedFirst, pubOldest, pubUncheckedSecond, pubMiddle),
                fx.repo.listEnabledSourceIdsForFullProbe("PUBLIC", ownerId = null, onlyUncheckedFirst = false),
            )
            assertEquals(
                listOf(userAUnchecked, userAChecked),
                fx.repo.listEnabledSourceIdsForFullProbe("private", ownerId = fx.userA, onlyUncheckedFirst = true),
            )
            assertEquals(
                listOf(userAChecked, userAUnchecked),
                fx.repo.listEnabledSourceIdsForFullProbe("PRIVATE", ownerId = fx.userA, onlyUncheckedFirst = false),
            )
            assertEquals(
                listOf(userBUnchecked),
                fx.repo.listEnabledSourceIdsForFullProbe("PRIVATE", ownerId = fx.userB),
            )
        }
    }

    @Test
    fun `listAutoDisabledSourceIdsForRecovery returns only auto-disabled sources oldest first and isolates scopes`() {
        createFixture().use { fx ->
            assertFailsWith<IllegalArgumentException> {
                fx.repo.listAutoDisabledSourceIdsForRecovery("PRIVATE", limit = 10)
            }
            assertFailsWith<IllegalArgumentException> {
                fx.repo.listAutoDisabledSourceIdsForRecovery("PRIVATE:abc", limit = 10)
            }
            assertFailsWith<IllegalArgumentException> {
                fx.repo.listAutoDisabledSourceIdsForRecovery("GLOBAL", limit = 10)
            }

            // Excluded: manually disabled (autoDisabledAt == null)
            fx.insertSource(
                scope = "PUBLIC",
                url = "https://pub-manual-disabled.example.com",
                enabled = false,
                lastCheckedAt = null,
                autoDisabledAt = null,
            )
            // Excluded: enabled even if stale autoDisabledAt exists
            fx.insertSource(
                scope = "PUBLIC",
                url = "https://pub-enabled-stale.example.com",
                enabled = true,
                lastCheckedAt = 100L,
                autoDisabledAt = 50L,
            )

            // Eligible PUBLIC auto-disabled rows
            val pubRecent = fx.insertSource(
                scope = "PUBLIC",
                url = "https://pub-auto-recent.example.com",
                enabled = false,
                lastCheckedAt = 5_000L,
                autoDisabledAt = 5_000L,
            )
            val pubNullFirst = fx.insertSource(
                scope = "PUBLIC",
                url = "https://pub-auto-null-1.example.com",
                enabled = false,
                lastCheckedAt = null,
                autoDisabledAt = 1_000L,
            )
            val pubOldest = fx.insertSource(
                scope = "PUBLIC",
                url = "https://pub-auto-oldest.example.com",
                enabled = false,
                lastCheckedAt = 2_000L,
                autoDisabledAt = 1_500L,
            )
            val pubNullSecond = fx.insertSource(
                scope = "PUBLIC",
                url = "https://pub-auto-null-2.example.com",
                enabled = false,
                lastCheckedAt = null,
                autoDisabledAt = 1_200L,
            )
            val pubMiddle = fx.insertSource(
                scope = "PUBLIC",
                url = "https://pub-auto-middle.example.com",
                enabled = false,
                lastCheckedAt = 3_000L,
                autoDisabledAt = 2_000L,
            )

            // PRIVATE pools
            val userAAuto = fx.insertSource(
                scope = "PRIVATE",
                ownerId = fx.userA,
                url = "https://a-auto.example.com",
                enabled = false,
                lastCheckedAt = 1_000L,
                autoDisabledAt = 900L,
            )
            fx.insertSource(
                scope = "PRIVATE",
                ownerId = fx.userA,
                url = "https://a-manual.example.com",
                enabled = false,
                lastCheckedAt = 500L,
                autoDisabledAt = null,
            )
            val userBAuto = fx.insertSource(
                scope = "PRIVATE",
                ownerId = fx.userB,
                url = "https://b-auto.example.com",
                enabled = false,
                lastCheckedAt = 500L,
                autoDisabledAt = 400L,
            )

            assertEquals(
                listOf(pubNullFirst, pubNullSecond, pubOldest, pubMiddle, pubRecent),
                fx.repo.listAutoDisabledSourceIdsForRecovery("PUBLIC", limit = 20),
            )
            assertEquals(
                listOf(pubNullFirst, pubNullSecond, pubOldest),
                fx.repo.listAutoDisabledSourceIdsForRecovery("PUBLIC", limit = 3),
            )
            assertEquals(
                emptyList(),
                fx.repo.listAutoDisabledSourceIdsForRecovery("PUBLIC", limit = 0),
            )
            assertEquals(
                listOf(pubNullFirst, pubNullSecond, pubOldest, pubMiddle),
                fx.repo.listAutoDisabledSourceIdsForRecovery("PUBLIC", limit = 20, checkedBeforeMs = 3_000L),
            )
            assertEquals(
                listOf(userAAuto),
                fx.repo.listAutoDisabledSourceIdsForRecovery("private:${fx.userA}", limit = 10),
            )
            assertEquals(
                listOf(userBAuto),
                fx.repo.listAutoDisabledSourceIdsForRecovery("PRIVATE:${fx.userB}", limit = 10),
            )
        }
    }

    @Test
    fun `listEnabledSourceIdsByStatuses returns only matching enabled sources ordered oldest first`() {
        createFixture().use { fx ->
            assertFailsWith<IllegalArgumentException> {
                fx.repo.listEnabledSourceIdsByStatuses("PRIVATE", statuses = setOf("TIMEOUT"), limit = 10)
            }
            assertEquals(
                emptyList(),
                fx.repo.listEnabledSourceIdsByStatuses("PUBLIC", statuses = emptySet(), limit = 10),
            )
            assertEquals(
                emptyList(),
                fx.repo.listEnabledSourceIdsByStatuses("PUBLIC", statuses = setOf("  "), limit = 10),
            )
            assertEquals(
                emptyList(),
                fx.repo.listEnabledSourceIdsByStatuses("PUBLIC", statuses = setOf("TIMEOUT"), limit = 0),
            )

            // Excluded: OK, EMPTY, NULL status, and disabled TIMEOUT
            fx.insertSource(scope = "PUBLIC", url = "https://pub-ok.example.com", lastCheckStatus = "OK", lastCheckedAt = 100L)
            fx.insertSource(scope = "PUBLIC", url = "https://pub-empty.example.com", lastCheckStatus = "EMPTY", lastCheckedAt = 100L)
            fx.insertSource(scope = "PUBLIC", url = "https://pub-null.example.com", lastCheckStatus = null, lastCheckedAt = 100L)
            fx.insertSource(
                scope = "PUBLIC",
                url = "https://pub-disabled-timeout.example.com",
                enabled = false,
                lastCheckStatus = "TIMEOUT",
                lastCheckedAt = 100L,
                autoDisabledAt = 100L,
            )

            // Matching PUBLIC rows
            val pubSsrfRecent = fx.insertSource(
                scope = "PUBLIC",
                url = "https://pub-ssrf.example.com",
                lastCheckStatus = "SSRF_BLOCKED",
                lastCheckedAt = 4_000L,
            )
            val pubTimeoutNull = fx.insertSource(
                scope = "PUBLIC",
                url = "https://pub-timeout-null.example.com",
                lastCheckStatus = "TIMEOUT",
                lastCheckedAt = null,
            )
            val pubErrorOld = fx.insertSource(
                scope = "PUBLIC",
                url = "https://pub-error-old.example.com",
                lastCheckStatus = "ERROR",
                lastCheckedAt = 2_000L,
            )

            // PRIVATE pools
            val userATimeout = fx.insertSource(
                scope = "PRIVATE",
                ownerId = fx.userA,
                url = "https://a-timeout.example.com",
                lastCheckStatus = "TIMEOUT",
                lastCheckedAt = 1_500L,
            )
            fx.insertSource(
                scope = "PRIVATE",
                ownerId = fx.userB,
                url = "https://b-error.example.com",
                lastCheckStatus = "ERROR",
                lastCheckedAt = 1_000L,
            )

            val targetStatuses = setOf("timeout", " ERROR ", "SSRF_BLOCKED")
            assertEquals(
                listOf(pubTimeoutNull, pubErrorOld, pubSsrfRecent),
                fx.repo.listEnabledSourceIdsByStatuses("PUBLIC", statuses = targetStatuses, limit = 10),
            )
            assertEquals(
                listOf(pubTimeoutNull, pubErrorOld),
                fx.repo.listEnabledSourceIdsByStatuses("PUBLIC", statuses = targetStatuses, limit = 2),
            )
            assertEquals(
                listOf(pubErrorOld),
                fx.repo.listEnabledSourceIdsByStatuses("PUBLIC", statuses = setOf("ERROR"), limit = 10),
            )
            assertEquals(
                listOf(userATimeout),
                fx.repo.listEnabledSourceIdsByStatuses("PRIVATE:${fx.userA}", statuses = targetStatuses, limit = 10),
            )
        }
    }
}
