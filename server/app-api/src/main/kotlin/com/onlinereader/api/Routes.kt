package com.onlinereader.api

import com.onlinereader.cache.CacheScope
import com.onlinereader.cache.CachedChapter
import com.onlinereader.cache.CachedToc
import com.onlinereader.cache.CachedTocEntry
import com.onlinereader.cache.ChapterCacheKey
import com.onlinereader.crawler.SearchSourceEvent
import com.onlinereader.crawler.SearchSourceTarget
import com.onlinereader.crawler.SsrfBlockedException
import com.onlinereader.crawler.SsrfGuard
import com.onlinereader.db.BookSourcesTable
import com.onlinereader.db.BooksTable
import com.onlinereader.db.BookshelfItemsTable
import com.onlinereader.db.UserBookmarksTable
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
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.server.application.ApplicationCall
import io.ktor.server.http.content.staticFiles
import io.ktor.server.request.receive
import io.ktor.server.request.receiveMultipart
import io.ktor.server.request.receiveText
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
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.jvm.javaio.copyTo
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.Dispatchers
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
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.MessageDigest

private val apiJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

private val coverExtensions = listOf("jpg", "jpeg", "png", "webp", "gif", "avif")

private data class SourceRecord(
    val id: Long,
    val scope: String,
    val ownerId: Long?,
    val name: String,
    val sourceUrl: String,
    val sourceHash: String,
    val rawJson: String,
    val parsed: BookSource,
)

private data class OnlineBookContext(
    val bookId: Long,
    val bookUrl: String,
    val sourceRow: ResultRow,
    val parsedSource: BookSource,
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

    fun ApplicationCall.requireAuth(): AuthPrincipal {
        val header = request.headers[HttpHeaders.Authorization].orEmpty()
        val token = header.removePrefix("Bearer ").trim()
        if (token.isEmpty()) throw AuthException(401, "Missing Bearer token")
        return authService.verifyToken(token) ?: throw AuthException(401, "Invalid or expired token")
    }

    fun sourceToDto(row: ResultRow): BookSourceDto {
        val idStr = row[BookSourcesTable.id].toString()
        val snap = services.sourceHealthTracker.snapshot(idStr)
        val hasLiveMetrics = snap.successCount > 0L || snap.failureCount > 0L || snap.failStreak > 0
        return BookSourceDto(
            id = row[BookSourcesTable.id],
            scope = row[BookSourcesTable.scope],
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
        )
    }

    fun persistSourceHealth(sourceId: Long) {
        val snap = services.sourceHealthTracker.snapshot(sourceId.toString())
        transaction(db) {
            BookSourcesTable.update({ BookSourcesTable.id eq sourceId }) {
                it[healthScore] = snap.healthScore
                if (snap.successCount > 0L) {
                    it[avgLatencyMs] = snap.avgLatencyMs.toInt().coerceAtLeast(0)
                }
                it[failStreak] = snap.failStreak
                it[updatedAt] = System.currentTimeMillis()
            }
        }
    }

    fun authorizeBookRow(bookId: Long, principal: AuthPrincipal): ResultRow {
        val row = transaction(db) {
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
            val sourceRow = transaction(db) {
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

    fun resolveOnlineBookContext(bookRow: ResultRow, principal: AuthPrincipal): OnlineBookContext {
        val bookId = bookRow[BooksTable.id]
        val bookUrl = bookRow[BooksTable.bookUrl]?.takeIf { it.isNotBlank() }
            ?: throw AuthException(400, "Online book is missing bookUrl")
        val sourceId = bookRow[BooksTable.sourceId]
            ?: throw AuthException(400, "Online book has no linked book source")
        val sourceRow = transaction(db) {
            BookSourcesTable.selectAll()
                .where { BookSourcesTable.id eq sourceId }
                .firstOrNull()
        } ?: throw AuthException(404, "Book source not found")

        val scopeStr = sourceRow[BookSourcesTable.scope]
        val sourceOwnerId = sourceRow[BookSourcesTable.ownerId]
        if (scopeStr == "PRIVATE" && sourceOwnerId != principal.userId) {
            throw AuthException(403, "Book source belongs to another user")
        }
        if (!sourceRow[BookSourcesTable.enabled]) {
            throw AuthException(400, "Book source is disabled")
        }

        val parsed = try {
            BookSourceParser.parseSingle(sourceRow[BookSourcesTable.rawJson])
        } catch (_: Exception) {
            throw AuthException(400, "Book source definition is invalid")
        }
        val cacheScope = if (scopeStr == "PUBLIC") CacheScope.PUBLIC else CacheScope.PRIVATE
        val cacheSourceKey = "${sourceRow[BookSourcesTable.id]}:${sourceRow[BookSourcesTable.sourceHash].take(12)}"
        return OnlineBookContext(
            bookId = bookId,
            bookUrl = bookUrl,
            sourceRow = sourceRow,
            parsedSource = parsed,
            cacheScope = cacheScope,
            cacheSourceKey = cacheSourceKey,
        )
    }

    suspend fun loadOrFetchOnlineToc(ctx: OnlineBookContext, principal: AuthPrincipal): CachedToc {
        val tocKey = ChapterCacheKey.tocKey(
            scope = ctx.cacheScope,
            sourceId = ctx.cacheSourceKey,
            bookKey = ctx.bookUrl,
            userId = if (ctx.cacheScope == CacheScope.PRIVATE) principal.userId.toString() else null,
        )
        services.chapterCache.getToc(tocKey)?.let { return it }

        return services.tocSingleFlight.execute(tocKey) {
            services.chapterCache.getToc(tocKey)?.let { return@execute it }

            val started = System.currentTimeMillis()
            val sourceIdLong = ctx.sourceRow[BookSourcesTable.id]
            try {
                val (info, items) = runInterruptible(Dispatchers.IO) {
                    val userCtx = services.newUserSourceContext(principal.userId)
                    val bookInfo = if (ctx.parsedSource.ruleBookInfo != null) {
                        runCatching {
                            services.bookSourceRunner.getBookInfo(ctx.parsedSource, ctx.bookUrl, userCtx, services.httpFetcher)
                        }.getOrNull()
                    } else {
                        null
                    }
                    val tocUrl = bookInfo?.tocUrl?.takeIf { it.isNotBlank() } ?: ctx.bookUrl
                    val chapterItems = services.bookSourceRunner.getChapterList(
                        source = ctx.parsedSource,
                        tocUrl = tocUrl,
                        userCtx = userCtx,
                        fetcher = services.httpFetcher,
                    )
                    bookInfo to chapterItems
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

                // Backfill book metadata when missing without overriding user-facing data recklessly
                if (info != null) {
                    transaction(db) {
                        BooksTable.update({ BooksTable.id eq ctx.bookId }) {
                            if (!info.intro.isBlank()) it[intro] = info.intro
                            if (safeCover != null) it[coverUrl] = safeCover
                            if (!info.lastChapter.isNullOrBlank()) it[latestChapter] = info.lastChapter
                            it[updatedAt] = System.currentTimeMillis()
                        }
                    }
                }
                toc
            } catch (se: SsrfBlockedException) {
                throw se
            } catch (e: Exception) {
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
    ): CachedChapter {
        val started = System.currentTimeMillis()
        val sourceIdLong = ctx.sourceRow[BookSourcesTable.id]
        try {
            val result = runInterruptible(Dispatchers.IO) {
                // Fresh UserSourceContext per (userId, sourceId) execution.
                val userCtx = services.newUserSourceContext(userId)
                services.bookSourceRunner.getChapterContent(
                    source = ctx.parsedSource,
                    chapterUrl = entry.url,
                    userCtx = userCtx,
                    fetcher = services.httpFetcher,
                )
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
            services.chapterCache.put(cached)
            return cached
        } catch (se: SsrfBlockedException) {
            throw se
        } catch (e: Exception) {
            val latency = (System.currentTimeMillis() - started).coerceAtLeast(0L)
            services.sourceHealthTracker.recordFailure(sourceIdLong.toString(), latency)
            persistSourceHealth(sourceIdLong)
            throw e
        }
    }

    fun loadAllTxtChapters(bookUuid: String, offsetParam: Int?, limitParam: Int?): List<TxtChapterMetaDto> {
        if (offsetParam != null || limitParam != null) {
            val page = txtBookIndexService.listChaptersByBookId(
                bookId = bookUuid,
                offset = offsetParam ?: 0,
                limit = limitParam ?: 100,
            )
            return page.chapters.map {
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
        return collected
    }

    fun readTxtChapterOr404(bookUuid: String, idx: Int): TxtChapterContentResponse {
        val index = txtBookIndexService.loadIndexByBookId(bookUuid)
        if (idx < 0 || idx >= index.chapters.size) {
            throw AuthException(404, "Chapter not found")
        }
        val ch = txtBookIndexService.readChapter(bookUuid, idx)
        return TxtChapterContentResponse(
            index = ch.index,
            title = ch.title,
            content = ch.content,
            paragraphs = splitPlainParagraphs(ch.content),
            charCount = ch.charCount,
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
                val req = call.receive<RegisterRequest>()
                call.respond(HttpStatusCode.Created, authService.register(req))
            }

            post("/login") {
                val req = call.receive<LoginRequest>()
                call.respond(authService.login(req))
            }

            get("/me") {
                val principal = call.requireAuth()
                val user = transaction(db) {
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
        }

        route("/admin") {
            get("/invites") {
                val principal = call.requireAuth()
                call.respond(authService.listInviteCodes(principal))
            }

            post("/invites") {
                val principal = call.requireAuth()
                val req = call.receive<CreateInviteRequest>()
                call.respond(HttpStatusCode.Created, authService.createInviteCode(principal, req))
            }

            delete("/invites/{code}") {
                val principal = call.requireAuth()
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
            // Lists PUBLIC pool metadata + caller's own PRIVATE sources (never exposes rawJson in list)
            get {
                val principal = call.requireAuth()
                val sources = transaction(db) {
                    BookSourcesTable.selectAll()
                        .where {
                            (BookSourcesTable.scope eq "PUBLIC") or
                                ((BookSourcesTable.scope eq "PRIVATE") and (BookSourcesTable.ownerId eq principal.userId))
                        }
                        .map(::sourceToDto)
                }
                call.respond(sources)
            }

            post {
                val principal = call.requireAuth()
                val req = call.receive<CreateSourceRequest>()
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

                val now = System.currentTimeMillis()
                val hash = computeSourceHash(req.rawJson)
                val ownerId = if (scope == "PUBLIC") null else principal.userId
                val cleanGroup = req.groupName?.trim()?.takeIf { it.isNotEmpty() }

                val id = transaction(db) {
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
                val principal = call.requireAuth()
                val req = call.receive<ImportSourcesRequest>()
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
                val existingUrls = transaction(db) {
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

                    val cleanGroup = parsed.bookSourceGroup?.trim()?.takeIf { it.isNotEmpty() }
                    val hash = parsed.computeHash()
                    val id = transaction(db) {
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

            get("/{id}") {
                val principal = call.requireAuth()
                val id = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid source id")
                val row = transaction(db) {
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

                val dto = sourceToDto(row)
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
                    ),
                )
            }

            patch("/{id}") {
                val principal = call.requireAuth()
                val id = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid source id")
                val bodyText = call.receiveText()
                val patchObj = try {
                    apiJson.parseToJsonElement(bodyText).jsonObject
                } catch (_: Exception) {
                    throw AuthException(400, "Invalid JSON patch payload")
                }

                val (updatedRow, shouldResetHealth) = transaction(db) {
                    val existing = BookSourcesTable.selectAll()
                        .where { BookSourcesTable.id eq id }
                        .firstOrNull() ?: return@transaction null to false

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

                    val nextRawJson = if (patchObj.containsKey("rawJson")) {
                        (patchObj["rawJson"] as? JsonPrimitive)?.contentOrNull
                            ?: throw AuthException(400, "Invalid rawJson value")
                    } else {
                        existing[BookSourcesTable.rawJson]
                    }

                    val nextEnabled = if (patchObj.containsKey("enabled")) {
                        (patchObj["enabled"] as? JsonPrimitive)?.booleanOrNull
                            ?: throw AuthException(400, "Invalid enabled boolean value")
                    } else {
                        existing[BookSourcesTable.enabled]
                    }

                    val definitionChanged = nextRawJson != existing[BookSourcesTable.rawJson] ||
                        nextUrl != existing[BookSourcesTable.sourceUrl]
                    val reEnabled = nextEnabled && !existing[BookSourcesTable.enabled]
                    val nextHash = if (definitionChanged) computeSourceHash(nextRawJson) else existing[BookSourcesTable.sourceHash]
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
                    refreshed to (definitionChanged || reEnabled)
                }
                if (updatedRow == null) {
                    throw AuthException(404, "Source not found")
                }
                if (shouldResetHealth) {
                    services.sourceHealthTracker.reset(id.toString())
                }

                call.respond(sourceToDto(updatedRow))
            }

            delete("/{id}") {
                val principal = call.requireAuth()
                val id = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid source id")

                val deleted = transaction(db) {
                    val row = BookSourcesTable.selectAll()
                        .where { BookSourcesTable.id eq id }
                        .firstOrNull() ?: return@transaction -1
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
                    BookSourcesTable.deleteWhere { BookSourcesTable.id eq id }
                }

                if (deleted <= 0) {
                    call.respond(HttpStatusCode.NotFound, ErrorResponse("Source not found"))
                } else {
                    services.sourceHealthTracker.reset(id.toString())
                    call.respond(HttpStatusCode.NoContent)
                }
            }
        }

        // Live SSE streaming search backed by SearchFanoutScheduler + BookSourceRunner + SourceHealthTracker
        sse("/search/stream") {
            val header = call.request.headers[HttpHeaders.Authorization].orEmpty()
            val token = header.removePrefix("Bearer ").trim()
                .ifEmpty { call.request.queryParameters["token"].orEmpty() }
            val principal = authService.verifyToken(token)
            if (principal == null) {
                send(
                    ServerSentEvent(
                        event = "error",
                        data = apiJson.encodeToString(ErrorResponse("Unauthorized")),
                    ),
                )
                return@sse
            }

            val query = call.request.queryParameters["q"]?.trim().orEmpty()
            if (query.isBlank() || query.length > 200) {
                send(
                    ServerSentEvent(
                        event = "error",
                        data = apiJson.encodeToString(ErrorResponse("Missing or invalid query parameter q")),
                    ),
                )
                return@sse
            }

            val enabledRows = transaction(db) {
                BookSourcesTable.selectAll()
                    .where {
                        (BookSourcesTable.enabled eq true) and (
                            (BookSourcesTable.scope eq "PUBLIC") or
                                ((BookSourcesTable.scope eq "PRIVATE") and (BookSourcesTable.ownerId eq principal.userId))
                            )
                    }
                    .toList()
            }

            val targets = mutableListOf<SearchSourceTarget<SourceRecord>>()
            for (row in enabledRows) {
                val rawJson = row[BookSourcesTable.rawJson]
                val parsed = runCatching { BookSourceParser.parseSingle(rawJson) }.getOrNull()
                if (parsed == null) {
                    val hideDetail = row[BookSourcesTable.scope] == "PUBLIC" && !principal.isAdmin
                    send(
                        ServerSentEvent(
                            event = "status",
                            data = apiJson.encodeToString(
                                SearchStatusEventDto(
                                    query = query,
                                    sourceId = row[BookSourcesTable.id],
                                    sourceName = row[BookSourcesTable.name],
                                    error = if (hideDetail) "Source configuration unavailable" else "Invalid book source JSON",
                                ),
                            ),
                        ),
                    )
                    continue
                }
                val record = SourceRecord(
                    id = row[BookSourcesTable.id],
                    scope = row[BookSourcesTable.scope],
                    ownerId = row[BookSourcesTable.ownerId],
                    name = row[BookSourcesTable.name],
                    sourceUrl = row[BookSourcesTable.sourceUrl],
                    sourceHash = row[BookSourcesTable.sourceHash],
                    rawJson = rawJson,
                    parsed = parsed,
                )
                targets.add(
                    SearchSourceTarget(
                        sourceId = record.id.toString(),
                        sourceName = record.name,
                        host = null, // rateLimiter is enforced per outbound request in CrawlerHttpFetcher
                        payload = record,
                    ),
                )
            }

            send(
                ServerSentEvent(
                    event = "status",
                    data = apiJson.encodeToString(
                        SearchStatusEventDto(
                            query = query,
                            activeSources = targets.size,
                            message = if (targets.isEmpty()) "No runnable enabled sources" else "Searching ${targets.size} sources",
                        ),
                    ),
                ),
            )

            if (targets.isEmpty()) {
                send(
                    ServerSentEvent(
                        event = "done",
                        data = apiJson.encodeToString(
                            SearchDoneEventDto(query = query, resultCount = 0, elapsedMs = 0L),
                        ),
                    ),
                )
                return@sse
            }

            services.searchScheduler.search(targets) { target ->
                val record = target.payload
                val rawResults = runInterruptible(Dispatchers.IO) {
                    // Fresh UserSourceContext per (userId, sourceId) search call.
                    val userCtx = services.newUserSourceContext(principal.userId)
                    services.bookSourceRunner.search(
                        source = record.parsed,
                        keyword = query,
                        page = 1,
                        userCtx = userCtx,
                        fetcher = services.httpFetcher,
                    )
                }
                rawResults.map { item ->
                    SearchResultDto(
                        sourceId = record.id,
                        sourceName = record.name,
                        sourceScope = record.scope,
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
                        val targetScope = targets.firstOrNull { it.sourceId == event.sourceId }?.payload?.scope
                        val hideDetail = targetScope == "PUBLIC" && !principal.isAdmin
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
                                    ),
                                ),
                            ),
                        )
                    }
                }
            }
        }

        route("/bookshelf") {
            get {
                val principal = call.requireAuth()
                val items = transaction(db) {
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
                val principal = call.requireAuth()
                val req = call.receive<AddBookshelfRequest>()
                val now = System.currentTimeMillis()
                val groupName = req.groupName.trim().ifEmpty { "default" }.take(128)

                val item = transaction(db) {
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
                            val safeCover = sanitizeHttpUrlOrNull(req.coverUrl)
                            val insertedId = BooksTable.insert {
                                it[type] = "ONLINE"
                                it[ownerId] = bookOwnerId
                                it[BooksTable.sourceId] = sourceId
                                it[BooksTable.bookUrl] = bookUrl
                                it[BooksTable.name] = name.take(255)
                                it[author] = req.author.trim().take(255)
                                it[coverUrl] = safeCover
                                it[intro] = req.intro?.take(4_000)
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
                val principal = call.requireAuth()
                val bookId = call.parameters["bookId"]?.toLongOrNull() ?: throw AuthException(400, "Invalid bookId")
                val deleted = transaction(db) {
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
                val principal = call.requireAuth()
                val req = call.receive<UpdateProgressRequest>()
                authorizeBookRow(req.bookId, principal)
                val now = System.currentTimeMillis()
                transaction(db) {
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
                val principal = call.requireAuth()
                val id = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid book id")
                val row = authorizeBookRow(id, principal)
                val type = row[BooksTable.type]
                val chapterCount: Int? = when (type) {
                    "LOCAL_TXT" -> row[BooksTable.filePath]?.substringBefore('.')?.let { uuid ->
                        runCatching { txtBookIndexService.loadIndexByBookId(uuid).chapters.size }.getOrNull()
                    }
                    "ONLINE" -> runCatching {
                        val ctx = resolveOnlineBookContext(row, principal)
                        val tocKey = ChapterCacheKey.tocKey(
                            scope = ctx.cacheScope,
                            sourceId = ctx.cacheSourceKey,
                            bookKey = ctx.bookUrl,
                            userId = if (ctx.cacheScope == CacheScope.PRIVATE) principal.userId.toString() else null,
                        )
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
                val principal = call.requireAuth()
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
                        val ctx = resolveOnlineBookContext(row, principal)
                        val toc = loadOrFetchOnlineToc(ctx, principal)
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
                val principal = call.requireAuth()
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
                        val ctx = resolveOnlineBookContext(row, principal)
                        val toc = loadOrFetchOnlineToc(ctx, principal)
                        val entry = toc.chapters.getOrNull(idx)
                            ?: throw AuthException(404, "Chapter not found")
                        val cacheKey = buildChapterCacheKey(ctx, entry.url, principal.userId)

                        var servedFromCache = true
                        val cachedChapter = services.chapterCache.get(cacheKey) ?: run {
                            servedFromCache = false
                            try {
                                services.chapterSingleFlight.execute(cacheKey) {
                                    services.chapterCache.get(cacheKey)?.let {
                                        servedFromCache = true
                                        return@execute it
                                    }
                                    fetchAndCacheOnlineChapter(ctx, entry, cacheKey, principal.userId)
                                }
                            } catch (se: SsrfBlockedException) {
                                throw se
                            } catch (e: Exception) {
                                val hideDetail = ctx.cacheScope == CacheScope.PUBLIC && !principal.isAdmin
                                throw AuthException(502, sanitizeUpstreamError(e, hideDetail, "Failed to fetch chapter"))
                            }
                        }

                        // Asynchronous background prefetch for N+1 / N+2 scoped to the same user/source cache key.
                        services.chapterPrefetcher.prefetchNext(
                            bookKey = "${ctx.cacheSourceKey}:${ctx.bookUrl}",
                            currentChapterIndex = idx,
                            totalChapters = toc.chapters.size,
                            count = config.prefetchAhead,
                            loader = { targetIdx ->
                                val targetEntry = toc.chapters[targetIdx]
                                val targetKey = buildChapterCacheKey(ctx, targetEntry.url, principal.userId)
                                fetchAndCacheOnlineChapter(ctx, targetEntry, targetKey, principal.userId)
                            },
                            keyBuilder = { _, targetIdx ->
                                val targetEntry = toc.chapters[targetIdx]
                                buildChapterCacheKey(ctx, targetEntry.url, principal.userId)
                            },
                        )

                        call.respond(
                            ChapterContentDto(
                                index = entry.index,
                                title = cachedChapter.title.ifBlank { entry.title },
                                content = cachedChapter.content,
                                paragraphs = splitPlainParagraphs(cachedChapter.content),
                                sourceName = ctx.sourceRow[BookSourcesTable.name],
                                cached = servedFromCache,
                            ),
                        )
                    }

                    else -> throw AuthException(400, "Chapter reading endpoint is not supported for $type books")
                }
            }

            get("/{id}/bookmarks") {
                val principal = call.requireAuth()
                val bookId = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid book id")
                authorizeBookRow(bookId, principal)
                val bookmarks = transaction(db) {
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
                val principal = call.requireAuth()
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

                val id = transaction(db) {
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
            val principal = call.requireAuth()
            val bookmarkId = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid bookmark id")
            val deleted = transaction(db) {
                val existing = UserBookmarksTable.selectAll()
                    .where { UserBookmarksTable.id eq bookmarkId }
                    .firstOrNull() ?: return@transaction -1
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
                val principal = call.requireAuth()
                val list = transaction(db) {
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
                val principal = call.requireAuth()
                val multipart = call.receiveMultipart(formFieldLimit = config.maxUploadBytes)

                val (quotaBytes, usedBytes) = transaction(db) {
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

                var originalName: String? = null
                var titleOverride: String? = null
                val tempFile = Files.createTempFile("online-reader-upload-", ".tmp")
                var receivedFile = false
                val bookUuid = bookStorage.allocateBookId()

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
                                        Files.newOutputStream(tempFile).use { out ->
                                            val copied = part.provider().copyTo(out, limit = config.maxUploadBytes + 1)
                                            if (copied > config.maxUploadBytes) {
                                                throw BookValidationException(
                                                    "File exceeds upload limit of ${config.maxUploadBytes} bytes",
                                                )
                                            }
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

                    val safeOriginal = originalName
                    if (!receivedFile || safeOriginal == null) {
                        throw BookValidationException("No file uploaded")
                    }
                    val uploadSize = Files.size(tempFile)
                    if (uploadSize <= 0L) {
                        throw BookValidationException("Uploaded file is empty")
                    }
                    bookStorage.checkUserQuota(usedBytes, uploadSize, quotaBytes)

                    val ext = safeOriginal.substringAfterLast('.', "").lowercase()
                    val now = System.currentTimeMillis()

                    val resultDto: LocalBookDto = when (ext) {
                        "txt" -> {
                            val ingest = Files.newInputStream(tempFile).use { input ->
                                txtBookIndexService.ingestTxt(
                                    inputStream = input,
                                    originalFilename = safeOriginal,
                                    maxBytes = config.maxUploadBytes,
                                    bookId = bookUuid,
                                    usedBytes = usedBytes,
                                    maxQuotaBytes = quotaBytes,
                                )
                            }
                            if (ingest.fileSizeBytes != uploadSize) {
                                try {
                                    bookStorage.checkUserQuota(usedBytes, ingest.fileSizeBytes, quotaBytes)
                                } catch (qe: QuotaExceededException) {
                                    try {
                                        bookStorage.deleteBookById(bookUuid)
                                    } catch (_: Throwable) {
                                    }
                                    throw qe
                                }
                            }
                            val displayName = (titleOverride ?: ingest.inferredTitle)
                                .ifBlank { safeOriginal.substringBeforeLast('.') }
                                .take(200)
                            val authorName = ingest.inferredAuthor.orEmpty().take(255)
                            val chapterLabel = "${ingest.chapterCount} 章"

                            try {
                                val dbId = transaction(db) {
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
                                try {
                                    bookStorage.deleteBookById(bookUuid)
                                } catch (_: Throwable) {
                                }
                                throw t
                            }
                        }

                        "epub" -> {
                            val inspection = epubMetadataExtractor.validateAndExtract(safeOriginal, tempFile)
                            val meta = inspection.metadata
                            val stored = bookStorage.storeValidatedTempFile(tempFile, "epub", bookUuid)
                            val cover = meta.coverImage
                            if (cover != null) {
                                try {
                                    bookStorage.storeCoverBytes(
                                        bookId = bookUuid,
                                        extension = cover.extension,
                                        bytes = cover.bytes,
                                        maxCoverBytes = config.maxCoverBytes,
                                    )
                                } catch (t: Throwable) {
                                    try {
                                        bookStorage.deleteBookById(bookUuid)
                                    } catch (_: Throwable) {
                                    }
                                    throw t
                                }
                            }
                            val displayName = (titleOverride ?: meta.title.orEmpty())
                                .ifBlank { safeOriginal.substringBeforeLast('.') }
                                .take(200)
                            val authorName = meta.primaryAuthor.orEmpty().take(255)
                            val chapterLabel = if (meta.chapterCount > 0) "${meta.chapterCount} 章" else null

                            try {
                                val dbId = transaction(db) {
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
                                try {
                                    bookStorage.deleteBookById(bookUuid)
                                } catch (_: Throwable) {
                                }
                                throw t
                            }
                        }

                        else -> throw BookValidationException("Only .txt and .epub files are supported")
                    }

                    call.respond(HttpStatusCode.Created, resultDto)
                } finally {
                    Files.deleteIfExists(tempFile)
                }
            }

            // Streams local file using HttpRangeParser + LocalBookStorage.openReadChannel (206 / 416)
            get("/{id}/file") {
                val principal = call.requireAuth()
                val id = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid book id")

                val row = transaction(db) {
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
                val filePath = bookStorage.resolveSafe(storedToken)
                if (!Files.isRegularFile(filePath)) throw AuthException(404, "Stored file missing on disk")
                val totalSize = Files.size(filePath)
                val mime = if (row[BooksTable.type] == "LOCAL_EPUB") {
                    ContentType("application", "epub+zip")
                } else {
                    ContentType.Text.Plain.withParameter("charset", "utf-8")
                }

                call.response.header(HttpHeaders.AcceptRanges, "bytes")
                call.response.header("X-Content-Type-Options", "nosniff")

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
                val principal = call.requireAuth()
                val id = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid book id")
                val row = transaction(db) {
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
                val coverHit = coverExtensions.firstNotNullOfOrNull { ext ->
                    val candidate = bookStorage.resolveSafe(bookStorage.coverFilename(bookUuid, ext))
                    if (Files.isRegularFile(candidate)) ext to candidate else null
                } ?: throw AuthException(404, "Cover not found")

                val (ext, coverPath) = coverHit
                val mime = coverMimeType(ext)
                call.response.header("X-Content-Type-Options", "nosniff")
                call.response.header(HttpHeaders.CacheControl, "private, max-age=3600")
                call.respondBytes(Files.readAllBytes(coverPath), contentType = mime)
            }

            get("/{id}/chapters") {
                val principal = call.requireAuth()
                val id = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid book id")
                val row = transaction(db) {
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
                val principal = call.requireAuth()
                val id = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid book id")
                val idx = call.parameters["idx"]?.toIntOrNull() ?: throw AuthException(400, "Invalid chapter index")
                val row = transaction(db) {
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
                val principal = call.requireAuth()
                val id = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid book id")
                val storedToken = transaction(db) {
                    val row = BooksTable.selectAll()
                        .where {
                            (BooksTable.id eq id) and
                                ((BooksTable.type eq "LOCAL_TXT") or (BooksTable.type eq "LOCAL_EPUB"))
                        }
                        .firstOrNull() ?: return@transaction null
                    if (row[BooksTable.ownerId] != principal.userId) {
                        throw AuthException(403, "Cannot delete another user's local book")
                    }
                    val token = row[BooksTable.filePath]
                    BookshelfItemsTable.deleteWhere { BookshelfItemsTable.bookId eq id }
                    UserBookmarksTable.deleteWhere { UserBookmarksTable.bookId eq id }
                    BooksTable.deleteWhere { BooksTable.id eq id }
                    token ?: ""
                } ?: throw AuthException(404, "Local book not found")

                if (storedToken.isNotEmpty()) {
                    val bookUuid = storedToken.substringBefore('.')
                    if (bookStorage.isValidBookId(bookUuid)) {
                        bookStorage.deleteBookById(bookUuid)
                    }
                }
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }

    // Optional SPA static assets fallback when serving built web/dist
    val webDir = config.staticWebDir?.toFile()
    if (webDir != null && webDir.isDirectory) {
        staticFiles("/", webDir) {
            default("index.html")
            fallback { path, call ->
                if (!path.startsWith("api/")) {
                    val index = webDir.resolve("index.html")
                    if (index.isFile) {
                        call.respondFile(index)
                    }
                }
            }
        }
    }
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

private fun validateSourceUrlSyntax(url: String) {
    try {
        SsrfGuard.validateUrlSyntax(url)
    } catch (e: Exception) {
        throw AuthException(400, "Invalid http/https URL: ${e.message ?: "malformed URL"}")
    }
}

private fun sanitizeHttpUrlOrNull(url: String?): String? {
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

private fun splitPlainParagraphs(content: String): List<String> =
    content.replace("\r\n", "\n")
        .replace('\r', '\n')
        .split('\n')
        .map { it.trim() }
        .filter { it.isNotEmpty() }

private fun sanitizeUpstreamError(error: Exception, hideDetail: Boolean, fallback: String): String {
    if (hideDetail) return fallback
    val msg = error.message?.trim()?.take(180)
    return if (msg.isNullOrEmpty()) fallback else "$fallback: $msg"
}
