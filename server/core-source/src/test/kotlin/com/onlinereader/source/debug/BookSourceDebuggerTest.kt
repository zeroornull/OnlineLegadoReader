package com.onlinereader.source.debug

import com.onlinereader.source.http.HttpFetcher
import com.onlinereader.source.http.HttpResponseData
import com.onlinereader.source.http.UserSourceContext
import com.onlinereader.source.model.BookInfoRule
import com.onlinereader.source.model.BookSource
import com.onlinereader.source.model.ContentRule
import com.onlinereader.source.model.ExploreRule
import com.onlinereader.source.model.SearchRule
import com.onlinereader.source.model.TocRule
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BookSourceDebuggerTest {

    private val chainSource = BookSource(
        bookSourceUrl = "https://debug.synthetic.test",
        bookSourceName = "Synthetic Debug Source",
        header = """{"Authorization":"Bearer secret-src-token","X-Api-Key":"api-123","Referer":"https://debug.synthetic.test/"}""",
        searchUrl = "/search?q={{key}}&token=super-secret-query-tok&p={{page}}",
        exploreUrl = "玄幻::/explore/1?p={{page}}",
        ruleSearch = SearchRule(
            bookList = "div.book",
            name = "a.title@text",
            author = "span.author@text",
            bookUrl = "a.title@href",
        ),
        ruleExplore = ExploreRule(
            bookList = "div.book",
            name = "a.title@text",
            author = "span.author@text",
            bookUrl = "a.title@href",
        ),
        ruleBookInfo = BookInfoRule(
            name = "h1@text",
            author = "span.author@text",
            intro = "p.intro@text",
            tocUrl = "a.toc@href",
        ),
        ruleToc = TocRule(
            chapterList = "ul.toc li",
            chapterName = "a@text||text",
            chapterUrl = "a@href",
            isVolume = "span.vol@text",
        ),
        ruleContent = ContentRule(
            title = "h2@text",
            content = """
                div.body@text
                <js>
                    java.put("debugOnlyVar", "leaked?");
                    source.setVariable("debugOnlySourceVar");
                    cache.put("debugOnlyCache", "v", 60);
                    java.log("content-js-log-1");
                    java.log("Bearer inline-secret-token-xyz");
                    result;
                </js>
            """.trimIndent(),
        ),
    )

    @Test
    fun `runs full synthetic chain trace captures jsLogs detects charset and avoids caller state mutation`() {
        val gbkChapterBytes = """<html><body><h2>第一章</h2><div class="body">GBK正文合成内容。</div></body></html>"""
            .toByteArray(Charset.forName("GB18030"))

        val fetcher = HttpFetcher { req ->
            when {
                req.url.contains("/search?") -> HttpResponseData(
                    finalUrl = req.url,
                    statusCode = 200,
                    headers = mapOf("Set-Cookie" to listOf("debug_cookie=1; Path=/")),
                    body = """
                        <div class="book"><a class="title" href="/book/1">星海测试</a><span class="author">合成作者</span></div>
                        <div class="book"><a class="title" href="/book/2">备用书</a><span class="author">作者B</span></div>
                    """.trimIndent(),
                )
                req.url.endsWith("/book/1") -> HttpResponseData(
                    finalUrl = req.url,
                    statusCode = 200,
                    body = """
                        <h1>星海测试</h1>
                        <span class="author">合成作者</span>
                        <p class="intro">简介内容</p>
                        <a class="toc" href="/book/1/toc">目录</a>
                    """.trimIndent(),
                )
                req.url.endsWith("/book/1/toc") -> HttpResponseData(
                    finalUrl = req.url,
                    statusCode = 200,
                    body = """
                        <ul class="toc">
                            <li><span class="vol">1</span>第一卷</li>
                            <li><a href="/ch/1">第一章</a></li>
                            <li><a href="/ch/2">第二章</a></li>
                        </ul>
                    """.trimIndent(),
                )
                req.url.endsWith("/ch/1") -> HttpResponseData(
                    finalUrl = req.url,
                    statusCode = 200,
                    body = "",
                    bodyBytes = gbkChapterBytes,
                    contentType = "text/html; charset=GBK",
                )
                else -> HttpResponseData(req.url, statusCode = 404, body = "missing")
            }
        }

        val callerCtx = UserSourceContext(
            userId = 42L,
            loginHeader = """{"Cookie":"sid=prod-secret-cookie","X-Auth-Token":"tok-999"}""",
            sourceVariable = "prod-source-var",
        )
        callerCtx.variableStore.put("prodVar", "keep-me")
        callerCtx.cookieStore.setCookie("https://debug.synthetic.test", "sid=original")
        callerCtx.cacheBridge.put("prodCache", "orig", 60)

        val trace = BookSourceDebugger().debugChain(
            source = chainSource,
            keyword = "星海",
            userCtx = callerCtx,
            fetcher = fetcher,
        )

        assertTrue(trace.ok)
        assertFalse(trace.truncated)
        assertEquals(
            listOf(DebugStage.SEARCH, DebugStage.BOOK_INFO, DebugStage.TOC, DebugStage.CONTENT),
            trace.steps.map { it.stage },
        )

        val searchStep = trace.steps[0]
        assertTrue(searchStep.ok)
        assertEquals("GET", searchStep.requestMethod)
        assertEquals(200, searchStep.statusCode)
        assertEquals(2, searchStep.matchedCount)
        assertTrue(searchStep.requestUrl.orEmpty().contains("token=<REDACTED>"))
        assertTrue(searchStep.requestUrl.orEmpty().contains("q="))
        assertFalse(searchStep.requestUrl.orEmpty().contains("super-secret-query-tok"))
        assertEquals("<REDACTED>", searchStep.requestHeaders["Authorization"])
        assertEquals("<REDACTED>", searchStep.requestHeaders["X-Api-Key"])
        assertEquals("<REDACTED>", searchStep.requestHeaders["Cookie"])
        assertEquals("<REDACTED>", searchStep.requestHeaders["X-Auth-Token"])
        assertEquals("https://debug.synthetic.test/", searchStep.requestHeaders["Referer"])

        val tocStep = trace.steps[2]
        assertEquals(3, tocStep.matchedCount)
        assertTrue(tocStep.sampleItems.first().startsWith("[VOL]"))

        val contentStep = trace.steps[3]
        assertTrue(contentStep.ok)
        assertEquals("GB18030", contentStep.detectedCharset)
        assertTrue(contentStep.rawPreview.contains("GBK正文合成内容"))
        assertEquals(listOf("content-js-log-1", "Bearer <REDACTED>"), contentStep.jsLogs)

        // Verify zero side effects on caller context.
        assertNull(callerCtx.variableStore.get("debugOnlyVar"))
        assertEquals("keep-me", callerCtx.variableStore.get("prodVar"))
        assertEquals("prod-source-var", callerCtx.sourceVariable)
        assertEquals("sid=original", callerCtx.cookieStore.getCookie("https://debug.synthetic.test"))
        assertNull(callerCtx.cacheBridge.get("debugOnlyCache"))
        assertEquals("orig", callerCtx.cacheBridge.get("prodCache"))
    }

    @Test
    fun `records partial failure trace when bookInfo stage fails and handles empty search`() {
        val failingInfoFetcher = HttpFetcher { req ->
            when {
                req.url.contains("/search?") -> HttpResponseData(
                    req.url,
                    statusCode = 200,
                    body = """<div class="book"><a class="title" href="/book/fail">测试书</a></div>""",
                )
                req.url.endsWith("/book/fail") -> error("Simulated upstream boom with Bearer top-secret-jwt")
                else -> error("Should not reach TOC or CONTENT")
            }
        }

        val failTrace = BookSourceDebugger().debugChain(
            source = chainSource,
            keyword = "test",
            userCtx = UserSourceContext(userId = 1L),
            fetcher = failingInfoFetcher,
        )
        assertFalse(failTrace.ok)
        assertEquals(listOf(DebugStage.SEARCH, DebugStage.BOOK_INFO), failTrace.steps.map { it.stage })
        assertTrue(failTrace.steps[0].ok)
        assertFalse(failTrace.steps[1].ok)
        assertNotNull(failTrace.steps[1].errorMessage)
        assertTrue(failTrace.steps[1].errorMessage!!.contains("Bearer <REDACTED>"))
        assertFalse(failTrace.steps[1].errorMessage!!.contains("top-secret-jwt"))

        val emptyTrace = BookSourceDebugger().debugChain(
            source = chainSource,
            keyword = "none",
            userCtx = UserSourceContext(userId = 1L),
            fetcher = HttpFetcher { req -> HttpResponseData(req.url, 200, body = "<html><body>empty</body></html>") },
        )
        assertFalse(emptyTrace.ok)
        assertEquals(1, emptyTrace.steps.size)
        assertEquals(0, emptyTrace.steps[0].matchedCount)
        assertTrue(emptyTrace.steps[0].extractedSummary.contains("chain stopped"))
    }

    @Test
    fun `supports single-stage explore and enforces redaction and strict trace truncation caps`() {
        val hugeContent = "字".repeat(20_000)
        val hugeHtml = """<div class="book"><a class="title" href="/b/1">书名</a></div><p>$hugeContent</p>"""
        val hugeFetcher = HttpFetcher { req ->
            HttpResponseData(req.url, statusCode = 200, body = hugeHtml)
        }

        val tightLimits = DebugLimits(
            maxRawPreviewBytes = 128,
            maxSampleItems = 1,
            maxLogsPerStep = 2,
            maxTotalTraceBytes = 600,
        )
        val debugger = BookSourceDebugger(limits = tightLimits)

        val trace = debugger.debugExplore(
            source = chainSource.copy(
                ruleExplore = ExploreRule(
                    bookList = "div.book",
                    name = "a.title@text",
                    bookUrl = "a.title@href",
                ),
            ),
            exploreUrl = "https://user:pass@debug.synthetic.test/explore?api_key=k123&page={{page}}&access_token=t456",
            page = 1,
            userCtx = UserSourceContext(userId = 1L),
            fetcher = hugeFetcher,
        )

        assertTrue(trace.ok)
        assertEquals(1, trace.steps.size)
        val step = trace.steps.single()
        assertEquals(DebugStage.EXPLORE, step.stage)
        assertTrue(step.rawPreview.toByteArray(StandardCharsets.UTF_8).size <= 128)
        assertTrue(trace.totalBytes <= 600, "Expected totalBytes <= 600, got ${trace.totalBytes}")
        assertTrue(step.requestUrl.orEmpty().contains("<REDACTED>@"))
        assertTrue(step.requestUrl.orEmpty().contains("api_key=<REDACTED>"))
        assertTrue(step.requestUrl.orEmpty().contains("access_token=<REDACTED>"))
        assertFalse(step.requestUrl.orEmpty().contains("pass"))
        assertFalse(step.requestUrl.orEmpty().contains("k123"))
        assertFalse(step.requestUrl.orEmpty().contains("t456"))

        val blankExplore = debugger.debugExplore(
            source = chainSource,
            exploreUrl = "   ",
            userCtx = UserSourceContext(userId = 1L),
            fetcher = hugeFetcher,
        )
        assertFalse(blankExplore.ok)
        assertEquals("Explore URL is blank", blankExplore.steps.single().errorMessage)
    }

    @Test
    fun `truncates utf8 preview safely without splitting multibyte chars or surrogate pairs`() {
        val mixed = "a中😀b文c"
        // a(1) + 中(3) + 😀(4) = 8 bytes; cap at 6 bytes must stop after "a中" (4 bytes).
        val cut = BookSourceDebugger.truncateUtf8(mixed, 6)
        assertEquals("a中", cut)
        assertTrue(cut.toByteArray(StandardCharsets.UTF_8).size <= 6)
    }

    @Test
    fun `supports single-stage search bookInfo toc and content with paginated extra fetch steps`() {
        val pagedSource = chainSource.copy(
            ruleToc = TocRule(
                chapterList = "ul li a",
                chapterName = "text",
                chapterUrl = "href",
                nextTocUrl = "a.next@href",
            ),
        )
        val fetcher = HttpFetcher { req ->
            when {
                req.url.endsWith("/toc/1") -> HttpResponseData(
                    req.url,
                    200,
                    body = """<ul><li><a href="/c/1">C1</a></li></ul><a class="next" href="/toc/2">next</a>""",
                )
                req.url.endsWith("/toc/2") -> HttpResponseData(
                    req.url,
                    200,
                    body = """<ul><li><a href="/c/2">C2</a></li></ul>""",
                )
                else -> HttpResponseData(req.url, 200, body = "<html></html>")
            }
        }
        val debugger = BookSourceDebugger()
        val tocTrace = debugger.debugChapterList(
            source = pagedSource,
            tocUrl = "https://debug.synthetic.test/toc/1",
            userCtx = UserSourceContext(userId = 1L),
            fetcher = fetcher,
        )
        assertTrue(tocTrace.ok)
        assertEquals(2, tocTrace.steps.size)
        assertEquals("toc", tocTrace.steps[0].stepName)
        assertEquals("toc:fetch-2", tocTrace.steps[1].stepName)
        assertEquals(2, tocTrace.steps[0].matchedCount)
    }

    @Test
    fun `redacts basic or_live api_key cookies matrix jsessionid json secrets and rawPreview echoes`() {
        val headers = BookSourceDebugger.redactHeaders(
            mapOf(
                "X-Custom-Api_Key" to "k-secret-1",
                "X-Access-Key" to "ak-secret-2",
                "X-Sig" to "sig-secret-3",
                "X-Request-Signature" to "sig-secret-4",
                "Proxy-Authorization" to "Basic dXNlcjpwYXNz",
                "X-App-Key" to "app-secret-5",
                "Accept" to "application/json",
            ),
        )
        assertEquals("<REDACTED>", headers["X-Custom-Api_Key"])
        assertEquals("<REDACTED>", headers["X-Access-Key"])
        assertEquals("<REDACTED>", headers["X-Sig"])
        assertEquals("<REDACTED>", headers["X-Request-Signature"])
        assertEquals("<REDACTED>", headers["Proxy-Authorization"])
        assertEquals("<REDACTED>", headers["X-App-Key"])
        assertEquals("application/json", headers["Accept"])

        val redactedUrl = BookSourceDebugger.redactUrl(
            "https://debug.synthetic.test/api;jsessionid=JSESS123/items" +
                "?key=k1&access_key=ak2&appkey=ap3&jwt=jwt4&auth_token=at5&pass=pw6&sig=s7" +
                "&api%5Fkey=enc8&redirect=https%3A%2F%2Fx.test%2Fcb%3Ftoken%3DencTok9%26ok%3D1" +
                "#access_token=fragTok10",
        )
        for (secret in listOf("JSESS123", "k1", "ak2", "ap3", "jwt4", "at5", "pw6", "s7", "enc8", "encTok9", "fragTok10")) {
            assertFalse(redactedUrl.contains(secret), "URL leaked secret '$secret': $redactedUrl")
        }
        assertTrue(redactedUrl.contains(";jsessionid=<REDACTED>"))
        assertTrue(redactedUrl.contains("key=<REDACTED>"))
        assertTrue(redactedUrl.contains("api%5Fkey=<REDACTED>"))
        assertTrue(redactedUrl.contains("%3Ftoken%3D<REDACTED>"))
        assertTrue(redactedUrl.contains("#access_token=<REDACTED>"))

        val redactedInline = BookSourceDebugger.redactInlineSecrets(
            "Authorization=Basic dXNlcjpwYXNz or_live_abc123XYZ_99\nCookie: sid=rawCookie1; other=rawCookie1b\nSet-Cookie: s=rawSetCookie2; HttpOnly\n" +
                """{"token":"jt1","password":"jp2","secret":"js3","apiKey":"ja4","access_token":"jat5"} basic concepts""",
        )
        for (secret in listOf("dXNlcjpwYXNz", "abc123XYZ_99", "rawCookie1", "rawCookie1b", "rawSetCookie2", "jt1", "jp2", "js3", "ja4", "jat5")) {
            assertFalse(redactedInline.contains(secret), "Inline text leaked secret '$secret': $redactedInline")
        }
        assertTrue(redactedInline.contains("Basic <REDACTED>"))
        assertTrue(redactedInline.contains("or_live_<REDACTED>"))
        assertTrue(redactedInline.contains("Cookie: <REDACTED>"))
        assertTrue(redactedInline.contains("Set-Cookie: <REDACTED>"))
        assertTrue(redactedInline.contains(""""token":"<REDACTED>""""))
        assertTrue(redactedInline.contains(""""password":"<REDACTED>""""))
        assertTrue(redactedInline.contains(""""secret":"<REDACTED>""""))
        assertTrue(redactedInline.contains(""""apiKey":"<REDACTED>""""))
        assertTrue(redactedInline.contains(""""access_token":"<REDACTED>""""))
        assertTrue(redactedInline.contains("basic concepts"))

        val rawEchoSource = chainSource.copy(
            ruleContent = ContentRule(
                content = """
                    div.body@text
                    <js>
                        java.log("Basic dXNlcjpwYXNz or_live_logSecret42");
                        result;
                    </js>
                """.trimIndent(),
            ),
        )
        val echoFetcher = HttpFetcher { req ->
            HttpResponseData(
                finalUrl = req.url,
                statusCode = 200,
                body = """<div class="body">{"token":"sampleTok99"}</div><pre>Cookie: sid=previewCookie88; Path=/ or_live_prev77 Basic YWRtaW46c2VjcmV0</pre>""",
            )
        }
        val trace = BookSourceDebugger().debugChapterContent(
            source = rawEchoSource,
            chapterUrl = "https://debug.synthetic.test/echo;jsessionid=ECHO_SESS",
            userCtx = UserSourceContext(userId = 7L),
            fetcher = echoFetcher,
        )
        val step = trace.steps.single()
        for (secret in listOf("ECHO_SESS", "logSecret42", "dXNlcjpwYXNz", "sampleTok99", "previewCookie88", "or_live_prev77", "YWRtaW46c2VjcmV0")) {
            assertFalse(step.requestUrl.orEmpty().contains(secret), "requestUrl leaked '$secret'")
            assertFalse(step.rawPreview.contains(secret), "rawPreview leaked '$secret': ${step.rawPreview}")
            assertFalse(step.sampleItems.any { secret in it }, "sampleItems leaked '$secret': ${step.sampleItems}")
            assertFalse(step.jsLogs.any { secret in it }, "jsLogs leaked '$secret': ${step.jsLogs}")
        }
    }

    @Test
    fun `debugChain and debugChapterContent pass chapter title into nested js mustache content rule`() {
        val nestedTitleRule = """
            @js:
            var lr = String(result);
            lr.replace(/({{n=(t=title.match(/\S+$/)[0].replace(/[*$|?+\\\^\[\](){}/]/g,".?")).replace(/^(正文[^\u4e00-\u9fa5A-Za-z]*|第?[一二三四五六七八九十百千万〇零0-9]+[章节回話话\s：:.．,，、]*)+/,""),n!=t&&/\S/.test(n)?"(?:第?\\s*[一二三四五六七八九十百千万〇零0-9]+\\s*[章节回話话：:.．,，、]*\\s*"+n+"|"+t+")":t}})/g, "⚙️$1⚙️");
        """.trimIndent()

        val source = chainSource.copy(
            ruleContent = ContentRule(
                title = null,
                content = nestedTitleRule,
            ),
        )
        val fetcher = HttpFetcher { req ->
            when {
                req.url.contains("/search?") -> HttpResponseData(
                    req.url,
                    200,
                    body = """<div class="book"><a class="title" href="/book/1">现代拂晓</a></div>""",
                )
                req.url.endsWith("/book/1") -> HttpResponseData(
                    req.url,
                    200,
                    body = """<h1>现代拂晓</h1><a class="toc" href="/book/1/toc">目录</a>""",
                )
                req.url.endsWith("/book/1/toc") -> HttpResponseData(
                    req.url,
                    200,
                    body = """<ul class="toc"><li><a href="/ch/1">免费 自序 一个站在近代门槛上的王朝</a></li></ul>""",
                )
                req.url.endsWith("/ch/1") -> HttpResponseData(
                    req.url,
                    200,
                    body = """<html><body><p>一个站在近代门槛上的王朝</p><p>正文开始。</p></body></html>""",
                )
                req.url.endsWith("/ch/0") -> HttpResponseData(
                    req.url,
                    200,
                    body = """<html><body><p>版权信息</p><p>出版说明。</p></body></html>""",
                )
                else -> HttpResponseData(req.url, 404, body = "missing")
            }
        }

        val debugger = BookSourceDebugger()
        val chainTrace = debugger.debugChain(
            source = source,
            keyword = "现代拂晓",
            userCtx = UserSourceContext(userId = 1L),
            fetcher = fetcher,
        )
        assertTrue(chainTrace.ok, "Expected chain trace ok, steps: ${chainTrace.steps}")
        val contentStep = chainTrace.steps.last()
        assertEquals(DebugStage.CONTENT, contentStep.stage)
        assertTrue(
            contentStep.sampleItems.any { it.contains("⚙️一个站在近代门槛上的王朝⚙️") },
            "Expected matched chapter title in samples: ${contentStep.sampleItems}",
        )

        val singleTrace = debugger.debugChapterContent(
            source = source,
            chapterUrl = "https://debug.synthetic.test/ch/0",
            userCtx = UserSourceContext(userId = 2L),
            fetcher = fetcher,
            chapterTitle = "免费 版权信息",
        )
        assertTrue(singleTrace.ok, "Expected single content trace ok, steps: ${singleTrace.steps}")
        assertTrue(
            singleTrace.steps.single().sampleItems.any { it.contains("⚙️版权信息⚙️") },
            "Expected matched chapter title in single trace samples: ${singleTrace.steps.single().sampleItems}",
        )
    }
}
