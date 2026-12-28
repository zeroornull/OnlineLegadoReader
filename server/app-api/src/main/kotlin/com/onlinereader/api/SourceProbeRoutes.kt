package com.onlinereader.api

import com.onlinereader.crawler.ChunkProbeCounts
import com.onlinereader.crawler.FullPoolProbeRunner
import com.onlinereader.crawler.FullPoolProbeStatus
import com.onlinereader.crawler.ProbeOutcomeKind
import com.onlinereader.crawler.SourceProbeExecution
import com.onlinereader.crawler.SourceProbeTarget
import com.onlinereader.db.BookSourcesTable
import com.onlinereader.db.SourceProbeStatus
import com.onlinereader.source.model.BookSourceParser
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.jdbc.selectAll

private const val MAX_PROBE_BATCH_JSON_BYTES = 16L * 1024L
private const val MAX_PROBE_SINGLE_JSON_BYTES = 4L * 1024L
private const val MAX_PROBE_BATCH_SIZE = 100
private const val MAX_FULL_PROBE_POOL_LIMIT = 10_000
private const val MAX_PROBE_KEYWORD_LEN = 32
private val ALLOWED_PROBE_STATUSES: Set<String> = SourceProbeStatus.entries.map { it.name }.toSet()

private val probeJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

/**
 * Registers probe routes inside `route("/sources")`.
 * Must be registered before `/{id}` routes so `/probe` paths are never shadowed.
 */
internal fun Route.registerSourceProbeRoutes(
    services: AppServices,
    requireSessionAuth: suspend (ApplicationCall) -> AuthPrincipal,
) {
    val db = services.dbHandle.database
    val config = services.config

    route("/probe") {
        post {
            val principal = requireSessionAuth(call)
            val bodyText = call.receiveTextBounded(MAX_PROBE_BATCH_JSON_BYTES)
            val req = if (bodyText.isBlank()) {
                SourceProbeRequest()
            } else {
                probeJson.decodeFromString<SourceProbeRequest>(bodyText)
            }

            val scope = req.scope.trim().uppercase()
            if (scope !in setOf("PUBLIC", "PRIVATE")) {
                throw AuthException(400, "Scope must be PUBLIC or PRIVATE")
            }
            if (scope == "PUBLIC" && !principal.isAdmin) {
                throw AuthException(403, "Admin role required to probe PUBLIC sources")
            }

            val requestedIds = req.sourceIds
                ?.distinct()
                ?.takeIf { it.isNotEmpty() }
            if (requestedIds != null && requestedIds.size > MAX_PROBE_BATCH_SIZE) {
                throw AuthException(400, "Maximum of $MAX_PROBE_BATCH_SIZE sources per probe batch")
            }

            val keyword = req.keyword
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.take(MAX_PROBE_KEYWORD_LEN)
                ?: config.autoProbeKeyword
            val threshold = (req.failureThreshold ?: config.autoProbeFailureThreshold).coerceIn(1, 10)

            val response = withSearchSlot(services, principal.userId, call) {
                val rows = dbQuery(db) {
                    val scopeFilter = if (scope == "PUBLIC") {
                        BookSourcesTable.scope eq "PUBLIC"
                    } else {
                        (BookSourcesTable.scope eq "PRIVATE") and (BookSourcesTable.ownerId eq principal.userId)
                    }
                    val condition = if (requestedIds != null) {
                        scopeFilter and (BookSourcesTable.id inList requestedIds)
                    } else {
                        scopeFilter and (BookSourcesTable.enabled eq true)
                    }
                    val query = BookSourcesTable.selectAll()
                        .where { condition }
                        .orderBy(BookSourcesTable.id to SortOrder.ASC)
                    if (requestedIds == null) {
                        query.limit(MAX_PROBE_BATCH_SIZE).toList()
                    } else {
                        query.toList()
                    }
                }

                services.executeSourceProbeBatch(
                    rows = rows,
                    keyword = keyword,
                    autoDisableEnabled = req.autoDisable,
                    failureThreshold = threshold,
                    callerUserId = principal.userId,
                )
            }

            call.respond(response)
        }

        get("/summary") {
            val principal = requireSessionAuth(call)
            val rawScope = call.request.queryParameters["scope"]?.trim()?.uppercase()
            val scope = if (rawScope.isNullOrEmpty()) "PRIVATE" else rawScope
            if (scope !in setOf("PUBLIC", "PRIVATE")) {
                throw AuthException(400, "Scope must be PUBLIC or PRIVATE")
            }
            val ownerId = if (scope == "PRIVATE") principal.userId else null
            val summary = withContext(Dispatchers.IO) {
                services.sourceProbeRepo.listProbeSummary(scope = scope, ownerId = ownerId)
            }
            call.respond(
                SourceProbeSummaryDto(
                    total = summary.total,
                    enabled = summary.enabled,
                    autoDisabled = summary.autoDisabled,
                    healthy = summary.healthy,
                    failing = summary.failing,
                    neverChecked = summary.neverChecked,
                ),
            )
        }

        get("/status") {
            requireSessionAuth(call).let { Unit }
            call.respond(
                SourceAutomationStatusDto(
                    autoSyncEnabled = config.autoSyncEnabled,
                    autoProbeEnabled = config.autoProbeEnabled,
                    autoProbeIntervalHours = config.autoProbeIntervalHours,
                    autoProbeFailureThreshold = config.autoProbeFailureThreshold,
                    lastProbeAt = services.lastProbeAt.get(),
                    lastSyncTickAt = services.lastSyncTickAt.get(),
                ),
            )
        }

        route("/full") {
            post {
                val principal = requireSessionAuth(call)
                val bodyText = call.receiveTextBounded(MAX_PROBE_SINGLE_JSON_BYTES)
                val req = if (bodyText.isBlank()) {
                    FullPoolProbeRequest()
                } else {
                    probeJson.decodeFromString<FullPoolProbeRequest>(bodyText)
                }

                val scope = req.scope.trim().uppercase()
                if (scope !in setOf("PUBLIC", "PRIVATE")) {
                    throw AuthException(400, "Scope must be PUBLIC or PRIVATE")
                }
                if (scope == "PUBLIC" && !principal.isAdmin) {
                    throw AuthException(403, "Admin role required to probe PUBLIC sources")
                }

                val normalizedStatuses = if (!req.statuses.isNullOrEmpty()) {
                    val parsed = req.statuses.map { it.trim().uppercase() }
                    val invalid = parsed.firstOrNull { it !in ALLOWED_PROBE_STATUSES }
                    if (invalid != null) {
                        throw AuthException(
                            400,
                            "Invalid probe status '$invalid'. Allowed: ${ALLOWED_PROBE_STATUSES.sorted().joinToString(", ")}",
                        )
                    }
                    parsed.toSet()
                } else {
                    null
                }
                if (req.recoveryOnly && normalizedStatuses != null) {
                    throw AuthException(400, "Cannot combine recoveryOnly with statuses")
                }

                val ownerId = if (scope == "PRIVATE") principal.userId else null
                val scopeKey = fullProbeScopeKey(scope, principal.userId)
                val keyword = req.keyword
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?.take(MAX_PROBE_KEYWORD_LEN)
                    ?: config.autoProbeKeyword
                val threshold = (req.failureThreshold ?: config.autoProbeFailureThreshold).coerceIn(1, 10)
                val chunkSize = (req.chunkSize ?: FullPoolProbeRunner.DEFAULT_CHUNK_SIZE).coerceIn(10, 100)

                val started = services.fullPoolProbeRunner.startWithLoader(
                    scopeKey = scopeKey,
                    chunkSize = chunkSize,
                    loadTargetSourceIds = {
                        withContext(Dispatchers.IO) {
                            when {
                                req.recoveryOnly -> services.sourceProbeRepo.listAutoDisabledSourceIdsForRecovery(
                                    scopeKey = scopeKey,
                                    limit = MAX_FULL_PROBE_POOL_LIMIT,
                                )
                                normalizedStatuses != null -> services.sourceProbeRepo.listEnabledSourceIdsByStatuses(
                                    scopeKey = scopeKey,
                                    statuses = normalizedStatuses,
                                    limit = MAX_FULL_PROBE_POOL_LIMIT,
                                )
                                else -> services.sourceProbeRepo.listEnabledSourceIdsForFullProbe(
                                    scope = scope,
                                    ownerId = ownerId,
                                    onlyUncheckedFirst = true,
                                )
                            }
                        }
                    },
                ) { chunkIds ->
                    val chunkRows = dbQuery(db) {
                        val scopeFilter = if (scope == "PUBLIC") {
                            BookSourcesTable.scope eq "PUBLIC"
                        } else {
                            (BookSourcesTable.scope eq "PRIVATE") and (BookSourcesTable.ownerId eq principal.userId)
                        }
                        val stateFilter = if (req.recoveryOnly) {
                            (BookSourcesTable.enabled eq false) and BookSourcesTable.autoDisabledAt.isNotNull()
                        } else {
                            BookSourcesTable.enabled eq true
                        }
                        BookSourcesTable.selectAll()
                            .where {
                                scopeFilter and
                                    stateFilter and
                                    (BookSourcesTable.id inList chunkIds)
                            }
                            .orderBy(BookSourcesTable.id to SortOrder.ASC)
                            .toList()
                    }
                    val batchResp = services.executeSourceProbeBatch(
                        rows = chunkRows,
                        keyword = keyword,
                        autoDisableEnabled = req.autoDisable,
                        failureThreshold = threshold,
                        // Background PUBLIC sweep never loads any user's cookies/variables.
                        callerUserId = if (scope == "PUBLIC") null else principal.userId,
                    )
                    ChunkProbeCounts(
                        ok = batchResp.ok,
                        empty = batchResp.empty,
                        timeout = batchResp.timeout,
                        ssrfBlocked = batchResp.ssrfBlocked,
                        error = batchResp.error,
                        autoDisabledCount = batchResp.autoDisabledCount,
                    )
                }

                if (started == null) {
                    call.respond(
                        HttpStatusCode.Conflict,
                        ErrorResponse("Full-pool probe already running for $scope"),
                    )
                    return@post
                }
                call.respond(HttpStatusCode.Accepted, started.toDto(maskError = false))
            }

            get("/status") {
                val principal = requireSessionAuth(call)
                val rawScope = call.request.queryParameters["scope"]?.trim()?.uppercase()
                val scope = if (rawScope.isNullOrEmpty()) "PRIVATE" else rawScope
                if (scope !in setOf("PUBLIC", "PRIVATE")) {
                    throw AuthException(400, "Scope must be PUBLIC or PRIVATE")
                }
                val scopeKey = fullProbeScopeKey(scope, principal.userId)
                val status = services.fullPoolProbeRunner.status(scopeKey)
                if (status == null) {
                    call.respond(HttpStatusCode.NoContent)
                    return@get
                }
                val maskError = scope == "PUBLIC" && !principal.isAdmin
                call.respond(HttpStatusCode.OK, status.toDto(maskError = maskError))
            }

            post("/cancel") {
                val principal = requireSessionAuth(call)
                val bodyText = call.receiveTextBounded(MAX_PROBE_SINGLE_JSON_BYTES)
                val req = if (bodyText.isBlank()) {
                    FullPoolProbeCancelRequest()
                } else {
                    probeJson.decodeFromString<FullPoolProbeCancelRequest>(bodyText)
                }
                val scope = req.scope.trim().uppercase()
                if (scope !in setOf("PUBLIC", "PRIVATE")) {
                    throw AuthException(400, "Scope must be PUBLIC or PRIVATE")
                }
                if (scope == "PUBLIC" && !principal.isAdmin) {
                    throw AuthException(403, "Admin role required to cancel PUBLIC full-pool probe")
                }
                val scopeKey = fullProbeScopeKey(scope, principal.userId)
                val existing = services.fullPoolProbeRunner.status(scopeKey)
                    ?: throw AuthException(404, "No full-pool probe job found for $scope")
                services.fullPoolProbeRunner.cancel(scopeKey)
                val refreshed = services.fullPoolProbeRunner.status(scopeKey) ?: existing
                call.respond(HttpStatusCode.OK, refreshed.toDto(maskError = false))
            }
        }
    }

    post("/{id}/probe") {
        val principal = requireSessionAuth(call)
        val sourceId = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid source id")
        val bodyText = call.receiveTextBounded(MAX_PROBE_SINGLE_JSON_BYTES)
        val req = if (bodyText.isBlank()) {
            SourceProbeSingleRequest()
        } else {
            probeJson.decodeFromString<SourceProbeSingleRequest>(bodyText)
        }

        val row = dbQuery(db) {
            BookSourcesTable.selectAll()
                .where { BookSourcesTable.id eq sourceId }
                .firstOrNull()
        } ?: throw AuthException(404, "Source not found")

        val scope = row[BookSourcesTable.scope]
        val ownerId = row[BookSourcesTable.ownerId]
        if (scope == "PUBLIC" && !principal.isAdmin) {
            throw AuthException(403, "Admin role required to probe PUBLIC sources")
        }
        if (scope == "PRIVATE" && ownerId != principal.userId) {
            throw AuthException(403, "Cannot probe another user's PRIVATE source")
        }

        val keyword = req.keyword
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.take(MAX_PROBE_KEYWORD_LEN)
            ?: config.autoProbeKeyword
        val threshold = (req.failureThreshold ?: config.autoProbeFailureThreshold).coerceIn(1, 10)

        val response = withSearchSlot(services, principal.userId, call) {
            services.executeSourceProbeBatch(
                rows = listOf(row),
                keyword = keyword,
                autoDisableEnabled = req.autoDisable,
                failureThreshold = threshold,
                callerUserId = principal.userId,
            )
        }

        call.respond(response.items.first())
    }
}

private data class ProbeSourcePayload(
    val id: Long,
    val name: String,
    val sourceUrl: String,
    val rawJson: String,
    val currentEnabled: Boolean,
)

internal suspend fun AppServices.executeSourceProbeBatch(
    rows: List<ResultRow>,
    keyword: String,
    autoDisableEnabled: Boolean,
    failureThreshold: Int,
    callerUserId: Long?,
): SourceProbeResponse {
    if (rows.isEmpty()) {
        return SourceProbeResponse(
            total = 0,
            ok = 0,
            empty = 0,
            timeout = 0,
            ssrfBlocked = 0,
            error = 0,
            autoDisabledCount = 0,
            elapsedMs = 0L,
            items = emptyList(),
        )
    }

    val normalizedKeyword = keyword.trim().takeIf { it.isNotEmpty() }?.take(MAX_PROBE_KEYWORD_LEN)
        ?: config.autoProbeKeyword
    val safeThreshold = failureThreshold.coerceIn(1, 10)

    val targets = rows.map { row ->
        val payload = ProbeSourcePayload(
            id = row[BookSourcesTable.id],
            name = row[BookSourcesTable.name],
            sourceUrl = row[BookSourcesTable.sourceUrl],
            rawJson = row[BookSourcesTable.rawJson],
            currentEnabled = row[BookSourcesTable.enabled],
        )
        SourceProbeTarget(
            sourceId = payload.id.toString(),
            sourceName = payload.name,
            host = null,
            keyword = normalizedKeyword,
            payload = payload,
        )
    }
    val payloadById = targets.associateBy { it.payload.id }

    val batch = sourceProbeScheduler.probeBatch(targets) { target ->
        val payload = target.payload
        val parsed = runCatching { BookSourceParser.parseSingle(payload.rawJson) }.getOrNull()
            ?: return@probeBatch SourceProbeExecution(
                kind = ProbeOutcomeKind.ERROR,
                matchedCount = 0,
                error = "Invalid book source JSON",
            )
        val results = runInterruptible(Dispatchers.IO) {
            val userCtx = if (callerUserId != null) {
                newUserSourceContext(
                    userId = callerUserId,
                    sourceId = payload.id,
                    sourceUrl = payload.sourceUrl,
                )
            } else {
                // Background scheduled probes never read any user's encrypted cookies/variables.
                newUserSourceContext(
                    userId = 0L,
                    sourceId = null,
                    sourceUrl = payload.sourceUrl,
                )
            }
            bookSourceRunner.search(
                source = parsed,
                keyword = target.keyword,
                page = 1,
                userCtx = userCtx,
                fetcher = httpFetcher,
            )
        }
        if (results.isNotEmpty()) {
            SourceProbeExecution(kind = ProbeOutcomeKind.OK, matchedCount = results.size)
        } else {
            SourceProbeExecution(kind = ProbeOutcomeKind.EMPTY, matchedCount = 0)
        }
    }

    val recordedAt = System.currentTimeMillis()
    var autoDisabledCount = 0
    val items = mutableListOf<SourceProbeItemDto>()

    for (result in batch.items) {
        val sourceIdLong = result.sourceId.toLong()
        val dbStatus = result.kind.toDbStatus()
        val recorded = withContext(Dispatchers.IO) {
            sourceProbeRepo.recordProbeResult(
                sourceId = sourceIdLong,
                status = dbStatus,
                latencyMs = result.latencyMs.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
                error = result.error,
                nowMs = recordedAt,
                autoDisableEnabled = autoDisableEnabled,
                autoDisableThreshold = safeThreshold,
            )
        }
        persistSourceHealthIfNeeded(sourceIdLong)

        val autoDisabled = recorded?.autoDisabled == true
        if (autoDisabled) {
            autoDisabledCount++
        }
        val fallbackEnabled = payloadById[sourceIdLong]?.payload?.currentEnabled ?: true
        items.add(
            SourceProbeItemDto(
                sourceId = sourceIdLong,
                sourceName = result.sourceName,
                status = result.kind.name,
                matchedCount = result.matchedCount,
                latencyMs = result.latencyMs,
                error = result.error,
                consecutiveFailures = recorded?.consecutiveFailures ?: 0,
                autoDisabled = autoDisabled,
                enabled = recorded?.enabled ?: fallbackEnabled,
            ),
        )
    }

    lastProbeAt.set(recordedAt)
    val touchedPublic = rows.any { it[BookSourcesTable.scope] == "PUBLIC" }
    if (touchedPublic) {
        invalidateSearchCachesForScope("PUBLIC", null)
    } else {
        rows.mapNotNull { it[BookSourcesTable.ownerId] }.distinct().forEach { ownerId ->
            invalidateSearchCachesForScope("PRIVATE", ownerId)
        }
    }

    return SourceProbeResponse(
        total = batch.total,
        ok = batch.ok,
        empty = batch.empty,
        timeout = batch.timeout,
        ssrfBlocked = batch.ssrfBlocked,
        error = batch.error,
        autoDisabledCount = autoDisabledCount,
        elapsedMs = batch.elapsedMs,
        items = items,
    )
}

private fun fullProbeScopeKey(scope: String, userId: Long): String =
    if (scope == "PUBLIC") "PUBLIC" else "PRIVATE:$userId"

private fun FullPoolProbeStatus.toDto(maskError: Boolean): FullPoolProbeStatusDto =
    FullPoolProbeStatusDto(
        scopeKey = scopeKey,
        jobId = jobId,
        running = running,
        cancelled = cancelled,
        total = total,
        processed = processed,
        ok = ok,
        empty = empty,
        timeout = timeout,
        ssrfBlocked = ssrfBlocked,
        error = error,
        autoDisabledCount = autoDisabledCount,
        startedAt = startedAt,
        finishedAt = finishedAt,
        errorMessage = if (maskError && errorMessage != null) "Probe failed" else errorMessage,
    )

private fun ProbeOutcomeKind.toDbStatus(): SourceProbeStatus = when (this) {
    ProbeOutcomeKind.OK -> SourceProbeStatus.OK
    ProbeOutcomeKind.EMPTY -> SourceProbeStatus.EMPTY
    ProbeOutcomeKind.ERROR -> SourceProbeStatus.ERROR
    ProbeOutcomeKind.TIMEOUT -> SourceProbeStatus.TIMEOUT
    ProbeOutcomeKind.SSRF_BLOCKED -> SourceProbeStatus.SSRF_BLOCKED
}
