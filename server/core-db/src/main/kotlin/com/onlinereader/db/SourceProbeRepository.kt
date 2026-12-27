package com.onlinereader.db

import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.sql.Connection
import java.sql.Types

enum class SourceProbeStatus {
    OK,
    EMPTY,
    ERROR,
    TIMEOUT,
    SSRF_BLOCKED,
}

data class ProbeRecordResult(
    val sourceId: Long,
    val status: SourceProbeStatus,
    val latencyMs: Int?,
    val consecutiveFailures: Int,
    val autoDisabled: Boolean,
    val enabled: Boolean,
    val lastCheckedAt: Long,
    val autoDisabledAt: Long?,
)

data class SourceProbeSummary(
    val total: Int,
    val enabled: Int,
    val autoDisabled: Int,
    val healthy: Int,
    val failing: Int,
    val neverChecked: Int,
)

data class DueSubscriptionRecord(
    val id: Long,
    val scope: String,
    val ownerId: Long?,
    val name: String,
    val subscriptionUrl: String,
    val syncIntervalMinutes: Int,
    val lastSyncedAt: Long?,
)

/**
 * Persistence helpers for book-source probe metadata, auto-disable tracking,
 * scope-isolated health summaries, and due-subscription scheduling queries.
 *
 * All probe metadata writes run inside a single atomic transaction and keep
 * `last_check_latency_ms` / `consecutive_check_failures` separate from runtime
 * `health_score` / `avg_latency_ms` / `fail_streak` columns managed by `SourceHealthTracker`.
 */
class SourceProbeRepository(
    private val database: Database,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /**
     * Records the result of probing [sourceId] in a single atomic transaction.
     *
     * - On [SourceProbeStatus.OK]: resets `consecutive_check_failures = 0`, clears
     *   `last_check_error` and `auto_disabled_at`, and preserves `enabled` as-is (does
     *   not silently re-enable a disabled source).
     * - On non-OK statuses: increments `consecutive_check_failures` by 1 and truncates
     *   [error] safely to [MAX_ERROR_LENGTH] characters. If [autoDisableEnabled] is true,
     *   the source is currently enabled, and the new streak reaches
     *   `autoDisableThreshold.coerceAtLeast(1)`, sets `enabled = false`,
     *   `auto_disabled_at = nowMs`, and returns `autoDisabled = true`.
     *
     * Returns `null` when no `book_sources` row exists with [sourceId].
     */
    fun recordProbeResult(
        sourceId: Long,
        status: SourceProbeStatus,
        latencyMs: Int?,
        error: String?,
        nowMs: Long = clock(),
        autoDisableEnabled: Boolean = true,
        autoDisableThreshold: Int = DEFAULT_AUTO_DISABLE_THRESHOLD,
    ): ProbeRecordResult? {
        val normalizedLatency = latencyMs?.coerceAtLeast(0)
        val isPostgres = isPostgresDatabase(database)

        return transaction(database) {
            val conn = connection.connection as Connection
            val selectSql = if (isPostgres) {
                SELECT_SOURCE_PROBE_STATE_FOR_UPDATE_SQL
            } else {
                SELECT_SOURCE_PROBE_STATE_SQL
            }

            val current = conn.prepareStatement(selectSql).use { ps ->
                ps.setLong(1, sourceId)
                ps.executeQuery().use { rs ->
                    if (!rs.next()) {
                        null
                    } else {
                        val rawAutoDisabledAt = rs.getLong(3)
                        val autoDisabledAt = if (rs.wasNull()) null else rawAutoDisabledAt
                        CurrentProbeState(
                            enabled = rs.getBoolean(1),
                            consecutiveCheckFailures = rs.getInt(2),
                            autoDisabledAt = autoDisabledAt,
                        )
                    }
                }
            } ?: return@transaction null

            val newConsecutiveFailures: Int
            val newError: String?
            val newEnabled: Boolean
            val newAutoDisabledAt: Long?
            val autoDisabledNow: Boolean

            if (status == SourceProbeStatus.OK) {
                newConsecutiveFailures = 0
                newError = null
                newEnabled = current.enabled
                newAutoDisabledAt = null
                autoDisabledNow = false
            } else {
                val baseFailures = current.consecutiveCheckFailures.coerceAtLeast(0)
                newConsecutiveFailures = if (baseFailures >= Int.MAX_VALUE) {
                    Int.MAX_VALUE
                } else {
                    baseFailures + 1
                }
                newError = truncateError(error)
                val threshold = autoDisableThreshold.coerceAtLeast(1)
                autoDisabledNow = autoDisableEnabled && current.enabled && newConsecutiveFailures >= threshold
                if (autoDisabledNow) {
                    newEnabled = false
                    newAutoDisabledAt = nowMs
                } else {
                    newEnabled = current.enabled
                    newAutoDisabledAt = current.autoDisabledAt
                }
            }

            conn.prepareStatement(UPDATE_SOURCE_PROBE_STATE_SQL).use { ps ->
                ps.setLong(1, nowMs)
                ps.setString(2, status.name)
                if (newError == null) {
                    ps.setNull(3, Types.VARCHAR)
                } else {
                    ps.setString(3, newError)
                }
                if (normalizedLatency == null) {
                    ps.setNull(4, Types.INTEGER)
                } else {
                    ps.setInt(4, normalizedLatency)
                }
                ps.setInt(5, newConsecutiveFailures)
                ps.setBoolean(6, newEnabled)
                if (newAutoDisabledAt == null) {
                    ps.setNull(7, Types.BIGINT)
                } else {
                    ps.setLong(7, newAutoDisabledAt)
                }
                ps.setLong(8, sourceId)
                ps.executeUpdate()
            }

            ProbeRecordResult(
                sourceId = sourceId,
                status = status,
                latencyMs = normalizedLatency,
                consecutiveFailures = newConsecutiveFailures,
                autoDisabled = autoDisabledNow,
                enabled = newEnabled,
                lastCheckedAt = nowMs,
                autoDisabledAt = newAutoDisabledAt,
            )
        }
    }

    /**
     * Resets failure streak, `auto_disabled_at`, and `last_check_error` when a user or
     * admin manually re-enables a source. Returns `true` if a row with [sourceId] existed.
     */
    fun resetProbeStateOnManualEnable(sourceId: Long): Boolean =
        transaction(database) {
            BookSourcesTable.update({ BookSourcesTable.id eq sourceId }) {
                it[consecutiveCheckFailures] = 0
                it[autoDisabledAt] = null
                it[lastCheckError] = null
            } > 0
        }

    /**
     * Aggregates probe health counts for either the `PUBLIC` pool (ignoring [ownerId])
     * or a single user's `PRIVATE` pool (requiring a non-null [ownerId]).
     */
    fun listProbeSummary(scope: String, ownerId: Long?): SourceProbeSummary {
        val normalizedScope = scope.trim().uppercase()
        return when (normalizedScope) {
            SCOPE_PUBLIC -> queryProbeSummary(SELECT_PUBLIC_PROBE_SUMMARY_SQL, ownerId = null)
            SCOPE_PRIVATE -> {
                val requiredOwnerId = requireNotNull(ownerId) {
                    "ownerId is required when scope is PRIVATE."
                }
                queryProbeSummary(SELECT_PRIVATE_PROBE_SUMMARY_SQL, ownerId = requiredOwnerId)
            }
            else -> throw IllegalArgumentException(
                "Unsupported book source scope: '$scope'. Expected $SCOPE_PUBLIC or $SCOPE_PRIVATE.",
            )
        }
    }

    /**
     * Lists enabled subscriptions with `sync_interval_minutes > 0` that are due for sync
     * as of [nowMs], enforcing a floor of [minIntervalMinutes] minutes between syncs.
     *
     * Ordered oldest `last_synced_at` first (nulls first, tie-broken by `id ASC`) and
     * bounded to `limit.coerceIn(1, 100)`.
     */
    fun listDueSubscriptions(
        nowMs: Long = clock(),
        minIntervalMinutes: Int = DEFAULT_MIN_SYNC_INTERVAL_MINUTES,
        limit: Int = DEFAULT_DUE_SUBSCRIPTIONS_LIMIT,
    ): List<DueSubscriptionRecord> {
        val safeMinIntervalMinutes = minIntervalMinutes.coerceAtLeast(0)
        val safeLimit = limit.coerceIn(1, MAX_DUE_SUBSCRIPTIONS_LIMIT)

        return transaction(database) {
            val conn = connection.connection as Connection
            val results = ArrayList<DueSubscriptionRecord>()
            conn.prepareStatement(SELECT_DUE_SUBSCRIPTIONS_SQL).use { ps ->
                ps.setLong(1, nowMs)
                ps.setInt(2, safeMinIntervalMinutes)
                ps.setLong(3, safeMinIntervalMinutes.toLong())
                ps.setInt(4, safeLimit)
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        val rawOwnerId = rs.getLong(3)
                        val ownerId = if (rs.wasNull()) null else rawOwnerId
                        val rawLastSyncedAt = rs.getLong(7)
                        val lastSyncedAt = if (rs.wasNull()) null else rawLastSyncedAt
                        results.add(
                            DueSubscriptionRecord(
                                id = rs.getLong(1),
                                scope = rs.getString(2),
                                ownerId = ownerId,
                                name = rs.getString(4),
                                subscriptionUrl = rs.getString(5),
                                syncIntervalMinutes = rs.getInt(6),
                                lastSyncedAt = lastSyncedAt,
                            ),
                        )
                    }
                }
            }
            results
        }
    }

    private fun queryProbeSummary(sql: String, ownerId: Long?): SourceProbeSummary =
        transaction(database) {
            val conn = connection.connection as Connection
            conn.prepareStatement(sql).use { ps ->
                if (ownerId != null) {
                    ps.setLong(1, ownerId)
                }
                ps.executeQuery().use { rs ->
                    if (!rs.next()) {
                        SourceProbeSummary(
                            total = 0,
                            enabled = 0,
                            autoDisabled = 0,
                            healthy = 0,
                            failing = 0,
                            neverChecked = 0,
                        )
                    } else {
                        SourceProbeSummary(
                            total = rs.getInt(1),
                            enabled = rs.getInt(2),
                            autoDisabled = rs.getInt(3),
                            healthy = rs.getInt(4),
                            failing = rs.getInt(5),
                            neverChecked = rs.getInt(6),
                        )
                    }
                }
            }
        }

    private fun truncateError(error: String?): String? {
        val trimmed = error?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (trimmed.length <= MAX_ERROR_LENGTH) return trimmed
        val end = if (Character.isHighSurrogate(trimmed[MAX_ERROR_LENGTH - 1])) {
            MAX_ERROR_LENGTH - 1
        } else {
            MAX_ERROR_LENGTH
        }
        return trimmed.substring(0, end)
    }

    private data class CurrentProbeState(
        val enabled: Boolean,
        val consecutiveCheckFailures: Int,
        val autoDisabledAt: Long?,
    )

    companion object {
        const val SCOPE_PUBLIC: String = "PUBLIC"
        const val SCOPE_PRIVATE: String = "PRIVATE"
        const val MAX_ERROR_LENGTH: Int = 500
        const val DEFAULT_AUTO_DISABLE_THRESHOLD: Int = 3
        const val DEFAULT_MIN_SYNC_INTERVAL_MINUTES: Int = 15
        const val DEFAULT_DUE_SUBSCRIPTIONS_LIMIT: Int = 20
        const val MAX_DUE_SUBSCRIPTIONS_LIMIT: Int = 100

        private const val SELECT_SOURCE_PROBE_STATE_SQL: String =
            "SELECT enabled, consecutive_check_failures, auto_disabled_at " +
                "FROM book_sources WHERE id = ?"

        private const val SELECT_SOURCE_PROBE_STATE_FOR_UPDATE_SQL: String =
            "SELECT enabled, consecutive_check_failures, auto_disabled_at " +
                "FROM book_sources WHERE id = ? FOR UPDATE"

        private const val UPDATE_SOURCE_PROBE_STATE_SQL: String =
            "UPDATE book_sources " +
                "SET last_checked_at = ?, " +
                "last_check_status = ?, " +
                "last_check_error = ?, " +
                "last_check_latency_ms = ?, " +
                "consecutive_check_failures = ?, " +
                "enabled = ?, " +
                "auto_disabled_at = ? " +
                "WHERE id = ?"

        private const val PROBE_SUMMARY_PROJECTION: String =
            "SELECT " +
                "COUNT(*), " +
                "COALESCE(SUM(CASE WHEN enabled = TRUE THEN 1 ELSE 0 END), 0), " +
                "COALESCE(SUM(CASE WHEN auto_disabled_at IS NOT NULL AND enabled = FALSE THEN 1 ELSE 0 END), 0), " +
                "COALESCE(SUM(CASE WHEN last_check_status = 'OK' THEN 1 ELSE 0 END), 0), " +
                "COALESCE(SUM(CASE WHEN last_check_status IS NOT NULL AND last_check_status <> 'OK' THEN 1 ELSE 0 END), 0), " +
                "COALESCE(SUM(CASE WHEN last_check_status IS NULL THEN 1 ELSE 0 END), 0) " +
                "FROM book_sources "

        private const val SELECT_PUBLIC_PROBE_SUMMARY_SQL: String =
            PROBE_SUMMARY_PROJECTION + "WHERE scope = 'PUBLIC'"

        private const val SELECT_PRIVATE_PROBE_SUMMARY_SQL: String =
            PROBE_SUMMARY_PROJECTION + "WHERE scope = 'PRIVATE' AND owner_id = ?"

        private const val SELECT_DUE_SUBSCRIPTIONS_SQL: String =
            "SELECT id, scope, owner_id, name, subscription_url, sync_interval_minutes, last_synced_at " +
                "FROM source_subscriptions " +
                "WHERE enabled = TRUE " +
                "AND sync_interval_minutes > 0 " +
                "AND (" +
                "last_synced_at IS NULL " +
                "OR (? - last_synced_at) >= (" +
                "CASE WHEN sync_interval_minutes > ? " +
                "THEN CAST(sync_interval_minutes AS BIGINT) " +
                "ELSE CAST(? AS BIGINT) END" +
                ") * 60000" +
                ") " +
                "ORDER BY CASE WHEN last_synced_at IS NULL THEN 0 ELSE 1 END ASC, " +
                "COALESCE(last_synced_at, 0) ASC, id ASC " +
                "LIMIT ?"
    }
}
