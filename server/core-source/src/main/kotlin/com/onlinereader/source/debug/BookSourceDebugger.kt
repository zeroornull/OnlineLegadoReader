package com.onlinereader.source.debug

import com.onlinereader.source.bridge.RuleCompilerCache
import com.onlinereader.source.http.CharsetDecoderUtil
import com.onlinereader.source.http.HttpFetcher
import com.onlinereader.source.http.HttpRequestSpec
import com.onlinereader.source.http.HttpResponseData
import com.onlinereader.source.http.InMemoryCacheBridge
import com.onlinereader.source.http.InMemoryUserCookieStore
import com.onlinereader.source.http.InMemoryUserVariableStore
import com.onlinereader.source.http.UserCookieStore
import com.onlinereader.source.http.UserSourceContext
import com.onlinereader.source.http.WebViewFetcher
import com.onlinereader.source.model.BookInfoResult
import com.onlinereader.source.model.BookSource
import com.onlinereader.source.model.ChapterContentResult
import com.onlinereader.source.rhino.SandboxedRhinoEngine
import com.onlinereader.source.runner.BookSourceRunner
import kotlinx.serialization.Serializable
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

@Serializable
enum class DebugStage {
    SEARCH,
    EXPLORE,
    BOOK_INFO,
    TOC,
    CONTENT,
}

@Serializable
data class DebugLimits(
    val maxSteps: Int = DEFAULT_MAX_STEPS,
    val maxRawPreviewBytes: Int = DEFAULT_MAX_RAW_PREVIEW_BYTES,
    val maxSampleItems: Int = DEFAULT_MAX_SAMPLE_ITEMS,
    val maxSampleItemLength: Int = DEFAULT_MAX_SAMPLE_ITEM_LENGTH,
    val maxSummaryLength: Int = DEFAULT_MAX_SUMMARY_LENGTH,
    val maxLogsPerStep: Int = DEFAULT_MAX_LOGS_PER_STEP,
    val maxLogEntryLength: Int = DEFAULT_MAX_LOG_ENTRY_LENGTH,
    val maxTotalTraceBytes: Int = DEFAULT_MAX_TOTAL_TRACE_BYTES,
    val maxTocPages: Int = DEFAULT_MAX_TOC_PAGES,
    val maxContentPages: Int = DEFAULT_MAX_CONTENT_PAGES,
) {
    init {
        require(maxSteps >= 1) { "maxSteps must be >= 1" }
        require(maxRawPreviewBytes >= 0) { "maxRawPreviewBytes must be >= 0" }
        require(maxSampleItems >= 0) { "maxSampleItems must be >= 0" }
        require(maxSampleItemLength >= 0) { "maxSampleItemLength must be >= 0" }
        require(maxSummaryLength >= 0) { "maxSummaryLength must be >= 0" }
        require(maxLogsPerStep >= 0) { "maxLogsPerStep must be >= 0" }
        require(maxLogEntryLength >= 0) { "maxLogEntryLength must be >= 0" }
        require(maxTotalTraceBytes >= 256) { "maxTotalTraceBytes must be >= 256" }
        require(maxTocPages >= 1) { "maxTocPages must be >= 1" }
        require(maxContentPages >= 1) { "maxContentPages must be >= 1" }
    }

    companion object {
        const val DEFAULT_MAX_STEPS: Int = 20
        const val DEFAULT_MAX_RAW_PREVIEW_BYTES: Int = 2_048
        const val DEFAULT_MAX_SAMPLE_ITEMS: Int = 5
        const val DEFAULT_MAX_SAMPLE_ITEM_LENGTH: Int = 300
        const val DEFAULT_MAX_SUMMARY_LENGTH: Int = 500
        const val DEFAULT_MAX_LOGS_PER_STEP: Int = 50
        const val DEFAULT_MAX_LOG_ENTRY_LENGTH: Int = 500
        const val DEFAULT_MAX_TOTAL_TRACE_BYTES: Int = 64 * 1024
        const val DEFAULT_MAX_TOC_PAGES: Int = 5
        const val DEFAULT_MAX_CONTENT_PAGES: Int = 5
    }
}

@Serializable
data class DebugStep(
    val stage: DebugStage,
    val stepName: String,
    val ok: Boolean,
    val elapsedMs: Long,
    val requestMethod: String? = null,
    val requestUrl: String? = null,
    val requestHeaders: Map<String, String> = emptyMap(),
    val statusCode: Int? = null,
    val detectedCharset: String? = null,
    val rawPreview: String = "",
    val extractedSummary: String = "",
    val matchedCount: Int = 0,
    val sampleItems: List<String> = emptyList(),
    val jsLogs: List<String> = emptyList(),
    val errorMessage: String? = null,
)

@Serializable
data class DebugTrace(
    val sourceUrl: String,
    val sourceName: String,
    val ok: Boolean,
    val totalElapsedMs: Long,
    val steps: List<DebugStep>,
    val truncated: Boolean = false,
    val totalBytes: Int = 0,
)

/**
 * Diagnostic step-by-step book-source debugger producing bounded, redacted traces
 * with zero side effects on caller/production state.
 *
 * Every debug call allocates an isolated [RuleCompilerCache], copy-on-write cookie/variable/cache
 * context, and dedicated [BookSourceRunner] (closed before returning).
 */
class BookSourceDebugger(
    private val limits: DebugLimits = DebugLimits(),
    private val rhinoEngineFactory: () -> SandboxedRhinoEngine = { SandboxedRhinoEngine() },
) {
    fun debugSearch(
        source: BookSource,
        keyword: String,
        page: Int = 1,
        userCtx: UserSourceContext,
        fetcher: HttpFetcher,
    ): DebugTrace = withSession(source, userCtx, fetcher) { session ->
        val results = executeStage(session, DebugStage.SEARCH, "search") {
            session.runner.search(source, keyword, page, session.scopedCtx, session.tracingFetcher)
        }
        val ok = session.recordStageResult(
            stage = DebugStage.SEARCH,
            stepName = "search",
            result = results,
            summary = { list -> "${list.size} book(s) matched for keyword '$keyword'" },
            count = { it.size },
            samples = { list -> list.map { "${it.name} | ${it.author} | ${redactUrl(it.bookUrl)}" } },
        )
        session.buildTrace(ok)
    }

    fun debugExplore(
        source: BookSource,
        exploreUrl: String,
        page: Int = 1,
        userCtx: UserSourceContext,
        fetcher: HttpFetcher,
    ): DebugTrace = withSession(source, userCtx, fetcher) { session ->
        if (exploreUrl.isBlank()) {
            session.appendStep(
                DebugStep(
                    stage = DebugStage.EXPLORE,
                    stepName = "explore",
                    ok = false,
                    elapsedMs = 0L,
                    errorMessage = "Explore URL is blank",
                ),
            )
            return@withSession session.buildTrace(ok = false)
        }
        val results = executeStage(session, DebugStage.EXPLORE, "explore") {
            session.runner.explore(source, exploreUrl, page, session.scopedCtx, session.tracingFetcher)
        }
        val ok = session.recordStageResult(
            stage = DebugStage.EXPLORE,
            stepName = "explore",
            result = results,
            summary = { list -> "${list.size} book(s) matched from explore page $page" },
            count = { it.size },
            samples = { list -> list.map { "${it.name} | ${it.author} | ${redactUrl(it.bookUrl)}" } },
        )
        session.buildTrace(ok)
    }

    fun debugBookInfo(
        source: BookSource,
        bookUrl: String,
        userCtx: UserSourceContext,
        fetcher: HttpFetcher,
    ): DebugTrace = withSession(source, userCtx, fetcher) { session ->
        val result = executeStage(session, DebugStage.BOOK_INFO, "bookInfo") {
            session.runner.getBookInfo(source, bookUrl, session.scopedCtx, session.tracingFetcher)
        }
        val ok = session.recordStageResult(
            stage = DebugStage.BOOK_INFO,
            stepName = "bookInfo",
            result = result,
            summary = { info -> formatBookInfoSummary(info) },
            count = { info -> if (info.name.isNotBlank() || info.tocUrl.isNotBlank()) 1 else 0 },
            samples = { info ->
                listOfNotNull(
                    info.name.takeIf { it.isNotBlank() }?.let { "name=$it" },
                    info.author.takeIf { it.isNotBlank() }?.let { "author=$it" },
                    info.tocUrl.takeIf { it.isNotBlank() }?.let { "tocUrl=${redactUrl(it)}" },
                )
            },
        )
        session.buildTrace(ok)
    }

    fun debugChapterList(
        source: BookSource,
        tocUrl: String,
        userCtx: UserSourceContext,
        fetcher: HttpFetcher,
    ): DebugTrace = withSession(source, userCtx, fetcher) { session ->
        val result = executeStage(session, DebugStage.TOC, "toc") {
            session.runner.getChapterList(source, tocUrl, session.scopedCtx, session.tracingFetcher)
        }
        val ok = session.recordStageResult(
            stage = DebugStage.TOC,
            stepName = "toc",
            result = result,
            summary = { chapters ->
                val readable = chapters.count { !it.isVolume && it.url.isNotBlank() }
                "${chapters.size} item(s) extracted ($readable readable chapter(s))"
            },
            count = { it.size },
            samples = { chapters ->
                chapters.map { ch ->
                    val tag = if (ch.isVolume) "[VOL] " else ""
                    "$tag#${ch.index} ${ch.title} | ${redactUrl(ch.url)}"
                }
            },
        )
        session.buildTrace(ok)
    }

    fun debugChapterContent(
        source: BookSource,
        chapterUrl: String,
        userCtx: UserSourceContext,
        fetcher: HttpFetcher,
        chapterTitle: String? = null,
    ): DebugTrace = withSession(source, userCtx, fetcher) { session ->
        val result = executeStage(session, DebugStage.CONTENT, "content") {
            session.runner.getChapterContent(
                source = source,
                chapterUrl = chapterUrl,
                userCtx = session.scopedCtx,
                fetcher = session.tracingFetcher,
                chapterTitle = chapterTitle,
            )
        }
        val ok = session.recordStageResult(
            stage = DebugStage.CONTENT,
            stepName = "content",
            result = result,
            summary = { content -> formatContentSummary(content) },
            count = { content -> if (content.content.isNotBlank()) 1 else 0 },
            samples = { content ->
                buildList {
                    content.title?.takeIf { it.isNotBlank() }?.let { add("title=$it") }
                    if (content.content.isNotBlank()) add(content.content)
                    content.warnings.forEach { add("warning=$it") }
                }
            },
        )
        session.buildTrace(ok)
    }

    /**
     * Runs the full synthetic diagnostic chain:
     * `search -> first book -> bookInfo -> TOC -> first readable chapter -> content`.
     *
     * Stops cleanly at the first failing/empty stage and returns a partial trace with `ok = false`.
     */
    fun debugChain(
        source: BookSource,
        keyword: String,
        userCtx: UserSourceContext,
        fetcher: HttpFetcher,
        page: Int = 1,
    ): DebugTrace = withSession(source, userCtx, fetcher) { session ->
        // 1. SEARCH
        val searchOutcome = executeStage(session, DebugStage.SEARCH, "search") {
            session.runner.search(source, keyword, page, session.scopedCtx, session.tracingFetcher)
        }
        val searchOk = session.recordStageResult(
            stage = DebugStage.SEARCH,
            stepName = "search",
            result = searchOutcome,
            summary = { list ->
                if (list.isEmpty()) "0 books matched; chain stopped"
                else "${list.size} book(s) matched; selected '${list.first().name}'"
            },
            count = { it.size },
            samples = { list -> list.map { "${it.name} | ${it.author} | ${redactUrl(it.bookUrl)}" } },
        )
        val firstBook = searchOutcome.value?.firstOrNull()
        if (!searchOk || firstBook == null) {
            return@withSession session.buildTrace(ok = false)
        }

        // 2. BOOK_INFO
        val infoOutcome = executeStage(session, DebugStage.BOOK_INFO, "bookInfo") {
            session.runner.getBookInfo(source, firstBook.bookUrl, session.scopedCtx, session.tracingFetcher)
        }
        val infoOk = session.recordStageResult(
            stage = DebugStage.BOOK_INFO,
            stepName = "bookInfo",
            result = infoOutcome,
            summary = { info -> formatBookInfoSummary(info) },
            count = { info -> if (info.name.isNotBlank() || info.tocUrl.isNotBlank()) 1 else 0 },
            samples = { info ->
                listOfNotNull(
                    info.name.takeIf { it.isNotBlank() }?.let { "name=$it" },
                    info.author.takeIf { it.isNotBlank() }?.let { "author=$it" },
                    info.tocUrl.takeIf { it.isNotBlank() }?.let { "tocUrl=${redactUrl(it)}" },
                )
            },
        )
        val bookInfo = infoOutcome.value
        if (!infoOk || bookInfo == null) {
            return@withSession session.buildTrace(ok = false)
        }
        val tocUrl = bookInfo.tocUrl.ifBlank { firstBook.bookUrl }

        // 3. TOC
        val tocOutcome = executeStage(session, DebugStage.TOC, "toc") {
            session.runner.getChapterList(source, tocUrl, session.scopedCtx, session.tracingFetcher)
        }
        val tocOk = session.recordStageResult(
            stage = DebugStage.TOC,
            stepName = "toc",
            result = tocOutcome,
            summary = { chapters ->
                val readable = chapters.count { !it.isVolume && it.url.isNotBlank() }
                if (readable == 0) "${chapters.size} item(s) extracted, 0 readable chapters; chain stopped"
                else "${chapters.size} item(s) extracted ($readable readable chapter(s))"
            },
            count = { it.size },
            samples = { chapters ->
                chapters.map { ch ->
                    val tag = if (ch.isVolume) "[VOL] " else ""
                    "$tag#${ch.index} ${ch.title} | ${redactUrl(ch.url)}"
                }
            },
        )
        val firstChapter = tocOutcome.value?.firstOrNull { !it.isVolume && it.url.isNotBlank() }
        if (!tocOk || firstChapter == null) {
            return@withSession session.buildTrace(ok = false)
        }

        // 4. CONTENT
        val contentOutcome = executeStage(session, DebugStage.CONTENT, "content") {
            session.runner.getChapterContent(
                source = source,
                chapterUrl = firstChapter.url,
                userCtx = session.scopedCtx,
                fetcher = session.tracingFetcher,
                chapterTitle = firstChapter.title,
            )
        }
        val contentOk = session.recordStageResult(
            stage = DebugStage.CONTENT,
            stepName = "content",
            result = contentOutcome,
            summary = { content -> formatContentSummary(content) },
            count = { content -> if (content.content.isNotBlank()) 1 else 0 },
            samples = { content ->
                buildList {
                    content.title?.takeIf { it.isNotBlank() }?.let { add("title=$it") }
                    if (content.content.isNotBlank()) add(content.content)
                    content.warnings.forEach { add("warning=$it") }
                }
            },
        )
        session.buildTrace(ok = contentOk && (contentOutcome.value?.content?.isNotBlank() == true))
    }

    private fun withSession(
        source: BookSource,
        userCtx: UserSourceContext,
        fetcher: HttpFetcher,
        block: (DebugSession) -> DebugTrace,
    ): DebugTrace {
        val logCollector = BoundedLogCollector(limits.maxLogsPerStep, limits.maxLogEntryLength)
        val fetchRecorder = FetchRecorder(limits)
        val tracingFetcher = HttpFetcher { request ->
            val started = System.nanoTime()
            try {
                val response = fetcher.fetch(request)
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started).coerceAtLeast(0L)
                fetchRecorder.recordSuccess(request, response, elapsedMs)
                response
            } catch (e: Throwable) {
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started).coerceAtLeast(0L)
                fetchRecorder.recordFailure(request, e, elapsedMs)
                throw e
            }
        }
        val tracingWebViewFetcher = userCtx.webViewFetcher?.let { delegate ->
            WebViewFetcher { request, webJs, sourceRegex ->
                val started = System.nanoTime()
                try {
                    val response = delegate.fetchWithWebView(request, webJs, sourceRegex)
                    val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started).coerceAtLeast(0L)
                    fetchRecorder.recordSuccess(request, response, elapsedMs)
                    response
                } catch (e: Throwable) {
                    val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started).coerceAtLeast(0L)
                    fetchRecorder.recordFailure(request, e, elapsedMs)
                    throw e
                }
            }
        }
        val scopedCtx = UserSourceContext(
            userId = userCtx.userId,
            cookieStore = ScopedCookieStore(userCtx.cookieStore),
            variableStore = InMemoryUserVariableStore(userCtx.variableStore.snapshot()),
            loginHeader = userCtx.loginHeader,
            sourceVariable = userCtx.sourceVariable,
            cacheBridge = InMemoryCacheBridge(),
            webViewFetcher = tracingWebViewFetcher,
            chineseConverter = userCtx.chineseConverter,
        )
        val runner = BookSourceRunner(
            compilerCache = RuleCompilerCache(),
            maxTocPages = limits.maxTocPages,
            maxContentPages = limits.maxContentPages,
            maxRetries = 2,
            rhinoEngineFactory = rhinoEngineFactory,
            jsLogListener = logCollector::append,
        )
        return runner.use {
            val session = DebugSession(
                source = source,
                limits = limits,
                runner = it,
                scopedCtx = scopedCtx,
                tracingFetcher = tracingFetcher,
                fetchRecorder = fetchRecorder,
                logCollector = logCollector,
                startedNanos = System.nanoTime(),
            )
            block(session)
        }
    }

    private fun <T> executeStage(
        session: DebugSession,
        stage: DebugStage,
        stepName: String,
        action: () -> T,
    ): StageOutcome<T> {
        session.fetchRecorder.clear()
        session.logCollector.drain()
        val started = System.nanoTime()
        return try {
            val value = action()
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started).coerceAtLeast(0L)
            StageOutcome(
                stage = stage,
                stepName = stepName,
                value = value,
                error = null,
                elapsedMs = elapsedMs,
                fetches = session.fetchRecorder.drain(),
                jsLogs = session.logCollector.drain(),
            )
        } catch (e: Throwable) {
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started).coerceAtLeast(0L)
            StageOutcome(
                stage = stage,
                stepName = stepName,
                value = null,
                error = e,
                elapsedMs = elapsedMs,
                fetches = session.fetchRecorder.drain(),
                jsLogs = session.logCollector.drain(),
            )
        }
    }

    private data class StageOutcome<T>(
        val stage: DebugStage,
        val stepName: String,
        val value: T?,
        val error: Throwable?,
        val elapsedMs: Long,
        val fetches: List<FetchTrace>,
        val jsLogs: List<String>,
    )

    private data class FetchTrace(
        val method: String,
        val url: String,
        val headers: Map<String, String>,
        val statusCode: Int?,
        val detectedCharset: String?,
        val rawPreview: String,
        val elapsedMs: Long,
        val errorMessage: String? = null,
    )

    private class DebugSession(
        val source: BookSource,
        val limits: DebugLimits,
        val runner: BookSourceRunner,
        val scopedCtx: UserSourceContext,
        val tracingFetcher: HttpFetcher,
        val fetchRecorder: FetchRecorder,
        val logCollector: BoundedLogCollector,
        val startedNanos: Long,
    ) {
        private val steps = mutableListOf<DebugStep>()
        private var usedBytes = 0
        private var truncated = false

        fun <T> recordStageResult(
            stage: DebugStage,
            stepName: String,
            result: StageOutcome<T>,
            summary: (T) -> String,
            count: (T) -> Int,
            samples: (T) -> List<String>,
        ): Boolean {
            val primaryFetch = result.fetches.firstOrNull()
            val value = result.value
            val ok = result.error == null && value != null
            val step = if (ok) {
                val boundedSamples = samples(value)
                    .take(limits.maxSampleItems)
                    .map { truncateChars(redactInlineSecrets(it), limits.maxSampleItemLength) }
                DebugStep(
                    stage = stage,
                    stepName = stepName,
                    ok = true,
                    elapsedMs = result.elapsedMs,
                    requestMethod = primaryFetch?.method,
                    requestUrl = primaryFetch?.url,
                    requestHeaders = primaryFetch?.headers.orEmpty(),
                    statusCode = primaryFetch?.statusCode,
                    detectedCharset = primaryFetch?.detectedCharset,
                    rawPreview = primaryFetch?.rawPreview.orEmpty(),
                    extractedSummary = truncateChars(redactInlineSecrets(summary(value)), limits.maxSummaryLength),
                    matchedCount = count(value),
                    sampleItems = boundedSamples,
                    jsLogs = result.jsLogs,
                )
            } else {
                val errText = result.error?.let { it.message?.takeIf(String::isNotBlank) ?: it::class.simpleName }
                    ?: "Stage failed"
                DebugStep(
                    stage = stage,
                    stepName = stepName,
                    ok = false,
                    elapsedMs = result.elapsedMs,
                    requestMethod = primaryFetch?.method,
                    requestUrl = primaryFetch?.url,
                    requestHeaders = primaryFetch?.headers.orEmpty(),
                    statusCode = primaryFetch?.statusCode,
                    detectedCharset = primaryFetch?.detectedCharset,
                    rawPreview = primaryFetch?.rawPreview.orEmpty(),
                    extractedSummary = "",
                    matchedCount = 0,
                    sampleItems = emptyList(),
                    jsLogs = result.jsLogs,
                    errorMessage = truncateChars(redactInlineSecrets(errText), limits.maxSummaryLength),
                )
            }
            appendStep(step)

            // Record any additional fetches (pagination, retries, java.ajax) within trace caps.
            for (idx in 1 until result.fetches.size) {
                val extra = result.fetches[idx]
                appendStep(
                    DebugStep(
                        stage = stage,
                        stepName = "$stepName:fetch-${idx + 1}",
                        ok = extra.errorMessage == null && (extra.statusCode ?: 500) < 400,
                        elapsedMs = extra.elapsedMs,
                        requestMethod = extra.method,
                        requestUrl = extra.url,
                        requestHeaders = extra.headers,
                        statusCode = extra.statusCode,
                        detectedCharset = extra.detectedCharset,
                        rawPreview = extra.rawPreview,
                        errorMessage = extra.errorMessage,
                    ),
                )
            }
            return ok
        }

        fun appendStep(rawStep: DebugStep) {
            if (steps.size >= limits.maxSteps) {
                truncated = true
                return
            }
            val remaining = limits.maxTotalTraceBytes - usedBytes
            if (remaining <= 0) {
                truncated = true
                return
            }
            val fitted = fitStepWithinBudget(rawStep, remaining)
            if (fitted == null) {
                truncated = true
                return
            }
            val (step, wasShrunk, size) = fitted
            if (wasShrunk) truncated = true
            steps.add(step)
            usedBytes += size
        }

        fun buildTrace(ok: Boolean): DebugTrace {
            val totalElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos).coerceAtLeast(0L)
            return DebugTrace(
                sourceUrl = redactUrl(source.bookSourceUrl),
                sourceName = source.bookSourceName,
                ok = ok,
                totalElapsedMs = totalElapsedMs,
                steps = steps.toList(),
                truncated = truncated,
                totalBytes = usedBytes,
            )
        }
    }

    private class FetchRecorder(private val limits: DebugLimits) {
        private val items = Collections.synchronizedList(mutableListOf<FetchTrace>())

        fun recordSuccess(request: HttpRequestSpec, response: HttpResponseData, elapsedMs: Long) {
            if (items.size >= limits.maxSteps) return
            val contentType = response.contentType ?: response.header("Content-Type")
            val (charsetName, preview) = extractPreview(response, request.charset, contentType, limits.maxRawPreviewBytes)
            items.add(
                FetchTrace(
                    method = request.method.uppercase(),
                    url = redactUrl(request.url),
                    headers = redactHeaders(request.headers),
                    statusCode = response.statusCode,
                    detectedCharset = charsetName,
                    rawPreview = preview,
                    elapsedMs = elapsedMs,
                ),
            )
        }

        fun recordFailure(request: HttpRequestSpec, error: Throwable, elapsedMs: Long) {
            if (items.size >= limits.maxSteps) return
            val msg = error.message?.takeIf(String::isNotBlank) ?: error::class.simpleName.orEmpty()
            items.add(
                FetchTrace(
                    method = request.method.uppercase(),
                    url = redactUrl(request.url),
                    headers = redactHeaders(request.headers),
                    statusCode = null,
                    detectedCharset = null,
                    rawPreview = "",
                    elapsedMs = elapsedMs,
                    errorMessage = truncateChars(redactInlineSecrets(msg), limits.maxSummaryLength),
                ),
            )
        }

        fun clear() {
            synchronized(items) { items.clear() }
        }

        fun drain(): List<FetchTrace> = synchronized(items) {
            val copy = ArrayList(items)
            items.clear()
            copy
        }
    }

    private class BoundedLogCollector(
        private val maxEntries: Int,
        private val maxEntryLength: Int,
    ) {
        private val logs = Collections.synchronizedList(mutableListOf<String>())

        fun append(entry: String) {
            if (maxEntries <= 0 || maxEntryLength <= 0) return
            val sanitized = truncateChars(redactInlineSecrets(entry), maxEntryLength)
            synchronized(logs) {
                if (logs.size < maxEntries) {
                    logs.add(sanitized)
                }
            }
        }

        fun drain(): List<String> = synchronized(logs) {
            val copy = ArrayList(logs)
            logs.clear()
            copy
        }
    }

    /**
     * Copy-on-write cookie store isolating debug runs from caller/production cookies.
     */
    private class ScopedCookieStore(
        private val base: UserCookieStore,
    ) : UserCookieStore {
        private val local = InMemoryUserCookieStore()
        private val overriddenHosts = ConcurrentHashMap.newKeySet<String>()

        override fun getCookie(url: String): String {
            val host = hostKey(url) ?: return ""
            return if (host in overriddenHosts) local.getCookie(url) else base.getCookie(url)
        }

        override fun setCookie(url: String, cookie: String) {
            val host = hostKey(url) ?: return
            ensureSeeded(host, url)
            local.setCookie(url, cookie)
        }

        override fun removeCookie(url: String) {
            val host = hostKey(url) ?: return
            overriddenHosts.add(host)
            local.removeCookie(url)
        }

        override fun mergeSetCookies(url: String, setCookieHeaders: List<String>) {
            if (setCookieHeaders.isEmpty()) return
            val host = hostKey(url) ?: return
            ensureSeeded(host, url)
            local.mergeSetCookies(url, setCookieHeaders)
        }

        private fun ensureSeeded(host: String, url: String) {
            if (overriddenHosts.add(host)) {
                val existing = base.getCookie(url)
                if (existing.isNotEmpty()) {
                    local.setCookie(url, existing)
                }
            }
        }

        private fun hostKey(url: String): String? {
            val trimmed = url.trim()
            if (trimmed.isEmpty()) return null
            val normalized = if ("://" in trimmed) trimmed else "https://$trimmed"
            return runCatching { URI(normalized).host?.lowercase() }.getOrNull()
        }
    }

    private fun formatBookInfoSummary(info: BookInfoResult): String =
        buildString {
            append("name='").append(info.name).append('\'')
            if (info.author.isNotBlank()) append(", author='").append(info.author).append('\'')
            append(", introChars=").append(info.intro.length)
            if (info.tocUrl.isNotBlank()) append(", tocUrl=").append(redactUrl(info.tocUrl))
        }

    private fun formatContentSummary(content: ChapterContentResult): String =
        "pages=${content.pageCount}, chars=${content.content.length}, warnings=${content.warnings.size}"

    companion object {
        private const val REDACTED = "<REDACTED>"
        private const val MAX_HEADER_COUNT = 32
        private const val MAX_HEADER_VALUE_LENGTH = 256
        private const val MAX_URL_LENGTH = 1_024
        private const val STEP_STRUCTURAL_OVERHEAD_BYTES = 128

        private val SENSITIVE_HEADER_SUBSTRINGS = listOf(
            "authorization",
            "cookie",
            "token",
            "secret",
            "password",
            "passwd",
            "api-key",
            "apikey",
            "api_key",
            "x-access-key",
            "x-sig",
            "signature",
            "proxy-auth",
            "app-key",
            "session",
            "csrf",
            "x-auth",
        )

        private val SENSITIVE_QUERY_PARAMS = setOf(
            "token",
            "access_token",
            "refresh_token",
            "id_token",
            "api_key",
            "apikey",
            "key",
            "access_key",
            "appkey",
            "app_key",
            "jwt",
            "auth_token",
            "auth",
            "authorization",
            "secret",
            "client_secret",
            "password",
            "passwd",
            "pwd",
            "pass",
            "session",
            "sessionid",
            "jsessionid",
            "phpsessid",
            "sid",
            "cookie",
            "sig",
            "signature",
            "csrf",
            "csrf_token",
        )

        private val BEARER_REGEX = Regex("""(?i)\bbearer\s+[^\s,;'"<>]+""")
        private val BASIC_REGEX = Regex("""(?i)\bbasic\s+([A-Za-z0-9+/=_-]{4,})""")
        private val OR_LIVE_TOKEN_REGEX = Regex("""\bor_live_[A-Za-z0-9_-]+""")
        private val COOKIE_HEADER_REGEX = Regex("""(?i)\b(set-cookie|cookie)\s*:\s*[^\r\n"'<>{}]+""")
        private val JSON_SECRET_REGEX = Regex(
            """(?i)"(token|password|passwd|secret|client_secret|apiKey|api_key|access_token|refresh_token|id_token|cookie|authorization|auth_token|x-api-key|x-access-key)"\s*:\s*"(?:[^"\\]|\\.)*"""",
        )
        private val MATRIX_PARAM_REGEX = Regex(""";([A-Za-z0-9_.%-]+)=([^;/?#]+)""")
        private val ENCODED_PARAM_PREFIX_REGEX = Regex("""(?i)(%3[Ff]|%26)([A-Za-z0-9_.%-]+?)%3[Dd]""")
        private val USERINFO_REGEX = Regex("""^([A-Za-z][A-Za-z0-9+.-]*://)([^/@?#]+)@""")

        internal fun redactHeaders(headers: Map<String, String>): Map<String, String> {
            if (headers.isEmpty()) return emptyMap()
            val out = LinkedHashMap<String, String>(minOf(headers.size, MAX_HEADER_COUNT))
            for ((k, v) in headers) {
                if (out.size >= MAX_HEADER_COUNT) break
                val lower = k.lowercase()
                val sensitive = SENSITIVE_HEADER_SUBSTRINGS.any { it in lower }
                out[k] = if (sensitive) REDACTED else truncateChars(redactInlineSecrets(v), MAX_HEADER_VALUE_LENGTH)
            }
            return out
        }

        internal fun redactUrl(rawUrl: String): String {
            if (rawUrl.isEmpty()) return ""
            var redacted = USERINFO_REGEX.replace(rawUrl) { match -> "${match.groupValues[1]}$REDACTED@" }
            redacted = OR_LIVE_TOKEN_REGEX.replace(redacted, "or_live_$REDACTED")

            val hashIdx = redacted.indexOf('#')
            val beforeFragment = if (hashIdx >= 0) redacted.substring(0, hashIdx) else redacted
            val fragment = if (hashIdx >= 0) redacted.substring(hashIdx + 1) else null

            val qIdx = beforeFragment.indexOf('?')
            val rawPath = if (qIdx >= 0) beforeFragment.substring(0, qIdx) else beforeFragment
            val rawQuery = if (qIdx >= 0) beforeFragment.substring(qIdx + 1) else null

            val sanitizedPath = redactMatrixParams(rawPath)
            val sanitizedQuery = rawQuery?.let(::redactQuerySegment)
            val sanitizedFragment = fragment?.let { frag ->
                if ('=' in frag) redactQuerySegment(frag) else redactMatrixParams(frag)
            }

            redacted = buildString(rawUrl.length + 32) {
                append(sanitizedPath)
                if (sanitizedQuery != null) {
                    append('?').append(sanitizedQuery)
                }
                if (sanitizedFragment != null) {
                    append('#').append(sanitizedFragment)
                }
            }
            redacted = redactEncodedQueryParams(redacted)
            return truncateChars(redacted, MAX_URL_LENGTH)
        }

        private fun redactMatrixParams(segment: String): String =
            MATRIX_PARAM_REGEX.replace(segment) { match ->
                val rawName = match.groupValues[1]
                if (isSensitiveParamName(rawName)) ";$rawName=$REDACTED" else match.value
            }

        private fun redactQuerySegment(query: String): String =
            query.split('&').joinToString("&") { part ->
                val eq = part.indexOf('=')
                if (eq <= 0) {
                    part
                } else {
                    val name = part.substring(0, eq)
                    if (isSensitiveParamName(name)) "$name=$REDACTED" else part
                }
            }

        private fun redactEncodedQueryParams(url: String): String {
            var cursor = 0
            val out = StringBuilder(url.length)
            while (cursor < url.length) {
                val match = ENCODED_PARAM_PREFIX_REGEX.find(url, cursor) ?: run {
                    out.append(url, cursor, url.length)
                    break
                }
                out.append(url, cursor, match.range.first)
                val name = match.groupValues[2]
                if (!isSensitiveParamName(name)) {
                    out.append(match.value)
                    cursor = match.range.last + 1
                } else {
                    out.append(match.value).append(REDACTED)
                    var end = match.range.last + 1
                    while (end < url.length) {
                        val ch = url[end]
                        if (ch == '&' || ch == '#' || ch == ';') break
                        if (ch == '%' && end + 2 < url.length) {
                            val hex = url.substring(end + 1, end + 3).lowercase()
                            if (hex == "26" || hex == "23" || hex == "3b") break
                        }
                        end++
                    }
                    cursor = end
                }
            }
            return out.toString()
        }

        private fun isSensitiveParamName(rawName: String): Boolean {
            val lowerRaw = rawName.lowercase()
            if (lowerRaw in SENSITIVE_QUERY_PARAMS) return true
            val decoded = try {
                URLDecoder.decode(rawName, StandardCharsets.UTF_8).lowercase()
            } catch (_: IllegalArgumentException) {
                return false
            }
            return decoded in SENSITIVE_QUERY_PARAMS
        }

        internal fun redactInlineSecrets(text: String): String {
            if (text.isEmpty()) return ""
            var out = BEARER_REGEX.replace(text, "Bearer $REDACTED")
            out = BASIC_REGEX.replace(out) { match ->
                val token = match.groupValues[1]
                if (looksLikeBasicCredential(token)) "Basic $REDACTED" else match.value
            }
            out = OR_LIVE_TOKEN_REGEX.replace(out, "or_live_$REDACTED")
            out = COOKIE_HEADER_REGEX.replace(out) { match -> "${match.groupValues[1]}: $REDACTED" }
            out = JSON_SECRET_REGEX.replace(out) { match -> "\"${match.groupValues[1]}\":\"$REDACTED\"" }
            return out
        }

        private fun looksLikeBasicCredential(token: String): Boolean {
            var hasUpper = false
            var hasLower = false
            var hasDigitOrBase64Symbol = false
            for (ch in token) {
                when {
                    ch in 'A'..'Z' -> hasUpper = true
                    ch in 'a'..'z' -> hasLower = true
                    ch in '0'..'9' || ch == '+' || ch == '/' || ch == '=' -> hasDigitOrBase64Symbol = true
                }
            }
            return hasDigitOrBase64Symbol || (hasUpper && hasLower) || (hasUpper && token.length >= 6)
        }

        private fun extractPreview(
            response: HttpResponseData,
            preferredCharset: String?,
            contentType: String?,
            maxPreviewBytes: Int,
        ): Pair<String, String> {
            if (maxPreviewBytes <= 0) {
                val charset = if (response.bodyBytes != null && response.body.isEmpty()) {
                    CharsetDecoderUtil.detectCharsetName(response.bodyBytes, preferredCharset, contentType)
                } else {
                    CharsetDecoderUtil.resolveCharset(preferredCharset)?.name() ?: StandardCharsets.UTF_8.name()
                }
                return charset to ""
            }
            return if (response.body.isNotEmpty() || response.bodyBytes == null) {
                val charset = CharsetDecoderUtil.resolveCharset(preferredCharset)?.name() ?: StandardCharsets.UTF_8.name()
                val rawSliceLen = minOf(response.body.length, maxPreviewBytes * 4 + 256)
                val rawSlice = if (rawSliceLen == response.body.length) response.body else response.body.substring(0, rawSliceLen)
                charset to truncateUtf8(redactInlineSecrets(rawSlice), maxPreviewBytes)
            } else {
                val bytes = response.bodyBytes
                val charset = CharsetDecoderUtil.resolveEffectiveCharset(bytes, preferredCharset, contentType)
                val sliceLen = minOf(bytes.size, maxPreviewBytes * 4)
                val decodedSlice = if (sliceLen == 0) "" else {
                    val slice = if (sliceLen == bytes.size) bytes else bytes.copyOf(sliceLen)
                    String(slice, charset).removePrefix("\uFEFF").let { s ->
                        if (sliceLen < bytes.size && s.endsWith('\uFFFD')) s.dropLast(1) else s
                    }
                }
                charset.name() to truncateUtf8(redactInlineSecrets(decodedSlice), maxPreviewBytes)
            }
        }

        private fun fitStepWithinBudget(step: DebugStep, maxBytes: Int): Triple<DebugStep, Boolean, Int>? {
            var current = step
            var shrunk = false
            var size = estimateStepBytes(current)
            if (size <= maxBytes) return Triple(current, false, size)

            if (current.rawPreview.isNotEmpty()) {
                val overage = size - maxBytes
                val previewBudget = (utf8Size(current.rawPreview) - overage).coerceAtLeast(0)
                current = current.copy(rawPreview = truncateUtf8(current.rawPreview, previewBudget))
                shrunk = true
                size = estimateStepBytes(current)
                if (size <= maxBytes) return Triple(current, true, size)
            }

            if (current.jsLogs.isNotEmpty()) {
                val trimmedLogs = mutableListOf<String>()
                var logBudget = (maxBytes - (size - current.jsLogs.sumOf { utf8Size(it) + 2 })).coerceAtLeast(0)
                for (entry in current.jsLogs) {
                    val entryBytes = utf8Size(entry) + 2
                    if (entryBytes <= logBudget) {
                        trimmedLogs.add(entry)
                        logBudget -= entryBytes
                    } else {
                        break
                    }
                }
                current = current.copy(jsLogs = trimmedLogs)
                shrunk = true
                size = estimateStepBytes(current)
                if (size <= maxBytes) return Triple(current, true, size)
            }

            if (current.sampleItems.isNotEmpty()) {
                current = current.copy(sampleItems = emptyList())
                shrunk = true
                size = estimateStepBytes(current)
                if (size <= maxBytes) return Triple(current, true, size)
            }

            if (current.requestHeaders.isNotEmpty()) {
                current = current.copy(requestHeaders = emptyMap())
                shrunk = true
                size = estimateStepBytes(current)
                if (size <= maxBytes) return Triple(current, true, size)
            }

            if (current.extractedSummary.isNotEmpty() || current.errorMessage != null) {
                current = current.copy(
                    extractedSummary = truncateUtf8(current.extractedSummary, 64),
                    errorMessage = current.errorMessage?.let { truncateUtf8(it, 128) },
                )
                shrunk = true
                size = estimateStepBytes(current)
                if (size <= maxBytes) return Triple(current, true, size)
            }

            if (size > maxBytes) {
                current = current.copy(
                    requestUrl = current.requestUrl?.let { truncateUtf8(it, 64) },
                    extractedSummary = "",
                    errorMessage = current.errorMessage?.let { truncateUtf8(it, 32) },
                )
                shrunk = true
                size = estimateStepBytes(current)
            }

            return if (size <= maxBytes) Triple(current, shrunk, size) else null
        }

        private fun estimateStepBytes(step: DebugStep): Int =
            STEP_STRUCTURAL_OVERHEAD_BYTES +
                utf8Size(step.stage.name) +
                utf8Size(step.stepName) +
                utf8Size(step.requestMethod.orEmpty()) +
                utf8Size(step.requestUrl.orEmpty()) +
                step.requestHeaders.entries.sumOf { (k, v) -> utf8Size(k) + utf8Size(v) + 4 } +
                utf8Size(step.detectedCharset.orEmpty()) +
                utf8Size(step.rawPreview) +
                utf8Size(step.extractedSummary) +
                step.sampleItems.sumOf { utf8Size(it) + 2 } +
                step.jsLogs.sumOf { utf8Size(it) + 2 } +
                utf8Size(step.errorMessage.orEmpty())

        private fun utf8Size(text: String): Int {
            var bytes = 0
            var i = 0
            while (i < text.length) {
                val ch = text[i]
                when {
                    ch.code <= 0x7F -> bytes += 1
                    ch.code <= 0x7FF -> bytes += 2
                    Character.isHighSurrogate(ch) && i + 1 < text.length && Character.isLowSurrogate(text[i + 1]) -> {
                        bytes += 4
                        i++
                    }
                    else -> bytes += 3
                }
                i++
            }
            return bytes
        }

        internal fun truncateUtf8(text: String, maxBytes: Int): String {
            if (maxBytes <= 0 || text.isEmpty()) return ""
            var bytes = 0
            var i = 0
            val len = text.length
            while (i < len) {
                val ch = text[i]
                val isSurrogatePair = Character.isHighSurrogate(ch) &&
                    i + 1 < len &&
                    Character.isLowSurrogate(text[i + 1])
                val charBytes = when {
                    ch.code <= 0x7F -> 1
                    ch.code <= 0x7FF -> 2
                    isSurrogatePair -> 4
                    else -> 3
                }
                if (bytes + charBytes > maxBytes) {
                    return text.substring(0, i)
                }
                bytes += charBytes
                i += if (isSurrogatePair) 2 else 1
            }
            return text
        }

        private fun truncateChars(text: String, maxChars: Int): String {
            if (maxChars <= 0 || text.isEmpty()) return ""
            return if (text.length <= maxChars) text else text.substring(0, maxChars)
        }
    }
}
