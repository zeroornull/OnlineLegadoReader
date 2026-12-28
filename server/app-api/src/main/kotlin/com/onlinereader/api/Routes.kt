package com.onlinereader.api

import com.onlinereader.cache.CacheScope
import com.onlinereader.cache.CachedChapter
import com.onlinereader.cache.CachedSearchBatch
import com.onlinereader.cache.CachedToc
import com.onlinereader.cache.CachedTocEntry
import com.onlinereader.cache.ChapterCacheKey
import com.onlinereader.cache.SearchResultCache
import com.onlinereader.crawler.PrimaryChapterOutcome
import com.onlinereader.crawler.SearchSourceEvent
import com.onlinereader.crawler.SearchSourceTarget
import com.onlinereader.crawler.SsrfBlockedException
import com.onlinereader.crawler.SsrfGuard
import com.onlinereader.crawler.SuspiciousChapterDetector
import com.onlinereader.db.BookSourcesTable
import com.onlinereader.db.BooksTable
import com.onlinereader.db.BookshelfItemsTable
import com.onlinereader.db.ReadingDailyStatsTable
import com.onlinereader.db.UserBookmarksTable
import com.onlinereader.db.UserHighlightsTable
import com.onlinereader.db.UserSourceStateTable
import com.onlinereader.db.UsersTable
import com.onlinereader.localbook.BookValidationException
import com.onlinereader.localbook.HttpRangeParser
import com.onlinereader.localbook.QuotaExceededException
import com.onlinereader.localbook.RangeParseResult
import com.onlinereader.source.model.BookSource
import com.onlinereader.source.model.BookSourceParser
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.hooks.ResponseSent
import io.ktor.server.http.content.staticFiles
import io.ktor.server.plugins.origin
import io.ktor.server.request.httpMethod
import io.ktor.server.request.receive
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.receiveMultipart
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondFile
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.sse.sse
import io.ktor.sse.ServerSentEvent
import io.ktor.util.AttributeKey
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.jvm.javaio.copyTo
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

private val AUTH_PRINCIPAL_ATTR = AttributeKey<AuthPrincipal>("OnlineReaderAuthPrincipal")
private val SEARCH_SLOT_RELEASED_ATTR = AttributeKey<AtomicBoolean>("OnlineReaderSearchSlotReleased")

private val apiJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

private val coverExtensions = listOf("jpg", "jpeg", "png", "webp", "gif", "avif")

private data class PatchSourceResult(
    val row: ResultRow?,
    val reEnabled: Boolean,
    val shouldResetHealth: Boolean,
    val prevScope: String?,
    val prevOwnerId: Long?,
)

internal data class OnlineBookContext(
    val bookId: Long,
    val bookUrl: String,
    val sourceRow: ResultRow,
    val parsedSource: BookSource?,
    val sourceEnabled: Boolean,
    val cacheScope: CacheScope,
    val cacheSourceKey: String,
)

fun Route.registerApiRoutes(services: AppServices) {
    val config = services.config
    val dbHandle = services.dbHandle
    val db = dbHandle.database
    val authService = services.authService
    val bookStorage = services.bookStorage
    val txtBookIndexService = services.txtBookIndexService
    val epubMetadataExtractor = services.epubMetadataExtractor

    suspend fun ApplicationCall.requireAuth(vararg allowedScopes: String): AuthPrincipal {
        val token = extractBearerToken(request.headers[HttpHeaders.Authorization])
            ?: throw AuthException(401, "Missing Bearer token")
        val principal = authService.authenticateToken(token)
        if (principal.isApiKey && allowedScopes.isNotEmpty() && !principal.hasAnyScope(*allowedScopes)) {
            throw AuthException(403, "API key lacks required scope")
        }
        return principal
    }

    suspend fun ApplicationCall.requireSessionAuth(): AuthPrincipal {
        val token = extractBearerToken(request.headers[HttpHeaders.Authorization])
            ?: throw AuthException(401, "Missing Bearer token")
        val principal = authService.authenticateToken(token)
        if (principal.isApiKey) {
            throw AuthException(403, "API keys are not permitted for this endpoint")
        }
        return principal
    }

    fun sourceToDto(row: ResultRow, isAdmin: Boolean): BookSourceDto {
        val idStr = row[BookSourcesTable.id].toString()
        val snap = services.sourceHealthTracker.snapshot(idStr)
        val hasLiveMetrics = snap.successCount > 0L || snap.failureCount > 0L || snap.failStreak > 0
        val scope = row[BookSourcesTable.scope]
        val maskedCheckError = if (scope == "PUBLIC" && !isAdmin) null else row[BookSourcesTable.lastCheckError]
        return BookSourceDto(
            id = row[BookSourcesTable.id],
            scope = scope,
            ownerId = row[BookSourcesTable.ownerId],
            sourceUrl = row[BookSourcesTable.sourceUrl],
            name = row[BookSourcesTable.name],
            groupName = row[BookSourcesTable.groupName],
            enabled = row[BookSourcesTable.enabled],
            healthScore = if (hasLiveMetrics) snap.healthScore else row[BookSourcesTable.healthScore],
            avgLatencyMs = if (hasLiveMetrics && snap.successCount > 0L) {
                snap.avgLatencyMs.toInt()
            } else {
                row[BookSourcesTable.avgLatencyMs]
            },
            failStreak = if (hasLiveMetrics) snap.failStreak else row[BookSourcesTable.failStreak],
            updatedAt = row[BookSourcesTable.updatedAt],
            lastCheckedAt = row[BookSourcesTable.lastCheckedAt],
            lastCheckStatus = row[BookSourcesTable.lastCheckStatus],
            lastCheckError = maskedCheckError,
            lastCheckLatencyMs = row[BookSourcesTable.lastCheckLatencyMs],
            consecutiveCheckFailures = row[BookSourcesTable.consecutiveCheckFailures],
            autoDisabledAt = row[BookSourcesTable.autoDisabledAt],
        )
    }

    suspend fun persistSourceHealth(sourceId: Long) {
        services.persistSourceHealthIfNeeded(sourceId)
    }

    suspend fun authorizeBookRow(bookId: Long, principal: AuthPrincipal): ResultRow {
        val row = dbQuery(db) {
            BooksTable.selectAll()
                .where { BooksTable.id eq bookId }
                .firstOrNull()
        } ?: throw AuthException(404, "Book not found")

        val type = row[BooksTable.type]
        val ownerId = row[BooksTable.ownerId]
        if (type == "LOCAL_TXT" || type == "LOCAL_EPUB") {
            if (ownerId != principal.userId) {
                throw AuthException(403, "Book belongs to another user")
            }
            return row
        }

        // ONLINE book access check
        if (ownerId != null && ownerId != principal.userId) {
            throw AuthException(403, "Book belongs to another user")
        }
        val sourceId = row[BooksTable.sourceId]
        if (sourceId != null) {
            val sourceRow = dbQuery(db) {
                BookSourcesTable.selectAll()
                    .where { BookSourcesTable.id eq sourceId }
                    .firstOrNull()
            } ?: throw AuthException(404, "Book source no longer exists")
            if (sourceRow[BookSourcesTable.scope] == "PRIVATE" && sourceRow[BookSourcesTable.ownerId] != principal.userId) {
                throw AuthException(403, "Book source belongs to another user")
            }
        }
        return row
    }

    suspend fun resolveOnlineBookContext(
        bookRow: ResultRow,
        principal: AuthPrincipal,
        requireEnabled: Boolean = true,
    ): OnlineBookContext {
        val bookId = bookRow[BooksTable.id]
        val bookUrl = bookRow[BooksTable.bookUrl]?.takeIf { it.isNotBlank() }
            ?: throw AuthException(400, "Online book is missing bookUrl")
        val sourceId = bookRow[BooksTable.sourceId]
            ?: throw AuthException(400, "Online book has no linked book source")
        val sourceRow = dbQuery(db) {
            BookSourcesTable.selectAll()
                .where { BookSourcesTable.id eq sourceId }
                .firstOrNull()
        } ?: throw AuthException(404, "Book source not found")

        val scopeStr = sourceRow[BookSourcesTable.scope]
        val sourceOwnerId = sourceRow[BookSourcesTable.ownerId]
        if (scopeStr == "PRIVATE" && sourceOwnerId != principal.userId) {
            throw AuthException(403, "Book source belongs to another user")
        }
        val sourceEnabled = sourceRow[BookSourcesTable.enabled]
        if (requireEnabled && !sourceEnabled) {
            throw AuthException(400, "Book source is disabled")
        }

        val parsed = if (requireEnabled || sourceEnabled) {
            try {
                BookSourceParser.parseSingle(sourceRow[BookSourcesTable.rawJson])
            } catch (_: Exception) {
                if (requireEnabled) {
                    throw AuthException(400, "Book source definition is invalid")
                }
                null
            }
        } else {
            null
        }
        val cacheScope = if (scopeStr == "PUBLIC") CacheScope.PUBLIC else CacheScope.PRIVATE
        val cacheSourceKey = "${sourceRow[BookSourcesTable.id]}:${sourceRow[BookSourcesTable.sourceHash].take(12)}"
        return OnlineBookContext(
            bookId = bookId,
            bookUrl = bookUrl,
            sourceRow = sourceRow,
            parsedSource = parsed,
            sourceEnabled = sourceEnabled,
            cacheScope = cacheScope,
            cacheSourceKey = cacheSourceKey,
        )
    }

    fun buildTocCacheKey(ctx: OnlineBookContext, userId: Long): String =
        ChapterCacheKey.tocKey(
            scope = ctx.cacheScope,
            sourceId = ctx.cacheSourceKey,
            bookKey = ctx.bookUrl,
            userId = if (ctx.cacheScope == CacheScope.PRIVATE) userId.toString() else null,
        )

    suspend fun loadOrFetchOnlineToc(ctx: OnlineBookContext, principal: AuthPrincipal): CachedToc {
        val tocKey = buildTocCacheKey(ctx, principal.userId)
        services.chapterCache.getToc(tocKey)?.let { return it }

        return services.tocSingleFlight.execute(tocKey) {
            services.chapterCache.getToc(tocKey)?.let { return@execute it }
            if (!ctx.sourceEnabled) {
                throw AuthException(400, "Book source is disabled")
            }
            val parsedSource = ctx.parsedSource
                ?: throw AuthException(400, "Book source definition is invalid")

            val started = System.currentTimeMillis()
            val sourceIdLong = ctx.sourceRow[BookSourcesTable.id]
            try {
                val (info, items) = withSourceRateLimit(parsedSource) {
                    runInterruptible(Dispatchers.IO) {
                        val userCtx = services.newUserSourceContext(
                            userId = principal.userId,
                            sourceId = sourceIdLong,
                            sourceUrl = ctx.sourceRow[BookSourcesTable.sourceUrl],
                        )
                        val bookInfo = if (parsedSource.ruleBookInfo != null) {
                            runCatching {
                                services.bookSourceRunner.getBookInfo(parsedSource, ctx.bookUrl, userCtx, services.httpFetcher)
                            }.getOrNull()
                        } else {
                            null
                        }
                        val tocUrl = bookInfo?.tocUrl?.takeIf { it.isNotBlank() } ?: ctx.bookUrl
                        val chapterItems = services.bookSourceRunner.getChapterList(
                            source = parsedSource,
                            tocUrl = tocUrl,
                            userCtx = userCtx,
                            fetcher = services.httpFetcher,
                        )
                        bookInfo to chapterItems
                    }
                }
                val latency = (System.currentTimeMillis() - started).coerceAtLeast(0L)
                services.sourceHealthTracker.recordSuccess(sourceIdLong.toString(), latency)
                persistSourceHealth(sourceIdLong)

                val safeCover = sanitizeHttpUrlOrNull(info?.coverUrl)
                val toc = CachedToc(
                    cacheKey = tocKey,
                    bookKey = ctx.bookUrl,
                    sourceId = ctx.cacheSourceKey,
                    title = info?.name?.takeIf { it.isNotBlank() },
                    author = info?.author?.takeIf { it.isNotBlank() },
                    coverUrl = safeCover,
                    intro = info?.intro?.takeIf { it.isNotBlank() },
                    chapters = items.mapIndexed { idx, item ->
                        CachedTocEntry(
                            index = idx,
                            title = item.title,
                            url = item.url,
                            isVolume = item.isVolume,
                        )
                    },
                    fetchedAt = System.currentTimeMillis(),
                )
                services.chapterCache.putToc(toc)

                // Refresh authoritative metadata from source (always overwrite all metadata for PUBLIC books).
                if (info != null) {
                    val isPublic = ctx.cacheScope == CacheScope.PUBLIC
                    dbQuery(db) {
                        BooksTable.update({ BooksTable.id eq ctx.bookId }) {
                            if (isPublic && info.name.isNotBlank()) it[name] = info.name.trim().take(255)
                            if (isPublic && info.author.isNotBlank()) it[author] = info.author.trim().take(255)
                            if (isPublic) {
                                it[intro] = info.intro.takeIf { s -> s.isNotBlank() }?.take(4_000)
                                it[coverUrl] = safeCover
                                it[latestChapter] = info.lastChapter?.takeIf { s -> s.isNotBlank() }?.take(255)
                            } else {
                                if (info.intro.isNotBlank()) it[intro] = info.intro.take(4_000)
                                if (safeCover != null) it[coverUrl] = safeCover
                                if (!info.lastChapter.isNullOrBlank()) it[latestChapter] = info.lastChapter!!.take(255)
                            }
                            it[updatedAt] = System.currentTimeMillis()
                        }
                    }
                }
                toc
            } catch (se: SsrfBlockedException) {
                throw se
            } catch (e: Exception) {
                SsrfGuard.unwrapSsrfException(e)?.let { throw it }
                val latency = (System.currentTimeMillis() - started).coerceAtLeast(0L)
                services.sourceHealthTracker.recordFailure(sourceIdLong.toString(), latency)
                persistSourceHealth(sourceIdLong)
                val hideDetail = ctx.cacheScope == CacheScope.PUBLIC && !principal.isAdmin
                throw AuthException(502, sanitizeUpstreamError(e, hideDetail, "Failed to fetch chapter list"))
            }
        }
    }

    fun buildChapterCacheKey(ctx: OnlineBookContext, chapterUrl: String, userId: Long): String =
        ChapterCacheKey.chapterKey(
            scope = ctx.cacheScope,
            sourceId = ctx.cacheSourceKey,
            bookKey = ctx.bookUrl,
            chapterUrl = chapterUrl,
            userId = if (ctx.cacheScope == CacheScope.PRIVATE) userId.toString() else null,
        )

    suspend fun fetchAndCacheOnlineChapter(
        ctx: OnlineBookContext,
        entry: CachedTocEntry,
        cacheKey: String,
        userId: Long,
        pinned: Boolean = false,
        pinOwner: String? = null,
    ): CachedChapter {
        if (!ctx.sourceEnabled) {
            throw AuthException(400, "Book source is disabled")
        }
        val parsedSource = ctx.parsedSource
            ?: throw AuthException(400, "Book source definition is invalid")
        val started = System.currentTimeMillis()
        val sourceIdLong = ctx.sourceRow[BookSourcesTable.id]
        try {
            val result = withSourceRateLimit(parsedSource) {
                runInterruptible(Dispatchers.IO) {
                    // Fresh UserSourceContext per (userId, sourceId) execution.
                    val userCtx = services.newUserSourceContext(
                        userId = userId,
                        sourceId = sourceIdLong,
                        sourceUrl = ctx.sourceRow[BookSourcesTable.sourceUrl],
                    )
                    services.bookSourceRunner.getChapterContent(
                        source = parsedSource,
                        chapterUrl = entry.url,
                        userCtx = userCtx,
                        fetcher = services.httpFetcher,
                        chapterTitle = entry.title,
                    )
                }
            }
            val latency = (System.currentTimeMillis() - started).coerceAtLeast(0L)
            services.sourceHealthTracker.recordSuccess(sourceIdLong.toString(), latency)
            persistSourceHealth(sourceIdLong)

            val cached = CachedChapter(
                cacheKey = cacheKey,
                title = result.title?.takeIf { it.isNotBlank() } ?: entry.title,
                content = result.content,
                fetchedAt = System.currentTimeMillis(),
            )
            val assessment = SuspiciousChapterDetector.assess(cached.content)
            val shouldCachePrimary = assessment.reason != SuspiciousChapterDetector.REASON_EMPTY_CONTENT &&
                assessment.reason != SuspiciousChapterDetector.REASON_PLACEHOLDER_TEXT
            if (shouldCachePrimary) {
                if (pinned) {
                    services.chapterCache.put(cached, pinned = true, pinOwner = pinOwner)
                } else {
                    services.chapterCache.put(cached)
                }
            }
            return cached
        } catch (se: SsrfBlockedException) {
            throw se
        } catch (e: Exception) {
            SsrfGuard.unwrapSsrfException(e)?.let { throw it }
            val latency = (System.currentTimeMillis() - started).coerceAtLeast(0L)
            services.sourceHealthTracker.recordFailure(sourceIdLong.toString(), latency)
            persistSourceHealth(sourceIdLong)
            throw e
        }
    }

    suspend fun loadAllTxtChapters(bookUuid: String, offsetParam: Int?, limitParam: Int?): List<TxtChapterMetaDto> =
        withContext(Dispatchers.IO) {
            if (offsetParam != null || limitParam != null) {
                val page = txtBookIndexService.listChaptersByBookId(
                    bookId = bookUuid,
                    offset = offsetParam ?: 0,
                    limit = limitParam ?: 100,
                )
                return@withContext page.chapters.map {
                    TxtChapterMetaDto(
                        index = it.index,
                        title = it.title,
                        startLine = 0,
                        endLine = 0,
                        byteStart = it.byteStart,
                        byteEnd = it.byteEnd,
                        charCount = it.charCount,
                    )
                }
            }

            val collected = mutableListOf<TxtChapterMetaDto>()
            var offset = 0
            while (true) {
                val page = txtBookIndexService.listChaptersByBookId(bookUuid, offset = offset, limit = 1_000)
                for (ch in page.chapters) {
                    collected.add(
                        TxtChapterMetaDto(
                            index = ch.index,
                            title = ch.title,
                            startLine = 0,
                            endLine = 0,
                            byteStart = ch.byteStart,
                            byteEnd = ch.byteEnd,
                            charCount = ch.charCount,
                        ),
                    )
                }
                offset += page.chapters.size
                if (page.chapters.isEmpty() || offset >= page.totalChapters) break
            }
            collected
        }

    suspend fun readTxtChapterOr404(bookUuid: String, idx: Int): TxtChapterContentResponse =
        withContext(Dispatchers.IO) {
            val index = txtBookIndexService.loadIndexByBookId(bookUuid)
            if (idx < 0 || idx >= index.chapters.size) {
                throw AuthException(404, "Chapter not found")
            }
            val ch = txtBookIndexService.readChapter(bookUuid, idx)
            val bodyContent = stripLeadingChapterHeading(ch.content, ch.title)
            TxtChapterContentResponse(
                index = ch.index,
                title = ch.title,
                content = bodyContent,
                paragraphs = splitPlainParagraphs(bodyContent),
                charCount = bodyContent.length,
                byteStart = ch.byteStart,
                byteEnd = ch.byteEnd,
            )
        }

    route("/api") {
        get("/health") {
            call.respond(
                HealthResponse(
                    status = "ok",
                    version = "0.1.0-SNAPSHOT",
                    dbType = dbHandle.dbType.name,
                    timestamp = System.currentTimeMillis(),
                ),
            )
        }

        route("/auth") {
            post("/register") {
                val clientIp = call.request.origin.remoteHost.ifBlank { "unknown" }
                if (!services.registerRateLimiter.tryAcquire(clientIp)) {
                    call.response.header(HttpHeaders.RetryAfter, "60")
                    throw AuthException(429, "Too many registration attempts; please retry later")
                }
                val req = call.receive<RegisterRequest>()
                call.respond(HttpStatusCode.Created, authService.register(req))
            }

            post("/login") {
                val clientIp = call.request.origin.remoteHost.ifBlank { "unknown" }
                if (!services.loginIpRateLimiter.tryAcquire(clientIp)) {
                    call.response.header(HttpHeaders.RetryAfter, "60")
                    throw AuthException(429, "Too many login attempts; please retry later")
                }
                val req = call.receive<LoginRequest>()
                val usernameKey = req.username.trim().lowercase().take(64)
                if (usernameKey.isNotEmpty() && !services.loginUserRateLimiter.tryAcquire(usernameKey)) {
                    call.response.header(HttpHeaders.RetryAfter, "60")
                    throw AuthException(429, "Too many login attempts; please retry later")
                }
                call.respond(authService.login(req))
            }

            get("/me") {
                val principal = call.requireAuth()
                val user = dbQuery(db) {
                    UsersTable.selectAll()
                        .where { UsersTable.id eq principal.userId }
                        .firstOrNull()
                } ?: throw AuthException(401, "User not found")
                call.respond(
                    UserProfile(
                        id = user[UsersTable.id],
                        username = user[UsersTable.username],
                        role = user[UsersTable.role],
                        quotaBytes = user[UsersTable.quotaBytes],
                    ),
                )
            }

            post("/password") {
                val principal = call.requireAuth()
                if (principal.isApiKey) {
                    throw AuthException(403, "API keys cannot change account password")
                }
                val bodyText = call.receiveTextBounded(AUTH_PASSWORD_MAX_BODY_BYTES)
                val req = apiJson.decodeFromString<ChangePasswordRequest>(bodyText)
                call.respond(authService.changePassword(principal.userId, req.currentPassword, req.newPassword))
            }
        }

        route("/admin") {
            get("/invites") {
                val principal = call.requireSessionAuth()
                call.respond(authService.listInviteCodes(principal))
            }

            post("/invites") {
                val principal = call.requireSessionAuth()
                val req = call.receive<CreateInviteRequest>()
                call.respond(HttpStatusCode.Created, authService.createInviteCode(principal, req))
            }

            delete("/invites/{code}") {
                val principal = call.requireSessionAuth()
                val code = call.parameters["code"] ?: throw AuthException(400, "Missing invite code")
                val deleted = authService.deleteInviteCode(principal, code)
                if (!deleted) {
                    call.respond(HttpStatusCode.NotFound, ErrorResponse("Invite code not found"))
                } else {
                    call.respond(HttpStatusCode.NoContent)
                }
            }
        }

        route("/sources") {
            val maxSourceEnvelopeBytes = config.maxImportPayloadBytes.toLong() * 2L + 64L * 1024L

            // Lists PUBLIC pool metadata + caller's own PRIVATE sources (never exposes rawJson in list)
            get {
                val principal = call.requireAuth("read", "sources:read")
                val sources = dbQuery(db) {
                    BookSourcesTable.selectAll()
                        .where {
                            (BookSourcesTable.scope eq "PUBLIC") or
                                ((BookSourcesTable.scope eq "PRIVATE") and (BookSourcesTable.ownerId eq principal.userId))
                        }
                        .map { sourceToDto(it, principal.isAdmin) }
                }
                call.respond(sources)
            }

            post {
                val principal = call.requireSessionAuth()
                val bodyText = call.receiveTextBounded(maxSourceEnvelopeBytes)
                val req = apiJson.decodeFromString<CreateSourceRequest>(bodyText)
                val scope = req.scope.uppercase()
                if (scope !in setOf("PUBLIC", "PRIVATE")) {
                    throw AuthException(400, "Scope must be PUBLIC or PRIVATE")
                }
                if (scope == "PUBLIC" && !principal.isAdmin) {
                    throw AuthException(403, "Only admins can manage PUBLIC book sources")
                }
                val trimmedName = req.name.trim()
                val trimmedUrl = req.sourceUrl.trim()
                if (trimmedName.isBlank() || trimmedUrl.isBlank()) {
                    throw AuthException(400, "Source name and sourceUrl are required")
                }
                validateSourceUrlSyntax(trimmedUrl)

                val rawBytes = req.rawJson.toByteArray(Charsets.UTF_8).size
                if (rawBytes > config.maxImportPayloadBytes) {
                    throw AuthException(400, "Source payload exceeds ${config.maxImportPayloadBytes} bytes")
                }
                val parsed = try {
                    BookSourceParser.parseSingle(req.rawJson)
                } catch (_: Exception) {
                    throw AuthException(400, "Invalid BookSource JSON definition")
                }
                if (parsed.bookSourceName.isBlank() || parsed.bookSourceUrl.isBlank()) {
                    throw AuthException(400, "BookSource rawJson requires non-blank bookSourceName and bookSourceUrl")
                }
                validateSourceUrlSyntax(parsed.bookSourceUrl.trim())

                val now = System.currentTimeMillis()
                val hash = parsed.computeHash()
                val ownerId = if (scope == "PUBLIC") null else principal.userId
                val cleanGroup = req.groupName?.trim()?.takeIf { it.isNotEmpty() }

                val id = try {
                    dbQuery(db, maxAttempts = 1) {
                        if (scope == "PRIVATE") {
                            val privateCount = BookSourcesTable.selectAll()
                                .where {
                                    (BookSourcesTable.scope eq "PRIVATE") and
                                        (BookSourcesTable.ownerId eq principal.userId)
                                }
                                .count()
                            if (privateCount >= MAX_PRIVATE_SOURCES_PER_USER) {
                                throw AuthException(400, "Maximum of $MAX_PRIVATE_SOURCES_PER_USER PRIVATE sources reached")
                            }
                        }
                        BookSourcesTable.insert {
                            it[BookSourcesTable.scope] = scope
                            it[BookSourcesTable.ownerId] = ownerId
                            it[BookSourcesTable.sourceUrl] = trimmedUrl
                            it[BookSourcesTable.name] = trimmedName
                            it[BookSourcesTable.groupName] = cleanGroup
                            it[BookSourcesTable.rawJson] = req.rawJson
                            it[BookSourcesTable.sourceHash] = hash
                            it[BookSourcesTable.enabled] = req.enabled
                            it[BookSourcesTable.updatedAt] = now
                        }[BookSourcesTable.id]
                    }
                } catch (e: Exception) {
                    if (isUniqueConstraintViolation(e)) {
                        throw AuthException(409, "Book source with this sourceUrl already exists in the selected scope")
                    }
                    throw e
                }
                services.invalidateSearchCachesForScope(scope, ownerId)

                call.respond(
                    HttpStatusCode.Created,
                    BookSourceDto(
                        id = id,
                        scope = scope,
                        ownerId = ownerId,
                        sourceUrl = trimmedUrl,
                        name = trimmedName,
                        groupName = cleanGroup,
                        enabled = req.enabled,
                        healthScore = 100.0,
                        avgLatencyMs = 0,
                        failStreak = 0,
                        updatedAt = now,
                    ),
                )
            }

            post("/import") {
                val principal = call.requireSessionAuth()
                val bodyText = call.receiveTextBounded(maxSourceEnvelopeBytes)
                val req = apiJson.decodeFromString<ImportSourcesRequest>(bodyText)
                val scope = req.scope.uppercase()
                if (scope !in setOf("PUBLIC", "PRIVATE")) {
                    throw AuthException(400, "Scope must be PUBLIC or PRIVATE")
                }
                if (scope == "PUBLIC" && !principal.isAdmin) {
                    throw AuthException(403, "Only admins can import PUBLIC book sources")
                }
                val rawBytes = req.rawJson.toByteArray(Charsets.UTF_8).size
                if (rawBytes > config.maxImportPayloadBytes) {
                    throw AuthException(400, "Import payload exceeds ${config.maxImportPayloadBytes} bytes")
                }
                val trimmed = req.rawJson.trim()
                if (trimmed.isEmpty()) {
                    throw AuthException(400, "Import JSON must not be empty")
                }

                val rawElements: List<String> = try {
                    when (val root = BookSourceParser.json.parseToJsonElement(trimmed)) {
                        is JsonArray -> root.map { it.toString() }
                        is JsonObject -> listOf(root.toString())
                        else -> throw AuthException(400, "Book source JSON must be an object or array")
                    }
                } catch (ae: AuthException) {
                    throw ae
                } catch (_: Exception) {
                    throw AuthException(400, "Invalid JSON syntax for book source import")
                }

                val ownerId = if (scope == "PUBLIC") null else principal.userId
                val existingUrls = dbQuery(db) {
                    BookSourcesTable.selectAll()
                        .where {
                            if (scope == "PUBLIC") {
                                BookSourcesTable.scope eq "PUBLIC"
                            } else {
                                (BookSourcesTable.scope eq "PRIVATE") and (BookSourcesTable.ownerId eq principal.userId)
                            }
                        }
                        .mapTo(mutableSetOf()) { it[BookSourcesTable.sourceUrl] }
                }
                var privateCount = if (scope == "PRIVATE") existingUrls.size.toLong() else 0L
                if (scope == "PRIVATE" && privateCount >= MAX_PRIVATE_SOURCES_PER_USER) {
                    throw AuthException(400, "Maximum of $MAX_PRIVATE_SOURCES_PER_USER PRIVATE sources reached")
                }

                val importedDtos = mutableListOf<BookSourceDto>()
                var skipped = 0
                var failed = 0
                val now = System.currentTimeMillis()

                for (elementJson in rawElements) {
                    val parsed = try {
                        BookSourceParser.parseSingle(elementJson)
                    } catch (_: Exception) {
                        failed++
                        continue
                    }

                    val name = parsed.bookSourceName.trim()
                    val sourceUrl = parsed.bookSourceUrl.trim()
                    if (name.isEmpty() || sourceUrl.isEmpty()) {
                        failed++
                        continue
                    }
                    try {
                        validateSourceUrlSyntax(sourceUrl)
                    } catch (_: Exception) {
                        failed++
                        continue
                    }
                    if (!existingUrls.add(sourceUrl)) {
                        skipped++
                        continue
                    }
                    if (scope == "PRIVATE" && privateCount >= MAX_PRIVATE_SOURCES_PER_USER) {
                        skipped++
                        continue
                    }

                    val cleanGroup = parsed.bookSourceGroup?.trim()?.takeIf { it.isNotEmpty() }
                    val hash = parsed.computeHash()
                    val id = try {
                        dbQuery(db, maxAttempts = 1) {
                            BookSourcesTable.insert {
                                it[BookSourcesTable.scope] = scope
                                it[BookSourcesTable.ownerId] = ownerId
                                it[BookSourcesTable.sourceUrl] = sourceUrl
                                it[BookSourcesTable.name] = name
                                it[BookSourcesTable.groupName] = cleanGroup
                                it[BookSourcesTable.rawJson] = elementJson
                                it[BookSourcesTable.sourceHash] = hash
                                it[BookSourcesTable.enabled] = parsed.enabled
                                it[BookSourcesTable.updatedAt] = now
                            }[BookSourcesTable.id]
                        }
                    } catch (e: Exception) {
                        if (isUniqueConstraintViolation(e)) {
                            skipped++
                            continue
                        }
                        throw e
                    }
                    if (scope == "PRIVATE") {
                        privateCount++
                    }

                    importedDtos.add(
                        BookSourceDto(
                            id = id,
                            scope = scope,
                            ownerId = ownerId,
                            sourceUrl = sourceUrl,
                            name = name,
                            groupName = cleanGroup,
                            enabled = parsed.enabled,
                            healthScore = 100.0,
                            avgLatencyMs = 0,
                            failStreak = 0,
                            updatedAt = now,
                        ),
                    )
                }
                if (importedDtos.isNotEmpty()) {
                    services.invalidateSearchCachesForScope(scope, ownerId)
                }

                call.respond(
                    HttpStatusCode.OK,
                    ImportSourcesResult(
                        imported = importedDtos.size,
                        skipped = skipped,
                        failed = failed,
                        sources = importedDtos,
                    ),
                )
            }

            registerSourceProbeRoutes(
                services = services,
                requireSessionAuth = { call -> call.requireSessionAuth() },
            )

            get("/{id}") {
                val principal = call.requireSessionAuth()
                val id = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid source id")
                val row = dbQuery(db) {
                    BookSourcesTable.selectAll()
                        .where { BookSourcesTable.id eq id }
                        .firstOrNull()
                } ?: throw AuthException(404, "Source not found")

                val scope = row[BookSourcesTable.scope]
                val ownerId = row[BookSourcesTable.ownerId]
                if (scope == "PUBLIC" && !principal.isAdmin) {
                    throw AuthException(403, "Admin role required to read raw PUBLIC source definition")
                }
                if (scope == "PRIVATE" && ownerId != principal.userId) {
                    throw AuthException(403, "Cannot access another user's PRIVATE source")
                }

                val dto = sourceToDto(row, principal.isAdmin)
                call.respond(
                    BookSourceDetailDto(
                        id = dto.id,
                        scope = dto.scope,
                        ownerId = dto.ownerId,
                        sourceUrl = dto.sourceUrl,
                        name = dto.name,
                        groupName = dto.groupName,
                        enabled = dto.enabled,
                        healthScore = dto.healthScore,
                        avgLatencyMs = dto.avgLatencyMs,
                        failStreak = dto.failStreak,
                        updatedAt = dto.updatedAt,
                        rawJson = row[BookSourcesTable.rawJson],
                        lastCheckedAt = dto.lastCheckedAt,
                        lastCheckStatus = dto.lastCheckStatus,
                        lastCheckError = dto.lastCheckError,
                        lastCheckLatencyMs = dto.lastCheckLatencyMs,
                        consecutiveCheckFailures = dto.consecutiveCheckFailures,
                        autoDisabledAt = dto.autoDisabledAt,
                    ),
                )
            }

            patch("/{id}") {
                val principal = call.requireSessionAuth()
                val id = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid source id")
                val bodyText = call.receiveTextBounded(maxSourceEnvelopeBytes)
                val patchObj = try {
                    apiJson.parseToJsonElement(bodyText).jsonObject
                } catch (_: Exception) {
                    throw AuthException(400, "Invalid JSON patch payload")
                }

                // Validate rawJson payload size & schema before entering DB write transaction (L-1).
                val patchedRawJsonParsed = if (patchObj.containsKey("rawJson")) {
                    val candidateRaw = (patchObj["rawJson"] as? JsonPrimitive)?.contentOrNull
                        ?: throw AuthException(400, "Invalid rawJson value")
                    if (candidateRaw.toByteArray(Charsets.UTF_8).size > config.maxImportPayloadBytes) {
                        throw AuthException(400, "Source payload exceeds ${config.maxImportPayloadBytes} bytes")
                    }
                    val parsed = try {
                        BookSourceParser.parseSingle(candidateRaw)
                    } catch (_: Exception) {
                        throw AuthException(400, "Invalid BookSource JSON definition")
                    }
                    if (parsed.bookSourceName.isBlank() || parsed.bookSourceUrl.isBlank()) {
                        throw AuthException(400, "BookSource rawJson requires non-blank bookSourceName and bookSourceUrl")
                    }
                    validateSourceUrlSyntax(parsed.bookSourceUrl.trim())
                    candidateRaw to parsed
                } else {
                    null
                }

                val patchResult = try {
                    dbQuery(db, maxAttempts = 1) {
                        val existing = BookSourcesTable.selectAll()
                            .where { BookSourcesTable.id eq id }
                            .firstOrNull() ?: return@dbQuery PatchSourceResult(null, false, false, null, null)

                        val currentScope = existing[BookSourcesTable.scope]
                        val currentOwner = existing[BookSourcesTable.ownerId]
                        if (currentScope == "PUBLIC" && !principal.isAdmin) {
                            throw AuthException(403, "Admin role required to modify PUBLIC sources")
                        }
                        if (currentScope == "PRIVATE" && currentOwner != principal.userId) {
                            throw AuthException(403, "Cannot modify another user's PRIVATE source")
                        }

                        val nextScope = if (patchObj.containsKey("scope")) {
                            val candidate = (patchObj["scope"] as? JsonPrimitive)?.contentOrNull?.uppercase()
                                ?: throw AuthException(400, "Invalid scope value")
                            if (candidate !in setOf("PUBLIC", "PRIVATE")) {
                                throw AuthException(400, "Scope must be PUBLIC or PRIVATE")
                            }
                            if (candidate == "PUBLIC" && !principal.isAdmin) {
                                throw AuthException(403, "Only admins can move sources to PUBLIC scope")
                            }
                            candidate
                        } else {
                            currentScope
                        }
                        val nextOwnerId = if (nextScope == "PUBLIC") null else (currentOwner ?: principal.userId)

                        val nextName = if (patchObj.containsKey("name")) {
                            (patchObj["name"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                                ?: throw AuthException(400, "Source name must not be blank")
                        } else {
                            existing[BookSourcesTable.name]
                        }

                        val nextUrl = if (patchObj.containsKey("sourceUrl")) {
                            val u = (patchObj["sourceUrl"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                                ?: throw AuthException(400, "sourceUrl must not be blank")
                            validateSourceUrlSyntax(u)
                            u
                        } else {
                            existing[BookSourcesTable.sourceUrl]
                        }

                        val nextGroup = if (patchObj.containsKey("groupName")) {
                            val elem = patchObj["groupName"]
                            if (elem is JsonNull) null
                            else (elem as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                        } else {
                            existing[BookSourcesTable.groupName]
                        }

                        val nextRawJson = patchedRawJsonParsed?.first ?: existing[BookSourcesTable.rawJson]

                        val nextEnabled = if (patchObj.containsKey("enabled")) {
                            (patchObj["enabled"] as? JsonPrimitive)?.booleanOrNull
                                ?: throw AuthException(400, "Invalid enabled boolean value")
                        } else {
                            existing[BookSourcesTable.enabled]
                        }

                        val definitionChanged = nextRawJson != existing[BookSourcesTable.rawJson] ||
                            nextUrl != existing[BookSourcesTable.sourceUrl]
                        val reEnabled = nextEnabled && !existing[BookSourcesTable.enabled]
                        val nextHash = if (definitionChanged) {
                            patchedRawJsonParsed?.second?.computeHash() ?: computeSourceHash(nextRawJson)
                        } else {
                            existing[BookSourcesTable.sourceHash]
                        }
                        val now = System.currentTimeMillis()

                        BookSourcesTable.update({ BookSourcesTable.id eq id }) {
                            it[scope] = nextScope
                            it[ownerId] = nextOwnerId
                            it[name] = nextName
                            it[sourceUrl] = nextUrl
                            it[groupName] = nextGroup
                            it[rawJson] = nextRawJson
                            it[sourceHash] = nextHash
                            it[enabled] = nextEnabled
                            if (definitionChanged || reEnabled) {
                                it[healthScore] = 100.0
                                it[failStreak] = 0
                            }
                            it[updatedAt] = now
                        }

                        val refreshed = BookSourcesTable.selectAll()
                            .where { BookSourcesTable.id eq id }
                            .first()
                        PatchSourceResult(
                            row = refreshed,
                            reEnabled = reEnabled,
                            shouldResetHealth = definitionChanged || reEnabled,
                            prevScope = currentScope,
                            prevOwnerId = currentOwner,
                        )
                    }
                } catch (e: Exception) {
                    if (isUniqueConstraintViolation(e)) {
                        throw AuthException(409, "Book source with this sourceUrl already exists in the selected scope")
                    }
                    throw e
                }
                val updatedRow = patchResult.row ?: throw AuthException(404, "Source not found")
                val finalRow = if (patchResult.reEnabled) {
                    withContext(Dispatchers.IO) {
                        services.sourceProbeRepo.resetProbeStateOnManualEnable(id)
                    }
                    dbQuery(db) {
                        BookSourcesTable.selectAll()
                            .where { BookSourcesTable.id eq id }
                            .first()
                    }
                } else {
                    updatedRow
                }
                if (patchResult.shouldResetHealth) {
                    services.sourceHealthTracker.reset(id.toString())
                    services.clearSourceHealthPersistState(id)
                }
                val nextScope = finalRow[BookSourcesTable.scope]
                val nextOwnerId = finalRow[BookSourcesTable.ownerId]
                if (patchResult.prevScope == "PUBLIC" || nextScope == "PUBLIC") {
                    services.invalidateSearchCachesForScope("PUBLIC", null)
                } else {
                    services.invalidateSearchCachesForScope("PRIVATE", patchResult.prevOwnerId ?: nextOwnerId)
                    if (nextOwnerId != null && nextOwnerId != patchResult.prevOwnerId) {
                        services.invalidateSearchCachesForScope("PRIVATE", nextOwnerId)
                    }
                }

                call.respond(sourceToDto(finalRow, principal.isAdmin))
            }

            delete("/{id}") {
                val principal = call.requireSessionAuth()
                val id = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid source id")

                val deletedScope = dbQuery(db) {
                    val row = BookSourcesTable.selectAll()
                        .where { BookSourcesTable.id eq id }
                        .firstOrNull() ?: return@dbQuery null
                    val scope = row[BookSourcesTable.scope]
                    val ownerId = row[BookSourcesTable.ownerId]
                    if (scope == "PUBLIC" && !principal.isAdmin) {
                        throw AuthException(403, "Admin role required to delete PUBLIC sources")
                    }
                    if (scope == "PRIVATE" && ownerId != principal.userId) {
                        throw AuthException(403, "Cannot delete another user's PRIVATE source")
                    }
                    // Clear FK references cleanly before deleting the source row (foreign_keys=ON)
                    UserSourceStateTable.deleteWhere { UserSourceStateTable.sourceId eq id }
                    BooksTable.update({ BooksTable.sourceId eq id }) {
                        it[sourceId] = null
                    }
                    val count = BookSourcesTable.deleteWhere { BookSourcesTable.id eq id }
                    if (count > 0) (scope to ownerId) else null
                }

                if (deletedScope == null) {
                    call.respond(HttpStatusCode.NotFound, ErrorResponse("Source not found"))
                } else {
                    services.sourceHealthTracker.reset(id.toString())
                    services.clearSourceHealthPersistState(id)
                    services.invalidateSearchCachesForScope(deletedScope.first, deletedScope.second)
                    call.respond(HttpStatusCode.NoContent)
                }
            }
        }

        // Live SSE streaming search backed by SearchFanoutScheduler + BookSourceRunner + SourceHealthTracker.
        // Strictly Bearer-header authenticated (no ?token= fallback, M-1) with per-user concurrency cap (M-5).
        route("/search/stream") {
            install(
                createRouteScopedPlugin("SearchStreamAuth") {
                    onCall { call ->
                        if (call.request.httpMethod != HttpMethod.Get) return@onCall
                        val principal = call.requireAuth("search")
                        if (!services.tryAcquireSearchSlot(principal.userId)) {
                            call.response.header(HttpHeaders.RetryAfter, "2")
                            throw AuthException(
                                429,
                                "Too many concurrent searches; please wait for an active search to finish",
                            )
                        }
                        call.attributes.put(AUTH_PRINCIPAL_ATTR, principal)
                        call.attributes.put(SEARCH_SLOT_RELEASED_ATTR, AtomicBoolean(false))
                    }
                    on(ResponseSent) { call ->
                        val principal = call.attributes.getOrNull(AUTH_PRINCIPAL_ATTR) ?: return@on
                        val released = call.attributes.getOrNull(SEARCH_SLOT_RELEASED_ATTR) ?: return@on
                        if (released.compareAndSet(false, true)) {
                            services.releaseSearchSlot(principal.userId)
                        }
                    }
                },
            )

            sse {
                val principal = call.attributes[AUTH_PRINCIPAL_ATTR]
                val released = call.attributes[SEARCH_SLOT_RELEASED_ATTR]
                try {

                val query = call.request.queryParameters["q"]?.trim().orEmpty()
                val normalizedKeyword = SearchResultCache.normalizeKeyword(query)
                if (normalizedKeyword == null || query.length > 200) {
                    send(
                        ServerSentEvent(
                            event = "error",
                            data = apiJson.encodeToString(ErrorResponse("Missing or invalid query parameter q")),
                        ),
                    )
                    return@sse
                }

                val offset = (call.request.queryParameters["offset"]?.toIntOrNull() ?: 0).coerceAtLeast(0)
                val limit = (call.request.queryParameters["limit"]?.toIntOrNull() ?: config.searchDefaultLimit)
                    .coerceIn(1, 200)
                val budgetMs = (call.request.queryParameters["budgetMs"]?.toLongOrNull() ?: config.searchDefaultBudgetMs)
                    .coerceIn(1_000L, 60_000L)

                val prioritizedIds = withContext(Dispatchers.IO) {
                    services.sourceProbeRepo.listPrioritizedEnabledSourceIds(
                        userId = principal.userId,
                        includePublic = true,
                        includePrivate = true,
                    )
                }

                val hasPrivateSources = dbQuery(db) {
                    !BookSourcesTable.select(BookSourcesTable.id)
                        .where {
                            (BookSourcesTable.enabled eq true) and
                                (BookSourcesTable.scope eq "PRIVATE") and
                                (BookSourcesTable.ownerId eq principal.userId)
                        }
                        .limit(1)
                        .empty()
                }

                val cacheEnabled = config.searchCacheTtlSeconds > 0L
                val cacheKey = if (hasPrivateSources) {
                    SearchResultCache.userScopedKey(principal.userId, normalizedKeyword, offset, limit)
                } else {
                    SearchResultCache.publicKey(normalizedKeyword, offset, limit)
                }

                val cachedBatch = if (cacheEnabled) services.searchResultCache.get(cacheKey) else null
                if (cachedBatch != null) {
                    send(
                        ServerSentEvent(
                            event = "status",
                            data = apiJson.encodeToString(
                                SearchStatusEventDto(
                                    query = query,
                                    activeSources = cachedBatch.totalSources,
                                    message = "Loaded ${cachedBatch.items.size} cached result(s)",
                                ),
                            ),
                        ),
                    )
                    if (cachedBatch.items.isNotEmpty()) {
                        send(
                            ServerSentEvent(
                                event = "result",
                                data = apiJson.encodeToString(cachedBatch.items),
                            ),
                        )
                    }
                    send(
                        ServerSentEvent(
                            event = "done",
                            data = apiJson.encodeToString(
                                SearchDoneEventDto(
                                    query = query,
                                    resultCount = cachedBatch.items.size,
                                    elapsedMs = cachedBatch.elapsedMs,
                                    totalSources = cachedBatch.totalSources,
                                    succeededSources = cachedBatch.succeededSources,
                                    failedSources = cachedBatch.failedSources,
                                    skippedSources = cachedBatch.skippedSources,
                                    poolTotal = cachedBatch.poolTotal,
                                    offset = cachedBatch.offset,
                                    remainingSources = cachedBatch.remainingSources,
                                    hasMore = cachedBatch.hasMore,
                                    nextOffset = cachedBatch.nextOffset,
                                    timedOutBudget = cachedBatch.timedOutBudget,
                                    cached = true,
                                ),
                            ),
                        ),
                    )
                    return@sse
                }

                if (prioritizedIds.isEmpty()) {
                    send(
                        ServerSentEvent(
                            event = "status",
                            data = apiJson.encodeToString(
                                SearchStatusEventDto(
                                    query = query,
                                    activeSources = 0,
                                    message = "No runnable enabled sources",
                                ),
                            ),
                        ),
                    )
                    send(
                        ServerSentEvent(
                            event = "done",
                            data = apiJson.encodeToString(
                                SearchDoneEventDto(
                                    query = query,
                                    resultCount = 0,
                                    elapsedMs = 0L,
                                    poolTotal = 0,
                                    offset = offset,
                                    remainingSources = 0,
                                    hasMore = false,
                                    nextOffset = null,
                                    timedOutBudget = false,
                                    cached = false,
                                ),
                            ),
                        ),
                    )
                    return@sse
                }

                // Prioritize lightweight IDs first so raw_json is only fetched for [offset, offset + limit).
                val reorderedTargets = services.sourceHealthTracker.prioritizeBy(
                    prioritizedIds.map { id ->
                        SearchSourceTarget(
                            sourceId = id.toString(),
                            sourceName = "Source #$id",
                            host = null, // rateLimiter is enforced per outbound request in CrawlerHttpFetcher
                            payload = id,
                        )
                    },
                ) { it.sourceId }
                val poolTotal = reorderedTargets.size
                val startIdx = offset.coerceAtMost(poolTotal)
                val endIdx = (startIdx.toLong() + limit.toLong()).coerceAtMost(poolTotal.toLong()).toInt()
                val batchIds = reorderedTargets.subList(startIdx, endIdx).map { it.payload }

                val batchRowsById = if (batchIds.isEmpty()) {
                    emptyMap()
                } else {
                    dbQuery(db) {
                        BookSourcesTable.selectAll()
                            .where {
                                (BookSourcesTable.id inList batchIds) and
                                    (BookSourcesTable.enabled eq true) and (
                                    (BookSourcesTable.scope eq "PUBLIC") or
                                        ((BookSourcesTable.scope eq "PRIVATE") and (BookSourcesTable.ownerId eq principal.userId))
                                    )
                            }
                            .associateBy { it[BookSourcesTable.id] }
                    }
                }

                val targets = reorderedTargets.map { target ->
                    val row = batchRowsById[target.payload]
                    if (row != null) target.copy(sourceName = row[BookSourcesTable.name]) else target
                }

                send(
                    ServerSentEvent(
                        event = "status",
                        data = apiJson.encodeToString(
                            SearchStatusEventDto(
                                query = query,
                                activeSources = batchIds.size,
                                message = if (batchIds.isEmpty()) {
                                    "No more enabled sources in range"
                                } else {
                                    "Searching ${batchIds.size} of $poolTotal sources"
                                },
                            ),
                        ),
                    ),
                )

                val collectedItems = mutableListOf<SearchResultDto>()
                services.searchScheduler.search(
                    sources = targets,
                    offset = offset,
                    limit = limit,
                    totalBudgetMs = budgetMs,
                ) { target ->
                    val sourceId = target.payload
                    val row = batchRowsById[sourceId] ?: dbQuery(db) {
                        BookSourcesTable.selectAll()
                            .where {
                                (BookSourcesTable.id eq sourceId) and
                                    (BookSourcesTable.enabled eq true) and (
                                    (BookSourcesTable.scope eq "PUBLIC") or
                                        ((BookSourcesTable.scope eq "PRIVATE") and (BookSourcesTable.ownerId eq principal.userId))
                                    )
                            }
                            .firstOrNull()
                    } ?: return@search emptyList()

                    val sourceScope = row[BookSourcesTable.scope]
                    val sourceName = row[BookSourcesTable.name]
                    val sourceUrl = row[BookSourcesTable.sourceUrl]
                    val parsed = BookSourceParser.parseSingle(row[BookSourcesTable.rawJson])

                    val rawResults = runInterruptible(Dispatchers.IO) {
                        // Fresh UserSourceContext per (userId, sourceId) search call.
                        val userCtx = services.newUserSourceContext(
                            userId = principal.userId,
                            sourceId = sourceId,
                            sourceUrl = sourceUrl,
                        )
                        services.bookSourceRunner.search(
                            source = parsed,
                            keyword = query,
                            page = 1,
                            userCtx = userCtx,
                            fetcher = services.httpFetcher,
                        )
                    }
                    rawResults.map { item ->
                        SearchResultDto(
                            sourceId = sourceId,
                            sourceName = sourceName,
                            sourceScope = sourceScope,
                            bookUrl = item.bookUrl,
                            name = item.name,
                            author = item.author,
                            coverUrl = sanitizeHttpUrlOrNull(item.coverUrl),
                            intro = item.intro,
                            latestChapter = item.lastChapter,
                            kind = item.kind,
                        )
                    }
                }.collect { event ->
                    when (event) {
                        is SearchSourceEvent.Result -> {
                            val sourceIdLong = event.sourceId.toLongOrNull()
                            val snap = services.sourceHealthTracker.snapshot(event.sourceId)
                            if (sourceIdLong != null) {
                                persistSourceHealth(sourceIdLong)
                            }
                            send(
                                ServerSentEvent(
                                    event = "status",
                                    data = apiJson.encodeToString(
                                        SearchStatusEventDto(
                                            query = query,
                                            sourceId = sourceIdLong,
                                            sourceName = event.sourceName,
                                            latencyMs = event.latencyMs,
                                            message = "Found ${event.items.size} result(s)",
                                        ),
                                    ),
                                ),
                            )
                            if (event.items.isNotEmpty()) {
                                val enriched = event.items.map {
                                    it.copy(latencyMs = event.latencyMs, healthScore = snap.healthScore)
                                }
                                collectedItems.addAll(enriched)
                                send(
                                    ServerSentEvent(
                                        event = "result",
                                        data = apiJson.encodeToString(enriched),
                                    ),
                                )
                            }
                        }

                        is SearchSourceEvent.Error -> {
                            val sourceIdLong = event.sourceId.toLongOrNull()
                            if (sourceIdLong != null) {
                                persistSourceHealth(sourceIdLong)
                            }
                            val targetScope = sourceIdLong?.let { batchRowsById[it]?.get(BookSourcesTable.scope) }
                            val hideDetail = (targetScope == null || targetScope == "PUBLIC") && !principal.isAdmin
                            send(
                                ServerSentEvent(
                                    event = "status",
                                    data = apiJson.encodeToString(
                                        SearchStatusEventDto(
                                            query = query,
                                            sourceId = sourceIdLong,
                                            sourceName = event.sourceName,
                                            latencyMs = event.latencyMs,
                                            error = if (hideDetail) {
                                                if (event.timedOut) "Source timed out" else "Source temporarily unavailable"
                                            } else {
                                                event.message.take(200)
                                            },
                                        ),
                                    ),
                                ),
                            )
                        }

                        is SearchSourceEvent.SkippedCircuitOpen -> {
                            send(
                                ServerSentEvent(
                                    event = "status",
                                    data = apiJson.encodeToString(
                                        SearchStatusEventDto(
                                            query = query,
                                            sourceId = event.sourceId.toLongOrNull(),
                                            sourceName = event.sourceName,
                                            error = "Skipped (circuit breaker open)",
                                        ),
                                    ),
                                ),
                            )
                        }

                        is SearchSourceEvent.Done -> {
                            if (cacheEnabled) {
                                val toCache = CachedSearchBatch(
                                    items = collectedItems,
                                    poolTotal = event.poolTotal,
                                    offset = event.offset,
                                    remainingSources = event.remainingSources,
                                    hasMore = event.hasMore,
                                    nextOffset = event.nextOffset,
                                    totalSources = event.totalSources,
                                    succeededSources = event.succeededSources,
                                    failedSources = event.failedSources,
                                    skippedSources = event.skippedSources,
                                    elapsedMs = event.elapsedMs,
                                    timedOutBudget = event.timedOutBudget,
                                    cachedAtMs = System.currentTimeMillis(),
                                )
                                if (!(toCache.timedOutBudget && toCache.succeededSources == 0) &&
                                    SearchResultCache.shouldCache(toCache)
                                ) {
                                    services.searchResultCache.put(cacheKey, toCache)
                                }
                            }
                            send(
                                ServerSentEvent(
                                    event = "done",
                                    data = apiJson.encodeToString(
                                        SearchDoneEventDto(
                                            query = query,
                                            resultCount = event.totalItems,
                                            elapsedMs = event.elapsedMs,
                                            totalSources = event.totalSources,
                                            succeededSources = event.succeededSources,
                                            failedSources = event.failedSources,
                                            skippedSources = event.skippedSources,
                                            poolTotal = event.poolTotal,
                                            offset = event.offset,
                                            remainingSources = event.remainingSources,
                                            hasMore = event.hasMore,
                                            nextOffset = event.nextOffset,
                                            timedOutBudget = event.timedOutBudget,
                                            cached = false,
                                        ),
                                    ),
                                ),
                            )
                        }
                    }
                }
                } finally {
                    if (released.compareAndSet(false, true)) {
                        services.releaseSearchSlot(principal.userId)
                    }
                }
            }
        }

        route("/bookshelf") {
            get {
                val principal = call.requireAuth("read", "bookshelf:read")
                val items = dbQuery(db) {
                    (BookshelfItemsTable innerJoin BooksTable)
                        .selectAll()
                        .where { BookshelfItemsTable.userId eq principal.userId }
                        .map { row ->
                            val type = row[BooksTable.type]
                            BookshelfItemDto(
                                bookId = row[BooksTable.id],
                                name = row[BooksTable.name],
                                author = row[BooksTable.author],
                                type = type,
                                groupName = row[BookshelfItemsTable.groupName],
                                progressChapterIdx = row[BookshelfItemsTable.progressChapterIdx],
                                progressCfi = row[BookshelfItemsTable.progressCfi],
                                progressPct = row[BookshelfItemsTable.progressPct],
                                progressTextPos = row[BookshelfItemsTable.progressTextPos],
                                lastReadAt = row[BookshelfItemsTable.lastReadAt],
                                hasUpdate = row[BookshelfItemsTable.hasUpdate],
                                // Leave coverUrl null for LOCAL_EPUB so frontend fetches /cover with Bearer auth.
                                coverUrl = if (type == "ONLINE") sanitizeHttpUrlOrNull(row[BooksTable.coverUrl]) else null,
                                latestChapter = row[BooksTable.latestChapter],
                                sourceId = row[BooksTable.sourceId],
                                intro = row[BooksTable.intro],
                            )
                        }
                }
                call.respond(items)
            }

            post {
                val principal = call.requireAuth("bookshelf:write")
                val req = call.receive<AddBookshelfRequest>()
                val now = System.currentTimeMillis()
                val groupName = req.groupName.trim().ifEmpty { "default" }.take(128)

                val item = dbQuery(db) {
                    val bookRow: ResultRow = if (req.bookId != null) {
                        val existing = BooksTable.selectAll()
                            .where { BooksTable.id eq req.bookId }
                            .firstOrNull() ?: throw AuthException(404, "Book not found")
                        val owner = existing[BooksTable.ownerId]
                        if (owner != null && owner != principal.userId) {
                            throw AuthException(403, "Book belongs to another user")
                        }
                        val srcId = existing[BooksTable.sourceId]
                        if (srcId != null) {
                            val src = BookSourcesTable.selectAll()
                                .where { BookSourcesTable.id eq srcId }
                                .firstOrNull() ?: throw AuthException(404, "Book source not found")
                            if (src[BookSourcesTable.scope] == "PRIVATE" && src[BookSourcesTable.ownerId] != principal.userId) {
                                throw AuthException(403, "Book source belongs to another user")
                            }
                        }
                        existing
                    } else {
                        val name = req.name.trim()
                        val sourceId = req.sourceId ?: throw AuthException(400, "sourceId is required for online books")
                        val bookUrl = req.bookUrl?.trim()?.takeIf { it.isNotEmpty() }
                            ?: throw AuthException(400, "bookUrl is required for online books")
                        if (name.isEmpty()) throw AuthException(400, "Book name is required")
                        validateSourceUrlSyntax(bookUrl)

                        val sourceRow = BookSourcesTable.selectAll()
                            .where { BookSourcesTable.id eq sourceId }
                            .firstOrNull() ?: throw AuthException(404, "Book source not found")
                        val sourceScope = sourceRow[BookSourcesTable.scope]
                        if (sourceScope == "PRIVATE" && sourceRow[BookSourcesTable.ownerId] != principal.userId) {
                            throw AuthException(403, "Book source belongs to another user")
                        }

                        val bookOwnerId = if (sourceScope == "PUBLIC") null else principal.userId
                        val existingBook = BooksTable.selectAll()
                            .where {
                                (BooksTable.type eq "ONLINE") and
                                    (BooksTable.sourceId eq sourceId) and
                                    (BooksTable.bookUrl eq bookUrl) and
                                    (if (bookOwnerId == null) BooksTable.ownerId.isNull() else BooksTable.ownerId eq bookOwnerId)
                            }
                            .firstOrNull()

                        if (existingBook != null) {
                            existingBook
                        } else {
                            // Avoid poisoning shared PUBLIC book rows with unverified caller-supplied coverUrl/intro.
                            val safeCover = if (bookOwnerId == null) null else sanitizeHttpUrlOrNull(req.coverUrl)
                            val safeIntro = if (bookOwnerId == null) null else req.intro?.take(4_000)
                            val insertedId = BooksTable.insert {
                                it[type] = "ONLINE"
                                it[ownerId] = bookOwnerId
                                it[BooksTable.sourceId] = sourceId
                                it[BooksTable.bookUrl] = bookUrl
                                it[BooksTable.name] = name.take(255)
                                it[author] = req.author.trim().take(255)
                                it[coverUrl] = safeCover
                                it[intro] = safeIntro
                                it[latestChapter] = req.latestChapter?.take(255)
                                it[updatedAt] = now
                            }[BooksTable.id]
                            BooksTable.selectAll().where { BooksTable.id eq insertedId }.first()
                        }
                    }

                    val targetBookId = bookRow[BooksTable.id]
                    val existingShelf = BookshelfItemsTable.selectAll()
                        .where {
                            (BookshelfItemsTable.userId eq principal.userId) and
                                (BookshelfItemsTable.bookId eq targetBookId)
                        }
                        .firstOrNull()

                    val shelfRow = if (existingShelf != null) {
                        existingShelf
                    } else {
                        BookshelfItemsTable.insert {
                            it[userId] = principal.userId
                            it[bookId] = targetBookId
                            it[BookshelfItemsTable.groupName] = groupName
                            it[lastReadAt] = now
                            it[lastSeenChapterCount] = bookRow[BooksTable.latestChapterCount]
                            it[hasUpdate] = false
                        }
                        BookshelfItemsTable.selectAll()
                            .where {
                                (BookshelfItemsTable.userId eq principal.userId) and
                                    (BookshelfItemsTable.bookId eq targetBookId)
                            }
                            .first()
                    }

                    val type = bookRow[BooksTable.type]
                    BookshelfItemDto(
                        bookId = targetBookId,
                        name = bookRow[BooksTable.name],
                        author = bookRow[BooksTable.author],
                        type = type,
                        groupName = shelfRow[BookshelfItemsTable.groupName],
                        progressChapterIdx = shelfRow[BookshelfItemsTable.progressChapterIdx],
                        progressCfi = shelfRow[BookshelfItemsTable.progressCfi],
                        progressPct = shelfRow[BookshelfItemsTable.progressPct],
                        progressTextPos = shelfRow[BookshelfItemsTable.progressTextPos],
                        lastReadAt = shelfRow[BookshelfItemsTable.lastReadAt],
                        hasUpdate = shelfRow[BookshelfItemsTable.hasUpdate],
                        coverUrl = if (type == "ONLINE") sanitizeHttpUrlOrNull(bookRow[BooksTable.coverUrl]) else null,
                        latestChapter = bookRow[BooksTable.latestChapter],
                        sourceId = bookRow[BooksTable.sourceId],
                        intro = bookRow[BooksTable.intro],
                    )
                }

                call.respond(HttpStatusCode.Created, item)
            }

            delete("/{bookId}") {
                val principal = call.requireAuth("bookshelf:write")
                val bookId = call.parameters["bookId"]?.toLongOrNull() ?: throw AuthException(400, "Invalid bookId")
                val deleted = dbQuery(db) {
                    BookshelfItemsTable.deleteWhere {
                        (BookshelfItemsTable.userId eq principal.userId) and
                            (BookshelfItemsTable.bookId eq bookId)
                    }
                }
                if (deleted <= 0) {
                    call.respond(HttpStatusCode.NotFound, ErrorResponse("Bookshelf item not found"))
                } else {
                    call.respond(HttpStatusCode.NoContent)
                }
            }

            post("/progress") {
                val principal = call.requireAuth("bookshelf:write")
                val req = call.receive<UpdateProgressRequest>()
                authorizeBookRow(req.bookId, principal)
                val now = System.currentTimeMillis()
                dbQuery(db) {
                    val updated = BookshelfItemsTable.update({
                        (BookshelfItemsTable.userId eq principal.userId) and
                            (BookshelfItemsTable.bookId eq req.bookId)
                    }) {
                        it[progressChapterIdx] = req.chapterIdx.coerceAtLeast(0)
                        it[progressCfi] = req.cfi?.take(512)
                        it[progressPct] = req.pct.coerceIn(0.0, 100.0)
                        it[progressTextPos] = req.textPos.coerceAtLeast(0)
                        it[lastReadAt] = now
                    }
                    if (updated == 0) {
                        BookshelfItemsTable.insert {
                            it[userId] = principal.userId
                            it[bookId] = req.bookId
                            it[progressChapterIdx] = req.chapterIdx.coerceAtLeast(0)
                            it[progressCfi] = req.cfi?.take(512)
                            it[progressPct] = req.pct.coerceIn(0.0, 100.0)
                            it[progressTextPos] = req.textPos.coerceAtLeast(0)
                            it[lastReadAt] = now
                        }
                    }
                }
                call.respond(HttpStatusCode.NoContent)
            }
        }

        route("/books") {
            get("/{id}") {
                val principal = call.requireAuth("read", "books:read")
                val id = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid book id")
                val row = authorizeBookRow(id, principal)
                val type = row[BooksTable.type]
                val chapterCount: Int? = when (type) {
                    "LOCAL_TXT" -> row[BooksTable.filePath]?.substringBefore('.')?.let { uuid ->
                        withContext(Dispatchers.IO) {
                            runCatching { txtBookIndexService.loadIndexByBookId(uuid).chapters.size }.getOrNull()
                        }
                    }
                    "ONLINE" -> runCatching {
                        val ctx = resolveOnlineBookContext(row, principal, requireEnabled = false)
                        val tocKey = buildTocCacheKey(ctx, principal.userId)
                        services.chapterCache.getToc(tocKey)?.chapters?.size
                    }.getOrNull()
                    else -> null
                }

                call.respond(
                    BookDetailDto(
                        id = row[BooksTable.id],
                        type = type,
                        name = row[BooksTable.name],
                        author = row[BooksTable.author],
                        sourceId = row[BooksTable.sourceId],
                        bookUrl = if (type == "ONLINE" && (row[BooksTable.ownerId] == principal.userId || principal.isAdmin)) {
                            row[BooksTable.bookUrl]
                        } else {
                            null
                        },
                        coverUrl = if (type == "ONLINE") sanitizeHttpUrlOrNull(row[BooksTable.coverUrl]) else null,
                        intro = row[BooksTable.intro],
                        latestChapter = row[BooksTable.latestChapter],
                        chapterCount = chapterCount,
                        updatedAt = row[BooksTable.updatedAt],
                    ),
                )
            }

            get("/{id}/chapters") {
                val principal = call.requireAuth("read", "books:read")
                val id = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid book id")
                val row = authorizeBookRow(id, principal)
                val type = row[BooksTable.type]

                when (type) {
                    "LOCAL_TXT" -> {
                        val stored = row[BooksTable.filePath] ?: throw AuthException(404, "Book file missing")
                        val uuid = stored.substringBefore('.')
                        val chapters = loadAllTxtChapters(uuid, offsetParam = null, limitParam = null)
                        call.respond(
                            chapters.map {
                                ChapterMetaDto(
                                    index = it.index,
                                    title = it.title,
                                    startLine = 0,
                                    endLine = 0,
                                    isVip = false,
                                )
                            },
                        )
                    }

                    "ONLINE" -> {
                        val ctx = resolveOnlineBookContext(row, principal, requireEnabled = false)
                        val toc = loadOrFetchOnlineToc(ctx, principal)
                        dbQuery(db) {
                            BookshelfItemsTable.update({
                                (BookshelfItemsTable.userId eq principal.userId) and
                                    (BookshelfItemsTable.bookId eq ctx.bookId)
                            }) {
                                it[lastSeenChapterCount] = toc.chapters.size
                                it[hasUpdate] = false
                            }
                        }
                        val exposeUrl = ctx.cacheScope == CacheScope.PRIVATE || principal.isAdmin
                        call.respond(
                            toc.chapters.map { entry ->
                                ChapterMetaDto(
                                    index = entry.index,
                                    title = entry.title,
                                    url = if (exposeUrl) entry.url else null,
                                    isVip = false,
                                )
                            },
                        )
                    }

                    else -> throw AuthException(400, "Chapters endpoint is not supported for $type books")
                }
            }

            get("/{id}/chapters/{idx}") {
                val principal = call.requireAuth("read", "books:read")
                val id = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid book id")
                val idx = call.parameters["idx"]?.toIntOrNull() ?: throw AuthException(400, "Invalid chapter index")
                if (idx < 0) throw AuthException(400, "Chapter index must be non-negative")
                val row = authorizeBookRow(id, principal)
                val type = row[BooksTable.type]

                when (type) {
                    "LOCAL_TXT" -> {
                        val stored = row[BooksTable.filePath] ?: throw AuthException(404, "Book file missing")
                        val uuid = stored.substringBefore('.')
                        val ch = readTxtChapterOr404(uuid, idx)
                        call.respond(
                            ChapterContentDto(
                                index = ch.index,
                                title = ch.title,
                                content = ch.content,
                                paragraphs = ch.paragraphs,
                                sourceName = "Local TXT",
                                cached = false,
                            ),
                        )
                    }

                    "ONLINE" -> {
                        val fallbackParam = call.request.queryParameters["fallback"]?.trim()?.lowercase()
                        val allowFallback = fallbackParam != "false" && fallbackParam != "0"

                        val ctx = resolveOnlineBookContext(row, principal, requireEnabled = false)
                        val toc = loadOrFetchOnlineToc(ctx, principal)
                        val entry = toc.chapters.getOrNull(idx)
                            ?: throw AuthException(404, "Chapter not found")
                        if (entry.isVolume || entry.url.isBlank()) {
                            throw AuthException(400, "Volume header entry has no readable chapter content")
                        }
                        val cacheKey = buildChapterCacheKey(ctx, entry.url, principal.userId)
                        val primarySourceName = ctx.sourceRow[BookSourcesTable.name]
                        val bookTitle = toc.title?.takeIf { it.isNotBlank() } ?: row[BooksTable.name]
                        val bookAuthor = toc.author?.takeIf { it.isNotBlank() } ?: row[BooksTable.author]
                        val readableTargetIndex = toc.chapters.take(entry.index).count { !it.isVolume && it.url.isNotBlank() }

                        var servedFromCache = true
                        var primaryError: Exception? = null
                        val cachedChapter = services.chapterCache.get(cacheKey, allowExpiredIfPinned = true) ?: run {
                            if (!ctx.sourceEnabled) {
                                throw AuthException(400, "Book source is disabled")
                            }
                            servedFromCache = false
                            try {
                                services.chapterSingleFlight.execute(cacheKey) {
                                    services.chapterCache.get(cacheKey, allowExpiredIfPinned = true)?.let {
                                        servedFromCache = true
                                        return@execute it
                                    }
                                    fetchAndCacheOnlineChapter(ctx, entry, cacheKey, principal.userId)
                                }
                            } catch (se: SsrfBlockedException) {
                                throw se
                            } catch (e: AuthException) {
                                throw e
                            } catch (e: Exception) {
                                SsrfGuard.unwrapSsrfException(e)?.let { throw it }
                                primaryError = e
                                null
                            }
                        }

                        if (cachedChapter == null) {
                            val err = primaryError!!
                            if (allowFallback) {
                                val resolved = resolveChapterFallback(
                                    services = services,
                                    principal = principal,
                                    ctx = ctx,
                                    bookName = bookTitle,
                                    bookAuthor = bookAuthor,
                                    entry = entry,
                                    readableTargetIndex = readableTargetIndex,
                                    primaryOutcome = PrimaryChapterOutcome.Failure(
                                        error = err.message ?: "primary_failed",
                                        errorCode = err.javaClass.simpleName,
                                    ),
                                    alreadyHoldsSearchSlot = false,
                                )
                                if (resolved != null && resolved.fallbackUsed) {
                                    call.respond(
                                        ChapterContentDto(
                                            index = entry.index,
                                            title = resolved.title.ifBlank { entry.title },
                                            content = resolved.content,
                                            paragraphs = splitPlainParagraphs(resolved.content),
                                            sourceName = resolved.resolvedSourceName,
                                            cached = false,
                                            fallbackUsed = true,
                                            fallbackSourceName = resolved.resolvedSourceName,
                                            fallbackReason = resolved.reason,
                                            originalSourceName = primarySourceName,
                                        ),
                                    )
                                    return@get
                                }
                            }
                            val hideDetail = ctx.cacheScope == CacheScope.PUBLIC && !principal.isAdmin
                            throw AuthException(502, sanitizeUpstreamError(err, hideDetail, "Failed to fetch chapter"))
                        }

                        // Asynchronous background prefetch for next readable chapters (skipping volume/blank-URL headers, M-6).
                        // persistResult = false avoids double L2 writes because fetchAndCacheOnlineChapter already writes cache (M-9/L-9).
                        if (ctx.sourceEnabled && config.prefetchAhead > 0) {
                            val prefetchIndices = toc.chapters
                                .asSequence()
                                .drop(idx + 1)
                                .filter { !it.isVolume && it.url.isNotBlank() }
                                .take(config.prefetchAhead)
                                .map { it.index }
                                .toList()
                            if (prefetchIndices.isNotEmpty()) {
                                services.chapterPrefetcher.prefetch(
                                    bookKey = "${ctx.cacheSourceKey}:${ctx.bookUrl}",
                                    chapterIndices = prefetchIndices,
                                    loader = { targetIdx ->
                                        val targetEntry = toc.chapters[targetIdx]
                                        val targetKey = buildChapterCacheKey(ctx, targetEntry.url, principal.userId)
                                        fetchAndCacheOnlineChapter(ctx, targetEntry, targetKey, principal.userId)
                                    },
                                    keyBuilder = { _, targetIdx ->
                                        val targetEntry = toc.chapters[targetIdx]
                                        buildChapterCacheKey(ctx, targetEntry.url, principal.userId)
                                    },
                                    persistResult = false,
                                )
                            }
                        }

                        val primaryTitle = cachedChapter.title.ifBlank { entry.title }
                        if (ctx.sourceEnabled && allowFallback && SuspiciousChapterDetector.assess(cachedChapter.content).isSuspicious) {
                            val resolved = resolveChapterFallback(
                                services = services,
                                principal = principal,
                                ctx = ctx,
                                bookName = bookTitle,
                                bookAuthor = bookAuthor,
                                entry = entry,
                                readableTargetIndex = readableTargetIndex,
                                primaryOutcome = PrimaryChapterOutcome.Success(
                                    content = cachedChapter.content,
                                    title = primaryTitle,
                                ),
                                alreadyHoldsSearchSlot = false,
                            )
                            if (resolved != null && resolved.fallbackUsed) {
                                call.respond(
                                    ChapterContentDto(
                                        index = entry.index,
                                        title = resolved.title.ifBlank { entry.title },
                                        content = resolved.content,
                                        paragraphs = splitPlainParagraphs(resolved.content),
                                        sourceName = resolved.resolvedSourceName,
                                        cached = false,
                                        fallbackUsed = true,
                                        fallbackSourceName = resolved.resolvedSourceName,
                                        fallbackReason = resolved.reason,
                                        originalSourceName = primarySourceName,
                                    ),
                                )
                                return@get
                            }
                        }

                        call.respond(
                            ChapterContentDto(
                                index = entry.index,
                                title = primaryTitle,
                                content = cachedChapter.content,
                                paragraphs = splitPlainParagraphs(cachedChapter.content),
                                sourceName = primarySourceName,
                                cached = servedFromCache,
                            ),
                        )
                    }

                    else -> throw AuthException(400, "Chapter reading endpoint is not supported for $type books")
                }
            }

            get("/{id}/bookmarks") {
                val principal = call.requireAuth("read", "books:read")
                val bookId = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid book id")
                authorizeBookRow(bookId, principal)
                val bookmarks = dbQuery(db) {
                    UserBookmarksTable.selectAll()
                        .where {
                            (UserBookmarksTable.userId eq principal.userId) and
                                (UserBookmarksTable.bookId eq bookId)
                        }
                        .orderBy(UserBookmarksTable.createdAt to SortOrder.DESC)
                        .map { row ->
                            BookmarkDto(
                                id = row[UserBookmarksTable.id],
                                bookId = row[UserBookmarksTable.bookId],
                                chapterIdx = row[UserBookmarksTable.chapterIdx],
                                locator = row[UserBookmarksTable.locator],
                                excerpt = row[UserBookmarksTable.excerpt],
                                note = row[UserBookmarksTable.note],
                                createdAt = row[UserBookmarksTable.createdAt],
                            )
                        }
                }
                call.respond(bookmarks)
            }

            post("/{id}/bookmarks") {
                val principal = call.requireAuth("bookshelf:write")
                val bookId = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid book id")
                authorizeBookRow(bookId, principal)
                val req = call.receive<CreateBookmarkRequest>()
                val locator = req.locator.trim()
                if (req.chapterIdx < 0) throw AuthException(400, "chapterIdx must be non-negative")
                if (locator.isEmpty() || locator.length > 512) {
                    throw AuthException(400, "locator must be 1..512 characters")
                }
                val excerpt = req.excerpt?.take(2_000)
                val note = req.note?.take(2_000)
                val now = System.currentTimeMillis()

                val id = dbQuery(db) {
                    UserBookmarksTable.insert {
                        it[userId] = principal.userId
                        it[UserBookmarksTable.bookId] = bookId
                        it[chapterIdx] = req.chapterIdx
                        it[UserBookmarksTable.locator] = locator
                        it[UserBookmarksTable.excerpt] = excerpt
                        it[UserBookmarksTable.note] = note
                        it[createdAt] = now
                    }[UserBookmarksTable.id]
                }

                call.respond(
                    HttpStatusCode.Created,
                    BookmarkDto(
                        id = id,
                        bookId = bookId,
                        chapterIdx = req.chapterIdx,
                        locator = locator,
                        excerpt = excerpt,
                        note = note,
                        createdAt = now,
                    ),
                )
            }
        }

        delete("/bookmarks/{id}") {
            val principal = call.requireAuth("bookshelf:write")
            val bookmarkId = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid bookmark id")
            val deleted = dbQuery(db) {
                val existing = UserBookmarksTable.selectAll()
                    .where { UserBookmarksTable.id eq bookmarkId }
                    .firstOrNull() ?: return@dbQuery -1
                if (existing[UserBookmarksTable.userId] != principal.userId) {
                    throw AuthException(403, "Cannot delete another user's bookmark")
                }
                UserBookmarksTable.deleteWhere { UserBookmarksTable.id eq bookmarkId }
            }
            if (deleted <= 0) {
                call.respond(HttpStatusCode.NotFound, ErrorResponse("Bookmark not found"))
            } else {
                call.respond(HttpStatusCode.NoContent)
            }
        }

        route("/local-books") {
            get {
                val principal = call.requireAuth("read", "books:read")
                val list = dbQuery(db) {
                    BooksTable.selectAll()
                        .where {
                            (BooksTable.ownerId eq principal.userId) and
                                ((BooksTable.type eq "LOCAL_TXT") or (BooksTable.type eq "LOCAL_EPUB"))
                        }
                        .map { row ->
                            LocalBookDto(
                                id = row[BooksTable.id],
                                type = row[BooksTable.type],
                                name = row[BooksTable.name],
                                author = row[BooksTable.author],
                                fileSize = row[BooksTable.fileSize],
                                updatedAt = row[BooksTable.updatedAt],
                                coverUrl = null,
                            )
                        }
                }
                call.respond(list)
            }

            post("/upload") {
                val principal = call.requireSessionAuth()

                val (quotaBytes, usedBytes) = dbQuery(db) {
                    val user = UsersTable.selectAll()
                        .where { UsersTable.id eq principal.userId }
                        .firstOrNull() ?: throw AuthException(401, "User not found")
                    val used = BooksTable.selectAll()
                        .where {
                            (BooksTable.ownerId eq principal.userId) and
                                ((BooksTable.type eq "LOCAL_TXT") or (BooksTable.type eq "LOCAL_EPUB"))
                        }
                        .sumOf { it[BooksTable.fileSize] }
                    user[UsersTable.quotaBytes] to used
                }

                // Reject immediately before reading multipart or staging any file on disk (M-2).
                if (usedBytes >= quotaBytes) {
                    throw QuotaExceededException(usedBytes = usedBytes, incomingBytes = 1L, maxQuotaBytes = quotaBytes)
                }
                val remainingQuota = quotaBytes - usedBytes
                val maxAllowedBytes = minOf(config.maxUploadBytes, remainingQuota)

                val multipart = call.receiveMultipart(formFieldLimit = UPLOAD_FORM_FIELD_LIMIT_BYTES)

                var originalName: String? = null
                var titleOverride: String? = null
                var tempFile: Path? = null
                var receivedFile = false
                val bookUuid = bookStorage.allocateBookId()

                try {
                    try {
                        multipart.forEachPart { part ->
                            try {
                                when (part) {
                                    is PartData.FormItem -> {
                                        if (part.name == "title") titleOverride = part.value.trim().takeIf { it.isNotEmpty() }
                                    }

                                    is PartData.FileItem -> {
                                        if (!receivedFile) {
                                            originalName = part.originalFileName ?: "upload"
                                            val staged = withContext(Dispatchers.IO) {
                                                bookStorage.createStagingTempFile("upload-")
                                            }
                                            tempFile = staged
                                            val copied = withContext(Dispatchers.IO) {
                                                Files.newOutputStream(staged).use { out ->
                                                    part.provider().copyTo(out, limit = maxAllowedBytes + 1L)
                                                }
                                            }
                                            if (copied > maxAllowedBytes) {
                                                if (copied > config.maxUploadBytes) {
                                                    throw BookValidationException(
                                                        "File exceeds upload limit of ${config.maxUploadBytes} bytes",
                                                    )
                                                }
                                                throw QuotaExceededException(
                                                    usedBytes = usedBytes,
                                                    incomingBytes = copied,
                                                    maxQuotaBytes = quotaBytes,
                                                )
                                            }
                                            receivedFile = true
                                        }
                                    }

                                    else -> Unit
                                }
                            } finally {
                                part.release()
                            }
                        }
                    } catch (ioe: java.io.IOException) {
                        if (ioe.message?.contains("formFieldLimit", ignoreCase = true) == true) {
                            throw BookValidationException(
                                "Multipart form field exceeds limit of $UPLOAD_FORM_FIELD_LIMIT_BYTES bytes",
                            )
                        }
                        throw ioe
                    }

                    val safeOriginal = originalName
                    val stagedFile = tempFile
                    if (!receivedFile || safeOriginal == null || stagedFile == null) {
                        throw BookValidationException("No file uploaded")
                    }
                    val uploadSize = withContext(Dispatchers.IO) { Files.size(stagedFile) }
                    if (uploadSize <= 0L) {
                        throw BookValidationException("Uploaded file is empty")
                    }
                    bookStorage.checkUserQuota(usedBytes, uploadSize, quotaBytes)

                    val ext = safeOriginal.substringAfterLast('.', "").lowercase()
                    val now = System.currentTimeMillis()

                    val resultDto: LocalBookDto = when (ext) {
                        "txt" -> {
                            val ingest = withContext(Dispatchers.IO) {
                                txtBookIndexService.ingestTxtFromFile(
                                    rawTempFile = stagedFile,
                                    originalFilename = safeOriginal,
                                    maxBytes = config.maxUploadBytes,
                                    bookId = bookUuid,
                                    usedBytes = usedBytes,
                                    maxQuotaBytes = quotaBytes,
                                    deleteSourceOnFinish = true,
                                )
                            }
                            val displayName = (titleOverride ?: ingest.inferredTitle.trim())
                                .ifBlank { safeOriginal.substringBeforeLast('.') }
                                .take(200)
                            val authorName = ingest.inferredAuthor.orEmpty().take(255)
                            val chapterLabel = "${ingest.chapterCount} 章"

                            try {
                                val dbId = dbQuery(db) {
                                    // Re-check quota inside the insert transaction to prevent concurrent upload bypass (M-2).
                                    val latestUser = UsersTable.selectAll()
                                        .where { UsersTable.id eq principal.userId }
                                        .firstOrNull() ?: throw AuthException(401, "User not found")
                                    val latestUsed = BooksTable.selectAll()
                                        .where {
                                            (BooksTable.ownerId eq principal.userId) and
                                                ((BooksTable.type eq "LOCAL_TXT") or (BooksTable.type eq "LOCAL_EPUB"))
                                        }
                                        .sumOf { it[BooksTable.fileSize] }
                                    bookStorage.checkUserQuota(
                                        latestUsed,
                                        ingest.fileSizeBytes,
                                        latestUser[UsersTable.quotaBytes],
                                    )

                                    val id = BooksTable.insert {
                                        it[type] = "LOCAL_TXT"
                                        it[ownerId] = principal.userId
                                        it[name] = displayName
                                        it[author] = authorName
                                        it[filePath] = ingest.storedFilename
                                        it[fileHash] = ingest.normalizedSha256
                                        it[fileSize] = ingest.fileSizeBytes
                                        it[latestChapter] = chapterLabel
                                        it[updatedAt] = now
                                    }[BooksTable.id]

                                    BookshelfItemsTable.insert {
                                        it[userId] = principal.userId
                                        it[bookId] = id
                                        it[lastReadAt] = now
                                    }
                                    id
                                }
                                LocalBookDto(
                                    id = dbId,
                                    type = "LOCAL_TXT",
                                    name = displayName,
                                    author = authorName,
                                    fileSize = ingest.fileSizeBytes,
                                    updatedAt = now,
                                    coverUrl = null,
                                )
                            } catch (t: Throwable) {
                                withContext(Dispatchers.IO) {
                                    try {
                                        bookStorage.deleteBookById(bookUuid)
                                    } catch (_: Throwable) {
                                    }
                                }
                                throw t
                            }
                        }

                        "epub" -> {
                            val inspection = withContext(Dispatchers.IO) {
                                epubMetadataExtractor.validateAndExtract(safeOriginal, stagedFile)
                            }
                            val meta = inspection.metadata
                            val stored = withContext(Dispatchers.IO) {
                                bookStorage.storeValidatedTempFile(stagedFile, "epub", bookUuid)
                            }
                            val cover = meta.coverImage
                            if (cover != null) {
                                try {
                                    withContext(Dispatchers.IO) {
                                        bookStorage.storeCoverBytes(
                                            bookId = bookUuid,
                                            extension = cover.extension,
                                            bytes = cover.bytes,
                                            maxCoverBytes = config.maxCoverBytes,
                                        )
                                    }
                                } catch (t: Throwable) {
                                    withContext(Dispatchers.IO) {
                                        try {
                                            bookStorage.deleteBookById(bookUuid)
                                        } catch (_: Throwable) {
                                        }
                                    }
                                    throw t
                                }
                            }
                            val displayName = (titleOverride ?: meta.title?.trim().orEmpty())
                                .ifBlank { safeOriginal.substringBeforeLast('.') }
                                .take(200)
                            val authorName = meta.primaryAuthor.orEmpty().take(255)
                            val chapterLabel = if (meta.chapterCount > 0) "${meta.chapterCount} 章" else null

                            try {
                                val dbId = dbQuery(db) {
                                    // Re-check quota inside the insert transaction to prevent concurrent upload bypass (M-2).
                                    val latestUser = UsersTable.selectAll()
                                        .where { UsersTable.id eq principal.userId }
                                        .firstOrNull() ?: throw AuthException(401, "User not found")
                                    val latestUsed = BooksTable.selectAll()
                                        .where {
                                            (BooksTable.ownerId eq principal.userId) and
                                                ((BooksTable.type eq "LOCAL_TXT") or (BooksTable.type eq "LOCAL_EPUB"))
                                        }
                                        .sumOf { it[BooksTable.fileSize] }
                                    bookStorage.checkUserQuota(
                                        latestUsed,
                                        stored.sizeBytes,
                                        latestUser[UsersTable.quotaBytes],
                                    )

                                    val id = BooksTable.insert {
                                        it[type] = "LOCAL_EPUB"
                                        it[ownerId] = principal.userId
                                        it[name] = displayName
                                        it[author] = authorName
                                        it[intro] = meta.description?.take(4_000)
                                        it[filePath] = stored.storedFilename
                                        it[fileHash] = stored.sha256
                                        it[fileSize] = stored.sizeBytes
                                        it[latestChapter] = chapterLabel
                                        it[updatedAt] = now
                                    }[BooksTable.id]

                                    BookshelfItemsTable.insert {
                                        it[userId] = principal.userId
                                        it[bookId] = id
                                        it[lastReadAt] = now
                                    }
                                    id
                                }
                                LocalBookDto(
                                    id = dbId,
                                    type = "LOCAL_EPUB",
                                    name = displayName,
                                    author = authorName,
                                    fileSize = stored.sizeBytes,
                                    updatedAt = now,
                                    coverUrl = null,
                                )
                            } catch (t: Throwable) {
                                withContext(Dispatchers.IO) {
                                    try {
                                        bookStorage.deleteBookById(bookUuid)
                                    } catch (_: Throwable) {
                                    }
                                }
                                throw t
                            }
                        }

                        else -> throw BookValidationException("Only .txt and .epub files are supported")
                    }

                    call.respond(HttpStatusCode.Created, resultDto)
                } finally {
                    tempFile?.let { staged ->
                        withContext(Dispatchers.IO) {
                            Files.deleteIfExists(staged)
                        }
                    }
                }
            }

            // Streams local file using HttpRangeParser + LocalBookStorage.openReadChannel (206 / 416)
            get("/{id}/file") {
                val principal = call.requireAuth("read", "books:read")
                val id = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid book id")

                val row = dbQuery(db) {
                    BooksTable.selectAll()
                        .where {
                            (BooksTable.id eq id) and
                                ((BooksTable.type eq "LOCAL_TXT") or (BooksTable.type eq "LOCAL_EPUB"))
                        }
                        .firstOrNull()
                } ?: throw AuthException(404, "Local book not found")
                if (row[BooksTable.ownerId] != principal.userId) {
                    throw AuthException(403, "Book belongs to another user")
                }

                val storedToken = row[BooksTable.filePath] ?: throw AuthException(404, "Book file missing")
                val totalSize = withContext(Dispatchers.IO) {
                    val filePath = bookStorage.resolveSafe(storedToken)
                    if (!Files.isRegularFile(filePath)) throw AuthException(404, "Stored file missing on disk")
                    Files.size(filePath)
                }
                val mime = if (row[BooksTable.type] == "LOCAL_EPUB") {
                    ContentType("application", "epub+zip")
                } else {
                    ContentType.Text.Plain.withParameter("charset", "utf-8")
                }

                call.response.header(HttpHeaders.AcceptRanges, "bytes")

                when (val rangeResult = HttpRangeParser.parseSingleRange(call.request.headers[HttpHeaders.Range], totalSize)) {
                    is RangeParseResult.Unsatisfiable -> {
                        call.response.header(HttpHeaders.ContentRange, "bytes */$totalSize")
                        call.respond(HttpStatusCode.RequestedRangeNotSatisfiable, ErrorResponse(rangeResult.reason))
                    }

                    is RangeParseResult.Satisfiable -> {
                        val range = rangeResult.range
                        call.response.header(HttpHeaders.ContentRange, range.contentRangeHeader)
                        call.respond(
                            object : OutgoingContent.WriteChannelContent() {
                                override val status: HttpStatusCode = HttpStatusCode.PartialContent
                                override val contentType: ContentType = mime
                                override val contentLength: Long = range.contentLength

                                override suspend fun writeTo(channel: ByteWriteChannel) {
                                    streamFileRange(bookStorage, storedToken, range.start, range.contentLength, channel)
                                }
                            },
                        )
                    }

                    RangeParseResult.NoRange -> {
                        call.respond(
                            object : OutgoingContent.WriteChannelContent() {
                                override val status: HttpStatusCode = HttpStatusCode.OK
                                override val contentType: ContentType = mime
                                override val contentLength: Long = totalSize

                                override suspend fun writeTo(channel: ByteWriteChannel) {
                                    streamFileRange(bookStorage, storedToken, 0L, totalSize, channel)
                                }
                            },
                        )
                    }
                }
            }

            get("/{id}/cover") {
                val principal = call.requireAuth("read", "books:read")
                val id = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid book id")
                val row = dbQuery(db) {
                    BooksTable.selectAll()
                        .where {
                            (BooksTable.id eq id) and
                                ((BooksTable.type eq "LOCAL_TXT") or (BooksTable.type eq "LOCAL_EPUB"))
                        }
                        .firstOrNull()
                } ?: throw AuthException(404, "Local book not found")
                if (row[BooksTable.ownerId] != principal.userId) {
                    throw AuthException(403, "Book belongs to another user")
                }

                val storedToken = row[BooksTable.filePath] ?: throw AuthException(404, "Cover not found")
                val bookUuid = storedToken.substringBefore('.')
                val (ext, coverBytes) = withContext(Dispatchers.IO) {
                    val coverHit = coverExtensions.firstNotNullOfOrNull { candidateExt ->
                        val candidate = bookStorage.resolveSafe(bookStorage.coverFilename(bookUuid, candidateExt))
                        if (Files.isRegularFile(candidate)) candidateExt to candidate else null
                    } ?: throw AuthException(404, "Cover not found")
                    coverHit.first to Files.readAllBytes(coverHit.second)
                }
                val mime = coverMimeType(ext)
                call.response.header(HttpHeaders.CacheControl, "private, max-age=3600")
                call.respondBytes(coverBytes, contentType = mime)
            }

            get("/{id}/chapters") {
                val principal = call.requireAuth("read", "books:read")
                val id = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid book id")
                val row = dbQuery(db) {
                    BooksTable.selectAll()
                        .where {
                            (BooksTable.id eq id) and
                                ((BooksTable.type eq "LOCAL_TXT") or (BooksTable.type eq "LOCAL_EPUB"))
                        }
                        .firstOrNull()
                } ?: throw AuthException(404, "Local book not found")
                if (row[BooksTable.ownerId] != principal.userId) {
                    throw AuthException(403, "Book belongs to another user")
                }
                if (row[BooksTable.type] != "LOCAL_TXT") {
                    throw AuthException(400, "Chapter indexing endpoint is only for LOCAL_TXT books")
                }

                val offsetParam = call.request.queryParameters["offset"]?.toIntOrNull()
                val limitParam = call.request.queryParameters["limit"]?.toIntOrNull()
                val bookUuid = row[BooksTable.filePath]!!.substringBefore('.')
                call.respond(loadAllTxtChapters(bookUuid, offsetParam, limitParam))
            }

            get("/{id}/chapters/{idx}") {
                val principal = call.requireAuth("read", "books:read")
                val id = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid book id")
                val idx = call.parameters["idx"]?.toIntOrNull() ?: throw AuthException(400, "Invalid chapter index")
                val row = dbQuery(db) {
                    BooksTable.selectAll()
                        .where {
                            (BooksTable.id eq id) and
                                ((BooksTable.type eq "LOCAL_TXT") or (BooksTable.type eq "LOCAL_EPUB"))
                        }
                        .firstOrNull()
                } ?: throw AuthException(404, "Local book not found")
                if (row[BooksTable.ownerId] != principal.userId) {
                    throw AuthException(403, "Book belongs to another user")
                }
                if (row[BooksTable.type] != "LOCAL_TXT") {
                    throw AuthException(400, "Chapter reader endpoint is only for LOCAL_TXT books")
                }

                val bookUuid = row[BooksTable.filePath]!!.substringBefore('.')
                call.respond(readTxtChapterOr404(bookUuid, idx))
            }

            delete("/{id}") {
                val principal = call.requireSessionAuth()
                val id = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid book id")
                val storedToken = dbQuery(db) {
                    val row = BooksTable.selectAll()
                        .where {
                            (BooksTable.id eq id) and
                                ((BooksTable.type eq "LOCAL_TXT") or (BooksTable.type eq "LOCAL_EPUB"))
                        }
                        .firstOrNull() ?: return@dbQuery null
                    if (row[BooksTable.ownerId] != principal.userId) {
                        throw AuthException(403, "Cannot delete another user's local book")
                    }
                    val token = row[BooksTable.filePath]
                    BookshelfItemsTable.deleteWhere { BookshelfItemsTable.bookId eq id }
                    UserBookmarksTable.deleteWhere { UserBookmarksTable.bookId eq id }
                    UserHighlightsTable.deleteWhere { UserHighlightsTable.bookId eq id }
                    ReadingDailyStatsTable.deleteWhere { ReadingDailyStatsTable.bookId eq id }
                    BooksTable.deleteWhere { BooksTable.id eq id }
                    token ?: ""
                } ?: throw AuthException(404, "Local book not found")

                if (storedToken.isNotEmpty()) {
                    val bookUuid = storedToken.substringBefore('.')
                    if (bookStorage.isValidBookId(bookUuid)) {
                        withContext(Dispatchers.IO) {
                            bookStorage.deleteBookById(bookUuid)
                        }
                    }
                }
                call.respond(HttpStatusCode.NoContent)
            }
        }
        registerPhase2Routes(
            services = services,
            requireAuth = { call, scopes -> call.requireAuth(*scopes) },
            requireSessionAuth = { call -> call.requireSessionAuth() },
            authorizeBookRow = ::authorizeBookRow,
            persistSourceHealth = ::persistSourceHealth,
        )
        registerPhase3Routes(
            services = services,
            requireAuth = { call, scopes -> call.requireAuth(*scopes) },
            requireSessionAuth = { call -> call.requireSessionAuth() },
            authorizeBookRow = ::authorizeBookRow,
        )
        registerArchiveAndFallbackRoutes(
            services = services,
            requireSessionAuth = { call -> call.requireSessionAuth() },
            authorizeBookRow = ::authorizeBookRow,
            resolveOnlineBookContext = ::resolveOnlineBookContext,
            loadOrFetchOnlineToc = ::loadOrFetchOnlineToc,
            buildTocCacheKey = ::buildTocCacheKey,
            buildChapterCacheKey = ::buildChapterCacheKey,
            fetchAndCacheOnlineChapter = ::fetchAndCacheOnlineChapter,
        )

        // Ensure unknown /api and /api/* endpoints always return JSON 404 instead of SPA index.html.
        route("{...}") {
            handle {
                call.respond(HttpStatusCode.NotFound, ErrorResponse("Not found"))
            }
        }
        handle {
            call.respond(HttpStatusCode.NotFound, ErrorResponse("Not found"))
        }
    }

    // Optional SPA static assets fallback when serving built web/dist
    val webDir = config.staticWebDir?.toFile()
    if (webDir != null && webDir.isDirectory) {
        staticFiles("/", webDir) {
            default("index.html")
            fallback { path, call ->
                val normalized = path.trimStart('/')
                if (normalized == "api" || normalized.startsWith("api/")) {
                    call.respond(HttpStatusCode.NotFound, ErrorResponse("Not found"))
                    return@fallback
                }
                val index = webDir.resolve("index.html")
                if (index.isFile) {
                    call.respondFile(index)
                }
            }
        }
    }
}

internal suspend fun <T> withSourceRateLimit(source: BookSource, block: suspend () -> T): T {
    val spec = source.concurrentRateSpec ?: return block()
    val existing = currentCoroutineContext()[SourceRateLimitContext]
    val effective = if (existing != null) {
        SourceRateLimitContext(
            minIntervalMs = maxOf(existing.minIntervalMs, spec.minIntervalMs),
            burstCapacity = minOf(existing.burstCapacity, spec.burstCapacity),
        )
    } else {
        SourceRateLimitContext(spec.minIntervalMs, spec.burstCapacity)
    }
    return withContext(effective) {
        block()
    }
}

private const val AUTH_PASSWORD_MAX_BODY_BYTES: Long = 4L * 1024L
private const val UPLOAD_FORM_FIELD_LIMIT_BYTES: Long = 16L * 1024L

internal suspend fun <T> dbQuery(
    db: Database,
    maxAttempts: Int? = null,
    block: JdbcTransaction.() -> T,
): T =
    withContext(Dispatchers.IO) {
        transaction(db = db) {
            if (maxAttempts != null) {
                this.maxAttempts = maxAttempts
            }
            block()
        }
    }

private fun extractBearerToken(header: String?): String? {
    if (header.isNullOrBlank()) return null
    if (!header.startsWith("Bearer ", ignoreCase = false)) return null
    val token = header.substring("Bearer ".length).trim()
    if (token.isEmpty() || token.any { it.isWhitespace() }) return null
    return token
}

internal const val MAX_PRIVATE_SOURCES_PER_USER: Long = 500L

internal fun isUniqueConstraintViolation(error: Throwable): Boolean {
    var cur: Throwable? = error
    while (cur != null) {
        if (cur is java.sql.SQLException) {
            if (cur.sqlState == "23505") return true
            if (cur.errorCode == 19) {
                val msg = cur.message.orEmpty()
                if (msg.contains("UNIQUE constraint failed", ignoreCase = true) ||
                    msg.contains("PRIMARY KEY constraint failed", ignoreCase = true)
                ) {
                    return true
                }
            }
        }
        val msg = cur.message.orEmpty()
        if (msg.contains("UNIQUE constraint failed", ignoreCase = true) ||
            msg.contains("duplicate key value violates unique constraint", ignoreCase = true)
        ) {
            return true
        }
        cur = cur.cause
    }
    return false
}

internal suspend fun ApplicationCall.receiveTextBounded(maxBytes: Long): String {
    val channel = receiveChannel()
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8_192)
    var total = 0L
    while (true) {
        val read = channel.readAvailable(buffer, 0, buffer.size)
        if (read == -1) break
        if (read == 0) continue
        total += read
        if (total > maxBytes) {
            throw AuthException(400, "Request payload exceeds $maxBytes bytes")
        }
        out.write(buffer, 0, read)
    }
    return out.toString(Charsets.UTF_8)
}

private suspend fun streamFileRange(
    bookStorage: com.onlinereader.localbook.LocalBookStorage,
    storedToken: String,
    start: Long,
    length: Long,
    channel: ByteWriteChannel,
) {
    withContext(Dispatchers.IO) {
        bookStorage.openReadChannel(storedToken).use { fc ->
            val bufSize = 64 * 1024
            val buffer = ByteArray(bufSize)
            val byteBuffer = ByteBuffer.wrap(buffer)
            var position = start
            var remaining = length
            while (remaining > 0L) {
                byteBuffer.clear()
                val toRead = minOf(remaining, bufSize.toLong()).toInt()
                byteBuffer.limit(toRead)
                val read = fc.read(byteBuffer, position)
                if (read <= 0) break
                position += read
                remaining -= read
                channel.writeFully(buffer, 0, read)
            }
        }
    }
}

private fun coverMimeType(extension: String): ContentType = when (extension.lowercase()) {
    "jpg", "jpeg" -> ContentType.Image.JPEG
    "png" -> ContentType.Image.PNG
    "webp" -> ContentType("image", "webp")
    "gif" -> ContentType.Image.GIF
    "avif" -> ContentType("image", "avif")
    else -> ContentType.Application.OctetStream
}

internal fun validateSourceUrlSyntax(url: String) {
    try {
        SsrfGuard.validateUrlSyntax(url)
    } catch (e: Exception) {
        throw AuthException(400, "Invalid http/https URL: ${e.message ?: "malformed URL"}")
    }
}

internal fun sanitizeHttpUrlOrNull(url: String?): String? {
    val trimmed = url?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return try {
        val uri = SsrfGuard.validateUrlSyntax(trimmed)
        uri.toASCIIString().take(1024)
    } catch (_: Exception) {
        null
    }
}

private fun computeSourceHash(rawJson: String): String {
    val parsed = runCatching { BookSourceParser.parseSingle(rawJson) }.getOrNull()
    return if (parsed != null) {
        parsed.computeHash()
    } else {
        MessageDigest.getInstance("SHA-256")
            .digest(rawJson.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
}

private val headingWhitespaceRegex = Regex("\\s+")

private fun normalizeHeadingText(text: String): String =
    text.trim().replace(headingWhitespaceRegex, " ")

private fun stripLeadingChapterHeading(content: String, chapterTitle: String): String {
    val normalizedTitle = normalizeHeadingText(chapterTitle)
    if (normalizedTitle.isEmpty()) return content
    val normalizedContent = content.replace("\r\n", "\n").replace('\r', '\n')
    val trimmedLeading = normalizedContent.trimStart('\n')
    if (trimmedLeading.isEmpty()) return ""
    val firstNewline = trimmedLeading.indexOf('\n')
    val firstLine = if (firstNewline >= 0) trimmedLeading.substring(0, firstNewline) else trimmedLeading
    if (normalizeHeadingText(firstLine) != normalizedTitle) {
        return content
    }
    val remainder = if (firstNewline >= 0) trimmedLeading.substring(firstNewline + 1) else ""
    return remainder.trimStart('\n')
}

private fun splitPlainParagraphs(content: String): List<String> =
    content.replace("\r\n", "\n")
        .replace('\r', '\n')
        .split('\n')
        .map { it.trim() }
        .filter { it.isNotEmpty() }

internal fun sanitizeUpstreamError(error: Exception, hideDetail: Boolean, fallback: String): String {
    if (hideDetail) return fallback
    val msg = error.message?.trim()?.take(180)
    return if (msg.isNullOrEmpty()) fallback else "$fallback: $msg"
}
