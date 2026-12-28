package com.onlinereader.source.runner

import com.onlinereader.source.bridge.BridgeBook
import com.onlinereader.source.bridge.DefaultCookieBridge
import com.onlinereader.source.bridge.DefaultJavaBridge
import com.onlinereader.source.bridge.DefaultSourceBridge
import com.onlinereader.source.bridge.RuleCompilerCache
import com.onlinereader.source.bridge.SourceExecutionContext
import com.onlinereader.source.http.HttpFetcher
import com.onlinereader.source.http.HttpRequestSpec
import com.onlinereader.source.http.HttpResponseData
import com.onlinereader.source.http.HttpStatusException
import com.onlinereader.source.http.UserSourceContext
import com.onlinereader.source.model.BookInfoResult
import com.onlinereader.source.model.BookSource
import com.onlinereader.source.model.ChapterContentResult
import com.onlinereader.source.model.ChapterItem
import com.onlinereader.source.model.SearchBookResult
import com.onlinereader.source.rhino.SandboxedRhinoEngine
import com.onlinereader.source.rule.HtmlTextFormatter
import com.onlinereader.source.rule.RuleEvaluator
import com.onlinereader.source.url.ExploreCategory
import com.onlinereader.source.url.ExploreUrlParser
import com.onlinereader.source.url.UrlTemplateBuilder
import java.io.Closeable
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicInteger

/**
 * Orchestrates Legado 3.0 book-source execution across search, explore, book info,
 * paginated table of contents, and paginated chapter content.
 *
 * Key guarantees:
 * - Pure CSS/XPath/JSONPath/Regex rules never instantiate Rhino ([rhinoEngineFactory] is lazy).
 * - All outbound HTTP goes through the injected [HttpFetcher] (never bypasses SSRF/rate limits).
 * - Cookies, login headers, and variables live exclusively in the caller's [UserSourceContext].
 */
class BookSourceRunner internal constructor(
    val compilerCache: RuleCompilerCache,
    private val maxTocPages: Int,
    private val maxContentPages: Int,
    private val maxRetries: Int,
    private val rhinoEngineFactory: () -> SandboxedRhinoEngine,
    private val jsLogListener: ((String) -> Unit)?,
) : Closeable {

    constructor(
        compilerCache: RuleCompilerCache = RuleCompilerCache(),
        maxTocPages: Int = 50,
        maxContentPages: Int = 30,
        maxRetries: Int = 2,
        rhinoEngineFactory: () -> SandboxedRhinoEngine = { SandboxedRhinoEngine() },
    ) : this(
        compilerCache = compilerCache,
        maxTocPages = maxTocPages,
        maxContentPages = maxContentPages,
        maxRetries = maxRetries,
        rhinoEngineFactory = rhinoEngineFactory,
        jsLogListener = null,
    )

    private val rhinoInstantiationCount = AtomicInteger(0)

    @Volatile
    private var lazyRhino: SandboxedRhinoEngine? = null

    val rhinoCreated: Boolean
        get() = lazyRhino != null

    val rhinoInstanceCount: Int
        get() = rhinoInstantiationCount.get()

    val rhinoExecutionCount: Long
        get() = lazyRhino?.executionCount ?: 0L

    private fun getOrCreateRhino(): SandboxedRhinoEngine {
        lazyRhino?.let { return it }
        synchronized(this) {
            lazyRhino?.let { return it }
            rhinoInstantiationCount.incrementAndGet()
            return rhinoEngineFactory().also { lazyRhino = it }
        }
    }

    fun search(
        source: BookSource,
        keyword: String,
        page: Int = 1,
        userCtx: UserSourceContext,
        fetcher: HttpFetcher,
    ): List<SearchBookResult> {
        val searchUrl = source.searchUrl?.trim().orEmpty()
        val rule = source.ruleSearch ?: return emptyList()
        if (searchUrl.isEmpty() || rule.bookList.isNullOrBlank()) return emptyList()

        val sourceHash = source.computeHash()
        val jsRunner = createJsEvaluator(
            source = source,
            sourceHash = sourceHash,
            userCtx = userCtx,
            fetcher = fetcher,
            book = null,
            baseUrl = source.bookSourceUrl,
            extraDefaults = mapOf("key" to keyword, "page" to page),
        )

        val request = UrlTemplateBuilder.buildRequest(
            rawTemplate = searchUrl,
            source = source,
            userCtx = userCtx,
            baseUrl = source.bookSourceUrl,
            keyword = keyword,
            page = page,
            jsEvaluator = jsRunner,
        )
        val response = executeFetch(request, source, userCtx, fetcher, webJs = null, sourceRegex = null, warnings = null)
        val body = response.decodedBody(request.charset)
        val baseUrl = response.finalUrl.ifBlank { request.url }

        val evaluator = RuleEvaluator(
            sourceHash = sourceHash,
            userCtx = userCtx,
            compilerCache = compilerCache,
            jsEvaluator = createJsEvaluator(
                source = source,
                sourceHash = sourceHash,
                userCtx = userCtx,
                fetcher = fetcher,
                book = null,
                baseUrl = baseUrl,
                extraDefaults = mapOf("key" to keyword, "page" to page, "src" to body),
            ),
            baseUrl = baseUrl,
            book = null,
            jsBudgetRunner = sharedJsBudgetRunner(),
        )

        val items = evaluator.getElements(rule.bookList, body, baseUrl, extraVars = mapOf("key" to keyword, "page" to page))
        return items.mapNotNull { item ->
            val name = evaluator.getString(rule.name, item, baseUrl)
            val bookUrl = evaluator.getString(rule.bookUrl, item, baseUrl, isUrl = true)
            if (name.isBlank() || bookUrl.isBlank()) {
                null
            } else {
                SearchBookResult(
                    sourceUrl = source.bookSourceUrl,
                    sourceName = source.bookSourceName,
                    name = name,
                    author = evaluator.getString(rule.author, item, baseUrl),
                    bookUrl = bookUrl,
                    coverUrl = evaluator.getString(rule.coverUrl, item, baseUrl, isUrl = true).ifBlank { null },
                    intro = evaluator.getString(rule.intro, item, baseUrl).ifBlank { null },
                    kind = evaluator.getString(rule.kind, item, baseUrl).ifBlank { null },
                    lastChapter = evaluator.getString(rule.lastChapter, item, baseUrl).ifBlank { null },
                    wordCount = evaluator.getString(rule.wordCount, item, baseUrl).ifBlank { null },
                )
            }
        }
    }

    fun parseExploreCategories(source: BookSource): List<ExploreCategory> =
        ExploreUrlParser.parseSource(source)

    fun explore(
        source: BookSource,
        category: ExploreCategory,
        page: Int = 1,
        userCtx: UserSourceContext,
        fetcher: HttpFetcher,
    ): List<SearchBookResult> {
        if (category.isHeader || category.url.isBlank()) return emptyList()
        return explore(source, category.url, page, userCtx, fetcher)
    }

    fun explore(
        source: BookSource,
        exploreUrl: String,
        page: Int = 1,
        userCtx: UserSourceContext,
        fetcher: HttpFetcher,
    ): List<SearchBookResult> {
        val rule = source.ruleExplore
        val fallback = source.ruleSearch
        val bookListRule = rule?.bookList?.takeIf { it.isNotBlank() } ?: fallback?.bookList
        if (exploreUrl.isBlank() || bookListRule.isNullOrBlank()) return emptyList()

        val sourceHash = source.computeHash()
        val jsRunner = createJsEvaluator(source, sourceHash, userCtx, fetcher, null, source.bookSourceUrl, mapOf("page" to page))
        val request = UrlTemplateBuilder.buildRequest(
            rawTemplate = exploreUrl,
            source = source,
            userCtx = userCtx,
            baseUrl = source.bookSourceUrl,
            page = page,
            jsEvaluator = jsRunner,
        )
        val response = executeFetch(request, source, userCtx, fetcher, null, null, null)
        val body = response.decodedBody(request.charset)
        val baseUrl = response.finalUrl.ifBlank { request.url }

        val evaluator = RuleEvaluator(
            sourceHash = sourceHash,
            userCtx = userCtx,
            compilerCache = compilerCache,
            jsEvaluator = createJsEvaluator(source, sourceHash, userCtx, fetcher, null, baseUrl, mapOf("page" to page, "src" to body)),
            baseUrl = baseUrl,
            book = null,
            jsBudgetRunner = sharedJsBudgetRunner(),
        )

        val items = evaluator.getElements(bookListRule, body, baseUrl)
        return items.mapNotNull { item ->
            val name = evaluator.getString(rule?.name ?: fallback?.name, item, baseUrl)
            val bookUrl = evaluator.getString(rule?.bookUrl ?: fallback?.bookUrl, item, baseUrl, isUrl = true)
            if (name.isBlank() || bookUrl.isBlank()) null
            else SearchBookResult(
                sourceUrl = source.bookSourceUrl,
                sourceName = source.bookSourceName,
                name = name,
                author = evaluator.getString(rule?.author ?: fallback?.author, item, baseUrl),
                bookUrl = bookUrl,
                coverUrl = evaluator.getString(rule?.coverUrl ?: fallback?.coverUrl, item, baseUrl, isUrl = true).ifBlank { null },
                intro = evaluator.getString(rule?.intro ?: fallback?.intro, item, baseUrl).ifBlank { null },
                kind = evaluator.getString(rule?.kind ?: fallback?.kind, item, baseUrl).ifBlank { null },
                lastChapter = evaluator.getString(rule?.lastChapter ?: fallback?.lastChapter, item, baseUrl).ifBlank { null },
                wordCount = evaluator.getString(rule?.wordCount ?: fallback?.wordCount, item, baseUrl).ifBlank { null },
            )
        }
    }

    fun getBookInfo(
        source: BookSource,
        bookUrl: String,
        userCtx: UserSourceContext,
        fetcher: HttpFetcher,
    ): BookInfoResult {
        val sourceHash = source.computeHash()
        val bridgeBook = createBridgeBook(source, bookUrl, userCtx)
        val request = UrlTemplateBuilder.buildRequest(
            rawTemplate = bookUrl,
            source = source,
            userCtx = userCtx,
            baseUrl = source.bookSourceUrl,
            jsEvaluator = createJsEvaluator(source, sourceHash, userCtx, fetcher, bridgeBook, source.bookSourceUrl),
        )
        val response = executeFetch(request, source, userCtx, fetcher, null, null, null)
        val body = response.decodedBody(request.charset)
        val baseUrl = response.finalUrl.ifBlank { request.url }

        val rule = source.ruleBookInfo
        if (rule == null) {
            return BookInfoResult(
                sourceUrl = source.bookSourceUrl,
                sourceName = source.bookSourceName,
                bookUrl = baseUrl,
                tocUrl = baseUrl,
            )
        }

        val evaluator = RuleEvaluator(
            sourceHash = sourceHash,
            userCtx = userCtx,
            compilerCache = compilerCache,
            jsEvaluator = createJsEvaluator(source, sourceHash, userCtx, fetcher, bridgeBook, baseUrl, mapOf("src" to body)),
            baseUrl = baseUrl,
            book = bridgeBook,
            jsBudgetRunner = sharedJsBudgetRunner(),
        )

        val root: Any = if (!rule.init.isNullOrBlank()) {
            evaluator.getElements(rule.init, body, baseUrl).firstOrNull() ?: body
        } else {
            body
        }

        val name = evaluator.getString(rule.name, root, baseUrl)
        val author = evaluator.getString(rule.author, root, baseUrl)
        val intro = HtmlTextFormatter.formatToCleanText(evaluator.getString(rule.intro, root, baseUrl))
        val kind = evaluator.getString(rule.kind, root, baseUrl).ifBlank { null }
        val lastChapter = evaluator.getString(rule.lastChapter, root, baseUrl).ifBlank { null }
        val coverUrl = evaluator.getString(rule.coverUrl, root, baseUrl, isUrl = true).ifBlank { null }
        val tocUrl = evaluator.getString(rule.tocUrl, root, baseUrl, isUrl = true).ifBlank { baseUrl }
        val wordCount = evaluator.getString(rule.wordCount, root, baseUrl).ifBlank { null }

        bridgeBook.name = name
        bridgeBook.author = author
        bridgeBook.tocUrl = tocUrl

        return BookInfoResult(
            sourceUrl = source.bookSourceUrl,
            sourceName = source.bookSourceName,
            bookUrl = baseUrl,
            name = name,
            author = author,
            intro = intro,
            kind = kind,
            lastChapter = lastChapter,
            coverUrl = coverUrl,
            tocUrl = tocUrl,
            wordCount = wordCount,
        )
    }

    fun getChapterList(
        source: BookSource,
        tocUrl: String,
        userCtx: UserSourceContext,
        fetcher: HttpFetcher,
    ): List<ChapterItem> {
        val rule = source.ruleToc ?: return emptyList()
        if (rule.chapterList.isNullOrBlank()) return emptyList()

        val sourceHash = source.computeHash()
        val bridgeBook = createBridgeBook(source, tocUrl, userCtx).apply { this.tocUrl = tocUrl }
        val chapters = mutableListOf<ChapterItem>()
        val seenChapterUrls = HashSet<String>()
        val visitedPages = HashSet<String>()
        val queue = ArrayDeque<String>()
        queue.add(tocUrl)

        var pagesFetched = 0
        while (queue.isNotEmpty() && pagesFetched < maxTocPages) {
            val currentTemplate = queue.removeFirst()
            val request = UrlTemplateBuilder.buildRequest(
                rawTemplate = currentTemplate,
                source = source,
                userCtx = userCtx,
                baseUrl = source.bookSourceUrl,
                jsEvaluator = createJsEvaluator(source, sourceHash, userCtx, fetcher, bridgeBook, source.bookSourceUrl),
            )
            val normalizedUrl = normalizePageKey(request.url)
            if (!visitedPages.add(normalizedUrl)) continue

            val response = executeFetch(request, source, userCtx, fetcher, null, null, null)
            pagesFetched++
            val finalKey = normalizePageKey(response.finalUrl)
            visitedPages.add(finalKey)

            var body = response.decodedBody(request.charset)
            val baseUrl = response.finalUrl.ifBlank { request.url }

            val jsRunner = createJsEvaluator(source, sourceHash, userCtx, fetcher, bridgeBook, baseUrl, mapOf("src" to body))
            if (!rule.preUpdateJs.isNullOrBlank()) {
                val updated = jsRunner(rule.preUpdateJs, mapOf("result" to body, "baseUrl" to baseUrl))
                if (updated is String && updated.isNotEmpty()) {
                    body = updated
                }
            }

            val evaluator = RuleEvaluator(
                sourceHash = sourceHash,
                userCtx = userCtx,
                compilerCache = compilerCache,
                jsEvaluator = jsRunner,
                baseUrl = baseUrl,
                book = bridgeBook,
                jsBudgetRunner = sharedJsBudgetRunner(),
            )

            val elements = evaluator.getElements(
                ruleStr = rule.chapterList,
                content = body,
                baseUrl = baseUrl,
                allowReversePrefix = true,
            )
            for (el in elements) {
                val title = evaluator.getString(rule.chapterName, el, baseUrl)
                val chapterUrl = evaluator.getString(rule.chapterUrl, el, baseUrl, isUrl = true)
                val isVolumeRaw = evaluator.getString(rule.isVolume, el, baseUrl)
                val isVipRaw = evaluator.getString(rule.isVip, el, baseUrl)
                val updateTime = evaluator.getString(rule.updateTime, el, baseUrl).ifBlank { null }

                val isVolume = isTruthy(isVolumeRaw) || (chapterUrl.isBlank() && title.isNotBlank())
                val isVip = isTruthy(isVipRaw)
                if (title.isBlank() && chapterUrl.isBlank()) continue
                if (!isVolume && chapterUrl.isNotEmpty() && !seenChapterUrls.add(chapterUrl)) {
                    continue
                }

                chapters.add(
                    ChapterItem(
                        index = chapters.size,
                        title = title,
                        url = chapterUrl,
                        isVolume = isVolume,
                        isVip = isVip,
                        updateTime = updateTime,
                    ),
                )
            }

            if (!rule.nextTocUrl.isNullOrBlank()) {
                val nextUrls = evaluator.getStringList(rule.nextTocUrl, body, baseUrl, isUrl = true)
                for (nextUrl in nextUrls) {
                    val key = normalizePageKey(nextUrl)
                    if (nextUrl.isNotBlank() && key !in visitedPages && !queue.contains(nextUrl)) {
                        queue.addLast(nextUrl)
                    }
                }
            }
        }

        return chapters
    }

    fun getChapterContent(
        source: BookSource,
        chapterUrl: String,
        userCtx: UserSourceContext,
        fetcher: HttpFetcher,
        indentParagraphs: Boolean = false,
        chapterTitle: String? = null,
    ): ChapterContentResult {
        val rule = source.ruleContent
        if (rule == null || rule.content.isNullOrBlank()) {
            return ChapterContentResult(
                chapterUrl = chapterUrl,
                content = "",
                pageCount = 0,
                warnings = listOf("Source has no content rule configured"),
            )
        }

        val sourceHash = source.computeHash()
        val bridgeBook = createBridgeBook(source, chapterUrl, userCtx)
        val visitedPages = HashSet<String>()
        val pageContents = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        var extractedTitle: String? = null
        val fallbackTitle = chapterTitle?.takeIf { it.isNotBlank() }?.trim().orEmpty()
        var nextUrl: String? = chapterUrl

        var pageCount = 0
        while (!nextUrl.isNullOrBlank() && pageCount < maxContentPages) {
            val currentTemplate = nextUrl
            nextUrl = null

            val requestTitle = extractedTitle ?: fallbackTitle
            val requestVars = mapOf(
                "title" to requestTitle,
                "chapter" to linkedMapOf("title" to requestTitle, "url" to currentTemplate),
            )
            val request = UrlTemplateBuilder.buildRequest(
                rawTemplate = currentTemplate,
                source = source,
                userCtx = userCtx,
                baseUrl = source.bookSourceUrl,
                jsEvaluator = createJsEvaluator(
                    source = source,
                    sourceHash = sourceHash,
                    userCtx = userCtx,
                    fetcher = fetcher,
                    book = bridgeBook,
                    baseUrl = source.bookSourceUrl,
                    extraDefaults = requestVars,
                ),
            )
            val key = normalizePageKey(request.url)
            if (!visitedPages.add(key)) {
                warnings.add("Stopped nextContentUrl loop at $currentTemplate")
                break
            }

            val response = executeFetch(
                request = request,
                source = source,
                userCtx = userCtx,
                fetcher = fetcher,
                webJs = rule.webJs,
                sourceRegex = rule.sourceRegex,
                warnings = warnings,
            )
            pageCount++
            visitedPages.add(normalizePageKey(response.finalUrl))

            val body = response.decodedBody(request.charset)
            val baseUrl = response.finalUrl.ifBlank { request.url }

            val initialTitle = extractedTitle ?: fallbackTitle
            val initialTitleVars = mapOf(
                "title" to initialTitle,
                "chapter" to linkedMapOf("title" to initialTitle, "url" to chapterUrl),
            )
            val evaluator = RuleEvaluator(
                sourceHash = sourceHash,
                userCtx = userCtx,
                compilerCache = compilerCache,
                jsEvaluator = createJsEvaluator(
                    source = source,
                    sourceHash = sourceHash,
                    userCtx = userCtx,
                    fetcher = fetcher,
                    book = bridgeBook,
                    baseUrl = baseUrl,
                    extraDefaults = mapOf(
                        "src" to body,
                        "title" to initialTitle,
                        "chapter" to linkedMapOf("title" to initialTitle, "url" to chapterUrl),
                    ),
                ),
                baseUrl = baseUrl,
                book = bridgeBook,
                jsBudgetRunner = sharedJsBudgetRunner(),
            )

            if (extractedTitle == null && !rule.title.isNullOrBlank()) {
                extractedTitle = evaluator.getString(
                    ruleStr = rule.title,
                    content = body,
                    baseUrl = baseUrl,
                    extraVars = initialTitleVars,
                ).ifBlank { null }
            }

            val effectiveTitle = extractedTitle ?: fallbackTitle
            val contentVars = mapOf(
                "title" to effectiveTitle,
                "chapter" to linkedMapOf("title" to effectiveTitle, "url" to chapterUrl),
            )

            val rawContent = evaluator.getString(
                ruleStr = rule.content,
                content = body,
                baseUrl = baseUrl,
                extraVars = contentVars,
            )
            if (rawContent.isNotBlank()) {
                pageContents.add(rawContent)
            }

            if (!rule.nextContentUrl.isNullOrBlank()) {
                val candidate = evaluator.getString(
                    ruleStr = rule.nextContentUrl,
                    content = body,
                    baseUrl = baseUrl,
                    isUrl = true,
                    extraVars = contentVars,
                )
                if (candidate.isNotBlank()) {
                    val candidateKey = normalizePageKey(candidate)
                    if (candidateKey in visitedPages) {
                        // Normal termination when last page links back to itself or an earlier page.
                        break
                    }
                    nextUrl = candidate
                }
            }
        }

        if (nextUrl != null && pageCount >= maxContentPages) {
            warnings.add("Reached maxContentPages limit ($maxContentPages)")
        }

        val combined = pageContents.joinToString("\n")
        val cleanupEvaluator = RuleEvaluator(sourceHash, userCtx, compilerCache)
        val afterReplace = cleanupEvaluator.applyReplaceRegex(combined, rule.replaceRegex, warnings)
        val cleanedText = HtmlTextFormatter.formatToCleanText(afterReplace, indentParagraphs = indentParagraphs)

        return ChapterContentResult(
            chapterUrl = chapterUrl,
            title = extractedTitle,
            content = cleanedText,
            pageCount = pageCount,
            warnings = warnings,
        )
    }

    private fun executeFetch(
        request: HttpRequestSpec,
        source: BookSource,
        userCtx: UserSourceContext,
        fetcher: HttpFetcher,
        webJs: String?,
        sourceRegex: String?,
        warnings: MutableList<String>?,
    ): HttpResponseData {
        if (request.webView) {
            val webViewFetcher = userCtx.webViewFetcher
            if (webViewFetcher != null) {
                val resp = webViewFetcher.fetchWithWebView(request, webJs, sourceRegex)
                if (source.enabledCookieJar) {
                    userCtx.cookieStore.mergeSetCookies(resp.finalUrl, resp.setCookieHeaders())
                }
                return resp
            } else {
                warnings?.add("Source requested webView for ${request.url}, but no WebViewFetcher is configured; falling back to HTTP")
            }
        }

        val attempts = 1 + request.retry.coerceIn(0, maxRetries)
        var lastError: Throwable? = null
        var lastResponse: HttpResponseData? = null
        repeat(attempts) { attempt ->
            try {
                val resp = fetcher.fetch(request)
                if (source.enabledCookieJar) {
                    userCtx.cookieStore.mergeSetCookies(resp.finalUrl, resp.setCookieHeaders())
                }
                lastResponse = resp
                val hasRetryAfter = resp.headerValues("Retry-After").any { it.isNotBlank() }
                if (shouldRecordBackoffWarning(resp.statusCode, hasRetryAfter)) {
                    warnings?.add(formatBackoffWarning(resp.statusCode, request.url, resp.retryAfterMs))
                }
                if (!shouldRetryStatus(resp.statusCode, hasRetryAfter) || attempt == attempts - 1) {
                    return resp
                }
            } catch (e: HttpStatusException) {
                if (!shouldRetryStatus(e.statusCode, hasRetryAfter = e.retryAfterMs != null)) {
                    throw e
                }
                lastError = e
                if (attempt == attempts - 1) throw e
            } catch (e: Throwable) {
                lastError = e
                if (attempt == attempts - 1) throw e
            }
        }
        return lastResponse ?: throw (lastError ?: IllegalStateException("Fetch failed for ${request.url}"))
    }

    private fun shouldRetryStatus(statusCode: Int, hasRetryAfter: Boolean): Boolean {
        if (statusCode < 500) return false
        if (statusCode == 503 && hasRetryAfter) return false
        return true
    }

    private fun shouldRecordBackoffWarning(statusCode: Int, hasRetryAfter: Boolean): Boolean =
        statusCode == 429 || statusCode == 403 || (statusCode == 503 && hasRetryAfter)

    private fun formatBackoffWarning(statusCode: Int, url: String, retryAfterMs: Long?): String =
        if (retryAfterMs != null) {
            "HTTP $statusCode received for $url (retryAfterMs=$retryAfterMs)"
        } else {
            "HTTP $statusCode received for $url"
        }

    private fun sharedJsBudgetRunner(): ((() -> Any?) -> Any?) =
        { block -> getOrCreateRhino().runWithSharedBudget(block = block) }

    private fun createJsEvaluator(
        source: BookSource,
        sourceHash: String,
        userCtx: UserSourceContext,
        fetcher: HttpFetcher,
        book: BridgeBook?,
        baseUrl: String,
        extraDefaults: Map<String, Any?> = emptyMap(),
    ): (String, Map<String, Any?>) -> Any? {
        fun buildEvaluator(
            parentBaseUrl: String,
            parentDefaults: Map<String, Any?>,
        ): (String, Map<String, Any?>) -> Any? = { script, vars ->
            // Rhino is ONLY initialized the first time this lambda is actually invoked.
            val engine = getOrCreateRhino()
            val effectiveBaseUrl = (vars["baseUrl"] as? String)?.takeIf { it.isNotBlank() } ?: parentBaseUrl

            val mergedVars = LinkedHashMap<String, Any?>(parentDefaults.size + vars.size + 2)
            mergedVars.putAll(parentDefaults)
            mergedVars.putAll(vars)
            mergedVars["baseUrl"] = effectiveBaseUrl
            if (book != null) mergedVars.putIfAbsent("book", book)

            val selfJsEvaluator = buildEvaluator(effectiveBaseUrl, mergedVars)
            val javaBridge = DefaultJavaBridge(
                bookSource = source,
                userCtx = userCtx,
                fetcher = fetcher,
                compilerCache = compilerCache,
                sourceHash = sourceHash,
                currentContent = mergedVars["result"],
                currentBaseUrl = effectiveBaseUrl,
                book = book,
                jsEvaluator = selfJsEvaluator,
                maxHttpCallsPerScript = engine.maxHttpCallsPerScript,
                logListener = jsLogListener,
            )
            val execCtx = SourceExecutionContext(
                java = javaBridge,
                source = DefaultSourceBridge(source, userCtx),
                cookie = DefaultCookieBridge(userCtx),
                cache = userCtx.cacheBridge,
                variables = mergedVars,
            )

            engine.evaluate(
                script = script,
                context = execCtx,
                sourceHash = sourceHash,
                jsLib = source.jsLib,
            )
        }
        return buildEvaluator(baseUrl, extraDefaults)
    }

    private fun createBridgeBook(source: BookSource, bookUrl: String, userCtx: UserSourceContext): BridgeBook {
        val prefix = "book:${bookUrl.hashCode()}:"
        return BridgeBook(
            bookUrl = bookUrl,
            origin = source.bookSourceUrl,
            originName = source.bookSourceName,
            variableGetter = { k -> userCtx.variableStore.get(prefix + k).orEmpty() },
            variablePutter = { k, v -> userCtx.variableStore.put(prefix + k, v) },
        )
    }

    private fun isTruthy(value: String): Boolean {
        val trimmed = value.trim().lowercase()
        return trimmed.isNotEmpty() && trimmed != "false" && trimmed != "0" && trimmed != "null"
    }

    private fun normalizePageKey(url: String): String =
        url.trim().substringBefore('#')

    override fun close() {
        lazyRhino?.close()
    }
}
