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
    fun `OK resets failure streak, clears autoDisabledAt and error, and does not re-enable disabled source`() {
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
            assertFalse(f2.enabled)
            assertEquals(2_000L, f2.autoDisabledAt)

            val rowAfterDisable = fx.readSourceRow(sourceId)
            assertEquals(SourceProbeRepository.MAX_ERROR_LENGTH, rowAfterDisable[BookSourcesTable.lastCheckError]?.length)

            // Probing OK clears failure state & autoDisabledAt, but leaves enabled = false.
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
            assertFalse(ok.enabled)
            assertEquals(3_000L, ok.lastCheckedAt)
            assertNull(ok.autoDisabledAt)

            val rowAfterOk = fx.readSourceRow(sourceId)
            assertEquals("OK", rowAfterOk[BookSourcesTable.lastCheckStatus])
            assertNull(rowAfterOk[BookSourcesTable.lastCheckError])
            assertEquals(95, rowAfterOk[BookSourcesTable.lastCheckLatencyMs])
            assertEquals(0, rowAfterOk[BookSourcesTable.consecutiveCheckFailures])
            assertFalse(rowAfterOk[BookSourcesTable.enabled])
            assertNull(rowAfterOk[BookSourcesTable.autoDisabledAt])
            // Runtime tracker columns remain untouched.
            assertEquals(180, rowAfterOk[BookSourcesTable.avgLatencyMs])
            assertEquals(4, rowAfterOk[BookSourcesTable.failStreak])
            assertEquals(62.5, rowAfterOk[BookSourcesTable.healthScore])

            // Manually disabled source must also stay disabled on OK.
            val manualDisabledId = fx.insertSource(
                url = "https://manual-disabled.example.com",
                enabled = false,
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
            assertEquals(0, manualOk.consecutiveFailures)
            assertNull(manualOk.autoDisabledAt)
        }
    }

    @Test
    fun `consecutive failures across error types auto-disable exactly once at threshold`() {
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
}
