package com.onlinereader.api

import com.onlinereader.db.UserHighlightRecord
import com.onlinereader.db.UserHighlightRepository
import com.onlinereader.db.UserHighlightsTable
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

private const val MAX_HIGHLIGHT_JSON_BYTES = 16L * 1024L
private const val MAX_HEARTBEAT_JSON_BYTES = 4L * 1024L
private const val MAX_MAINTENANCE_JSON_BYTES = 4L * 1024L
private const val DEFAULT_STATS_DAYS = 30
private const val MAX_STATS_DAYS = 90
private const val DEFAULT_ORPHAN_GC_DAYS = 30
private const val MIN_ORPHAN_GC_DAYS = 1
private const val MAX_ORPHAN_GC_DAYS = 36_500
private const val MILLIS_PER_DAY = 86_400_000L

private val phase3Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

internal fun Route.registerPhase3Routes(
    services: AppServices,
    requireAuth: suspend (ApplicationCall, Array<out String>) -> AuthPrincipal,
    requireSessionAuth: suspend (ApplicationCall) -> AuthPrincipal,
    authorizeBookRow: suspend (Long, AuthPrincipal) -> ResultRow,
) {
    val db = services.dbHandle.database

    // -------------------------------------------------------------------------
    // Highlights & Notes CRUD (strict per-user isolation)
    // -------------------------------------------------------------------------
    route("/books/{id}/highlights") {
        get {
            val principal = requireAuth(call, arrayOf("read", "books:read"))
            val bookId = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid book id")
            authorizeBookRow(bookId, principal).let { Unit }
            val highlights = withContext(Dispatchers.IO) {
                services.userHighlightRepo.listForBook(principal.userId, bookId)
            }
            call.respond(highlights.map(UserHighlightRecord::toDto))
        }

        post {
            val principal = requireSessionAuth(call)
            val bookId = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid book id")
            authorizeBookRow(bookId, principal).let { Unit }
            val bodyText = call.receiveTextBounded(MAX_HIGHLIGHT_JSON_BYTES)
            val req = phase3Json.decodeFromString<CreateHighlightRequest>(bodyText)

            val created = try {
                withContext(Dispatchers.IO) {
                    services.userHighlightRepo.create(
                        userId = principal.userId,
                        bookId = bookId,
                        chapterIdx = req.chapterIdx,
                        startLocator = req.startLocator,
                        endLocator = req.endLocator,
                        excerpt = req.excerpt,
                        note = req.note,
                        color = req.color,
                    )
                }
            } catch (iae: IllegalArgumentException) {
                throw AuthException(400, iae.message ?: "Invalid highlight payload")
            }

            call.respond(HttpStatusCode.Created, created.toDto())
        }
    }

    route("/highlights/{id}") {
        patch {
            val principal = requireSessionAuth(call)
            val highlightId = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid highlight id")
            val bodyText = call.receiveTextBounded(MAX_HIGHLIGHT_JSON_BYTES)
            val patchObj: JsonObject = try {
                phase3Json.parseToJsonElement(bodyText).jsonObject
            } catch (_: Exception) {
                throw AuthException(400, "Invalid JSON patch payload")
            }

            val hasNote = patchObj.containsKey("note")
            val requestedNote: String? = if (hasNote) {
                when (val elem = patchObj["note"]) {
                    is JsonNull -> null
                    is JsonPrimitive -> {
                        if (!elem.isString) throw AuthException(400, "note must be a string or null")
                        val trimmed = elem.content.trim()
                        if (trimmed.length > UserHighlightRepository.MAX_NOTE_LENGTH) {
                            throw AuthException(
                                400,
                                "note must not exceed ${UserHighlightRepository.MAX_NOTE_LENGTH} characters",
                            )
                        }
                        trimmed.ifEmpty { null }
                    }
                    else -> throw AuthException(400, "note must be a string or null")
                }
            } else {
                null
            }

            val requestedColor: String? = if (patchObj.containsKey("color")) {
                val elem = patchObj["color"]
                if (elem !is JsonPrimitive || !elem.isString) {
                    throw AuthException(400, "color must be a string")
                }
                val cleaned = elem.content.trim().lowercase()
                if (cleaned !in UserHighlightRepository.ALLOWED_COLORS) {
                    throw AuthException(
                        400,
                        "Invalid highlight color '${elem.content}'. Allowed colors: ${UserHighlightRepository.ALLOWED_COLORS.joinToString(", ")}",
                    )
                }
                cleaned
            } else {
                null
            }

            val existing = dbQuery(db) {
                UserHighlightsTable.selectAll()
                    .where { UserHighlightsTable.id eq highlightId }
                    .firstOrNull()
            } ?: throw AuthException(404, "Highlight not found")

            if (existing[UserHighlightsTable.userId] != principal.userId) {
                throw AuthException(403, "Cannot modify another user's highlight")
            }

            val nextNote = if (hasNote) requestedNote else existing[UserHighlightsTable.note]
            val updated = try {
                withContext(Dispatchers.IO) {
                    services.userHighlightRepo.update(
                        userId = principal.userId,
                        highlightId = highlightId,
                        note = nextNote,
                        color = requestedColor,
                    )
                }
            } catch (iae: IllegalArgumentException) {
                throw AuthException(400, iae.message ?: "Invalid highlight update")
            } ?: throw AuthException(404, "Highlight not found")

            call.respond(HttpStatusCode.OK, updated.toDto())
        }

        delete {
            val principal = requireSessionAuth(call)
            val highlightId = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid highlight id")

            val ownerId = dbQuery(db) {
                UserHighlightsTable.selectAll()
                    .where { UserHighlightsTable.id eq highlightId }
                    .firstOrNull()
                    ?.get(UserHighlightsTable.userId)
            } ?: run {
                call.respond(HttpStatusCode.NotFound, ErrorResponse("Highlight not found"))
                return@delete
            }

            if (ownerId != principal.userId) {
                throw AuthException(403, "Cannot delete another user's highlight")
            }

            val deleted = withContext(Dispatchers.IO) {
                services.userHighlightRepo.delete(principal.userId, highlightId)
            }
            if (!deleted) {
                call.respond(HttpStatusCode.NotFound, ErrorResponse("Highlight not found"))
            } else {
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }

    // -------------------------------------------------------------------------
    // Reading Stats (per-user heartbeat accumulation & summary)
    // -------------------------------------------------------------------------
    route("/stats") {
        post("/heartbeat") {
            val principal = requireSessionAuth(call)
            if (!services.readingHeartbeatRateLimiter.tryAcquire(principal.userId.toString())) {
                call.response.header(HttpHeaders.RetryAfter, "60")
                throw AuthException(429, "Too many reading heartbeats; please retry later")
            }

            val bodyText = call.receiveTextBounded(MAX_HEARTBEAT_JSON_BYTES)
            val req = phase3Json.decodeFromString<ReadingStatsHeartbeatRequest>(bodyText)
            if (req.deltaSeconds < 0 || req.deltaChapters < 0 || req.deltaChars < 0L) {
                throw AuthException(400, "Heartbeat deltas must be non-negative")
            }
            authorizeBookRow(req.bookId, principal).let { Unit }

            if (req.deltaSeconds == 0 && req.deltaChapters == 0 && req.deltaChars == 0L) {
                call.respond(HttpStatusCode.NoContent)
                return@post
            }

            val todayUtc = currentUtcDateString()
            withContext(Dispatchers.IO) {
                services.readingStatsRepo.recordHeartbeat(
                    userId = principal.userId,
                    bookId = req.bookId,
                    statDate = todayUtc,
                    deltaSeconds = req.deltaSeconds,
                    deltaChapters = req.deltaChapters,
                    deltaChars = req.deltaChars,
                )
            }
            call.respond(HttpStatusCode.NoContent)
        }

        get("/reading") {
            val principal = requireAuth(call, arrayOf("read", "bookshelf:read"))
            val days = (call.request.queryParameters["days"]?.toIntOrNull() ?: DEFAULT_STATS_DAYS)
                .coerceIn(1, MAX_STATS_DAYS)
            val summary = withContext(Dispatchers.IO) {
                services.readingStatsRepo.getSummary(
                    userId = principal.userId,
                    days = days,
                )
            }
            call.respond(
                ReadingStatsSummaryDto(
                    totalSeconds = summary.totalSeconds,
                    totalChapters = summary.totalChapters,
                    totalChars = summary.totalChars,
                    streakDays = summary.streakDays,
                    activeBooks = summary.activeBooks,
                    daily = summary.daily.map { pt ->
                        ReadingStatsDailyDto(
                            date = pt.statDate,
                            durationSeconds = pt.durationSeconds,
                            chaptersRead = pt.chaptersRead,
                            charsRead = pt.charsRead,
                        )
                    },
                    topBooks = summary.topBooks.map { entry ->
                        ReadingStatsTopBookDto(
                            bookId = entry.bookId,
                            title = entry.bookName,
                            author = entry.author,
                            durationSeconds = entry.durationSeconds,
                            chaptersRead = entry.chaptersRead,
                        )
                    },
                ),
            )
        }
    }

    // -------------------------------------------------------------------------
    // Admin Maintenance Endpoints (ADMIN session only)
    // -------------------------------------------------------------------------
    route("/admin/maintenance") {
        post("/gc-orphan-books") {
            val principal = requireSessionAuth(call)
            if (!principal.isAdmin) {
                throw AuthException(403, "Admin role required")
            }
            val bodyText = call.receiveTextBounded(MAX_MAINTENANCE_JSON_BYTES)
            val req = if (bodyText.isBlank()) {
                GcOrphanBooksRequest(olderThanDays = DEFAULT_ORPHAN_GC_DAYS)
            } else {
                phase3Json.decodeFromString<GcOrphanBooksRequest>(bodyText)
            }
            val olderThanDays = req.olderThanDays.coerceIn(MIN_ORPHAN_GC_DAYS, MAX_ORPHAN_GC_DAYS)
            val cutoffEpochMs = System.currentTimeMillis() - olderThanDays.toLong() * MILLIS_PER_DAY

            val (deletedCount, remainingOrphans) = withContext(Dispatchers.IO) {
                val deleted = services.maintenanceRepo.deleteOrphanOnlineBooks(cutoffEpochMs)
                val remaining = services.maintenanceRepo.countOrphanOnlineBooks(cutoffEpochMs)
                deleted to remaining
            }
            call.respond(
                HttpStatusCode.OK,
                GcOrphanBooksResponse(
                    deletedCount = deletedCount,
                    remainingOrphans = remainingOrphans,
                ),
            )
        }

        post("/migrate-legacy-state") {
            val principal = requireSessionAuth(call)
            if (!principal.isAdmin) {
                throw AuthException(403, "Admin role required")
            }
            if (!services.userSourceStateRepo.isEncryptionConfigured) {
                call.respond(
                    HttpStatusCode.ServiceUnavailable,
                    ErrorResponse("SOURCE_STATE_ENC_KEY is not configured"),
                )
                return@post
            }
            val result = withContext(Dispatchers.IO) {
                services.maintenanceRepo.migrateLegacyVariablesJsonToEncrypted(services.userSourceStateRepo)
            }
            call.respond(
                HttpStatusCode.OK,
                MigrateLegacyStateResponse(
                    migratedCount = result.migratedCount,
                    remainingCount = result.remainingCount,
                ),
            )
        }
    }
}

private fun UserHighlightRecord.toDto(): HighlightDto =
    HighlightDto(
        id = id,
        bookId = bookId,
        chapterIdx = chapterIdx,
        startLocator = startLocator,
        endLocator = endLocator,
        excerpt = excerpt,
        note = note,
        color = color,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

private fun currentUtcDateString(): String =
    Instant.ofEpochMilli(System.currentTimeMillis())
        .atZone(ZoneOffset.UTC)
        .toLocalDate()
        .format(DateTimeFormatter.ISO_LOCAL_DATE)
