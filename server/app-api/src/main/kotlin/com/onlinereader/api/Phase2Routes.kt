package com.onlinereader.api

import com.onlinereader.crawler.FallbackCandidate
import com.onlinereader.crawler.FallbackQuery
import com.onlinereader.crawler.ResponseBodyTooLargeException
import com.onlinereader.crawler.SearchSourceEvent
import com.onlinereader.crawler.SearchSourceTarget
import com.onlinereader.crawler.SsrfBlockedException
import com.onlinereader.crawler.SsrfGuard
import com.onlinereader.crawler.UpdateCheckSnapshot
import com.onlinereader.crawler.UpdateCheckStatus
import com.onlinereader.crawler.UpdateCheckTarget
import com.onlinereader.db.ApiKeysTable
import com.onlinereader.db.BookSourcesTable
import com.onlinereader.db.BooksTable
import com.onlinereader.db.BookshelfItemsTable
import com.onlinereader.db.SourceSubscriptionsTable
import com.onlinereader.db.UserSourceState
import com.onlinereader.db.UserSourceStateInput
import com.onlinereader.source.http.HttpRequestSpec
import com.onlinereader.source.model.BookSource
import com.onlinereader.source.model.BookSourceParser
import com.onlinereader.source.subscription.SourceSubscriptionParser
import com.onlinereader.source.subscription.SubscriptionDiffPolicy
import com.onlinereader.source.subscription.SubscriptionParseConfig
import com.onlinereader.source.subscription.SubscriptionPayloadTooLargeException
import com.onlinereader.source.url.UrlTemplateBuilder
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
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

private val ALLOWED_API_KEY_SCOPES = setOf(
    "read",
    "search",
    "bookshelf:read",
    "bookshelf:write",
    "books:read",
    "sources:read",
)
private val DEFAULT_API_KEY_SCOPES = listOf("read", "search", "bookshelf:write")

private val COOKIE_ATTRIBUTE_NAMES = setOf(
    "path", "domain", "expires", "max-age", "secure", "httponly", "samesite",
)

private const val MAX_SOURCE_STATE_COOKIES_BYTES = 32 * 1024
private const val MAX_SOURCE_STATE_HEADER_BYTES = 16 * 1024
private const val MAX_SOURCE_STATE_VARS_COUNT = 100
private const val MAX_SOURCE_STATE_VARS_BYTES = 64 * 1024
private const val MAX_CONTROL_JSON_BYTES = 16L * 1024L
private const val MAX_STATE_JSON_BYTES = 160L * 1024L
private const val MAX_API_KEYS_ACTIVE_PER_USER = 20L
private const val MAX_PRIVATE_SUBSCRIPTIONS_PER_USER = 20L
private const val MAX_CHECK_UPDATES_BATCH_SIZE = 50
private const val SUBSCRIPTION_GENERIC_ERROR = "Sync failed"
private val commaOptionRegex = Regex(""",\s*\{""")

private val phase2Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

internal fun Route.registerPhase2Routes(
    services: AppServices,
    requireAuth: suspend (ApplicationCall, Array<out String>) -> AuthPrincipal,
    requireSessionAuth: suspend (ApplicationCall) -> AuthPrincipal,
    authorizeBookRow: suspend (Long, AuthPrincipal) -> ResultRow,
    persistSourceHealth: suspend (Long) -> Unit,
) {
    val db = services.dbHandle.database
    val config = services.config

    // -------------------------------------------------------------------------
    // Admin Diagnostics (ADMIN session only)
    // -------------------------------------------------------------------------
    get("/admin/diagnostics") {
        val principal = requireSessionAuth(call)
        if (!principal.isAdmin) {
            throw AuthException(403, "Admin role required")
        }
        val cacheStats = services.chapterCache.stats()
        val sourceSnapshots = services.sourceHealthTracker.allSnapshots()
        call.respond(
            AdminDiagnosticsResponse(
                cache = CacheStatsDto(
                    l1HitCount = cacheStats.l1HitCount,
                    l1MissCount = cacheStats.l1MissCount,
                    l1EvictionCount = cacheStats.l1EvictionCount,
                    l2HitCount = cacheStats.l2HitCount,
                    l2MissCount = cacheStats.l2MissCount,
                    l2EntryCount = cacheStats.l2EntryCount,
                    l2TotalBytes = cacheStats.l2TotalBytes,
                    tocL1HitCount = cacheStats.tocL1HitCount,
                    tocL1MissCount = cacheStats.tocL1MissCount,
                ),
                sources = sourceSnapshots.map { s ->
                    SourceHealthDto(
                        sourceId = s.sourceId,
                        successCount = s.successCount,
                        failureCount = s.failureCount,
                        failStreak = s.failStreak,
                        timeoutCount = s.timeoutCount,
                        avgLatencyMs = s.avgLatencyMs,
                        p50LatencyMs = s.p50LatencyMs,
                        p95LatencyMs = s.p95LatencyMs,
                        healthScore = s.healthScore,
                        circuitState = s.circuitState.name,
                        circuitOpenUntilMs = s.circuitOpenUntilMs,
                    )
                },
                activeEnv = ActiveEnvDiagnosticsDto(
                    dbType = services.dbHandle.dbType.name,
                    webviewEnabled = services.webViewFetcher != null,
                    encryptedStateEnabled = services.userSourceStateRepo.isEncryptionConfigured,
                ),
            ),
        )
    }

    // -------------------------------------------------------------------------
    // Book Source Debugger, Explore, and Encrypted Per-User Source State
    // -------------------------------------------------------------------------
    route("/sources/{id}") {
        post("/debug") {
            val principal = requireSessionAuth(call)
            val sourceId = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid source id")
            val bodyText = call.receiveTextBounded(MAX_CONTROL_JSON_BYTES)
            val req = phase2Json.decodeFromString<DebugSourceRequest>(bodyText)
            val stage = req.stage.trim().uppercase()
            val page = req.page.coerceIn(1, 100)

            val sourceRow = dbQuery(db) {
                BookSourcesTable.selectAll()
                    .where { BookSourcesTable.id eq sourceId }
                    .firstOrNull()
            } ?: throw AuthException(404, "Source not found")

            val scope = sourceRow[BookSourcesTable.scope]
            val ownerId = sourceRow[BookSourcesTable.ownerId]
            if (scope == "PUBLIC" && !principal.isAdmin) {
                throw AuthException(403, "Admin role required to debug PUBLIC sources")
            }
            if (scope == "PRIVATE" && ownerId != principal.userId) {
                throw AuthException(403, "Cannot debug another user's PRIVATE source")
            }

            val parsedSource = try {
                BookSourceParser.parseSingle(sourceRow[BookSourcesTable.rawJson])
            } catch (_: Exception) {
                throw AuthException(400, "Book source definition is invalid")
            }

            val baseUrl = sourceRow[BookSourcesTable.sourceUrl]
            val allowPrivateHosts = services.httpClient.allowPrivateHosts
            val allowBenchmarkFakeIp = services.httpClient.allowBenchmarkFakeIp
            val trace = withSearchSlot(services, principal.userId, call) {
                when (stage) {
                    "FULL" -> {
                        val keyword = req.keyword?.trim().orEmpty()
                        if (keyword.isEmpty() || keyword.length > 200) {
                            throw AuthException(400, "Non-blank keyword (<= 200 chars) is required for FULL debug")
                        }
                        runInterruptible(Dispatchers.IO) {
                            val userCtx = services.newUserSourceContext(principal.userId, sourceId, baseUrl)
                            services.bookSourceDebugger.debugChain(parsedSource, keyword, userCtx, services.httpFetcher, page)
                        }
                    }

                    "SEARCH" -> {
                        val keyword = req.keyword?.trim().orEmpty()
                        if (keyword.isEmpty() || keyword.length > 200) {
                            throw AuthException(400, "Non-blank keyword (<= 200 chars) is required for SEARCH debug")
                        }
                        runInterruptible(Dispatchers.IO) {
                            val userCtx = services.newUserSourceContext(principal.userId, sourceId, baseUrl)
                            services.bookSourceDebugger.debugSearch(parsedSource, keyword, page, userCtx, services.httpFetcher)
                        }
                    }

                    "EXPLORE" -> {
                        if (!parsedSource.enabledExplore) {
                            throw AuthException(400, "Explore is disabled for this book source")
                        }
                        val targetUrl = req.url?.trim().orEmpty()
                        if (targetUrl.isEmpty()) throw AuthException(400, "url is required for EXPLORE debug")
                        val allowedExploreTemplates = services.bookSourceRunner.parseExploreCategories(parsedSource)
                            .filter { !it.isHeader }
                            .map { it.url.trim() }
                            .filter { it.isNotEmpty() }
                            .toSet()
                        validateDebugUrlStrict(
                            rawUrl = targetUrl,
                            sourceBaseUrl = baseUrl,
                            page = page,
                            stage = stage,
                            allowPrivateHosts = allowPrivateHosts,
                            allowBenchmarkFakeIp = allowBenchmarkFakeIp,
                            allowedExploreTemplates = allowedExploreTemplates,
                        )
                        runInterruptible(Dispatchers.IO) {
                            val userCtx = services.newUserSourceContext(principal.userId, sourceId, baseUrl)
                            services.bookSourceDebugger.debugExplore(parsedSource, targetUrl, page, userCtx, services.httpFetcher)
                        }
                    }

                    "BOOK_INFO" -> {
                        val targetUrl = req.url?.trim().orEmpty()
                        if (targetUrl.isEmpty()) throw AuthException(400, "url is required for BOOK_INFO debug")
                        validateDebugUrlStrict(
                            rawUrl = targetUrl,
                            sourceBaseUrl = baseUrl,
                            page = page,
                            stage = stage,
                            allowPrivateHosts = allowPrivateHosts,
                            allowBenchmarkFakeIp = allowBenchmarkFakeIp,
                        )
                        runInterruptible(Dispatchers.IO) {
                            val userCtx = services.newUserSourceContext(principal.userId, sourceId, baseUrl)
                            services.bookSourceDebugger.debugBookInfo(parsedSource, targetUrl, userCtx, services.httpFetcher)
                        }
                    }

                    "TOC" -> {
                        val targetUrl = req.url?.trim().orEmpty()
                        if (targetUrl.isEmpty()) throw AuthException(400, "url is required for TOC debug")
                        validateDebugUrlStrict(
                            rawUrl = targetUrl,
                            sourceBaseUrl = baseUrl,
                            page = page,
                            stage = stage,
                            allowPrivateHosts = allowPrivateHosts,
                            allowBenchmarkFakeIp = allowBenchmarkFakeIp,
                        )
                        runInterruptible(Dispatchers.IO) {
                            val userCtx = services.newUserSourceContext(principal.userId, sourceId, baseUrl)
                            services.bookSourceDebugger.debugChapterList(parsedSource, targetUrl, userCtx, services.httpFetcher)
                        }
                    }

                    "CONTENT" -> {
                        val targetUrl = req.url?.trim().orEmpty()
                        if (targetUrl.isEmpty()) throw AuthException(400, "url is required for CONTENT debug")
                        validateDebugUrlStrict(
                            rawUrl = targetUrl,
                            sourceBaseUrl = baseUrl,
                            page = page,
                            stage = stage,
                            allowPrivateHosts = allowPrivateHosts,
                            allowBenchmarkFakeIp = allowBenchmarkFakeIp,
                        )
                        runInterruptible(Dispatchers.IO) {
                            val userCtx = services.newUserSourceContext(principal.userId, sourceId, baseUrl)
                            services.bookSourceDebugger.debugChapterContent(parsedSource, targetUrl, userCtx, services.httpFetcher)
                        }
                    }

                    else -> throw AuthException(400, "Unsupported debug stage: $stage")
                }
            }

            call.respond(
                DebugSourceResponse(
                    sourceId = sourceId,
                    sourceName = trace.sourceName,
                    ok = trace.ok,
                    steps = trace.steps.map { step ->
                        DebugStepDto(
                            stage = step.stage.name,
                            stepName = step.stepName,
                            ok = step.ok,
                            elapsedMs = step.elapsedMs,
                            requestMethod = step.requestMethod.orEmpty(),
                            requestUrl = step.requestUrl.orEmpty(),
                            statusCode = step.statusCode,
                            detectedCharset = step.detectedCharset,
                            rawPreview = step.rawPreview,
                            extractedSummary = step.extractedSummary.takeIf { it.isNotBlank() },
                            matchedCount = step.matchedCount,
                            sampleItems = step.sampleItems,
                            jsLogs = step.jsLogs,
                            errorMessage = step.errorMessage,
                        )
                    },
                    truncated = trace.truncated,
                    totalBytes = trace.totalBytes,
                    extractedSummary = trace.steps.lastOrNull { it.extractedSummary.isNotBlank() }?.extractedSummary,
                ),
            )
        }

        get("/explore") {
            val principal = requireAuth(call, arrayOf("read", "sources:read"))
            val sourceId = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid source id")
            val sourceRow = loadAccessibleSourceOrThrow(db, sourceId, principal)
            val parsedSource = try {
                BookSourceParser.parseSingle(sourceRow[BookSourcesTable.rawJson])
            } catch (_: Exception) {
                throw AuthException(400, "Book source definition is invalid")
            }
            val categories = services.bookSourceRunner.parseExploreCategories(parsedSource)
            call.respond(
                ExploreCategoriesResponse(
                    sourceId = sourceId,
                    categories = categories.map { c ->
                        ExploreCategoryDto(
                            title = c.title,
                            url = c.url,
                            isHeader = c.isHeader,
                        )
                    },
                ),
            )
        }

        get("/explore/books") {
            val principal = requireAuth(call, arrayOf("read", "sources:read"))
            val sourceId = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid source id")
            val rawUrl = call.request.queryParameters["url"]?.trim().orEmpty()
            if (rawUrl.isEmpty()) {
                throw AuthException(400, "Query parameter url is required")
            }
            val page = (call.request.queryParameters["page"]?.toIntOrNull() ?: 1).coerceIn(1, 200)

            val sourceRow = loadAccessibleSourceOrThrow(db, sourceId, principal)
            if (!sourceRow[BookSourcesTable.enabled]) {
                throw AuthException(400, "Book source is disabled")
            }
            val parsedSource = try {
                BookSourceParser.parseSingle(sourceRow[BookSourcesTable.rawJson])
            } catch (_: Exception) {
                throw AuthException(400, "Book source definition is invalid")
            }
            if (!parsedSource.enabledExplore) {
                throw AuthException(400, "Explore is disabled for this book source")
            }
            val allowedTemplates = services.bookSourceRunner.parseExploreCategories(parsedSource)
                .filter { !it.isHeader }
                .map { it.url.trim() }
                .filter { it.isNotEmpty() }
                .toSet()
            if (rawUrl !in allowedTemplates) {
                throw AuthException(403, "Explore url must match a configured category for this source")
            }

            val sourceBaseUrl = sourceRow[BookSourcesTable.sourceUrl]
            val parsedTemplate = UrlTemplateBuilder.parse(rawUrl)
            val candidateUrl = resolvePlainUrl(parsedTemplate.urlTemplate, sourceBaseUrl, page)
            SsrfGuard.validateUrl(
                candidateUrl,
                allowPrivateHosts = services.httpClient.allowPrivateHosts,
                allowBenchmarkFakeIp = services.httpClient.allowBenchmarkFakeIp,
            )

            val results = withSearchSlot(services, principal.userId, call) {
                val started = System.currentTimeMillis()
                val fetched = try {
                    runInterruptible(Dispatchers.IO) {
                        val userCtx = services.newUserSourceContext(principal.userId, sourceId, sourceBaseUrl)
                        services.bookSourceRunner.explore(
                            source = parsedSource,
                            exploreUrl = rawUrl,
                            page = page,
                            userCtx = userCtx,
                            fetcher = services.httpFetcher,
                        )
                    }
                } catch (se: SsrfBlockedException) {
                    throw se
                } catch (e: Exception) {
                    SsrfGuard.unwrapSsrfException(e)?.let { throw it }
                    val latency = (System.currentTimeMillis() - started).coerceAtLeast(0L)
                    services.sourceHealthTracker.recordFailure(sourceId.toString(), latency)
                    persistSourceHealth(sourceId)
                    val hideDetail = sourceRow[BookSourcesTable.scope] == "PUBLIC" && !principal.isAdmin
                    throw AuthException(502, sanitizeUpstreamError(e, hideDetail, "Failed to load explore category"))
                }

                val latency = (System.currentTimeMillis() - started).coerceAtLeast(0L)
                services.sourceHealthTracker.recordSuccess(sourceId.toString(), latency)
                persistSourceHealth(sourceId)
                fetched
            }

            val sourceName = sourceRow[BookSourcesTable.name]
            call.respond(
                results.map { item ->
                    ExploreBookResultDto(
                        sourceId = sourceId,
                        sourceName = sourceName,
                        bookUrl = item.bookUrl,
                        name = item.name,
                        author = item.author,
                        coverUrl = sanitizeHttpUrlOrNull(item.coverUrl),
                        intro = item.intro,
                        latestChapter = item.lastChapter,
                    )
                },
            )
        }

        get("/state") {
            val principal = requireSessionAuth(call)
            val sourceId = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid source id")
            if (!services.userSourceStateRepo.isEncryptionConfigured) {
                call.respond(
                    HttpStatusCode.ServiceUnavailable,
                    ErrorResponse("SOURCE_STATE_ENC_KEY is not configured"),
                )
                return@get
            }
            loadAccessibleSourceOrThrow(db, sourceId, principal)
            val saved = withContext(Dispatchers.IO) {
                services.userSourceStateRepo.get(principal.userId, sourceId)
            }
            call.respond(toSourceStateSummary(sourceId, saved))
        }

        put("/state") {
            val principal = requireSessionAuth(call)
            val sourceId = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid source id")
            if (!services.userSourceStateRepo.isEncryptionConfigured) {
                call.respond(
                    HttpStatusCode.ServiceUnavailable,
                    ErrorResponse("SOURCE_STATE_ENC_KEY is not configured"),
                )
                return@put
            }
            loadAccessibleSourceOrThrow(db, sourceId, principal)
            val bodyText = call.receiveTextBounded(MAX_STATE_JSON_BYTES)
            val req = phase2Json.decodeFromString<UpdateSourceStateRequest>(bodyText)

            req.cookies?.let {
                if (it.toByteArray(StandardCharsets.UTF_8).size > MAX_SOURCE_STATE_COOKIES_BYTES) {
                    throw AuthException(400, "cookies exceeds maximum size of $MAX_SOURCE_STATE_COOKIES_BYTES bytes")
                }
            }
            req.loginHeader?.let {
                if (it.toByteArray(StandardCharsets.UTF_8).size > MAX_SOURCE_STATE_HEADER_BYTES) {
                    throw AuthException(400, "loginHeader exceeds maximum size of $MAX_SOURCE_STATE_HEADER_BYTES bytes")
                }
            }
            val encodedVars = req.variables?.let { vars ->
                if (vars.size > MAX_SOURCE_STATE_VARS_COUNT) {
                    throw AuthException(400, "variables exceeds maximum count of $MAX_SOURCE_STATE_VARS_COUNT")
                }
                val normalized = LinkedHashMap<String, String>(vars.size)
                for ((k, v) in vars) {
                    val trimmedKey = k.trim()
                    if (trimmedKey.isEmpty()) {
                        throw AuthException(400, "Variable key must not be blank")
                    }
                    if (normalized.containsKey(trimmedKey)) {
                        throw AuthException(400, "Duplicate variable key after trimming: $trimmedKey")
                    }
                    normalized[trimmedKey] = v
                }
                val encoded = buildJsonObject {
                    normalized.forEach { (k, v) -> put(k, v) }
                }.toString()
                if (encoded.toByteArray(StandardCharsets.UTF_8).size > MAX_SOURCE_STATE_VARS_BYTES) {
                    throw AuthException(400, "variables exceeds maximum size of $MAX_SOURCE_STATE_VARS_BYTES bytes")
                }
                if (normalized.isEmpty()) null else encoded
            }

            val saved = services.withSourceStateLock(principal.userId, sourceId) {
                withContext(Dispatchers.IO) {
                    val existing = services.userSourceStateRepo.get(principal.userId, sourceId)
                    val nextCookies = when {
                        req.cookies == null -> existing?.cookies
                        req.cookies.isBlank() -> null
                        else -> req.cookies.trim()
                    }
                    val nextLoginHeader = when {
                        req.loginHeader == null -> existing?.loginHeader
                        req.loginHeader.isBlank() -> null
                        else -> req.loginHeader.trim()
                    }
                    val nextVarsJson = when {
                        req.variables == null -> existing?.variablesJson
                        else -> encodedVars
                    }
                    if (nextCookies == null && nextLoginHeader == null && nextVarsJson == null) {
                        services.userSourceStateRepo.delete(principal.userId, sourceId)
                        null
                    } else {
                        services.userSourceStateRepo.upsert(
                            userId = principal.userId,
                            sourceId = sourceId,
                            state = UserSourceStateInput(
                                cookies = nextCookies,
                                variablesJson = nextVarsJson,
                                loginHeader = nextLoginHeader,
                            ),
                        )
                    }
                }
            }
            call.respond(toSourceStateSummary(sourceId, saved))
        }

        delete("/state") {
            val principal = requireSessionAuth(call)
            val sourceId = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid source id")
            if (!services.userSourceStateRepo.isEncryptionConfigured) {
                call.respond(
                    HttpStatusCode.ServiceUnavailable,
                    ErrorResponse("SOURCE_STATE_ENC_KEY is not configured"),
                )
                return@delete
            }
            loadAccessibleSourceOrThrow(db, sourceId, principal)
            withContext(Dispatchers.IO) {
                services.userSourceStateRepo.delete(principal.userId, sourceId)
            }
            call.respond(HttpStatusCode.NoContent)
        }
    }

    // -------------------------------------------------------------------------
    // Book Source Subscriptions (ADMIN for PUBLIC, owner for PRIVATE)
    // -------------------------------------------------------------------------
    route("/subscriptions") {
        get {
            val principal = requireSessionAuth(call)
            val rows = dbQuery(db) {
                SourceSubscriptionsTable.selectAll()
                    .where {
                        (SourceSubscriptionsTable.scope eq "PUBLIC") or
                            (
                                (SourceSubscriptionsTable.scope eq "PRIVATE") and
                                    (SourceSubscriptionsTable.ownerId eq principal.userId)
                                )
                    }
                    .orderBy(SourceSubscriptionsTable.id to SortOrder.ASC)
                    .map { row -> subscriptionRowToDto(row, isAdmin = principal.isAdmin) }
            }
            call.respond(rows)
        }

        post {
            val principal = requireSessionAuth(call)
            if (!services.subscriptionCreateRateLimiter.tryAcquire(principal.userId.toString())) {
                call.response.header(HttpHeaders.RetryAfter, "60")
                throw AuthException(429, "Too many subscription creation requests; please retry later")
            }
            val bodyText = call.receiveTextBounded(MAX_CONTROL_JSON_BYTES)
            val req = phase2Json.decodeFromString<CreateSubscriptionRequest>(bodyText)
            val scope = req.scope.trim().uppercase()
            if (scope !in setOf("PUBLIC", "PRIVATE")) {
                throw AuthException(400, "Scope must be PUBLIC or PRIVATE")
            }
            if (scope == "PUBLIC" && !principal.isAdmin) {
                throw AuthException(403, "Only admins can manage PUBLIC subscriptions")
            }
            val cleanName = req.name.trim()
            val cleanUrl = req.subscriptionUrl.trim()
            if (cleanName.isEmpty() || cleanName.length > 255) {
                throw AuthException(400, "Subscription name must be 1..255 characters")
            }
            if (cleanUrl.isEmpty() || cleanUrl.length > 1024) {
                throw AuthException(400, "subscriptionUrl must be 1..1024 characters")
            }
            validateSourceUrlSyntax(cleanUrl)
            SsrfGuard.validateUrl(
                cleanUrl,
                allowPrivateHosts = services.httpClient.allowPrivateHosts,
                allowBenchmarkFakeIp = services.httpClient.allowBenchmarkFakeIp,
            )

            val interval = req.syncIntervalMinutes.coerceIn(15, 10_080)
            val ownerId = if (scope == "PUBLIC") null else principal.userId
            val now = System.currentTimeMillis()

            val dto = dbQuery(db) {
                if (scope == "PRIVATE") {
                    val count = SourceSubscriptionsTable.selectAll()
                        .where {
                            (SourceSubscriptionsTable.scope eq "PRIVATE") and
                                (SourceSubscriptionsTable.ownerId eq principal.userId)
                        }
                        .count()
                    if (count >= MAX_PRIVATE_SUBSCRIPTIONS_PER_USER) {
                        throw AuthException(400, "Maximum of $MAX_PRIVATE_SUBSCRIPTIONS_PER_USER PRIVATE subscriptions reached")
                    }
                }
                val id = SourceSubscriptionsTable.insert {
                    it[SourceSubscriptionsTable.scope] = scope
                    it[SourceSubscriptionsTable.ownerId] = ownerId
                    it[name] = cleanName
                    it[subscriptionUrl] = cleanUrl
                    it[enabled] = req.enabled
                    it[syncIntervalMinutes] = interval
                    it[lastAddedCount] = 0
                    it[lastUpdatedCount] = 0
                    it[createdAt] = now
                    it[updatedAt] = now
                }[SourceSubscriptionsTable.id]
                subscriptionRowToDto(
                    SourceSubscriptionsTable.selectAll()
                        .where { SourceSubscriptionsTable.id eq id }
                        .first(),
                    isAdmin = principal.isAdmin,
                )
            }
            call.respond(HttpStatusCode.Created, dto)
        }

        patch("/{id}") {
            val principal = requireSessionAuth(call)
            val id = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid subscription id")
            val bodyText = call.receiveTextBounded(MAX_CONTROL_JSON_BYTES)
            val req = phase2Json.decodeFromString<UpdateSubscriptionRequest>(bodyText)

            val cleanName = req.name?.let {
                val trimmed = it.trim()
                if (trimmed.isEmpty() || trimmed.length > 255) {
                    throw AuthException(400, "Subscription name must be 1..255 characters")
                }
                trimmed
            }
            val cleanUrl = req.subscriptionUrl?.let {
                val trimmed = it.trim()
                if (trimmed.isEmpty() || trimmed.length > 1024) {
                    throw AuthException(400, "subscriptionUrl must be 1..1024 characters")
                }
                validateSourceUrlSyntax(trimmed)
                SsrfGuard.validateUrl(
                    trimmed,
                    allowPrivateHosts = services.httpClient.allowPrivateHosts,
                    allowBenchmarkFakeIp = services.httpClient.allowBenchmarkFakeIp,
                )
                trimmed
            }
            val nextInterval = req.syncIntervalMinutes?.coerceIn(15, 10_080)
            val now = System.currentTimeMillis()

            val updatedDto = dbQuery(db) {
                val row = SourceSubscriptionsTable.selectAll()
                    .where { SourceSubscriptionsTable.id eq id }
                    .firstOrNull() ?: throw AuthException(404, "Subscription not found")
                authorizeSubscriptionRow(row, principal)

                SourceSubscriptionsTable.update({ SourceSubscriptionsTable.id eq id }) {
                    if (cleanName != null) it[name] = cleanName
                    if (cleanUrl != null) it[subscriptionUrl] = cleanUrl
                    if (req.enabled != null) it[enabled] = req.enabled
                    if (nextInterval != null) it[syncIntervalMinutes] = nextInterval
                    it[updatedAt] = now
                }
                subscriptionRowToDto(
                    SourceSubscriptionsTable.selectAll()
                        .where { SourceSubscriptionsTable.id eq id }
                        .first(),
                    isAdmin = principal.isAdmin,
                )
            }
            call.respond(updatedDto)
        }

        delete("/{id}") {
            val principal = requireSessionAuth(call)
            val id = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid subscription id")
            val deleted = dbQuery(db) {
                val row = SourceSubscriptionsTable.selectAll()
                    .where { SourceSubscriptionsTable.id eq id }
                    .firstOrNull() ?: return@dbQuery -1
                authorizeSubscriptionRow(row, principal)
                SourceSubscriptionsTable.deleteWhere { SourceSubscriptionsTable.id eq id }
            }
            if (deleted <= 0) {
                call.respond(HttpStatusCode.NotFound, ErrorResponse("Subscription not found"))
            } else {
                call.respond(HttpStatusCode.NoContent)
            }
        }

        post("/{id}/sync") {
            val principal = requireSessionAuth(call)
            val id = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid subscription id")
            if (!services.subscriptionSyncRateLimiter.tryAcquire(principal.userId.toString())) {
                call.response.header(HttpHeaders.RetryAfter, "60")
                throw AuthException(429, "Too many subscription sync requests; please retry later")
            }

            val subRow = dbQuery(db) {
                SourceSubscriptionsTable.selectAll()
                    .where { SourceSubscriptionsTable.id eq id }
                    .firstOrNull()
            } ?: throw AuthException(404, "Subscription not found")
            authorizeSubscriptionRow(subRow, principal)

            val scope = subRow[SourceSubscriptionsTable.scope]
            val ownerId = subRow[SourceSubscriptionsTable.ownerId]
            val subUrl = subRow[SourceSubscriptionsTable.subscriptionUrl]
            validateSourceUrlSyntax(subUrl)
            val hidePersistedDetail = (scope == "PUBLIC")
            val maxSubscriptionBytes = minOf(config.maxImportPayloadBytes, services.httpClient.defaultMaxBodyBytes)
            val now = System.currentTimeMillis()

            val responsePayload = withSearchSlot(services, principal.userId, call) {
                if (!services.tryAcquireSubscriptionSync(id)) {
                    throw AuthException(409, "Subscription sync already in progress")
                }
                try {
                    val response = try {
                        runInterruptible(Dispatchers.IO) {
                            services.httpFetcher.fetch(HttpRequestSpec(url = subUrl, method = "GET"))
                        }
                    } catch (se: SsrfBlockedException) {
                        val cleanMsg = formatSsrfErrorMessage(se)
                        dbQuery(db) {
                            SourceSubscriptionsTable.update({ SourceSubscriptionsTable.id eq id }) {
                                it[lastSyncedAt] = now
                                it[lastStatus] = "BLOCKED"
                                it[lastError] = if (hidePersistedDetail) "Target URL blocked by SSRF guard" else cleanMsg.take(500)
                                it[updatedAt] = now
                            }
                        }
                        throw se
                    } catch (_: ResponseBodyTooLargeException) {
                        val errMsg = "Subscription payload exceeds size limit ($maxSubscriptionBytes bytes)"
                        dbQuery(db) {
                            SourceSubscriptionsTable.update({ SourceSubscriptionsTable.id eq id }) {
                                it[lastSyncedAt] = now
                                it[lastStatus] = "ERROR"
                                it[lastError] = if (hidePersistedDetail) "Subscription payload exceeds size limit" else errMsg
                                it[updatedAt] = now
                            }
                        }
                        throw AuthException(400, errMsg)
                    } catch (e: Exception) {
                        val ssrf = SsrfGuard.unwrapSsrfException(e)
                        if (ssrf != null) {
                            val cleanMsg = formatSsrfErrorMessage(ssrf)
                            dbQuery(db) {
                                SourceSubscriptionsTable.update({ SourceSubscriptionsTable.id eq id }) {
                                    it[lastSyncedAt] = now
                                    it[lastStatus] = "BLOCKED"
                                    it[lastError] = if (hidePersistedDetail) "Target URL blocked by SSRF guard" else cleanMsg.take(500)
                                    it[updatedAt] = now
                                }
                            }
                            throw ssrf
                        }
                        val storedErr = sanitizeUpstreamError(e, hideDetail = hidePersistedDetail, fallback = "Failed to fetch subscription")
                        val clientErr = sanitizeUpstreamError(e, hideDetail = (hidePersistedDetail && !principal.isAdmin), fallback = "Failed to fetch subscription")
                        dbQuery(db) {
                            SourceSubscriptionsTable.update({ SourceSubscriptionsTable.id eq id }) {
                                it[lastSyncedAt] = now
                                it[lastStatus] = "ERROR"
                                it[lastError] = storedErr.take(500)
                                it[updatedAt] = now
                            }
                        }
                        throw AuthException(502, clientErr)
                    }

                    if (response.statusCode !in 200..299) {
                        val storedErr = if (hidePersistedDetail) SUBSCRIPTION_GENERIC_ERROR else "Subscription returned HTTP ${response.statusCode}"
                        val clientErr = "Subscription returned HTTP ${response.statusCode}"
                        dbQuery(db) {
                            SourceSubscriptionsTable.update({ SourceSubscriptionsTable.id eq id }) {
                                it[lastSyncedAt] = now
                                it[lastStatus] = "ERROR"
                                it[lastError] = storedErr
                                it[updatedAt] = now
                            }
                        }
                        throw AuthException(502, clientErr)
                    }

                    val rawBody = response.decodedBody()
                    val payloadHash = sha256Hex(rawBody)

                    val existingRows = dbQuery(db) {
                        BookSourcesTable.selectAll()
                            .where {
                                if (scope == "PUBLIC") {
                                    BookSourcesTable.scope eq "PUBLIC"
                                } else {
                                    (BookSourcesTable.scope eq "PRIVATE") and (BookSourcesTable.ownerId eq ownerId)
                                }
                            }
                            .toList()
                    }
                    val existingByUrl = LinkedHashMap<String, ResultRow>()
                    val existingParsed = mutableListOf<BookSource>()
                    for (row in existingRows) {
                        val url = row[BookSourcesTable.sourceUrl].trim()
                        existingByUrl.putIfAbsent(url, row)
                        runCatching { BookSourceParser.parseSingle(row[BookSourcesTable.rawJson]) }.getOrNull()?.let {
                            existingParsed.add(it)
                        }
                    }

                    val diff = try {
                        SourceSubscriptionParser.diff(
                            existing = existingParsed,
                            rawJson = rawBody,
                            config = SubscriptionParseConfig(maxBytes = maxSubscriptionBytes),
                            policy = SubscriptionDiffPolicy(autoDeleteRemoved = false),
                        )
                    } catch (e: SubscriptionPayloadTooLargeException) {
                        val errMsg = e.message ?: "Subscription payload exceeds size limit"
                        dbQuery(db) {
                            SourceSubscriptionsTable.update({ SourceSubscriptionsTable.id eq id }) {
                                it[lastSyncedAt] = now
                                it[lastStatus] = "ERROR"
                                it[lastError] = if (hidePersistedDetail) "Subscription payload exceeds size limit" else errMsg.take(500)
                                it[updatedAt] = now
                            }
                        }
                        throw AuthException(400, errMsg)
                    } catch (e: Exception) {
                        val storedErr = if (hidePersistedDetail) "Invalid subscription payload" else "Invalid subscription payload: ${e.message ?: "parse error"}".take(200)
                        val clientErr = "Invalid subscription payload: ${e.message ?: "parse error"}".take(200)
                        dbQuery(db) {
                            SourceSubscriptionsTable.update({ SourceSubscriptionsTable.id eq id }) {
                                it[lastSyncedAt] = now
                                it[lastStatus] = "ERROR"
                                it[lastError] = storedErr
                                it[updatedAt] = now
                            }
                        }
                        throw AuthException(502, clientErr)
                    }

                    var addedCount = 0
                    var updatedCount = 0
                    var extraInvalidCount = 0
                    var privateCount = if (scope == "PRIVATE") existingRows.size.toLong() else 0L
                    val resetHealthIds = mutableListOf<Long>()

                    for (src in diff.added) {
                        val cleanUrl = src.bookSourceUrl.trim()
                        val cleanName = src.bookSourceName.trim()
                        if (cleanUrl.isEmpty() || cleanName.isEmpty()) {
                            extraInvalidCount++
                            continue
                        }
                        try {
                            validateSourceUrlSyntax(cleanUrl)
                        } catch (_: Exception) {
                            extraInvalidCount++
                            continue
                        }
                        if (existingByUrl.containsKey(cleanUrl)) {
                            continue
                        }
                        if (scope == "PRIVATE" && privateCount >= MAX_PRIVATE_SOURCES_PER_USER) {
                            extraInvalidCount++
                            continue
                        }
                        val canonicalJson = BookSourceParser.json.encodeToString(BookSource.serializer(), src)
                        val inserted = try {
                            dbQuery(db, maxAttempts = 1) {
                                BookSourcesTable.insert {
                                    it[BookSourcesTable.scope] = scope
                                    it[BookSourcesTable.ownerId] = ownerId
                                    it[sourceUrl] = cleanUrl
                                    it[name] = cleanName.take(255)
                                    it[groupName] = src.bookSourceGroup?.trim()?.takeIf { g -> g.isNotEmpty() }?.take(255)
                                    it[rawJson] = canonicalJson
                                    it[sourceHash] = src.computeHash()
                                    it[enabled] = src.enabled
                                    it[updatedAt] = now
                                }
                                true
                            }
                        } catch (e: Exception) {
                            if (isUniqueConstraintViolation(e)) {
                                false
                            } else {
                                throw e
                            }
                        }
                        if (inserted) {
                            addedCount++
                            if (scope == "PRIVATE") {
                                privateCount++
                            }
                        }
                    }

                    val updatedSubDto = dbQuery(db) {
                        for (entry in diff.updated) {
                            val src = entry.updated
                            val cleanUrl = entry.bookSourceUrl.trim()
                            val existing = existingByUrl[cleanUrl] ?: continue
                            try {
                                validateSourceUrlSyntax(cleanUrl)
                            } catch (_: Exception) {
                                extraInvalidCount++
                                continue
                            }
                            val targetId = existing[BookSourcesTable.id]
                            val canonicalJson = BookSourceParser.json.encodeToString(BookSource.serializer(), src)
                            BookSourcesTable.update({ BookSourcesTable.id eq targetId }) {
                                it[name] = src.bookSourceName.trim().ifEmpty { existing[BookSourcesTable.name] }.take(255)
                                it[groupName] = src.bookSourceGroup?.trim()?.takeIf { g -> g.isNotEmpty() }?.take(255)
                                it[rawJson] = canonicalJson
                                it[sourceHash] = entry.newHash
                                it[enabled] = src.enabled
                                it[healthScore] = 100.0
                                it[failStreak] = 0
                                it[updatedAt] = now
                            }
                            resetHealthIds.add(targetId)
                            updatedCount++
                        }

                        // Never auto-delete diff.removed entries!
                        SourceSubscriptionsTable.update({ SourceSubscriptionsTable.id eq id }) {
                            it[lastSyncedAt] = now
                            it[lastStatus] = "OK"
                            it[lastError] = null
                            it[lastAddedCount] = addedCount
                            it[lastUpdatedCount] = updatedCount
                            it[lastHash] = payloadHash
                            it[updatedAt] = now
                        }
                        subscriptionRowToDto(
                            SourceSubscriptionsTable.selectAll()
                                .where { SourceSubscriptionsTable.id eq id }
                                .first(),
                            isAdmin = principal.isAdmin,
                        )
                    }

                    resetHealthIds.forEach { srcId ->
                        services.sourceHealthTracker.reset(srcId.toString())
                        services.clearSourceHealthPersistState(srcId)
                    }

                    SyncSubscriptionResponse(
                        subscription = updatedSubDto,
                        added = addedCount,
                        updated = updatedCount,
                        unchanged = diff.unchanged.size,
                        removedCandidates = diff.removed.size,
                        invalidCount = diff.invalidCount + extraInvalidCount,
                    )
                } finally {
                    services.releaseSubscriptionSync(id)
                }
            }

            call.respond(responsePayload)
        }
    }

    // -------------------------------------------------------------------------
    // Personal API Keys (session auth only; SHA-256 hash stored)
    // -------------------------------------------------------------------------
    route("/keys") {
        get {
            val principal = requireSessionAuth(call)
            val keys = withContext(Dispatchers.IO) {
                services.apiKeyRepo.listKeys(principal.userId)
            }
            call.respond(
                keys.map { rec ->
                    ApiKeyDto(
                        id = rec.id,
                        name = rec.name,
                        keyPrefix = rec.keyPrefix,
                        scopes = rec.scopes,
                        lastUsedAt = rec.lastUsedAt,
                        expiresAt = rec.expiresAt,
                        revoked = rec.revoked,
                        createdAt = rec.createdAt,
                    )
                },
            )
        }

        post {
            val principal = requireSessionAuth(call)
            if (!services.apiKeyCreateRateLimiter.tryAcquire(principal.userId.toString())) {
                call.response.header(HttpHeaders.RetryAfter, "60")
                throw AuthException(429, "Too many API key creation requests; please retry later")
            }
            val bodyText = call.receiveTextBounded(MAX_CONTROL_JSON_BYTES)
            val req = phase2Json.decodeFromString<CreateApiKeyRequest>(bodyText)
            val cleanName = req.name.trim()
            if (cleanName.isEmpty() || cleanName.length > 128) {
                throw AuthException(400, "API key name must be 1..128 characters")
            }
            val requestedScopes = req.scopes
                ?.map { it.trim().lowercase() }
                ?.filter { it.isNotEmpty() }
                ?.distinct()
                ?.takeIf { it.isNotEmpty() }
                ?: DEFAULT_API_KEY_SCOPES
            val disallowed = requestedScopes.filter { it !in ALLOWED_API_KEY_SCOPES }
            if (disallowed.isNotEmpty()) {
                throw AuthException(400, "Unsupported API key scope(s): ${disallowed.joinToString(", ")}")
            }
            val now = System.currentTimeMillis()
            val expiresAt = req.ttlDays?.let { days ->
                if (days !in 1..3650) {
                    throw AuthException(400, "ttlDays must be between 1 and 3650")
                }
                now + days.toLong() * 86_400_000L
            }

            val activeCount = dbQuery(db) {
                ApiKeysTable.selectAll()
                    .where {
                        (ApiKeysTable.userId eq principal.userId) and
                            (ApiKeysTable.revoked eq false) and
                            (ApiKeysTable.expiresAt.isNull() or (ApiKeysTable.expiresAt greater now))
                    }
                    .count()
            }
            if (activeCount >= MAX_API_KEYS_ACTIVE_PER_USER) {
                throw AuthException(400, "Maximum of $MAX_API_KEYS_ACTIVE_PER_USER active API keys reached")
            }

            val created = withContext(Dispatchers.IO) {
                services.apiKeyRepo.createKey(
                    userId = principal.userId,
                    name = cleanName,
                    scopes = requestedScopes,
                    expiresAt = expiresAt,
                )
            }
            call.respond(
                HttpStatusCode.Created,
                CreateApiKeyResponse(
                    apiKey = ApiKeyDto(
                        id = created.key.id,
                        name = created.key.name,
                        keyPrefix = created.key.keyPrefix,
                        scopes = created.key.scopes,
                        lastUsedAt = created.key.lastUsedAt,
                        expiresAt = created.key.expiresAt,
                        revoked = created.key.revoked,
                        createdAt = created.key.createdAt,
                    ),
                    plaintextKey = created.plaintextKey,
                ),
            )
        }

        delete("/{id}") {
            val principal = requireSessionAuth(call)
            val keyId = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid API key id")
            val revoked = withContext(Dispatchers.IO) {
                services.apiKeyRepo.revokeKey(principal.userId, keyId)
            }
            if (!revoked) {
                call.respond(HttpStatusCode.NotFound, ErrorResponse("API key not found"))
            } else {
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }

    // -------------------------------------------------------------------------
    // One-Click Switch Source
    // -------------------------------------------------------------------------
    route("/books/{id}") {
        post("/switch-candidates") {
            val principal = requireAuth(call, arrayOf("search"))
            val bookId = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid book id")
            val bookRow = authorizeBookRow(bookId, principal)
            val bodyText = call.receiveTextBounded(MAX_CONTROL_JSON_BYTES)
            val req = if (bodyText.isBlank()) {
                SwitchCandidatesRequest()
            } else {
                phase2Json.decodeFromString<SwitchCandidatesRequest>(bodyText)
            }
            val queryKeyword = req.keyword?.trim()?.takeIf { it.isNotEmpty() }
                ?: bookRow[BooksTable.name].trim()
            if (queryKeyword.isEmpty() || queryKeyword.length > 200) {
                throw AuthException(400, "Keyword must be 1..200 characters")
            }

            val currentSourceId = bookRow[BooksTable.sourceId]
            val currentBookUrl = bookRow[BooksTable.bookUrl]
            val candidates = withSearchSlot(services, principal.userId, call) {
                val enabledRows = dbQuery(db) {
                    BookSourcesTable.selectAll()
                        .where {
                            (BookSourcesTable.enabled eq true) and (
                                (BookSourcesTable.scope eq "PUBLIC") or
                                    (
                                        (BookSourcesTable.scope eq "PRIVATE") and
                                            (BookSourcesTable.ownerId eq principal.userId)
                                        )
                                )
                        }
                        .toList()
                }

                data class CandidateSource(val id: Long, val name: String, val url: String, val parsed: BookSource)

                val targets = enabledRows.mapNotNull { row ->
                    val parsed = runCatching { BookSourceParser.parseSingle(row[BookSourcesTable.rawJson]) }.getOrNull()
                        ?: return@mapNotNull null
                    val src = CandidateSource(
                        id = row[BookSourcesTable.id],
                        name = row[BookSourcesTable.name],
                        url = row[BookSourcesTable.sourceUrl],
                        parsed = parsed,
                    )
                    SearchSourceTarget(
                        sourceId = src.id.toString(),
                        sourceName = src.name,
                        host = null,
                        payload = src,
                    )
                }

                val collected = mutableListOf<FallbackCandidate>()
                if (targets.isNotEmpty()) {
                    services.searchScheduler.search(targets) { target ->
                        val src = target.payload
                        val rawResults = runInterruptible(Dispatchers.IO) {
                            val userCtx = services.newUserSourceContext(principal.userId, src.id, src.url)
                            services.bookSourceRunner.search(
                                source = src.parsed,
                                keyword = queryKeyword,
                                page = 1,
                                userCtx = userCtx,
                                fetcher = services.httpFetcher,
                            )
                        }
                        rawResults.map { item ->
                            FallbackCandidate(
                                sourceId = src.id.toString(),
                                sourceName = src.name,
                                bookUrl = item.bookUrl,
                                title = item.name,
                                author = item.author,
                                latestChapter = item.lastChapter,
                                coverUrl = sanitizeHttpUrlOrNull(item.coverUrl),
                            )
                        }
                    }.collect { event ->
                        when (event) {
                            is SearchSourceEvent.Result -> {
                                event.sourceId.toLongOrNull()?.let { persistSourceHealth(it) }
                                event.items.forEach { c ->
                                    collected.add(c.copy(latencyMs = event.latencyMs))
                                }
                            }

                            is SearchSourceEvent.Error -> {
                                event.sourceId.toLongOrNull()?.let { persistSourceHealth(it) }
                            }

                            else -> Unit
                        }
                    }
                }
                collected
            }

            val ranked = services.sourceFallbackSelector.select(
                query = FallbackQuery(
                    title = bookRow[BooksTable.name],
                    author = bookRow[BooksTable.author].takeIf { it.isNotBlank() },
                    excludeSourceId = currentSourceId?.toString(),
                    excludeBookUrl = currentBookUrl,
                ),
                candidates = candidates,
                maxResults = 20,
                includeOpenCircuit = false,
            )

            call.respond(
                SwitchCandidatesResponse(
                    candidates = ranked.mapIndexed { idx, r ->
                        SwitchCandidateDto(
                            sourceId = r.candidate.sourceId.toLong(),
                            sourceName = r.candidate.sourceName,
                            bookUrl = r.candidate.bookUrl,
                            name = r.candidate.title,
                            author = r.candidate.author.orEmpty(),
                            coverUrl = sanitizeHttpUrlOrNull(r.candidate.coverUrl),
                            latestChapter = r.candidate.latestChapter,
                            healthScore = r.healthScore,
                            avgLatencyMs = r.effectiveLatencyMs,
                            matchRank = idx + 1,
                        )
                    },
                ),
            )
        }

        post("/switch-source") {
            val principal = requireAuth(call, arrayOf("bookshelf:write"))
            val oldBookId = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid book id")
            val oldBookRow = authorizeBookRow(oldBookId, principal)
            if (oldBookRow[BooksTable.type] != "ONLINE") {
                throw AuthException(400, "Only ONLINE books support source switching")
            }

            val bodyText = call.receiveTextBounded(MAX_CONTROL_JSON_BYTES)
            val req = phase2Json.decodeFromString<SwitchSourceRequest>(bodyText)
            val targetUrl = req.bookUrl.trim()
            if (targetUrl.isEmpty() || targetUrl.length > 1024) {
                throw AuthException(400, "bookUrl must be 1..1024 characters")
            }
            validateSourceUrlSyntax(targetUrl)

            val targetSourceRow = loadAccessibleSourceOrThrow(db, req.sourceId, principal)
            if (!targetSourceRow[BookSourcesTable.enabled]) {
                throw AuthException(400, "Target book source is disabled")
            }
            val targetScope = targetSourceRow[BookSourcesTable.scope]
            val newBookOwnerId = if (targetScope == "PUBLIC") null else principal.userId
            val now = System.currentTimeMillis()

            val switched = dbQuery(db) {
                // Only modify the caller's own bookshelf entry; NEVER mutate oldBookRow or other users' rows!
                val oldShelf = BookshelfItemsTable.selectAll()
                    .where {
                        (BookshelfItemsTable.userId eq principal.userId) and
                            (BookshelfItemsTable.bookId eq oldBookId)
                    }
                    .firstOrNull() ?: throw AuthException(404, "Bookshelf item not found")

                val existingTargetBook = BooksTable.selectAll()
                    .where {
                        (BooksTable.type eq "ONLINE") and
                            (BooksTable.sourceId eq req.sourceId) and
                            (BooksTable.bookUrl eq targetUrl) and
                            (
                                if (newBookOwnerId == null) BooksTable.ownerId.isNull()
                                else BooksTable.ownerId eq newBookOwnerId
                                )
                    }
                    .firstOrNull()

                val targetBookRow = existingTargetBook ?: run {
                    val safeOldCover = sanitizeHttpUrlOrNull(oldBookRow[BooksTable.coverUrl])
                    val insertedId = BooksTable.insert {
                        it[type] = "ONLINE"
                        it[ownerId] = newBookOwnerId
                        it[sourceId] = req.sourceId
                        it[bookUrl] = targetUrl
                        it[name] = oldBookRow[BooksTable.name]
                        it[author] = oldBookRow[BooksTable.author]
                        // Avoid poisoning new shared PUBLIC book rows with unverified metadata/caller fields.
                        it[coverUrl] = if (newBookOwnerId == null) null else safeOldCover
                        it[intro] = if (newBookOwnerId == null) null else oldBookRow[BooksTable.intro]
                        it[latestChapter] = if (newBookOwnerId == null) {
                            null
                        } else {
                            req.latestChapter?.trim()?.takeIf { c -> c.isNotEmpty() }?.take(255)
                                ?: oldBookRow[BooksTable.latestChapter]
                        }
                        it[updatedAt] = now
                    }[BooksTable.id]
                    BooksTable.selectAll().where { BooksTable.id eq insertedId }.first()
                }

                val newBookId = targetBookRow[BooksTable.id]
                val finalShelf = if (newBookId == oldBookId) {
                    oldShelf
                } else {
                    val existingNewShelf = BookshelfItemsTable.selectAll()
                        .where {
                            (BookshelfItemsTable.userId eq principal.userId) and
                                (BookshelfItemsTable.bookId eq newBookId)
                        }
                        .firstOrNull()

                    if (existingNewShelf != null) {
                        val oldChapterIdx = oldShelf[BookshelfItemsTable.progressChapterIdx]
                        val newChapterIdx = existingNewShelf[BookshelfItemsTable.progressChapterIdx]
                        if (oldChapterIdx > newChapterIdx || (newChapterIdx == 0 && existingNewShelf[BookshelfItemsTable.progressPct] == 0.0)) {
                            BookshelfItemsTable.update({
                                (BookshelfItemsTable.userId eq principal.userId) and
                                    (BookshelfItemsTable.bookId eq newBookId)
                            }) {
                                it[progressChapterIdx] = oldChapterIdx
                                it[progressCfi] = oldShelf[BookshelfItemsTable.progressCfi]
                                it[progressPct] = oldShelf[BookshelfItemsTable.progressPct]
                                it[progressTextPos] = oldShelf[BookshelfItemsTable.progressTextPos]
                                it[lastReadAt] = maxOf(oldShelf[BookshelfItemsTable.lastReadAt], existingNewShelf[BookshelfItemsTable.lastReadAt])
                            }
                        }
                    } else {
                        BookshelfItemsTable.insert {
                            it[userId] = principal.userId
                            it[bookId] = newBookId
                            it[groupName] = oldShelf[BookshelfItemsTable.groupName]
                            it[progressChapterIdx] = oldShelf[BookshelfItemsTable.progressChapterIdx]
                            it[progressCfi] = oldShelf[BookshelfItemsTable.progressCfi]
                            it[progressPct] = oldShelf[BookshelfItemsTable.progressPct]
                            it[progressTextPos] = oldShelf[BookshelfItemsTable.progressTextPos]
                            it[lastReadAt] = oldShelf[BookshelfItemsTable.lastReadAt]
                            it[hasUpdate] = false
                            it[lastSeenChapterCount] = targetBookRow[BooksTable.latestChapterCount]
                        }
                    }

                    BookshelfItemsTable.deleteWhere {
                        (BookshelfItemsTable.userId eq principal.userId) and
                            (BookshelfItemsTable.bookId eq oldBookId)
                    }
                    if (req.migrateAnnotations) {
                        services.maintenanceRepo.migrateUserAnnotationsOnSwitchSource(
                            userId = principal.userId,
                            oldBookId = oldBookId,
                            newBookId = newBookId,
                        )
                    }
                    BookshelfItemsTable.selectAll()
                        .where {
                            (BookshelfItemsTable.userId eq principal.userId) and
                                (BookshelfItemsTable.bookId eq newBookId)
                        }
                        .first()
                }

                BookshelfItemDto(
                    bookId = newBookId,
                    name = targetBookRow[BooksTable.name],
                    author = targetBookRow[BooksTable.author],
                    type = targetBookRow[BooksTable.type],
                    groupName = finalShelf[BookshelfItemsTable.groupName],
                    progressChapterIdx = finalShelf[BookshelfItemsTable.progressChapterIdx],
                    progressCfi = finalShelf[BookshelfItemsTable.progressCfi],
                    progressPct = finalShelf[BookshelfItemsTable.progressPct],
                    progressTextPos = finalShelf[BookshelfItemsTable.progressTextPos],
                    lastReadAt = finalShelf[BookshelfItemsTable.lastReadAt],
                    hasUpdate = finalShelf[BookshelfItemsTable.hasUpdate],
                    coverUrl = sanitizeHttpUrlOrNull(targetBookRow[BooksTable.coverUrl]),
                    latestChapter = targetBookRow[BooksTable.latestChapter],
                    sourceId = targetBookRow[BooksTable.sourceId],
                    intro = targetBookRow[BooksTable.intro],
                )
            }
            call.respond(HttpStatusCode.OK, switched)
        }
    }

    // -------------------------------------------------------------------------
    // Bookshelf Update Checks (bounded concurrency, skips open circuits)
    // -------------------------------------------------------------------------
    post("/bookshelf/check-updates") {
        val principal = requireAuth(call, arrayOf("bookshelf:write"))
        val response = withSearchSlot(services, principal.userId, call) {
            val shelfRows = dbQuery(db) {
                (BookshelfItemsTable innerJoin BooksTable)
                    .selectAll()
                    .where {
                        (BookshelfItemsTable.userId eq principal.userId) and
                            (BooksTable.type eq "ONLINE")
                    }
                    .toList()
            }

            if (shelfRows.isEmpty()) {
                return@withSearchSlot CheckUpdatesResponse(checked = 0, updated = 0, skipped = 0, failed = 0, items = emptyList())
            }

            val boundedRows = shelfRows.take(MAX_CHECK_UPDATES_BATCH_SIZE)
            val overflowSkipped = (shelfRows.size - boundedRows.size).coerceAtLeast(0)
            val sourceIds = boundedRows.mapNotNull { it[BooksTable.sourceId] }.distinct()
            val sourcesById = if (sourceIds.isEmpty()) {
                emptyMap()
            } else {
                dbQuery(db) {
                    BookSourcesTable.selectAll()
                        .where {
                            (BookSourcesTable.id inList sourceIds) and (
                                (BookSourcesTable.scope eq "PUBLIC") or
                                    (
                                        (BookSourcesTable.scope eq "PRIVATE") and
                                            (BookSourcesTable.ownerId eq principal.userId)
                                        )
                                )
                        }
                        .toList()
                        .associateBy { it[BookSourcesTable.id] }
                }
            }

            data class CheckContext(
                val bookId: Long,
                val bookUrl: String,
                val sourceId: Long,
                val sourceUrl: String,
                val sourceScope: String,
                val isSharedPublicBook: Boolean,
                val previousShelfSeenCount: Int?,
                val parsedSource: BookSource,
            )

            val contextsByBookKey = LinkedHashMap<String, CheckContext>()
            val targets = mutableListOf<UpdateCheckTarget>()
            val earlyItems = mutableListOf<CheckUpdateItemDto>()
            var updatedCount = 0
            var skippedCount = overflowSkipped
            var failedCount = 0
            val nowMs = System.currentTimeMillis()

            for (row in boundedRows) {
                val bookId = row[BooksTable.id]
                val sourceId = row[BooksTable.sourceId]
                val bookUrl = row[BooksTable.bookUrl]?.trim().orEmpty()
                val srcRow = sourceId?.let { sourcesById[it] }

                if (sourceId == null || bookUrl.isEmpty() || srcRow == null || !srcRow[BookSourcesTable.enabled]) {
                    failedCount++
                    earlyItems.add(
                        CheckUpdateItemDto(
                            bookId = bookId,
                            status = UpdateCheckStatus.ERROR.name,
                            latestChapter = row[BooksTable.latestChapter],
                            chapterCount = row[BooksTable.latestChapterCount],
                            error = "Book source unavailable",
                        ),
                    )
                    continue
                }
                val parsed = runCatching { BookSourceParser.parseSingle(srcRow[BookSourcesTable.rawJson]) }.getOrNull()
                if (parsed == null) {
                    failedCount++
                    earlyItems.add(
                        CheckUpdateItemDto(
                            bookId = bookId,
                            status = UpdateCheckStatus.ERROR.name,
                            latestChapter = row[BooksTable.latestChapter],
                            chapterCount = row[BooksTable.latestChapterCount],
                            error = "Invalid book source definition",
                        ),
                    )
                    continue
                }

                val isSharedPublicBook = (srcRow[BookSourcesTable.scope] == "PUBLIC") && (row[BooksTable.ownerId] == null)
                val shelfSeenCount = row[BookshelfItemsTable.lastSeenChapterCount]
                val dbLatestCount = row[BooksTable.latestChapterCount]
                val alreadyHasUnseenPublicUpdate = isSharedPublicBook && dbLatestCount != null && (
                    (shelfSeenCount != null && shelfSeenCount < dbLatestCount) ||
                        (shelfSeenCount == null && row[BookshelfItemsTable.hasUpdate])
                    )
                if (alreadyHasUnseenPublicUpdate) {
                    dbQuery(db) {
                        BookshelfItemsTable.update({
                            (BookshelfItemsTable.userId eq principal.userId) and
                                (BookshelfItemsTable.bookId eq bookId)
                        }) {
                            it[hasUpdate] = true
                            it[lastSeenChapterCount] = dbLatestCount
                        }
                    }
                    updatedCount++
                    earlyItems.add(
                        CheckUpdateItemDto(
                            bookId = bookId,
                            status = UpdateCheckStatus.UPDATED.name,
                            latestChapter = row[BooksTable.latestChapter],
                            chapterCount = dbLatestCount,
                        ),
                    )
                    continue
                }

                if (services.isBookCheckOnCooldown(principal.userId, bookId, nowMs)) {
                    skippedCount++
                    earlyItems.add(
                        CheckUpdateItemDto(
                            bookId = bookId,
                            status = "SKIPPED_COOLDOWN",
                            latestChapter = row[BooksTable.latestChapter],
                            chapterCount = dbLatestCount,
                            error = "Checked recently; please wait before retrying",
                        ),
                    )
                    continue
                }

                services.recordBookCheck(principal.userId, bookId, nowMs)
                val bookKey = bookId.toString()
                contextsByBookKey[bookKey] = CheckContext(
                    bookId = bookId,
                    bookUrl = bookUrl,
                    sourceId = sourceId,
                    sourceUrl = srcRow[BookSourcesTable.sourceUrl],
                    sourceScope = srcRow[BookSourcesTable.scope],
                    isSharedPublicBook = isSharedPublicBook,
                    previousShelfSeenCount = shelfSeenCount,
                    parsedSource = parsed,
                )
                targets.add(
                    UpdateCheckTarget(
                        bookKey = bookKey,
                        sourceId = sourceId.toString(),
                        host = null,
                        currentLatestTitle = row[BooksTable.latestChapter],
                        currentChapterCount = shelfSeenCount ?: dbLatestCount,
                    ),
                )
            }

            val results = if (targets.isEmpty()) {
                emptyList()
            } else {
                services.bookUpdateScheduler.checkBatch(targets) { target ->
                    val ctx = contextsByBookKey.getValue(target.bookKey)
                    runInterruptible(Dispatchers.IO) {
                        val userCtx = services.newUserSourceContext(principal.userId, ctx.sourceId, ctx.sourceUrl)
                        val info = if (ctx.parsedSource.ruleBookInfo != null) {
                            runCatching {
                                services.bookSourceRunner.getBookInfo(ctx.parsedSource, ctx.bookUrl, userCtx, services.httpFetcher)
                            }.getOrNull()
                        } else {
                            null
                        }
                        val tocUrl = info?.tocUrl?.takeIf { it.isNotBlank() } ?: ctx.bookUrl
                        val chapters = services.bookSourceRunner.getChapterList(
                            source = ctx.parsedSource,
                            tocUrl = tocUrl,
                            userCtx = userCtx,
                            fetcher = services.httpFetcher,
                        )
                        val lastReadable = chapters.lastOrNull { !it.isVolume && it.title.isNotBlank() }?.title
                            ?: info?.lastChapter?.takeIf { it.isNotBlank() }
                        UpdateCheckSnapshot(
                            latestTitle = lastReadable,
                            chapterCount = chapters.size,
                        )
                    }
                }
            }

            val now = System.currentTimeMillis()
            val finalItems = mutableListOf<CheckUpdateItemDto>()
            finalItems.addAll(earlyItems)

            for (result in results) {
                val ctx = contextsByBookKey[result.bookKey] ?: continue
                persistSourceHealth(ctx.sourceId)
                val hideDetail = ctx.sourceScope == "PUBLIC" && !principal.isAdmin
                val safeError = when (result.status) {
                    UpdateCheckStatus.ERROR -> if (hideDetail) "Update check failed" else result.errorMessage?.take(200)
                    UpdateCheckStatus.SKIPPED_CIRCUIT_OPEN -> "Source circuit breaker open"
                    else -> null
                }

                when (result.status) {
                    UpdateCheckStatus.UPDATED -> updatedCount++
                    UpdateCheckStatus.SKIPPED_CIRCUIT_OPEN -> skippedCount++
                    UpdateCheckStatus.ERROR -> failedCount++
                    UpdateCheckStatus.UNCHANGED -> Unit
                }

                dbQuery(db) {
                    val resultCount = result.chapterCount
                    if (ctx.isSharedPublicBook) {
                        // Never write per-user cookie-driven lastCheckError onto shared PUBLIC BooksTable rows!
                        if (result.status == UpdateCheckStatus.UPDATED || result.status == UpdateCheckStatus.UNCHANGED) {
                            val currentBook = BooksTable.selectAll()
                                .where { BooksTable.id eq ctx.bookId }
                                .firstOrNull()
                            val dbPrevCount = currentBook?.get(BooksTable.latestChapterCount)
                            val canUpdateSharedMeta = resultCount == null || dbPrevCount == null || resultCount >= dbPrevCount
                            if (canUpdateSharedMeta) {
                                BooksTable.update({ BooksTable.id eq ctx.bookId }) {
                                    it[lastCheckedAt] = now
                                    result.latestTitle?.trim()?.takeIf { t -> t.isNotEmpty() }?.let { t ->
                                        it[latestChapter] = t.take(255)
                                    }
                                    if (resultCount != null) {
                                        it[latestChapterCount] = resultCount
                                    }
                                    it[updatedAt] = now
                                }
                            }
                            if (dbPrevCount != null && resultCount != null && resultCount > dbPrevCount) {
                                BookshelfItemsTable.update({
                                    (BookshelfItemsTable.bookId eq ctx.bookId) and (
                                        BookshelfItemsTable.lastSeenChapterCount.isNull() or
                                            (BookshelfItemsTable.lastSeenChapterCount less resultCount)
                                        )
                                }) {
                                    it[hasUpdate] = true
                                }
                            } else if (result.status == UpdateCheckStatus.UPDATED && resultCount != null) {
                                BookshelfItemsTable.update({
                                    (BookshelfItemsTable.bookId eq ctx.bookId) and (
                                        BookshelfItemsTable.lastSeenChapterCount.isNull() or
                                            (BookshelfItemsTable.lastSeenChapterCount lessEq resultCount)
                                        )
                                }) {
                                    it[hasUpdate] = true
                                }
                            }
                        }
                    } else {
                        BooksTable.update({ BooksTable.id eq ctx.bookId }) {
                            it[lastCheckedAt] = now
                            it[lastCheckError] = safeError
                            if (result.status == UpdateCheckStatus.UPDATED || result.status == UpdateCheckStatus.UNCHANGED) {
                                result.latestTitle?.trim()?.takeIf { t -> t.isNotEmpty() }?.let { t ->
                                    it[latestChapter] = t.take(255)
                                }
                                if (resultCount != null) {
                                    it[latestChapterCount] = resultCount
                                }
                                it[updatedAt] = now
                            }
                        }
                    }

                    if (result.status == UpdateCheckStatus.UPDATED || result.status == UpdateCheckStatus.UNCHANGED) {
                        val shouldAdvanceSeen = resultCount != null &&
                            (ctx.previousShelfSeenCount == null || resultCount >= ctx.previousShelfSeenCount)
                        if (result.status == UpdateCheckStatus.UPDATED || shouldAdvanceSeen) {
                            BookshelfItemsTable.update({
                                (BookshelfItemsTable.userId eq principal.userId) and
                                    (BookshelfItemsTable.bookId eq ctx.bookId)
                            }) {
                                if (result.status == UpdateCheckStatus.UPDATED) {
                                    it[hasUpdate] = true
                                }
                                if (shouldAdvanceSeen) {
                                    it[lastSeenChapterCount] = resultCount
                                }
                            }
                        }
                    }
                }

                finalItems.add(
                    CheckUpdateItemDto(
                        bookId = ctx.bookId,
                        status = result.status.name,
                        latestChapter = result.latestTitle,
                        chapterCount = result.chapterCount,
                        error = safeError,
                    ),
                )
            }

            CheckUpdatesResponse(
                checked = results.size + earlyItems.size,
                updated = updatedCount,
                skipped = skippedCount,
                failed = failedCount,
                items = finalItems,
            )
        }

        call.respond(response)
    }
}

private suspend fun loadAccessibleSourceOrThrow(
    db: org.jetbrains.exposed.v1.jdbc.Database,
    sourceId: Long,
    principal: AuthPrincipal,
): ResultRow {
    val row = dbQuery(db) {
        BookSourcesTable.selectAll()
            .where { BookSourcesTable.id eq sourceId }
            .firstOrNull()
    } ?: throw AuthException(404, "Source not found")
    val scope = row[BookSourcesTable.scope]
    val ownerId = row[BookSourcesTable.ownerId]
    if (scope == "PRIVATE" && ownerId != principal.userId) {
        throw AuthException(403, "Cannot access another user's PRIVATE source")
    }
    return row
}

private fun authorizeSubscriptionRow(row: ResultRow, principal: AuthPrincipal) {
    val scope = row[SourceSubscriptionsTable.scope]
    val ownerId = row[SourceSubscriptionsTable.ownerId]
    if (scope == "PUBLIC" && !principal.isAdmin) {
        throw AuthException(403, "Admin role required to manage PUBLIC subscriptions")
    }
    if (scope == "PRIVATE" && ownerId != principal.userId) {
        throw AuthException(403, "Cannot access another user's PRIVATE subscription")
    }
}

private suspend fun <T> withSearchSlot(
    services: AppServices,
    userId: Long,
    call: ApplicationCall,
    block: suspend () -> T,
): T {
    if (!services.tryAcquireSearchSlot(userId)) {
        call.response.header(HttpHeaders.RetryAfter, "2")
        throw AuthException(
            429,
            "Too many concurrent outbound requests; please wait for an active request to finish",
        )
    }
    try {
        return block()
    } finally {
        services.releaseSearchSlot(userId)
    }
}

private fun subscriptionRowToDto(row: ResultRow, isAdmin: Boolean): SubscriptionDto {
    val scope = row[SourceSubscriptionsTable.scope]
    val rawError = row[SourceSubscriptionsTable.lastError]
    val maskedError = if (scope == "PUBLIC" && !isAdmin && rawError != null) {
        SUBSCRIPTION_GENERIC_ERROR
    } else {
        rawError
    }
    return SubscriptionDto(
        id = row[SourceSubscriptionsTable.id],
        scope = scope,
        ownerId = row[SourceSubscriptionsTable.ownerId],
        name = row[SourceSubscriptionsTable.name],
        subscriptionUrl = row[SourceSubscriptionsTable.subscriptionUrl],
        enabled = row[SourceSubscriptionsTable.enabled],
        syncIntervalMinutes = row[SourceSubscriptionsTable.syncIntervalMinutes],
        lastSyncedAt = row[SourceSubscriptionsTable.lastSyncedAt],
        lastStatus = row[SourceSubscriptionsTable.lastStatus],
        lastError = maskedError,
        lastAddedCount = row[SourceSubscriptionsTable.lastAddedCount],
        lastUpdatedCount = row[SourceSubscriptionsTable.lastUpdatedCount],
    )
}

private fun toSourceStateSummary(sourceId: Long, state: UserSourceState?): SourceStateSummaryDto {
    if (state == null) {
        return SourceStateSummaryDto(
            sourceId = sourceId,
            configured = false,
            hasCookies = false,
            hasLoginHeader = false,
            cookieKeys = emptyList(),
            variableKeys = emptyList(),
            updatedAt = null,
        )
    }
    val hasCookies = !state.cookies.isNullOrBlank()
    val hasLoginHeader = !state.loginHeader.isNullOrBlank()
    val cookieKeys = extractCookieKeys(state.cookies)
    val variableKeys = extractVariableKeys(state.variablesJson)
    val configured = hasCookies || hasLoginHeader || variableKeys.isNotEmpty()
    return SourceStateSummaryDto(
        sourceId = sourceId,
        configured = configured,
        hasCookies = hasCookies,
        hasLoginHeader = hasLoginHeader,
        cookieKeys = cookieKeys,
        variableKeys = variableKeys,
        updatedAt = state.updatedAt,
    )
}

private fun extractCookieKeys(rawCookies: String?): List<String> {
    val trimmed = rawCookies?.trim().orEmpty()
    if (trimmed.isEmpty()) return emptyList()
    val keys = LinkedHashSet<String>()
    if (trimmed.startsWith("{")) {
        val obj = runCatching { phase2Json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
        if (obj != null) {
            obj.values.forEach { elem ->
                val str = (elem as? JsonPrimitive)?.content ?: return@forEach
                keys.addAll(parseCookieHeaderNames(str))
            }
            return keys.toList()
        }
    }
    keys.addAll(parseCookieHeaderNames(trimmed))
    return keys.toList()
}

private fun parseCookieHeaderNames(cookieHeader: String): List<String> {
    val names = mutableListOf<String>()
    cookieHeader.split(';').forEach { segment ->
        val trimmed = segment.trim()
        val eq = trimmed.indexOf('=')
        if (eq > 0) {
            val name = trimmed.substring(0, eq).trim()
            if (name.isNotEmpty() && name.lowercase() !in COOKIE_ATTRIBUTE_NAMES) {
                names.add(name)
            }
        }
    }
    return names
}

private fun extractVariableKeys(rawVarsJson: String?): List<String> {
    val trimmed = rawVarsJson?.trim().orEmpty()
    if (trimmed.isEmpty()) return emptyList()
    val obj = runCatching { phase2Json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull() ?: return emptyList()
    return obj.keys.sorted()
}

private fun resolvePlainUrl(rawUrl: String, sourceBaseUrl: String, page: Int): String {
    val substituted = rawUrl.trim().replace("{{page}}", page.toString())
    val hasScheme = Regex("^[A-Za-z][A-Za-z0-9+.-]*:").containsMatchIn(substituted)
    return if (hasScheme) {
        substituted
    } else {
        try {
            URI(sourceBaseUrl).resolve(substituted).toString()
        } catch (_: Exception) {
            throw AuthException(400, "Invalid relative URL template")
        }
    }
}

private fun validateDebugUrlStrict(
    rawUrl: String,
    sourceBaseUrl: String,
    page: Int,
    stage: String,
    allowPrivateHosts: Boolean,
    allowBenchmarkFakeIp: Boolean = false,
    allowedExploreTemplates: Set<String> = emptySet(),
) {
    val trimmed = rawUrl.trim()
    if (trimmed.isEmpty() || trimmed.length > 2_048) {
        throw AuthException(400, "url must be 1..2048 characters")
    }
    if (trimmed.any { it.code in 0..0x1F || it.code == 0x7F }) {
        throw AuthException(400, "url contains invalid control characters")
    }
    if (stage == "EXPLORE" && trimmed in allowedExploreTemplates) {
        val parsed = UrlTemplateBuilder.parse(trimmed)
        val candidateUrl = resolvePlainUrl(parsed.urlTemplate, sourceBaseUrl, page)
        SsrfGuard.validateUrl(
            candidateUrl,
            allowPrivateHosts = allowPrivateHosts,
            allowBenchmarkFakeIp = allowBenchmarkFakeIp,
        )
        return
    }
    if (trimmed.contains("@js:", ignoreCase = true) || trimmed.contains("<js>", ignoreCase = true)) {
        throw AuthException(400, "Inline JS expressions are not allowed in debug url")
    }
    val parsed = UrlTemplateBuilder.parse(trimmed)
    if (parsed.urlTemplate != trimmed || commaOptionRegex.containsMatchIn(trimmed)) {
        throw AuthException(400, "URL option overrides are not allowed in debug url")
    }
    if (trimmed.contains("{{")) {
        if (stage != "EXPLORE" || trimmed.replace("{{page}}", "").contains("{{")) {
            throw AuthException(400, "Template expressions are not allowed in debug url")
        }
    }
    val candidateUrl = resolvePlainUrl(trimmed, sourceBaseUrl, page)
    SsrfGuard.validateUrl(
        candidateUrl,
        allowPrivateHosts = allowPrivateHosts,
        allowBenchmarkFakeIp = allowBenchmarkFakeIp,
    )
}

private fun sha256Hex(text: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(StandardCharsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
