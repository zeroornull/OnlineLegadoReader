package com.onlinereader.api

import com.onlinereader.cache.BookCacheJobStatus
import com.onlinereader.cache.BookCacheOutcome
import com.onlinereader.cache.CachedToc
import com.onlinereader.cache.CachedTocEntry
import com.onlinereader.crawler.ChapterTitleMatcher
import com.onlinereader.crawler.CircuitState
import com.onlinereader.crawler.FallbackCandidate
import com.onlinereader.crawler.FallbackCandidateSource
import com.onlinereader.crawler.FallbackChapterHit
import com.onlinereader.crawler.FallbackQuery
import com.onlinereader.crawler.FallbackResolutionResult
import com.onlinereader.crawler.PrimaryChapterOutcome
import com.onlinereader.crawler.SearchSourceEvent
import com.onlinereader.crawler.SearchSourceTarget
import com.onlinereader.crawler.SsrfBlockedException
import com.onlinereader.crawler.SsrfGuard
import com.onlinereader.crawler.SuspiciousChapterDetector
import com.onlinereader.db.BookSourcesTable
import com.onlinereader.db.BooksTable
import com.onlinereader.db.BookshelfItemsTable
import com.onlinereader.db.UsersTable
import com.onlinereader.localbook.ArchiveBookSpec
import com.onlinereader.localbook.ArchiveChapter
import com.onlinereader.localbook.QuotaExceededException
import com.onlinereader.source.model.BookSource
import com.onlinereader.source.model.BookSourceParser
import com.onlinereader.source.model.ChapterItem
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

private const val MAX_ARCHIVE_REQUEST_BYTES = 4L * 1024L
private const val MAX_ARCHIVE_CHAPTERS = 5_000
private const val MAX_ARCHIVE_CONCURRENCY = 1
private const val MAX_ARCHIVE_COVER_BYTES = 2 * 1024 * 1024
private const val ARCHIVE_COVER_TIMEOUT_MS = 3_500L
private const val MAX_CACHE_REQUEST_BYTES = 4L * 1024L
private const val MAX_CACHE_CHAPTERS = 5_000
private const val DEFAULT_CACHE_AFTER_COUNT = 50
private const val MAX_FALLBACK_DISCOVERY_SOURCES = 6
private const val MAX_FALLBACK_MATCHED_SOURCES = 3
private const val FALLBACK_SEARCH_TIMEOUT_MS = 4_500L

private fun cachePinOwner(userId: Long): String = "u:$userId"
private fun cacheJobKey(userId: Long, bookId: Long): String = "u:$userId:b:$bookId"

private fun BookCacheJobStatus.toDto(): BookCacheJobStatusDto = BookCacheJobStatusDto(
    jobKey = jobKey,
    jobId = jobId,
    running = running,
    cancelled = cancelled,
    total = total,
    processed = processed,
    cached = cached,
    skipped = skipped,
    failed = failed,
    startedAt = startedAt,
    finishedAt = finishedAt,
    errorMessage = errorMessage,
    currentConcurrency = currentConcurrency,
    rateLimited = rateLimited,
    cooldownRemainingMs = cooldownRemainingMs,
    failedIndices = failedIndices,
)

private val archiveJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

internal data class FallbackSourceEntry(
    val id: Long,
    val name: String,
    val sourceUrl: String,
    val scope: String,
    val parsed: BookSource,
    val healthScore: Double,
)

internal data class MatchedFallbackBook(
    val source: FallbackSourceEntry,
    val bookUrl: String,
    val title: String,
    val healthScore: Double,
)

/**
 * Per-request memoization helper so multi-chapter archive runs discover fallback candidates
 * and fetch candidate TOCs at most once per matched `(sourceId, bookUrl)`.
 */
internal class FallbackSessionCache {
    private val discoveryMutex = Mutex()

    @Volatile
    private var discovered: List<MatchedFallbackBook>? = null
    private val tocCache = ConcurrentHashMap<String, List<ChapterItem>>()

    suspend fun getOrDiscover(loader: suspend () -> List<MatchedFallbackBook>): List<MatchedFallbackBook> {
        discovered?.let { return it }
        return discoveryMutex.withLock {
            discovered ?: loader().also { discovered = it }
        }
    }

    fun getCachedToc(sourceId: Long, bookUrl: String): List<ChapterItem>? =
        tocCache["$sourceId:$bookUrl"]

    fun putCachedToc(sourceId: Long, bookUrl: String, chapters: List<ChapterItem>) {
        tocCache["$sourceId:$bookUrl"] = chapters
    }
}

/**
 * Resolves a missing or suspicious chapter from healthy accessible fallback sources
 * (`PUBLIC` + caller's own `PRIVATE`, excluding the primary source).
 *
 * Security invariants:
 * - Never poisons the primary chapter cache (returns an ephemeral [FallbackResolutionResult]).
 * - Never bypasses SSRF checks; candidate fetches always run through [AppServices.httpFetcher].
 * - Always creates a fresh [com.onlinereader.source.http.UserSourceContext] per `(userId, sourceId)`.
 * - Never fails a chapter read with `429` if the per-user search slot is busy.
 */
internal suspend fun resolveChapterFallback(
    services: AppServices,
    principal: AuthPrincipal,
    ctx: OnlineBookContext,
    bookName: String,
    bookAuthor: String,
    entry: CachedTocEntry,
    readableTargetIndex: Int,
    primaryOutcome: PrimaryChapterOutcome,
    alreadyHoldsSearchSlot: Boolean,
    sessionCache: FallbackSessionCache? = null,
): FallbackResolutionResult? {
    val db = services.dbHandle.database
    val primarySourceId = ctx.sourceRow[BookSourcesTable.id]
    val primarySourceName = ctx.sourceRow[BookSourcesTable.name]

    val acquiredSlot = if (alreadyHoldsSearchSlot) {
        false
    } else {
        if (!services.tryAcquireSearchSlot(principal.userId)) {
            return null
        }
        true
    }

    try {
        val discover: suspend () -> List<MatchedFallbackBook> = {
            discoverFallbackBooks(
                services = services,
                db = db,
                principal = principal,
                primarySourceId = primarySourceId,
                primaryBookUrl = ctx.bookUrl,
                bookName = bookName,
                bookAuthor = bookAuthor,
            )
        }
        val matchedBooks = sessionCache?.getOrDiscover(discover) ?: discover()
        if (matchedBooks.isEmpty()) {
            return null
        }

        val candidates = matchedBooks.map { match ->
            FallbackCandidateSource(
                sourceId = match.source.id.toString(),
                sourceName = match.source.name,
                host = null,
                healthScore = match.healthScore,
                payload = match,
            )
        }

        val result = services.chapterFallbackResolver.resolve(
            primarySourceId = primarySourceId.toString(),
            primarySourceName = primarySourceName,
            primaryChapterUrl = entry.url,
            primaryOutcome = primaryOutcome,
            candidates = candidates,
        ) { candidate ->
            val matched = candidate.payload
            val src = matched.source
            val chapterItems = sessionCache?.getCachedToc(src.id, matched.bookUrl) ?: run {
                val loaded = runInterruptible(Dispatchers.IO) {
                    val userCtx = services.newUserSourceContext(
                        userId = principal.userId,
                        sourceId = src.id,
                        sourceUrl = src.sourceUrl,
                    )
                    val bookInfo = if (src.parsed.ruleBookInfo != null) {
                        runCatching {
                            services.bookSourceRunner.getBookInfo(
                                source = src.parsed,
                                bookUrl = matched.bookUrl,
                                userCtx = userCtx,
                                fetcher = services.httpFetcher,
                            )
                        }.getOrNull()
                    } else {
                        null
                    }
                    val tocUrl = bookInfo?.tocUrl?.takeIf { it.isNotBlank() } ?: matched.bookUrl
                    services.bookSourceRunner.getChapterList(
                        source = src.parsed,
                        tocUrl = tocUrl,
                        userCtx = userCtx,
                        fetcher = services.httpFetcher,
                    )
                }
                sessionCache?.putCachedToc(src.id, matched.bookUrl, loaded)
                loaded
            }

            val readableChapters = chapterItems.filter { !it.isVolume && it.url.isNotBlank() }
            if (readableChapters.isEmpty()) {
                return@resolve null
            }
            val matchedIdx = ChapterTitleMatcher.findBestMatchingChapterIndex(
                targetTitle = entry.title,
                targetIndex = readableTargetIndex,
                candidateTitles = readableChapters.map { it.title },
            ) ?: return@resolve null

            val targetChapter = readableChapters[matchedIdx]
            val contentResult = runInterruptible(Dispatchers.IO) {
                val userCtx = services.newUserSourceContext(
                    userId = principal.userId,
                    sourceId = src.id,
                    sourceUrl = src.sourceUrl,
                )
                services.bookSourceRunner.getChapterContent(
                    source = src.parsed,
                    chapterUrl = targetChapter.url,
                    userCtx = userCtx,
                    fetcher = services.httpFetcher,
                    chapterTitle = targetChapter.title,
                )
            }
            FallbackChapterHit(
                title = contentResult.title?.takeIf { it.isNotBlank() } ?: targetChapter.title,
                chapterUrl = targetChapter.url,
                content = contentResult.content,
            )
        }

        if (result != null) {
            for (attempt in result.attempts) {
                attempt.sourceId.toLongOrNull()?.let { services.persistSourceHealthIfNeeded(it) }
            }
        }
        return result
    } finally {
        if (acquiredSlot) {
            services.releaseSearchSlot(principal.userId)
        }
    }
}

private suspend fun discoverFallbackBooks(
    services: AppServices,
    db: org.jetbrains.exposed.v1.jdbc.Database,
    principal: AuthPrincipal,
    primarySourceId: Long,
    primaryBookUrl: String,
    bookName: String,
    bookAuthor: String,
): List<MatchedFallbackBook> {
    val cleanBookName = bookName.trim()
    if (cleanBookName.isEmpty()) {
        return emptyList()
    }

    val candidateRows = dbQuery(db) {
        BookSourcesTable.selectAll()
            .where {
                (BookSourcesTable.enabled eq true) and
                    (BookSourcesTable.id neq primarySourceId) and
                    (
                        (BookSourcesTable.scope eq "PUBLIC") or
                            (
                                (BookSourcesTable.scope eq "PRIVATE") and
                                    (BookSourcesTable.ownerId eq principal.userId)
                                )
                        )
            }
            .toList()
    }
    if (candidateRows.isEmpty()) {
        return emptyList()
    }

    data class RankedSourceRow(
        val entry: FallbackSourceEntry,
        val effectiveHealth: Double,
        val effectiveLatency: Double,
    )

    val rankedSources = candidateRows.mapNotNull { row ->
        val id = row[BookSourcesTable.id]
        val snap = services.sourceHealthTracker.snapshot(id.toString())
        if (snap.circuitState == CircuitState.OPEN) {
            return@mapNotNull null
        }
        val parsed = runCatching { BookSourceParser.parseSingle(row[BookSourcesTable.rawJson]) }.getOrNull()
            ?: return@mapNotNull null
        val hasLiveMetrics = snap.successCount > 0L || snap.failureCount > 0L || snap.failStreak > 0
        val effectiveHealth = if (hasLiveMetrics) snap.healthScore else row[BookSourcesTable.healthScore]
        val effectiveLatency = when {
            hasLiveMetrics && snap.successCount > 0L -> snap.avgLatencyMs
            row[BookSourcesTable.avgLatencyMs] > 0 -> row[BookSourcesTable.avgLatencyMs].toDouble()
            else -> Double.POSITIVE_INFINITY
        }
        RankedSourceRow(
            entry = FallbackSourceEntry(
                id = id,
                name = row[BookSourcesTable.name],
                sourceUrl = row[BookSourcesTable.sourceUrl],
                scope = row[BookSourcesTable.scope],
                parsed = parsed,
                healthScore = effectiveHealth,
            ),
            effectiveHealth = effectiveHealth,
            effectiveLatency = effectiveLatency,
        )
    }
        .sortedWith(
            compareByDescending<RankedSourceRow> { it.effectiveHealth }
                .thenBy { it.effectiveLatency }
                .thenBy { it.entry.id },
        )
        .take(MAX_FALLBACK_DISCOVERY_SOURCES)

    if (rankedSources.isEmpty()) {
        return emptyList()
    }

    val sourceById = rankedSources.associate { it.entry.id to it.entry }
    val targets = rankedSources.map { ranked ->
        SearchSourceTarget(
            sourceId = ranked.entry.id.toString(),
            sourceName = ranked.entry.name,
            host = null,
            payload = ranked.entry,
        )
    }

    val collected = mutableListOf<FallbackCandidate>()
    withTimeoutOrNull(FALLBACK_SEARCH_TIMEOUT_MS) {
        services.searchScheduler.search(targets) { target ->
            val src = target.payload
            val rawResults = runInterruptible(Dispatchers.IO) {
                val userCtx = services.newUserSourceContext(
                    userId = principal.userId,
                    sourceId = src.id,
                    sourceUrl = src.sourceUrl,
                )
                services.bookSourceRunner.search(
                    source = src.parsed,
                    keyword = cleanBookName,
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
                    event.sourceId.toLongOrNull()?.let { services.persistSourceHealthIfNeeded(it) }
                    event.items.forEach { c -> collected.add(c.copy(latencyMs = event.latencyMs)) }
                }
                is SearchSourceEvent.Error -> {
                    event.sourceId.toLongOrNull()?.let { services.persistSourceHealthIfNeeded(it) }
                }
                else -> Unit
            }
        }
    }

    if (collected.isEmpty()) {
        return emptyList()
    }

    val rankedMatches = services.sourceFallbackSelector.select(
        query = FallbackQuery(
            title = cleanBookName,
            author = bookAuthor.trim().takeIf { it.isNotEmpty() },
            excludeSourceId = primarySourceId.toString(),
            excludeBookUrl = primaryBookUrl,
        ),
        candidates = collected,
        maxResults = MAX_FALLBACK_MATCHED_SOURCES,
        includeOpenCircuit = false,
    )

    return rankedMatches.mapNotNull { ranked ->
        val sourceIdLong = ranked.candidate.sourceId.toLongOrNull() ?: return@mapNotNull null
        val srcEntry = sourceById[sourceIdLong] ?: return@mapNotNull null
        MatchedFallbackBook(
            source = srcEntry,
            bookUrl = ranked.candidate.bookUrl,
            title = ranked.candidate.title,
            healthScore = ranked.healthScore,
        )
    }
}

private data class ArchivedChapterOutcome(
    val order: Int,
    val title: String,
    val content: String?,
    val fallbackUsed: Boolean,
    val ssrfError: SsrfBlockedException? = null,
)

internal fun Route.registerArchiveAndFallbackRoutes(
    services: AppServices,
    requireSessionAuth: suspend (ApplicationCall) -> AuthPrincipal,
    authorizeBookRow: suspend (Long, AuthPrincipal) -> ResultRow,
    resolveOnlineBookContext: suspend (ResultRow, AuthPrincipal, Boolean) -> OnlineBookContext,
    loadOrFetchOnlineToc: suspend (OnlineBookContext, AuthPrincipal) -> CachedToc,
    buildTocCacheKey: (OnlineBookContext, Long) -> String,
    buildChapterCacheKey: (OnlineBookContext, String, Long) -> String,
    fetchAndCacheOnlineChapter: suspend (
        OnlineBookContext,
        CachedTocEntry,
        String,
        Long,
        Boolean,
        String?,
    ) -> com.onlinereader.cache.CachedChapter,
) {
    val db = services.dbHandle.database
    val config = services.config
    val bookStorage = services.bookStorage

    post("/books/{id}/archive") {
        val principal = requireSessionAuth(call)
        val bookId = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid book id")
        val bookRow = authorizeBookRow(bookId, principal)
        if (bookRow[BooksTable.type] != "ONLINE") {
            throw AuthException(400, "Only ONLINE books can be archived")
        }

        val bodyText = call.receiveTextBounded(MAX_ARCHIVE_REQUEST_BYTES)
        val req = if (bodyText.isBlank()) {
            ArchiveBookRequest()
        } else {
            archiveJson.decodeFromString<ArchiveBookRequest>(bodyText)
        }
        val format = req.format.trim().uppercase()
        if (format != "EPUB" && format != "TXT") {
            throw AuthException(400, "Unsupported archive format; expected EPUB or TXT")
        }
        val maxChapters = req.maxChapters.coerceIn(1, MAX_ARCHIVE_CHAPTERS)

        val response = withSearchSlot(services, principal.userId, call) {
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
            if (usedBytes >= quotaBytes) {
                throw QuotaExceededException(usedBytes = usedBytes, incomingBytes = 1L, maxQuotaBytes = quotaBytes)
            }

            val ctx = resolveOnlineBookContext(bookRow, principal, true)
            val toc = loadOrFetchOnlineToc(ctx, principal)
            val skippedChapters = toc.chapters.count { it.isVolume || it.url.isBlank() }
            val readableEntries = toc.chapters
                .filter { !it.isVolume && it.url.isNotBlank() }
                .take(maxChapters)

            val bookTitle = (toc.title?.takeIf { it.isNotBlank() } ?: bookRow[BooksTable.name])
                .trim()
                .ifBlank { "Untitled" }
                .take(200)
            val bookAuthor = (toc.author?.takeIf { it.isNotBlank() } ?: bookRow[BooksTable.author])
                .trim()
                .take(255)
            val bookIntro = (toc.intro?.takeIf { it.isNotBlank() } ?: bookRow[BooksTable.intro])
                ?.take(4_000)

            val fallbackSession = FallbackSessionCache()
            val semaphore = Semaphore(MAX_ARCHIVE_CONCURRENCY)

            val outcomes = coroutineScope {
                readableEntries.mapIndexed { readableIdx, entry ->
                    async {
                        semaphore.withPermit {
                            val cacheKey = buildChapterCacheKey(ctx, entry.url, principal.userId)
                            var primaryOutcome: PrimaryChapterOutcome? = null
                            var primarySsrf: SsrfBlockedException? = null
                            var primaryTitle = entry.title
                            var primaryContent: String? = null

                            val cachedHit = services.chapterCache.get(cacheKey)
                            if (cachedHit != null) {
                                primaryTitle = cachedHit.title.ifBlank { entry.title }
                                primaryContent = cachedHit.content
                                primaryOutcome = PrimaryChapterOutcome.Success(
                                    content = cachedHit.content,
                                    title = primaryTitle,
                                )
                            } else {
                                try {
                                    val fetched = services.chapterSingleFlight.execute(cacheKey) {
                                        services.chapterCache.get(cacheKey)?.let { return@execute it }
                                        fetchAndCacheOnlineChapter(ctx, entry, cacheKey, principal.userId, false, null)
                                    }
                                    primaryTitle = fetched.title.ifBlank { entry.title }
                                    primaryContent = fetched.content
                                    primaryOutcome = PrimaryChapterOutcome.Success(
                                        content = fetched.content,
                                        title = primaryTitle,
                                    )
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (se: SsrfBlockedException) {
                                    primarySsrf = se
                                } catch (e: Exception) {
                                    val unwrapped = SsrfGuard.unwrapSsrfException(e)
                                    if (unwrapped != null) {
                                        primarySsrf = unwrapped
                                    } else {
                                        primaryOutcome = PrimaryChapterOutcome.Failure(
                                            error = e.message ?: "primary_failed",
                                            errorCode = e.javaClass.simpleName,
                                        )
                                    }
                                }
                            }

                            if (primarySsrf != null) {
                                return@withPermit ArchivedChapterOutcome(
                                    order = readableIdx,
                                    title = entry.title,
                                    content = null,
                                    fallbackUsed = false,
                                    ssrfError = primarySsrf,
                                )
                            }

                            val outcome = primaryOutcome!!
                            val needsFallback = when (outcome) {
                                is PrimaryChapterOutcome.Failure -> true
                                is PrimaryChapterOutcome.Success ->
                                    SuspiciousChapterDetector.assess(outcome.content).isSuspicious
                            }

                            if (!needsFallback) {
                                val text = primaryContent?.takeIf { it.isNotBlank() }
                                return@withPermit ArchivedChapterOutcome(
                                    order = readableIdx,
                                    title = primaryTitle,
                                    content = text,
                                    fallbackUsed = false,
                                )
                            }

                            val resolved = resolveChapterFallback(
                                services = services,
                                principal = principal,
                                ctx = ctx,
                                bookName = bookTitle,
                                bookAuthor = bookAuthor,
                                entry = entry,
                                readableTargetIndex = readableIdx,
                                primaryOutcome = outcome,
                                alreadyHoldsSearchSlot = true,
                                sessionCache = fallbackSession,
                            )

                            when {
                                resolved != null && resolved.fallbackUsed && resolved.content.isNotBlank() ->
                                    ArchivedChapterOutcome(
                                        order = readableIdx,
                                        title = resolved.title.ifBlank { entry.title },
                                        content = resolved.content,
                                        fallbackUsed = true,
                                    )
                                primaryContent != null && primaryContent.isNotBlank() ->
                                    ArchivedChapterOutcome(
                                        order = readableIdx,
                                        title = primaryTitle,
                                        content = primaryContent,
                                        fallbackUsed = false,
                                    )
                                else ->
                                    ArchivedChapterOutcome(
                                        order = readableIdx,
                                        title = entry.title,
                                        content = null,
                                        fallbackUsed = false,
                                    )
                            }
                        }
                    }
                }.awaitAll()
            }

            val ordered = outcomes.sortedBy { it.order }
            val archivedChaptersList = ordered.mapNotNull { outcome ->
                val body = outcome.content ?: return@mapNotNull null
                ArchiveChapter(
                    index = outcome.order,
                    title = outcome.title,
                    content = body,
                )
            }.mapIndexed { idx, ch -> ch.copy(index = idx) }
            val fallbackChapters = ordered.count { it.content != null && it.fallbackUsed }
            val failedChapters = ordered.count { it.content == null }

            if (archivedChaptersList.isEmpty()) {
                val ssrfOnly = ordered.firstNotNullOfOrNull { it.ssrfError }
                if (ssrfOnly != null) {
                    throw ssrfOnly
                }
                throw AuthException(502, "No readable chapters could be archived")
            }

            var coverBytes: ByteArray? = null
            var coverMediaType: String? = null
            if (format == "EPUB") {
                val coverUrl = sanitizeHttpUrlOrNull(toc.coverUrl ?: bookRow[BooksTable.coverUrl])
                if (coverUrl != null) {
                    val fetchedCover = try {
                        withTimeoutOrNull(ARCHIVE_COVER_TIMEOUT_MS) {
                            services.httpClient.fetchAsync(
                                url = coverUrl,
                                maxBodyBytes = MAX_ARCHIVE_COVER_BYTES,
                            )
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        null
                    }
                    if (fetchedCover != null &&
                        fetchedCover.statusCode in 200..299 &&
                        fetchedCover.body.isNotEmpty() &&
                        fetchedCover.body.size <= MAX_ARCHIVE_COVER_BYTES
                    ) {
                        coverBytes = fetchedCover.body
                        coverMediaType = fetchedCover.contentType
                            ?.substringBefore(';')
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() }
                    }
                }
            }

            val now = System.currentTimeMillis()
            val spec = ArchiveBookSpec(
                title = bookTitle,
                author = bookAuthor.takeIf { it.isNotBlank() },
                language = "zh-CN",
                description = bookIntro,
                identifier = "online-reader-archive-$bookId-$now",
                coverBytes = coverBytes,
                coverMediaType = coverMediaType,
                chapters = archivedChaptersList,
            )

            val bookUuid = bookStorage.allocateBookId()
            val stagedFile: Path = withContext(Dispatchers.IO) {
                bookStorage.createStagingTempFile("archive-")
            }
            var storedCommitted = false

            try {
                val localBookDto = if (format == "EPUB") {
                    val writeResult = withContext(Dispatchers.IO) {
                        services.epubArchiveWriter.writeToFile(spec, stagedFile)
                    }
                    bookStorage.checkUserQuota(usedBytes, writeResult.sizeBytes, quotaBytes)

                    val inspection = withContext(Dispatchers.IO) {
                        services.epubMetadataExtractor.validateAndExtract("archive.epub", stagedFile)
                    }
                    val stored = withContext(Dispatchers.IO) {
                        bookStorage.storeValidatedTempFile(stagedFile, "epub", bookUuid)
                    }
                    storedCommitted = true

                    val cover = inspection.metadata.coverImage
                    if (cover != null) {
                        withContext(Dispatchers.IO) {
                            bookStorage.storeCoverBytes(
                                bookId = bookUuid,
                                extension = cover.extension,
                                bytes = cover.bytes,
                                maxCoverBytes = config.maxCoverBytes,
                            )
                        }
                    }

                    val chapterLabel = "${archivedChaptersList.size} 章"
                    val dbId = dbQuery(db) {
                        val latestUser = UsersTable.selectAll()
                            .where { UsersTable.id eq principal.userId }
                            .firstOrNull() ?: throw AuthException(401, "User not found")
                        val latestUsed = BooksTable.selectAll()
                            .where {
                                (BooksTable.ownerId eq principal.userId) and
                                    ((BooksTable.type eq "LOCAL_TXT") or (BooksTable.type eq "LOCAL_EPUB"))
                            }
                            .sumOf { it[BooksTable.fileSize] }
                        bookStorage.checkUserQuota(latestUsed, stored.sizeBytes, latestUser[UsersTable.quotaBytes])

                        val id = BooksTable.insert {
                            it[type] = "LOCAL_EPUB"
                            it[ownerId] = principal.userId
                            it[name] = bookTitle
                            it[author] = bookAuthor
                            it[intro] = bookIntro
                            it[filePath] = stored.storedFilename
                            it[fileHash] = stored.sha256
                            it[fileSize] = stored.sizeBytes
                            it[latestChapter] = chapterLabel
                            it[updatedAt] = now
                        }[BooksTable.id]

                        BookshelfItemsTable.insert {
                            it[userId] = principal.userId
                            it[BookshelfItemsTable.bookId] = id
                            it[lastReadAt] = now
                        }
                        id
                    }

                    LocalBookDto(
                        id = dbId,
                        type = "LOCAL_EPUB",
                        name = bookTitle,
                        author = bookAuthor,
                        fileSize = stored.sizeBytes,
                        updatedAt = now,
                        coverUrl = null,
                    )
                } else {
                    val writeResult = withContext(Dispatchers.IO) {
                        services.txtArchiveWriter.writeToFile(spec, stagedFile)
                    }
                    bookStorage.checkUserQuota(usedBytes, writeResult.sizeBytes, quotaBytes)

                    val ingest = withContext(Dispatchers.IO) {
                        services.txtBookIndexService.ingestTxtFromFile(
                            rawTempFile = stagedFile,
                            originalFilename = "archive.txt",
                            maxBytes = config.maxUploadBytes,
                            bookId = bookUuid,
                            usedBytes = usedBytes,
                            maxQuotaBytes = quotaBytes,
                            deleteSourceOnFinish = true,
                        )
                    }
                    storedCommitted = true

                    val chapterLabel = "${ingest.chapterCount} 章"
                    val dbId = dbQuery(db) {
                        val latestUser = UsersTable.selectAll()
                            .where { UsersTable.id eq principal.userId }
                            .firstOrNull() ?: throw AuthException(401, "User not found")
                        val latestUsed = BooksTable.selectAll()
                            .where {
                                (BooksTable.ownerId eq principal.userId) and
                                    ((BooksTable.type eq "LOCAL_TXT") or (BooksTable.type eq "LOCAL_EPUB"))
                            }
                            .sumOf { it[BooksTable.fileSize] }
                        bookStorage.checkUserQuota(latestUsed, ingest.fileSizeBytes, latestUser[UsersTable.quotaBytes])

                        val id = BooksTable.insert {
                            it[type] = "LOCAL_TXT"
                            it[ownerId] = principal.userId
                            it[name] = bookTitle
                            it[author] = bookAuthor
                            it[intro] = bookIntro
                            it[filePath] = ingest.storedFilename
                            it[fileHash] = ingest.normalizedSha256
                            it[fileSize] = ingest.fileSizeBytes
                            it[latestChapter] = chapterLabel
                            it[updatedAt] = now
                        }[BooksTable.id]

                        BookshelfItemsTable.insert {
                            it[userId] = principal.userId
                            it[BookshelfItemsTable.bookId] = id
                            it[lastReadAt] = now
                        }
                        id
                    }

                    LocalBookDto(
                        id = dbId,
                        type = "LOCAL_TXT",
                        name = bookTitle,
                        author = bookAuthor,
                        fileSize = ingest.fileSizeBytes,
                        updatedAt = now,
                        coverUrl = null,
                    )
                }

                ArchiveBookResponse(
                    localBook = localBookDto,
                    archivedChapters = archivedChaptersList.size,
                    skippedChapters = skippedChapters,
                    failedChapters = failedChapters,
                    fallbackChapters = fallbackChapters,
                    format = format,
                )
            } catch (t: Throwable) {
                if (storedCommitted) {
                    withContext(Dispatchers.IO) {
                        try {
                            bookStorage.deleteBookById(bookUuid)
                        } catch (_: Throwable) {
                            // best-effort cleanup
                        }
                    }
                }
                throw t
            } finally {
                withContext(Dispatchers.IO) {
                    try {
                        Files.deleteIfExists(stagedFile)
                    } catch (_: Throwable) {
                        // best-effort temp cleanup
                    }
                }
            }
        }

        call.respond(HttpStatusCode.Created, response)
    }

    post("/books/{id}/cache") {
        val principal = requireSessionAuth(call)
        val bookId = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid book id")
        val bookRow = authorizeBookRow(bookId, principal)
        if (bookRow[BooksTable.type] != "ONLINE") {
            throw AuthException(400, "Only ONLINE books support offline cache")
        }

        val bodyText = call.receiveTextBounded(MAX_CACHE_REQUEST_BYTES)
        val req = if (bodyText.isBlank()) {
            StartBookCacheRequest()
        } else {
            archiveJson.decodeFromString<StartBookCacheRequest>(bodyText)
        }
        val mode = req.mode.trim().uppercase()
        if (mode != "AFTER" && mode != "ALL_UNCACHED" && mode != "RETRY_FAILED") {
            throw AuthException(400, "Unsupported cache mode; expected AFTER, ALL_UNCACHED, or RETRY_FAILED")
        }
        if (mode == "RETRY_FAILED" && req.chapterIndices.isNullOrEmpty()) {
            throw AuthException(400, "chapterIndices must not be empty when mode is RETRY_FAILED")
        }

        val jobKey = cacheJobKey(principal.userId, bookId)
        if (services.bookCacheJobRunner.status(jobKey)?.running == true) {
            throw AuthException(409, "Offline cache job is already running for this book")
        }

        val ctx = resolveOnlineBookContext(bookRow, principal, true)
        val toc = loadOrFetchOnlineToc(ctx, principal)
        val pinOwner = cachePinOwner(principal.userId)
        val tocKey = buildTocCacheKey(ctx, principal.userId)

        val readableEntries = toc.chapters.filter { !it.isVolume && it.url.isNotBlank() }
        val targets = when (mode) {
            "AFTER" -> {
                val startIdx = req.startIndex.coerceAtLeast(0)
                val count = (req.count ?: DEFAULT_CACHE_AFTER_COUNT).coerceIn(1, MAX_CACHE_CHAPTERS)
                readableEntries.filter { it.index >= startIdx }.take(count)
            }
            "ALL_UNCACHED" -> {
                val startIdx = req.startIndex.coerceAtLeast(0)
                val dedupedSorted = readableEntries
                    .distinctBy { it.index }
                    .sortedBy { it.index }
                if (startIdx == 0) {
                    dedupedSorted.take(MAX_CACHE_CHAPTERS)
                } else {
                    val (fromStart, beforeStart) = dedupedSorted.partition { it.index >= startIdx }
                    (fromStart + beforeStart).take(MAX_CACHE_CHAPTERS)
                }
            }
            "RETRY_FAILED" -> {
                val readableByIndex = readableEntries.associateBy { it.index }
                val seen = LinkedHashSet<Int>()
                val selected = ArrayList<CachedTocEntry>()
                for (rawIdx in req.chapterIndices.orEmpty()) {
                    if (selected.size >= MAX_CACHE_CHAPTERS) break
                    if (rawIdx >= 0 && seen.add(rawIdx)) {
                        readableByIndex[rawIdx]?.let { selected.add(it) }
                    }
                }
                selected
            }
            else -> throw AuthException(400, "Unsupported cache mode; expected AFTER, ALL_UNCACHED, or RETRY_FAILED")
        }

        services.chapterCache.pin(tocKey, pinOwner)

        val targetHost = sequenceOf(targets.firstOrNull()?.url, ctx.sourceRow[BookSourcesTable.sourceUrl])
            .filterNotNull()
            .firstNotNullOfOrNull { url ->
                runCatching { URI(url).host?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() } }.getOrNull()
            }

        val maxCacheConcurrency = config.cacheJobMaxConcurrency.coerceIn(1, 4)
        val minCacheIntervalMs = config.cacheJobMinIntervalMs.coerceIn(0L, 10_000L)
        val sourceRateSpec = ctx.parsedSource?.concurrentRateSpec
        val effectiveMinIntervalMs = maxOf(sourceRateSpec?.minIntervalMs ?: 0L, minCacheIntervalMs)
        val effectiveBurstCapacity = if (maxCacheConcurrency == 1) {
            1
        } else {
            sourceRateSpec?.burstCapacity ?: 1
        }
        val cacheRateLimitContext = SourceRateLimitContext(
            minIntervalMs = effectiveMinIntervalMs,
            burstCapacity = effectiveBurstCapacity,
        )

        // Chapters already present in L2 are pinned for pinOwner and reported as SKIPPED
        // so jobs complete immediately without redundant upstream fetches. New chapters are
        // written directly pinned in a single Zstd write via fetchAndCacheOnlineChapter.
        val started = services.bookCacheJobRunner.start(
            jobKey = jobKey,
            items = targets,
            concurrency = maxCacheConcurrency,
            maxConcurrencyProvider = targetHost?.let { host ->
                { minOf(maxCacheConcurrency, services.rateLimiter.recommendedConcurrency(host)) }
            },
            itemIndexExtractor = { it.index },
            throttleStatusProvider = targetHost?.let { host ->
                {
                    val snap = services.rateLimiter.throttleSnapshot(host)
                    (snap.cooldownRemainingMs > 0L || snap.circuitOpen) to snap.cooldownRemainingMs
                }
            },
        ) { entry ->
            val cacheKey = buildChapterCacheKey(ctx, entry.url, principal.userId)
            currentCoroutineContext().ensureActive()
            if (services.chapterCache.hasChapter(cacheKey)) {
                if (services.chapterCache.isPinned(cacheKey, pinOwner)) {
                    return@start BookCacheOutcome.SKIPPED
                }
                if (services.chapterCache.pin(cacheKey, pinOwner)) {
                    return@start BookCacheOutcome.SKIPPED
                }
                if (services.chapterCache.hasChapter(cacheKey)) {
                    return@start BookCacheOutcome.FAILED
                }
            }

            try {
                var ranPinnedWrite = false
                val fetched = services.chapterSingleFlight.execute(cacheKey) {
                    services.chapterCache.get(cacheKey, allowExpiredIfPinned = true)?.let { return@execute it }
                    ranPinnedWrite = true
                    withContext(cacheRateLimitContext) {
                        fetchAndCacheOnlineChapter(ctx, entry, cacheKey, principal.userId, true, pinOwner)
                    }
                }
                currentCoroutineContext().ensureActive()
                val assessment = SuspiciousChapterDetector.assess(fetched.content)
                val cacheable = assessment.reason != SuspiciousChapterDetector.REASON_EMPTY_CONTENT &&
                    assessment.reason != SuspiciousChapterDetector.REASON_PLACEHOLDER_TEXT
                if (!cacheable) {
                    return@start BookCacheOutcome.FAILED
                }
                val pinned = when {
                    services.chapterCache.isPinned(cacheKey, pinOwner) -> true
                    ranPinnedWrite -> false
                    services.chapterCache.hasChapter(cacheKey) -> services.chapterCache.pin(cacheKey, pinOwner)
                    else -> services.chapterCache.put(fetched, pinned = true, pinOwner = pinOwner)
                }
                if (pinned) BookCacheOutcome.CACHED else BookCacheOutcome.FAILED
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                BookCacheOutcome.FAILED
            }
        } ?: throw AuthException(409, "Offline cache job is already running for this book")

        call.respond(HttpStatusCode.Accepted, started.toDto())
    }

    get("/books/{id}/cache/status") {
        val principal = requireSessionAuth(call)
        val bookId = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid book id")
        val bookRow = authorizeBookRow(bookId, principal)
        if (bookRow[BooksTable.type] != "ONLINE") {
            throw AuthException(400, "Only ONLINE books support offline cache")
        }

        val jobKey = cacheJobKey(principal.userId, bookId)
        val pinOwner = cachePinOwner(principal.userId)
        val ctx = resolveOnlineBookContext(bookRow, principal, false)
        val tocKey = buildTocCacheKey(ctx, principal.userId)
        // Never trigger a live network crawl on status polling; read cached TOC only.
        val cachedToc = services.chapterCache.getToc(tocKey)
        // Snapshot job status before scanning cache entries so observing running=false
        // guarantees all writes/pins from that job are already visible in the counts.
        val jobStatus = services.bookCacheJobRunner.status(jobKey)?.toDto()

        val cachedCount: Int
        val pinnedCount: Int
        val totalCount: Int
        if (cachedToc == null) {
            cachedCount = 0
            pinnedCount = 0
            totalCount = bookRow[BooksTable.latestChapterCount] ?: 0
        } else {
            val readableEntries = cachedToc.chapters.filter { !it.isVolume && it.url.isNotBlank() }
            val uniqueChapterKeys = LinkedHashSet<String>(readableEntries.size)
            for (entry in readableEntries) {
                uniqueChapterKeys.add(buildChapterCacheKey(ctx, entry.url, principal.userId))
            }
            // Single pass per key checks isPinned first so a chapter written+pinned mid-poll
            // cannot be counted as pinned without also being counted as cached (TOCTOU race).
            var cached = 0
            var pinned = 0
            for (key in uniqueChapterKeys) {
                if (services.chapterCache.isPinned(key, pinOwner)) {
                    pinned++
                    cached++
                } else if (services.chapterCache.hasChapter(key)) {
                    cached++
                }
            }
            cachedCount = cached
            pinnedCount = pinned
            totalCount = readableEntries.size
        }

        call.respond(
            HttpStatusCode.OK,
            BookCacheStatusResponse(
                bookId = bookId,
                cachedCount = cachedCount,
                pinnedCount = pinnedCount,
                totalCount = totalCount,
                job = jobStatus,
            ),
        )
    }

    post("/books/{id}/cache/cancel") {
        val principal = requireSessionAuth(call)
        val bookId = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid book id")
        val bookRow = authorizeBookRow(bookId, principal)
        if (bookRow[BooksTable.type] != "ONLINE") {
            throw AuthException(400, "Only ONLINE books support offline cache")
        }

        val jobKey = cacheJobKey(principal.userId, bookId)
        services.bookCacheJobRunner.cancel(jobKey)
        val updated = services.bookCacheJobRunner.status(jobKey)?.toDto()
        if (updated == null) {
            call.respondText("null", ContentType.Application.Json, HttpStatusCode.OK)
        } else {
            call.respond(HttpStatusCode.OK, updated)
        }
    }

    delete("/books/{id}/cache") {
        val principal = requireSessionAuth(call)
        val bookId = call.parameters["id"]?.toLongOrNull() ?: throw AuthException(400, "Invalid book id")
        val bookRow = authorizeBookRow(bookId, principal)
        if (bookRow[BooksTable.type] != "ONLINE") {
            throw AuthException(400, "Only ONLINE books support offline cache")
        }

        val jobKey = cacheJobKey(principal.userId, bookId)
        val pinOwner = cachePinOwner(principal.userId)
        services.bookCacheJobRunner.cancel(jobKey)

        val ctx = resolveOnlineBookContext(bookRow, principal, false)
        val tocKey = buildTocCacheKey(ctx, principal.userId)
        val cachedToc = services.chapterCache.getToc(tocKey)

        val keysToUnpin = buildList {
            add(tocKey)
            if (cachedToc != null) {
                for (entry in cachedToc.chapters) {
                    if (!entry.isVolume && entry.url.isNotBlank()) {
                        add(buildChapterCacheKey(ctx, entry.url, principal.userId))
                    }
                }
            }
        }
        val unpinnedCount = services.chapterCache.unpinAll(keysToUnpin, pinOwner)
        call.respond(HttpStatusCode.OK, ClearBookCacheResponse(unpinnedCount = unpinnedCount))
    }
}
