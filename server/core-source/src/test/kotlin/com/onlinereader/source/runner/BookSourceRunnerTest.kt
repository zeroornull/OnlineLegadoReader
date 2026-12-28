package com.onlinereader.source.runner

import com.onlinereader.source.http.ChineseConverter
import com.onlinereader.source.http.HttpFetcher
import com.onlinereader.source.http.HttpRequestSpec
import com.onlinereader.source.http.HttpResponseData
import com.onlinereader.source.http.HttpStatusException
import com.onlinereader.source.http.UserSourceContext
import com.onlinereader.source.http.WebViewFetcher
import com.onlinereader.source.model.BookInfoRule
import com.onlinereader.source.model.BookSource
import com.onlinereader.source.model.BookSourceParser
import com.onlinereader.source.model.ContentRule
import com.onlinereader.source.model.SearchRule
import com.onlinereader.source.model.TocRule
import com.onlinereader.source.rhino.RhinoExecutionException
import com.onlinereader.source.rhino.RhinoTimeoutException
import com.onlinereader.source.rhino.SandboxedRhinoEngine
import java.nio.charset.Charset
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class BookSourceRunnerTest {
    private val syntheticHtmlSource = BookSource(
        bookSourceUrl = "https://synthetic.test",
        bookSourceName = "Synthetic HTML Source",
        searchUrl = "/search?q={{key}}&p={{page}}",
        ruleSearch = SearchRule(
            bookList = "div.search-item",
            name = "h3.name a@text",
            author = "span.author@text",
            bookUrl = "h3.name a@href",
            coverUrl = "img.cover@data-src",
            intro = "p.intro@text",
            kind = "span.kind@text",
            lastChapter = "a.latest@text",
        ),
        ruleBookInfo = BookInfoRule(
            init = "section.book-detail",
            name = "h1@text",
            author = "meta.author@text||span.author@text",
            intro = "div.summary@html",
            kind = "span.category@text",
            coverUrl = "img@src",
            tocUrl = "a.toc-link@href",
        ),
        ruleToc = TocRule(
            chapterList = "ul.chapters li!0:-1",
            chapterName = "a@text||ownText",
            chapterUrl = "a@href",
            nextTocUrl = "a.next-toc@href",
            isVolume = "span.vol@text",
            isVip = "span.vip@text",
        ),
        ruleContent = ContentRule(
            title = "h2.ch-title@text",
            content = "div.chapter-body@html",
            nextContentUrl = "a.next-page@href",
            replaceRegex = "##【广告.*】##\n##请收藏本站##",
        ),
    )

    @Test
    fun `runs end-to-end HTML flow without instantiating Rhino`() {
        val encodedQuery = URLEncoder.encode("星海", StandardCharsets.UTF_8)
        val responses = mapOf(
            "https://synthetic.test/search?q=$encodedQuery&p=1" to """
                <html><body>
                    <div class="search-item">
                        <h3 class="name"><a href="/book/42">星海漂流</a></h3>
                        <span class="author">虚构作者</span>
                        <img class="cover" data-src="/img/42.jpg"/>
                        <p class="intro">一段合成简介。</p>
                        <span class="kind">科幻</span>
                        <a class="latest" href="/ch/4">第四章</a>
                    </div>
                </body></html>
            """.trimIndent(),
            "https://synthetic.test/book/42" to """
                <html><body>
                    <section class="book-detail">
                        <h1>星海漂流</h1>
                        <span class="author">虚构作者</span>
                        <span class="category">科幻</span>
                        <img src="/img/42-full.jpg"/>
                        <div class="summary"><p>第一行简介</p><script>evil()</script><p>第二行简介</p></div>
                        <a class="toc-link" href="/book/42/toc/1">查看目录</a>
                    </section>
                </body></html>
            """.trimIndent(),
            "https://synthetic.test/book/42/toc/1" to """
                <html><body>
                    <ul class="chapters">
                        <li>头部说明</li>
                        <li><span class="vol">1</span>第一卷</li>
                        <li><a href="/ch/1">第一章 起航</a></li>
                        <li><a href="/ch/2">第二章 迷航</a><span class="vip">VIP</span></li>
                        <li>尾部说明</li>
                    </ul>
                    <a class="next-toc" href="/book/42/toc/2">下一页</a>
                </body></html>
            """.trimIndent(),
            "https://synthetic.test/book/42/toc/2" to """
                <html><body>
                    <ul class="chapters">
                        <li>头部说明</li>
                        <li><a href="/ch/2">第二章 迷航</a></li>
                        <li><a href="/ch/3">第三章 归途</a></li>
                        <li>尾部说明</li>
                    </ul>
                    <!-- Loops back to page 1 to verify loop guard -->
                    <a class="next-toc" href="/book/42/toc/1">回到第一页</a>
                </body></html>
            """.trimIndent(),
            "https://synthetic.test/ch/1" to """
                <html><body>
                    <h2 class="ch-title">第一章 起航</h2>
                    <div class="chapter-body">
                        <p>飞船离开了港口。</p>
                        <script>alert("xss")</script>
                        <p>【广告位招租】星光照亮舷窗。</p>
                    </div>
                    <a class="next-page" href="/ch/1_2">下一页</a>
                </body></html>
            """.trimIndent(),
            "https://synthetic.test/ch/1_2" to """
                <html><body>
                    <h2 class="ch-title">第一章 起航（2）</h2>
                    <div class="chapter-body">
                        <p>旅途才刚刚开始。请收藏本站</p>
                    </div>
                    <a class="next-page" href="/ch/1_2">下一页</a>
                </body></html>
            """.trimIndent(),
        )

        val fetcher = HttpFetcher { req ->
            val body = responses[req.url] ?: error("Unexpected URL: ${req.url}")
            HttpResponseData(finalUrl = req.url, statusCode = 200, body = body)
        }

        BookSourceRunner().use { runner ->
            val userCtx = UserSourceContext(userId = 1L)
            val searchResults = runner.search(syntheticHtmlSource, "星海", 1, userCtx, fetcher)
            assertEquals(1, searchResults.size)
            assertEquals("星海漂流", searchResults[0].name)
            assertEquals("https://synthetic.test/book/42", searchResults[0].bookUrl)
            assertEquals("https://synthetic.test/img/42.jpg", searchResults[0].coverUrl)

            val info = runner.getBookInfo(syntheticHtmlSource, searchResults[0].bookUrl, userCtx, fetcher)
            assertEquals("星海漂流", info.name)
            assertEquals("第一行简介\n第二行简介", info.intro)
            assertEquals("https://synthetic.test/book/42/toc/1", info.tocUrl)

            val chapters = runner.getChapterList(syntheticHtmlSource, info.tocUrl, userCtx, fetcher)
            assertEquals(4, chapters.size)
            assertTrue(chapters[0].isVolume)
            assertEquals("第一卷", chapters[0].title)
            assertEquals("https://synthetic.test/ch/1", chapters[1].url)
            assertTrue(chapters[2].isVip)
            assertEquals("https://synthetic.test/ch/3", chapters[3].url)

            val content = runner.getChapterContent(syntheticHtmlSource, chapters[1].url, userCtx, fetcher)
            assertEquals("第一章 起航", content.title)
            assertEquals(2, content.pageCount)
            assertEquals(
                "飞船离开了港口。\n星光照亮舷窗。\n旅途才刚刚开始。",
                content.content,
            )
            assertFalse(content.content.contains("alert"))
            assertFalse(content.content.contains("广告"))
            assertFalse(runner.rhinoCreated, "Rhino must never be instantiated for pure non-JS rules")
            assertEquals(0, runner.rhinoInstanceCount)
        }
    }

    @Test
    fun `reverses TOC list when chapterList starts with minus and enforces maxTocPages`() {
        val reversedSource = syntheticHtmlSource.copy(
            ruleToc = TocRule(
                chapterList = "-ul.chapters li a",
                chapterName = "text",
                chapterUrl = "href",
                nextTocUrl = "a.next-toc@href",
            ),
        )
        val fetcher = HttpFetcher { req ->
            val pageNum = req.url.substringAfterLast('/').toInt()
            val html = """
                <ul class="chapters">
                    <li><a href="/c/${pageNum}a">A$pageNum</a></li>
                    <li><a href="/c/${pageNum}b">B$pageNum</a></li>
                </ul>
                <a class="next-toc" href="/toc/${pageNum + 1}">next</a>
            """.trimIndent()
            HttpResponseData(finalUrl = req.url, statusCode = 200, body = html)
        }

        BookSourceRunner(maxTocPages = 2).use { runner ->
            val chapters = runner.getChapterList(reversedSource, "https://synthetic.test/toc/1", UserSourceContext(1L), fetcher)
            assertEquals(listOf("B1", "A1", "B2", "A2"), chapters.map { it.title })
            assertFalse(runner.rhinoCreated)
        }
    }

    @Test
    fun `supports pure JSON source and GBK byte decoding without Rhino`() {
        val jsonSource = BookSourceParser.parseSingle(
            """
            {
              "bookSourceUrl": "https://api.synthetic.test",
              "bookSourceName": "JSON Source",
              "searchUrl": "/v1/search?k={{key}}&p={{page}}",
              "ruleSearch": {
                "bookList": "$.data.list[*]",
                "name": "$.title",
                "author": "$.author",
                "bookUrl": "/v1/book/{{$.id}}"
              },
              "ruleToc": {
                "chapterList": "$.chapters[*]",
                "chapterName": "$.name",
                "chapterUrl": "/v1/ch/{{$.cid}}"
              },
              "ruleContent": {
                "content": "$.text"
              }
            }
            """.trimIndent(),
        )
        val gbkText = "中文GBK内容测试：远山苍茫，星河流转，这是一段用于编码探测的合成章节正文。"
        val gbkBytes = """{"text":"$gbkText"}""".toByteArray(Charset.forName("GB18030"))
        val gbkHeaderBytes = """{"text":"显式头GBK内容"}""".toByteArray(Charset.forName("GB18030"))
        val fetcher = HttpFetcher { req ->
            when {
                req.url.contains("/v1/search") -> HttpResponseData(
                    req.url,
                    body = """{"data":{"list":[{"id":9,"title":"山海","author":"匿名"}]}}""",
                )
                req.url.endsWith("/v1/book/9") -> HttpResponseData(
                    req.url,
                    body = """{"chapters":[{"cid":100,"name":"序章"},{"cid":101,"name":"头解码"}]}""",
                )
                req.url.endsWith("/v1/ch/100") -> HttpResponseData(
                    req.url,
                    body = "",
                    bodyBytes = gbkBytes,
                    contentType = "application/json",
                )
                req.url.endsWith("/v1/ch/101") -> HttpResponseData(
                    req.url,
                    body = "",
                    bodyBytes = gbkHeaderBytes,
                    contentType = "application/json; charset=gbk",
                )
                else -> error("Unexpected ${req.url}")
            }
        }
        BookSourceRunner().use { runner ->
            val ctx = UserSourceContext(userId = 1L)
            val books = runner.search(jsonSource, "山海", 1, ctx, fetcher)
            assertEquals("https://api.synthetic.test/v1/book/9", books.single().bookUrl)
            val chapters = runner.getChapterList(jsonSource, books.single().bookUrl, ctx, fetcher)
            assertEquals("https://api.synthetic.test/v1/ch/100", chapters[0].url)
            val content = runner.getChapterContent(jsonSource, chapters[0].url, ctx, fetcher)
            assertEquals(gbkText, content.content)
            val headerContent = runner.getChapterContent(jsonSource, chapters[1].url, ctx, fetcher)
            assertEquals("显式头GBK内容", headerContent.content)
            assertFalse(runner.rhinoCreated)
        }
    }

    @Test
    fun `retries 5xx responses and dispatches webView requests through hook`() {
        var attempts = 0
        val retrySource = syntheticHtmlSource.copy(
            ruleContent = ContentRule(content = "div.c@text"),
        )
        val retryFetcher = HttpFetcher { req ->
            attempts++
            if (attempts < 3) {
                HttpResponseData(req.url, statusCode = 502, body = "Bad Gateway")
            } else {
                HttpResponseData(req.url, statusCode = 200, body = "<div class='c'>恢复成功</div>")
            }
        }
        BookSourceRunner().use { runner ->
            val urlWithRetry = """https://synthetic.test/ch/retry,{"retry":2}"""
            val result = runner.getChapterContent(retrySource, urlWithRetry, UserSourceContext(1L), retryFetcher)
            assertEquals(3, attempts)
            assertEquals("恢复成功", result.content)

            val webViewCalled = mutableListOf<String>()
            val webViewCtx = UserSourceContext(
                userId = 1L,
                webViewFetcher = WebViewFetcher { req, webJs, _ ->
                    webViewCalled.add("${req.url}|$webJs")
                    HttpResponseData(req.url, statusCode = 200, body = "<div class='c'>动态渲染内容</div>")
                },
            )
            val wvSource = syntheticHtmlSource.copy(
                ruleContent = ContentRule(content = "div.c@text", webJs = "window.__done"),
            )
            val wvResult = runner.getChapterContent(
                wvSource,
                """https://synthetic.test/ch/wv,{"webView":true}""",
                webViewCtx,
                HttpFetcher { error("HTTP fetcher should not be called when webViewFetcher is present") },
            )
            assertEquals("动态渲染内容", wvResult.content)
            assertEquals(listOf("https://synthetic.test/ch/wv|window.__done"), webViewCalled)
        }
    }

    @Test
    fun `executes Rhino js rules with java bridges and enforces per-user isolation`() {
        val seenRequests = mutableListOf<HttpRequestSpec>()
        val fetcher = HttpFetcher { req ->
            seenRequests.add(req)
            when {
                req.url.endsWith("/page") -> HttpResponseData(
                    finalUrl = req.url,
                    statusCode = 200,
                    headers = mapOf("Set-Cookie" to listOf("session=user-${req.headers["X-User"]}; Path=/")),
                    body = """<div class="seed">aGVsbG8=</div>""",
                )
                req.url.endsWith("/extra") -> HttpResponseData(
                    finalUrl = req.url,
                    statusCode = 200,
                    body = """{"token":"tok-${req.headers["Cookie"]}"}""",
                )
                req.url.endsWith("/post-check") -> HttpResponseData(
                    finalUrl = req.url,
                    statusCode = 200,
                    body = "POST:${req.body}:${req.headers["X-Custom"]}",
                )
                else -> HttpResponseData(req.url, 404, body = "missing")
            }
        }

        val jsSource = BookSource(
            bookSourceUrl = "https://js.synthetic.test",
            bookSourceName = "JS Bridge Source",
            jsLib = """function wrapVal(v) { return "[" + v + "]"; }""",
            ruleContent = ContentRule(
                content = """
                    class.seed@text
                    <js>
                        var decoded = java.base64Decode(result);
                        var md516 = java.md5Encode16(decoded);
                        var hex = java.hexDecodeToString(java.hexEncodeToString("ok"));
                        var enc = java.decodeURI(java.encodeURI("书名"));
                        var u = java.toURL("/sub/path?a=1", baseUrl);
                        var ts = java.timeFormatUTC(0, "yyyy-MM-dd HH:mm", 0);
                        var ajaxBody = java.ajax("https://js.synthetic.test/extra");
                        var tok = JSON.parse(ajaxBody).token;
                        var postResp = java.post("https://js.synthetic.test/post-check", "b=1", {"X-Custom": "hv"});
                        java.put("savedTok", tok);
                        source.setVariable("sv-" + decoded);
                        book.putVariable("bv", java.get("savedTok"));
                        java.setContent("<div class='x'><span class='v'>val1</span><span class='v'>val2</span></div>", baseUrl);
                        var els = java.getElements("span.v");
                        var first = java.getString("span.v.0@text");
                        var conv = java.t2s("繁");
                        java.log("logged:" + tok);
                        wrapVal(decoded + "|" + md516.length + "|" + hex + "|" + enc + "|" + u.getPath() + "|" + ts + "|" + tok + "|" + postResp.body() + "|" + els.size() + "|" + first + "|" + conv + "|" + source.getLoginHeader());
                    </js>
                """.trimIndent(),
            ),
        )

        val converter = object : ChineseConverter {
            override fun t2s(text: String): String = text.replace("繁", "简")
            override fun s2t(text: String): String = text.replace("简", "繁")
        }

        BookSourceRunner().use { runner ->
            val userA = UserSourceContext(
                userId = 10L,
                loginHeader = """{"X-User":"A"}""",
                chineseConverter = converter,
            )
            val userB = UserSourceContext(
                userId = 20L,
                loginHeader = """{"X-User":"B"}""",
                chineseConverter = converter,
            )

            val resA = runner.getChapterContent(jsSource, "https://js.synthetic.test/page", userA, fetcher)
            val resB = runner.getChapterContent(jsSource, "https://js.synthetic.test/page", userB, fetcher)

            assertTrue(runner.rhinoCreated)
            assertEquals(1, runner.rhinoInstanceCount)

            assertTrue(resA.content.contains("hello|16|ok|书名|/sub/path|1970-01-01 00:00|tok-session=user-A|POST:b=1:hv|2|val1|简|"))
            assertTrue(resB.content.contains("hello|16|ok|书名|/sub/path|1970-01-01 00:00|tok-session=user-B|POST:b=1:hv|2|val1|简|"))

            assertEquals("tok-session=user-A", userA.variableStore.get("savedTok"))
            assertEquals("tok-session=user-B", userB.variableStore.get("savedTok"))
            assertEquals("session=user-A", userA.cookieStore.getCookie("https://js.synthetic.test"))
            assertEquals("session=user-B", userB.cookieStore.getCookie("https://js.synthetic.test"))
            assertEquals("sv-hello", userA.sourceVariable)
            assertEquals("sv-hello", userB.sourceVariable)
            // Repeat evaluation should reuse compiled script cache instead of recompiling.
            assertTrue(runner.rhinoExecutionCount >= 2)
        }
    }

    @Test
    fun `handles invalid replaceRegex as warning without crashing`() {
        val badRegexSource = syntheticHtmlSource.copy(
            ruleContent = ContentRule(
                content = "div.c@text",
                replaceRegex = "##[unclosed##",
            ),
        )
        val fetcher = HttpFetcher { req ->
            HttpResponseData(req.url, 200, body = "<div class='c'>正文保留</div>")
        }
        BookSourceRunner().use { runner ->
            val result = runner.getChapterContent(badRegexSource, "https://synthetic.test/c", UserSourceContext(1L), fetcher)
            assertEquals("正文保留", result.content)
            assertTrue(result.warnings.any { it.contains("Invalid regex") })
        }
    }

    @Test
    fun `nested java getString js calls run inline without deadlocking and enforce maxNestingDepth`() {
        val nestedSource = syntheticHtmlSource.copy(
            ruleContent = ContentRule(
                content = """
                    div.seed@text
                    <js>
                        var open = "<" + "js>";
                        var close = "</" + "js>";
                        java.put("step", open + "var n = Number(result) + 1; n < 4 ? java.getString(java.get('step'), n) : 'done:' + n;" + close);
                        java.getString(java.get("step"), 0);
                    </js>
                """.trimIndent(),
            ),
        )
        val fetcher = HttpFetcher { req ->
            HttpResponseData(req.url, 200, body = "<div class='seed'>0</div>")
        }

        BookSourceRunner(
            rhinoEngineFactory = { SandboxedRhinoEngine(workerThreads = 4, maxNestingDepth = 4, defaultTimeoutMs = 2_000L) },
        ).use { runner ->
            val pool = Executors.newFixedThreadPool(8)
            try {
                val futures = (1..8).map { idx ->
                    pool.submit<String> {
                        runner.getChapterContent(
                            nestedSource,
                            "https://synthetic.test/nested/$idx",
                            UserSourceContext(idx.toLong()),
                            fetcher,
                        ).content
                    }
                }
                for (f in futures) {
                    assertEquals("done:4", f.get(5, TimeUnit.SECONDS))
                }
            } finally {
                pool.shutdownNow()
            }

            // Nesting 5 levels deep exceeds maxNestingDepth = 4
            val tooDeepSource = syntheticHtmlSource.copy(
                ruleContent = ContentRule(
                    content = """
                        div.seed@text
                        <js>
                            var open = "<" + "js>";
                            var close = "</" + "js>";
                            java.put("deep", open + "var n = Number(result) + 1; n < 5 ? java.getString(java.get('deep'), n) : 'done:' + n;" + close);
                            java.getString(java.get("deep"), 0);
                        </js>
                    """.trimIndent(),
                ),
            )
            val err = assertFailsWith<RhinoExecutionException> {
                runner.getChapterContent(tooDeepSource, "https://synthetic.test/too-deep", UserSourceContext(99L), fetcher)
            }
            assertTrue(err.message.orEmpty().contains("depth"), "Expected depth limit error, got: ${err.message}")
        }
    }

    @Test
    fun `enforces per-script HTTP budget across nested JS, propagates remaining deadline, and caps codec inputs`() {
        val ajaxCalls = AtomicInteger(0)
        val seenTimeouts = mutableListOf<Long?>()
        val fetcher = HttpFetcher { req ->
            if (req.url.endsWith("/page")) {
                HttpResponseData(req.url, 200, body = "<div class='seed'>start</div>")
            } else {
                ajaxCalls.incrementAndGet()
                synchronized(seenTimeouts) { seenTimeouts.add(req.timeoutMs) }
                HttpResponseData(req.url, 200, body = "resp")
            }
        }

        // 4 calls in outer script + 3 calls in nested JS = 7 > default cap of 6
        val fanoutSource = syntheticHtmlSource.copy(
            ruleContent = ContentRule(
                content = """
                    div.seed@text
                    <js>
                        for (var i = 0; i < 4; i++) { java.ajax("https://synthetic.test/api/" + i); }
                        var open = "<" + "js>";
                        var close = "</" + "js>";
                        java.getString(open + "for (var j = 0; j < 3; j++) { java.ajax('https://synthetic.test/nested-api/' + j); } 'done';" + close, result);
                    </js>
                """.trimIndent(),
            ),
        )

        BookSourceRunner(
            rhinoEngineFactory = { SandboxedRhinoEngine(defaultTimeoutMs = 2_000L, maxHttpCallsPerScript = 6) },
        ).use { runner ->
            val err = assertFailsWith<RhinoExecutionException> {
                runner.getChapterContent(fanoutSource, "https://synthetic.test/page", UserSourceContext(1L), fetcher)
            }
            assertEquals(6, ajaxCalls.get())
            assertTrue(err.message.orEmpty().contains("HTTP call budget"), "Unexpected error: ${err.message}")
            assertEquals(6, seenTimeouts.size)
            for (t in seenTimeouts) {
                assertNotNull(t)
                assertTrue(t in 100L..2_000L, "Expected clamped remaining deadline timeoutMs, got $t")
            }

            // Expired deadline aborts before calling fetcher
            val lateCalls = AtomicInteger(0)
            val slowSource = syntheticHtmlSource.copy(
                ruleContent = ContentRule(
                    content = """
                        div.seed@text
                        <js>
                            java.ajax("https://synthetic.test/slow-hop");
                            java.ajax("https://synthetic.test/never-called");
                        </js>
                    """.trimIndent(),
                ),
            )
            val slowFetcher = HttpFetcher { req ->
                if (req.url.endsWith("/page")) {
                    HttpResponseData(req.url, 200, body = "<div class='seed'>s</div>")
                } else {
                    lateCalls.incrementAndGet()
                    Thread.sleep(300L)
                    HttpResponseData(req.url, 200, body = "ok")
                }
            }
            BookSourceRunner(
                rhinoEngineFactory = { SandboxedRhinoEngine(defaultTimeoutMs = 200L) },
            ).use { shortRunner ->
                assertFailsWith<RhinoTimeoutException> {
                    shortRunner.getChapterContent(slowSource, "https://synthetic.test/page", UserSourceContext(2L), slowFetcher)
                }
                assertEquals(1, lateCalls.get(), "Second HTTP call must abort before hitting fetcher after deadline expired")
            }

            // Oversized base64Decode / hexDecodeToString inputs are rejected
            val base64CodecSource = syntheticHtmlSource.copy(
                ruleContent = ContentRule(
                    content = """
                        div.seed@text
                        <js>
                            java.base64Decode("A".repeat(1048577));
                        </js>
                    """.trimIndent(),
                ),
            )
            assertFailsWith<RhinoExecutionException> {
                runner.getChapterContent(base64CodecSource, "https://synthetic.test/page", UserSourceContext(3L), fetcher)
            }
            val hexCodecSource = syntheticHtmlSource.copy(
                ruleContent = ContentRule(
                    content = """
                        div.seed@text
                        <js>
                            java.hexDecodeToString("aa".repeat(524289));
                        </js>
                    """.trimIndent(),
                ),
            )
            assertFailsWith<RhinoExecutionException> {
                runner.getChapterContent(hexCodecSource, "https://synthetic.test/page", UserSourceContext(4L), fetcher)
            }
        }
    }

    @Test
    fun `supports real-world Legado compatibility patterns end-to-end with synthetic fixtures`() {
        val capturedSearchRequests = mutableListOf<HttpRequestSpec>()
        val capturedWebViewUrls = mutableListOf<String>()
        val compatSource = BookSource(
            bookSourceUrl = "https://compat.synthetic.test#tag-v1",
            bookSourceName = "Compat Synthetic Source",
            header = "{\n\t'User-Agent': \"SyntheticCompat/1.0\"\n}",
            searchUrl = "/modules/article/search.php,{'method':'post','body':'searchkey={{key}}','charset':'gb2312'}",
            ruleSearch = SearchRule(
                bookList = "#author@tbody@tr!0",
                name = "td.0@text",
                author = "td.1@text",
                bookUrl = "td.0@a@href##$##,{'webView': true}",
            ),
            ruleBookInfo = BookInfoRule(
                init = "body",
                name = "h1@text",
                tocUrl = "@onclick@js:result.match(/\\('([^']+)'\\)/)[1]",
            ),
            ruleContent = ContentRule(
                content = """
                    @js:
                    var urlProp = source.bookSourceUrl;
                    var keyProp = source.getKey();
                    var tok = org.jsoup.Jsoup.parse(result).select('input[name=_token]').attr('value');
                    tok + '|' + urlProp + '|' + (urlProp === keyProp);
                """.trimIndent(),
            ),
        )

        val fetcher = HttpFetcher { req ->
            when {
                req.url == "https://compat.synthetic.test/modules/article/search.php" -> {
                    capturedSearchRequests.add(req)
                    HttpResponseData(
                        finalUrl = req.url,
                        statusCode = 200,
                        body = """
                            <html><body>
                                <table id="author"><tbody>
                                    <tr><th>书名</th><th>作者</th></tr>
                                    <tr><td><a href="/book/99">剑来测试</a></td><td>合成作者</td></tr>
                                </tbody></table>
                            </body></html>
                        """.trimIndent(),
                    )
                }
                req.url == "https://compat.synthetic.test/ch/99" -> HttpResponseData(
                    finalUrl = req.url,
                    statusCode = 200,
                    body = """<html><body><input name="_token" value="csrf-42" /></body></html>""",
                )
                else -> error("Unexpected HTTP URL: ${req.url}")
            }
        }

        val userCtx = UserSourceContext(
            userId = 7L,
            webViewFetcher = WebViewFetcher { req, _, _ ->
                capturedWebViewUrls.add(req.url)
                HttpResponseData(
                    finalUrl = req.url,
                    statusCode = 200,
                    body = """<html><body onclick="go('/ch/99')"><h1>剑来测试</h1></body></html>""",
                )
            },
        )

        BookSourceRunner().use { runner ->
            val books = runner.search(compatSource, "剑", 1, userCtx, fetcher)
            assertEquals(1, books.size)
            assertEquals("POST", capturedSearchRequests.single().method)
            assertEquals("searchkey=%BD%A3", capturedSearchRequests.single().body)
            assertEquals("SyntheticCompat/1.0", capturedSearchRequests.single().headers["User-Agent"])
            assertEquals("https://compat.synthetic.test/book/99,{'webView': true}", books[0].bookUrl)

            val info = runner.getBookInfo(compatSource, books[0].bookUrl, userCtx, fetcher)
            assertEquals(listOf("https://compat.synthetic.test/book/99"), capturedWebViewUrls)
            assertEquals("https://compat.synthetic.test/ch/99", info.tocUrl)

            val content = runner.getChapterContent(compatSource, info.tocUrl, userCtx, fetcher)
            assertEquals("csrf-42|https://compat.synthetic.test#tag-v1|true", content.content)
        }
    }

    @Test
    fun `search resolves multiline bookUrl rule to first non-blank link without newline concatenation`() {
        val source = BookSource(
            bookSourceUrl = "https://multi.synthetic.test",
            bookSourceName = "Multi Link Source",
            searchUrl = "/search?k={{key}}",
            ruleSearch = SearchRule(
                bookList = "div.item",
                name = "h3@text",
                bookUrl = "a@href",
            ),
        )
        val fetcher = HttpFetcher { req ->
            HttpResponseData(
                finalUrl = req.url,
                statusCode = 200,
                body = """
                    <html><body>
                        <div class="item">
                            <h3>示例书</h3>
                            <a href="http://multi.synthetic.test/yt7561/">图</a>
                            <a href="/yt7561/">示例书</a>
                            <a href="/yt7561/9110445.html">最新章</a>
                        </div>
                    </body></html>
                """.trimIndent(),
            )
        }
        BookSourceRunner().use { runner ->
            val results = runner.search(source, "剑", 1, UserSourceContext(1L), fetcher)
            assertEquals(1, results.size)
            assertEquals("http://multi.synthetic.test/yt7561/", results[0].bookUrl)
            assertFalse(results[0].bookUrl.contains('\n'))
        }
    }

    @Test
    fun `supports safe Legado JS helpers getWebViewUA toast longToast randomUUID base64DecodeToByteArray and HMAC`() {
        val fetcher = HttpFetcher { req ->
            HttpResponseData(finalUrl = req.url, statusCode = 200, body = "<div class='seed'>ok</div>")
        }
        val helperSource = syntheticHtmlSource.copy(
            ruleContent = ContentRule(
                content = """
                    div.seed@text
                    <js>
                        java.toast("hello toast");
                        java.longToast("hello long toast");
                        java.toast(null);
                        var ua = java.getWebViewUA();
                        var id1 = java.randomUUID();
                        var id2 = java.randomUUID();
                        var bStd = java.base64DecodeToByteArray("aGVsbG8=");
                        var bUrl = java.base64DecodeToByteArray("aGVsbG8-_w");
                        var bEmpty = java.base64DecodeToByteArray("");
                        var bNull = java.base64DecodeToByteArray(null);
                        var hmacHex = java.HMacHex("The quick brown fox jumps over the lazy dog", "HmacSHA256", "key");
                        var hmacAlias = java.HMacHex("The quick brown fox jumps over the lazy dog", "sha-256", "key");
                        var hmacB64 = java.HMacBase64("The quick brown fox jumps over the lazy dog", "HmacSHA256", "key");
                        var hmacSha1 = java.HMacHex("The quick brown fox jumps over the lazy dog", "HmacSHA1", "key");
                        var rawLogs = java.getLogs();
                        var logArr = [];
                        for (var i = 0; i < rawLogs.size(); i++) { logArr.push(String(rawLogs.get(i))); }
                        var logs = logArr.join(",");
                        [
                            ua.indexOf("Chrome/") >= 0,
                            id1 !== id2,
                            /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(id1),
                            bStd.length,
                            bStd[0],
                            bUrl.length,
                            bEmpty.length,
                            bNull.length,
                            hmacHex,
                            hmacAlias === hmacHex,
                            hmacB64,
                            hmacSha1,
                            logs.indexOf("hello toast") >= 0,
                            logs.indexOf("hello long toast") >= 0
                        ].join("|");
                    </js>
                """.trimIndent(),
            ),
        )

        BookSourceRunner().use { runner ->
            val res = runner.getChapterContent(helperSource, "https://synthetic.test/helpers", UserSourceContext(1L), fetcher)
            assertEquals(
                "true|true|true|5|104|7|0|0|" +
                    "f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8|" +
                    "true|" +
                    "97yD9DBThCSxMpjmqm+xQ+9NWaFJRhdZl0edvC0aPNg=|" +
                    "de7c9b85b8b78aa6bc8a7a36f70a90701c9db4d9|" +
                    "true|true",
                res.content,
            )

            // Invalid HMAC algorithm rejected safely
            val badAlgoSource = syntheticHtmlSource.copy(
                ruleContent = ContentRule(
                    content = """
                        div.seed@text
                        <js>java.HMacHex("data", "PBKDF2WithHmacSHA256", "key");</js>
                    """.trimIndent(),
                ),
            )
            assertFailsWith<RhinoExecutionException> {
                runner.getChapterContent(badAlgoSource, "https://synthetic.test/bad-hmac", UserSourceContext(2L), fetcher)
            }

            // Oversized base64DecodeToByteArray and HMAC inputs rejected by codec caps
            val oversizedB64Source = syntheticHtmlSource.copy(
                ruleContent = ContentRule(
                    content = """
                        div.seed@text
                        <js>java.base64DecodeToByteArray("A".repeat(1048577));</js>
                    """.trimIndent(),
                ),
            )
            assertFailsWith<RhinoExecutionException> {
                runner.getChapterContent(oversizedB64Source, "https://synthetic.test/big-b64", UserSourceContext(3L), fetcher)
            }
            val oversizedHmacSource = syntheticHtmlSource.copy(
                ruleContent = ContentRule(
                    content = """
                        div.seed@text
                        <js>java.HMacHex("A".repeat(1048577), "HmacSHA256", "key");</js>
                    """.trimIndent(),
                ),
            )
            assertFailsWith<RhinoExecutionException> {
                runner.getChapterContent(oversizedHmacSource, "https://synthetic.test/big-hmac", UserSourceContext(4L), fetcher)
            }

            // ByteArray returned from base64DecodeToByteArray must not reopen reflection via getClass()
            val reflectByteArraySource = syntheticHtmlSource.copy(
                ruleContent = ContentRule(
                    content = """
                        div.seed@text
                        <js>java.base64DecodeToByteArray("aGVsbG8=").getClass().forName("java.lang.Runtime");</js>
                    """.trimIndent(),
                ),
            )
            assertFailsWith<RhinoExecutionException> {
                runner.getChapterContent(reflectByteArraySource, "https://synthetic.test/reflect-bytes", UserSourceContext(5L), fetcher)
            }
        }
    }

    @Test
    fun `supports allowlisted symmetric crypto helpers and blocks unsafe transforms keys inputs and reflection`() {
        val fetcher = HttpFetcher { req ->
            HttpResponseData(finalUrl = req.url, statusCode = 200, body = "<div class='seed'>ok</div>")
        }
        val cryptoSource = syntheticHtmlSource.copy(
            ruleContent = ContentRule(
                content = """
                    div.seed@text
                    <js>
                        var plain = "hello 世界 123!";
                        var desKey = "12345678";
                        var desIv = "87654321";
                        var aesKey = "0123456789abcdef";
                        var aesIv = "fedcba9876543210";
                        var desedeKey16 = "0123456789abcdef";
                        var desedeKey24 = "0123456789abcdef01234567";

                        var desCbcB64 = java.desEncodeToBase64String(plain, desKey, "DES/CBC/PKCS5Padding", desIv);
                        var desCbcRt = java.desDecodeToString(desCbcB64, desKey, "DES/CBC/PKCS5Padding", desIv);
                        var desEcbB64 = java.desEncodeToBase64String(plain, desKey, "DES/ECB/PKCS5Padding", "");
                        var desEcbRt = java.desDecodeToString(desEcbB64, desKey, "DES/ECB/PKCS5Padding", null);
                        var desDefB64 = java.desEncodeToBase64String(plain, desKey);
                        var desDefRt = java.desDecodeToString(desDefB64, desKey);

                        var aes = java.createSymmetricCrypto("AES/CBC/PKCS5Padding", aesKey, aesIv);
                        var aesB64 = aes.encryptBase64(plain);
                        var aesHex = aes.encryptHex(plain);
                        var aesBytes = aes.encrypt(plain);
                        var aesByteInput = aes.encryptBase64(java.base64DecodeToByteArray("aGVsbG8="));

                        var aesPkcs7 = java.createSymmetricCrypto("AES/CBC/PKCS7Padding", aesKey, aesIv);
                        var aesZero = java.createSymmetricCrypto("AES/CBC/ZeroPadding", aesKey, aesIv);
                        var aesNoPad = java.createSymmetricCrypto("AES/ECB/NoPadding", aesKey);

                        var des = java.createSymmetricCrypto("DES/ECB/PKCS5Padding", desKey);
                        var desB64 = des.encryptBase64(plain);
                        var desHex = des.encryptHex(plain);

                        var desede16 = java.createSymmetricCrypto("DESede/CBC/PKCS5Padding", desedeKey16, desIv);
                        var desede24 = java.createSymmetricCrypto("DESede/ECB/PKCS5Padding", desedeKey24);

                        var aesKeyBytes = java.base64DecodeToByteArray("MDEyMzQ1Njc4OWFiY2RlZg==");
                        var aesIvBytes = java.base64DecodeToByteArray("ZmVkY2JhOTg3NjU0MzIxMA==");
                        var aesFromBytes = java.createSymmetricCrypto("AES/CBC/PKCS5Padding", aesKeyBytes, aesIvBytes);

                        [
                            desCbcRt === plain,
                            desEcbRt === plain,
                            desDefRt === plain,
                            desDefB64 === desEcbB64,
                            aes.decryptStr(aesB64) === plain,
                            aes.decryptBase64(aesB64) === plain,
                            aes.decryptStr(aesHex) === plain,
                            aes.decryptStr(aesBytes) === plain,
                            String(aes.decrypt(aesHex).length),
                            aesFromBytes.decryptBase64(aesB64) === plain,
                            aes.decryptBase64(aesByteInput) === "hello",
                            aesPkcs7.encryptBase64(plain) === aesB64,
                            aesZero.decryptBase64(aesZero.encryptBase64(plain)) === plain,
                            aesNoPad.decryptStr(aesNoPad.encryptHex("0123456789abcdef")) === "0123456789abcdef",
                            des.decryptBase64(desB64) === plain,
                            des.decryptStr(desHex) === plain,
                            desB64 === desEcbB64,
                            desede16.decryptBase64(desede16.encryptBase64(plain)) === plain,
                            desede24.decryptStr(desede24.encryptHex(plain)) === plain,
                            String(des) === "BridgeSymmetricCrypto"
                        ].join("|");
                    </js>
                """.trimIndent(),
            ),
        )

        BookSourceRunner().use { runner ->
            val res = runner.getChapterContent(cryptoSource, "https://synthetic.test/crypto", UserSourceContext(1L), fetcher)
            assertEquals(
                "true|true|true|true|true|true|true|true|17|true|true|true|true|true|true|true|true|true|true|true",
                res.content,
            )

            // Unsupported transformations, invalid key/IV lengths, unaligned NoPadding, oversized inputs, and reflection remain blocked
            val rejectedScripts = listOf(
                """java.createSymmetricCrypto("RSA", "0123456789abcdef");""",
                """java.createSymmetricCrypto("AES/GCM/BadPadding", "0123456789abcdef", "0123456789abcdef");""",
                """java.createSymmetricCrypto("AES/CTR/NoPadding", "0123456789abcdef", "0123456789abcdef");""",
                """java.createSymmetricCrypto("not-a-cipher", "0123456789abcdef");""",
                """java.desEncodeToBase64String("hello", "0123456789abcdef", "AES/ECB/PKCS5Padding", null);""",
                """java.desEncodeToBase64String("hello", "short", "DES/ECB/PKCS5Padding", null);""",
                """java.desEncodeToBase64String("hello", "12345678", "DES/CBC/PKCS5Padding", "short");""",
                """java.desEncodeToBase64String("hello", "12345678", "DES/CBC/PKCS5Padding", "");""",
                """java.createSymmetricCrypto("AES/CBC/PKCS5Padding", "shortkey", "0123456789abcdef");""",
                """java.createSymmetricCrypto("AES/CBC/PKCS5Padding", "0123456789abcdef", "shortiv");""",
                """java.createSymmetricCrypto("AES/CBC/PKCS5Padding", "0123456789abcdef");""",
                """java.createSymmetricCrypto("DESede/ECB/PKCS5Padding", "12345678");""",
                """java.createSymmetricCrypto("AES/ECB/NoPadding", "0123456789abcdef").encryptBase64("short");""",
                """java.desEncodeToBase64String("A".repeat(1048577), "12345678", "DES/ECB/PKCS5Padding", null);""",
                """java.createSymmetricCrypto("AES/ECB/PKCS5Padding", "0123456789abcdef").encryptBase64("A".repeat(1048577));""",
                """java.createSymmetricCrypto("AES/ECB/PKCS5Padding", "A".repeat(1048577));""",
                """java.createSymmetricCrypto("AES/ECB/PKCS5Padding", "0123456789abcdef").decryptBase64("A".repeat(1048577));""",
                """java.createSymmetricCrypto("AES/ECB/PKCS5Padding", "0123456789abcdef").getClass();""",
                """java.createSymmetricCrypto("AES/ECB/PKCS5Padding", "0123456789abcdef").getClass().forName("java.lang.Runtime");""",
                """javax.crypto.Cipher.getInstance("AES/ECB/PKCS5Padding");""",
                """javax.crypto.Mac.getInstance("HmacSHA256");""",
                """JavaImporter(Packages.javax.crypto.Cipher);""",
                """Packages.java.io.File("/etc/passwd").exists();""",
                """org.jsoup.Jsoup.connect("http://127.0.0.1").get();""",
            )
            for ((idx, js) in rejectedScripts.withIndex()) {
                val badSource = syntheticHtmlSource.copy(
                    ruleContent = ContentRule(content = "div.seed@text\n<js>$js</js>"),
                )
                assertFailsWith<RhinoExecutionException>("Expected rejection for script #$idx: $js") {
                    runner.getChapterContent(badSource, "https://synthetic.test/crypto-reject/$idx", UserSourceContext(10L + idx), fetcher)
                }
            }
        }
    }

    @Test
    fun `evaluates Legado line-62 style mustache template inside @js regex with Jsoup dedup and catch braces`() {
        fun htmlForTitle(title: String) = """
            <html><body>
                <h1 class="ch-title">$title</h1>
                <article>
                    <div id="content" class="chapter-text">
                        <div class="inner">$title</div>
                        <p>第一段正文。</p>
                        <p>第二段正文。</p>
                    </div>
                    <div class="sidebar">无关侧栏</div>
                </article>
            </body></html>
        """.trimIndent()

        // Mirrors source #258 lines 49-64 (exact line 62 without space before `).replace`).
        val source258Style = syntheticHtmlSource.copy(
            ruleContent = ContentRule(
                title = "h1.ch-title@text",
                content = """
                    @js:
                    var dt = 0;
                    var i = 0;
                    var 查 = "";
                    if(true){try{
                    var doc = org.jsoup.Jsoup.parse(result);
                    var lr = doc.select("div");
                    for(c=lr.first(),v=1;v<lr.size();v++)if(lr.get(v).parents().contains(c)){
                    lr.remove(v);
                    v--}else c=lr.get(v);
                    lr=String((c=lr.size()==2&&i<4)?String(lr.first().text()).length>String(lr.get(1).text()).length?lr.first():lr.get(1):(c=lr.size()==1)?lr.first():lr);
                    if(查==""){
                    if(c&&(查=lr.match(/<([a-z]+) ([^>]+)>/))&&(查[2]=查[2].match(/(?:id|class|style)=(?:"[^"]+"|'[^']+')|[^= ]+(?=="[^"]+"|'[^']+')/g))){
                    book.putVariable("元",查[1]+'['+查[2].join('][')+']')
                    }else book.putVariable("序",i)}
                    if(java.get("原")!=1)lr=(!lr.indexOf("　　")?lr.replace(/>(?!　　|\s*(?:(?:(?:n?b)?s)?p)?;)\s*(?=[^\s<>])/g,">︴"):lr).replace(/((?:[〖【『「（《〈〔［\[(][^〖【『「（《〈〔［\[()］〕〉》）」』】〗\]]*[)］〕〉》）」』】〗\]]\s*)*(?:第?\s*[一二三四五六七八九十百千万〇零0-9]+\s*[章节回話话：:.．,，、]*\s*)?{{n=(t=title.match(/\S+$/)[0].replace(/[*$|?+\\\^\[\](){}/]/g,".?")).replace(/^(正文[^\u4e00-\u9fa5A-Za-z]*|第?[一二三四五六七八九十百千万〇零0-9]+[章节回話话\s：:.．,，、]*)+/,""),n!=t&&/\S/.test(n)?"(?:第?\\s*[一二三四五六七八九十百千万〇零0-9]+\\s*[章节回話话：:.．,，、]*\\s*"+n+"|"+t+")":t}}(?:\s*[〖【『「（《〈〔［\[(][^〖【『「（《〈〔［\[()］〕〉》）」』】〗\]]*[)］〕〉》）」』】〗\]])*)/g,"⚙️$1⚙️")+"📑"
                    }catch(e){}}
                    if(dt)book.putVariable(dt==1?"动":"静",',{"webView":true}');lr
                """.trimIndent(),
            ),
        )

        val fetcher = HttpFetcher { req ->
            val title = if (req.url.endsWith("/0")) "第1章 现代的拂晓(特别版)" else "第2章现代的拂晓(特别版)"
            HttpResponseData(finalUrl = req.url, statusCode = 200, body = htmlForTitle(title))
        }
        val userCtx = UserSourceContext(userId = 4L)

        BookSourceRunner().use { runner ->
            val res = runner.getChapterContent(source258Style, "https://synthetic.test/ch/0", userCtx, fetcher)
            assertEquals("第1章 现代的拂晓(特别版)", res.title)
            assertTrue(res.content.contains("⚙️第1章 现代的拂晓(特别版)⚙️"), "Actual content: ${res.content}")
            assertTrue(res.content.contains("第一段正文。"), "Actual content: ${res.content}")
            assertTrue(res.content.contains("第二段正文。"), "Actual content: ${res.content}")
            assertTrue(res.content.endsWith("📑"), "Actual content: ${res.content}")
            assertEquals(
                """div[id="content"][class="chapter-text"]""",
                userCtx.variableStore.get("book:${"https://synthetic.test/ch/0".hashCode()}:元"),
            )

            // Also cover the ternary branch (no whitespace between chapter prefix and title body)
            val resNoSpace = runner.getChapterContent(source258Style, "https://synthetic.test/ch/1", UserSourceContext(5L), fetcher)
            assertTrue(resNoSpace.content.contains("⚙️第2章现代的拂晓(特别版)⚙️"), "Actual content: ${resNoSpace.content}")
        }
    }

    @Test
    fun `js mustache expansion shares deadline budget blocks recursion and preserves sandbox security`() {
        val fetcher = HttpFetcher { req ->
            if (req.url.endsWith("/slow")) {
                Thread.sleep(160L)
                HttpResponseData(finalUrl = req.url, statusCode = 200, body = "1")
            } else {
                HttpResponseData(finalUrl = req.url, statusCode = 200, body = "<div class='seed'>ok</div>")
            }
        }

        // 1. JS returning "{{...}}" is spliced once without re-evaluating
        val selfLiteralSource = syntheticHtmlSource.copy(
            ruleContent = ContentRule(
                content = """
                    @js:
                    var re = /{{java.getString("@js: '{{1+1}}'")}}/;
                    re.source;
                """.trimIndent(),
            ),
        )
        BookSourceRunner().use { runner ->
            val res = runner.getChapterContent(selfLiteralSource, "https://synthetic.test/literal", UserSourceContext(1L), fetcher)
            assertEquals("{{1+1}}", res.content)
        }

        // 2. Recursive @js mustache expansion hits depth cap cleanly
        val recursiveSource = syntheticHtmlSource.copy(
            ruleContent = ContentRule(
                content = """
                    @js:
                    java.put("loop", "@js:var x = {{java.getString(java.get('loop'))}}; x;");
                    java.getString(java.get("loop"));
                """.trimIndent(),
            ),
        )
        BookSourceRunner().use { runner ->
            val err = assertFailsWith<RhinoExecutionException> {
                runner.getChapterContent(recursiveSource, "https://synthetic.test/recurse", UserSourceContext(2L), fetcher)
            }
            assertTrue(err.message.orEmpty().contains("depth"), "Expected depth error, got: ${err.message}")
        }

        // 3. Multiple {{...}} expressions share a single deadline across the whole @js stage
        val sharedDeadlineSource = syntheticHtmlSource.copy(
            ruleContent = ContentRule(
                content = """
                    @js:
                    var a = {{java.ajax("https://synthetic.test/slow")}};
                    var b = {{java.ajax("https://synthetic.test/slow")}};
                    String(a) + String(b);
                """.trimIndent(),
            ),
        )
        BookSourceRunner(
            rhinoEngineFactory = { SandboxedRhinoEngine(defaultTimeoutMs = 250L) },
        ).use { runner ->
            assertFailsWith<RhinoTimeoutException> {
                runner.getChapterContent(sharedDeadlineSource, "https://synthetic.test/deadline", UserSourceContext(3L), fetcher)
            }
        }

        // 4. Security checks inside {{...}} remain strictly blocked
        val blockedMustacheScripts = listOf(
            "@js:var x = {{new JavaImporter(Packages.java.io)}}; x;",
            "@js:var x = {{Packages.java.io.File('/etc/passwd').exists()}}; x;",
            "@js:var x = {{new java.io.File('/etc/passwd').exists()}}; x;",
            "@js:var x = {{org.jsoup.Jsoup.connect('http://127.0.0.1').get()}}; x;",
            "@js:var x = {{javax.crypto.Cipher.getInstance('AES/ECB/PKCS5Padding')}}; x;",
            "@js:var x = {{''.getClass().forName('java.lang.Runtime')}}; x;",
        )
        BookSourceRunner().use { runner ->
            for ((idx, contentRule) in blockedMustacheScripts.withIndex()) {
                val src = syntheticHtmlSource.copy(ruleContent = ContentRule(content = contentRule))
                assertFailsWith<RhinoExecutionException>("Expected blocked mustache script #$idx: $contentRule") {
                    runner.getChapterContent(src, "https://synthetic.test/sec/$idx", UserSourceContext(20L + idx), fetcher)
                }
            }
        }
    }

    @Test
    fun `getChapterContent binds chapterTitle into nested js mustache regex templates nested java getString and nextContentUrl`() {
        val nestedLine62Rule = """
            @js:
            var lr = String(result);
            lr = lr.replace(/({{n=(t=title.match(/\S+$/)[0].replace(/[*$|?+\\\^\[\](){}/]/g,".?")).replace(/^(正文[^\u4e00-\u9fa5A-Za-z]*|第?[一二三四五六七八九十百千万〇零0-9]+[章节回話话\s：:.．,，、]*)+/,""),n!=t&&/\S/.test(n)?"(?:第?\\s*[一二三四五六七八九十百千万〇零0-9]+\\s*[章节回話话：:.．,，、]*\\s*"+n+"|"+t+")":t}})/g, "⚙️$1⚙️");
            var innerTitle = java.getString("@js:/{{title.match(/\\S+$/)[0]}}/.source");
            var innerChapterTitle = java.getString("@js:String(chapter.title) + '|' + String(chapter.url)");
            lr + "\nINNER=" + innerTitle + "\nCH=" + innerChapterTitle;
        """.trimIndent()

        val baseContentRule = ContentRule(
            title = null,
            content = nestedLine62Rule,
            nextContentUrl = """@js:result.indexOf("page=1") >= 0 ? (baseUrl + "?seen=" + encodeURIComponent(title) + "&ch=" + encodeURIComponent(chapter.title)) : "" """,
        )
        val sourceWithoutTitleRule = syntheticHtmlSource.copy(ruleContent = baseContentRule)
        val sourceWithBlankTitleRule = sourceWithoutTitleRule.copy(
            ruleContent = baseContentRule.copy(title = "h1.missing@text"),
        )
        val sourceWithMatchingTitleRule = sourceWithoutTitleRule.copy(
            ruleContent = baseContentRule.copy(title = "h1.page-title@text", nextContentUrl = null),
        )

        val seenUrls = mutableListOf<String>()
        val fetcher = HttpFetcher { req ->
            seenUrls.add(req.url)
            when {
                req.url.endsWith("/ch/1") -> HttpResponseData(
                    finalUrl = req.url,
                    statusCode = 200,
                    body = """<html><body><p>一个站在近代门槛上的王朝</p><p>page=1</p></body></html>""",
                )
                req.url.contains("?seen=") -> HttpResponseData(
                    finalUrl = req.url,
                    statusCode = 200,
                    body = """<html><body><p>第二页正文</p></body></html>""",
                )
                req.url.endsWith("/ch/0") -> HttpResponseData(
                    finalUrl = req.url,
                    statusCode = 200,
                    body = """<html><body><p>版权信息</p><p>示例正文</p></body></html>""",
                )
                req.url.endsWith("/ch/override") -> HttpResponseData(
                    finalUrl = req.url,
                    statusCode = 200,
                    body = """<html><body><h1 class="page-title">HTML标题</h1><p>HTML标题正文</p></body></html>""",
                )
                else -> HttpResponseData(req.url, statusCode = 404, body = "")
            }
        }

        BookSourceRunner().use { runner ->
            val prefaceTitle = "免费 自序 一个站在近代门槛上的王朝"
            val res1 = runner.getChapterContent(
                source = sourceWithoutTitleRule,
                chapterUrl = "https://synthetic.test/ch/1",
                userCtx = UserSourceContext(userId = 1L),
                fetcher = fetcher,
                chapterTitle = prefaceTitle,
            )
            assertEquals(2, res1.pageCount)
            assertTrue(res1.content.contains("⚙️一个站在近代门槛上的王朝⚙️"), "Actual content: ${res1.content}")
            assertTrue(res1.content.contains("INNER=一个站在近代门槛上的王朝"), "Actual content: ${res1.content}")
            assertTrue(res1.content.contains("CH=$prefaceTitle|https://synthetic.test/ch/1"), "Actual content: ${res1.content}")
            assertTrue(
                seenUrls.any { it.contains("seen=") && it.contains("ch=") },
                "Expected nextContentUrl to receive title and chapter.title, got: $seenUrls",
            )
            val nextUrl = seenUrls.first { it.contains("seen=") }
            assertTrue(nextUrl.contains("%E5%85%8D%E8%B4%B9"), "Expected encoded chapterTitle in nextUrl: $nextUrl")

            // ruleContent.title present but matching blank ("") still falls back to chapterTitle
            val res0 = runner.getChapterContent(
                source = sourceWithBlankTitleRule,
                chapterUrl = "https://synthetic.test/ch/0",
                userCtx = UserSourceContext(userId = 2L),
                fetcher = fetcher,
                chapterTitle = "免费 版权信息",
            )
            assertTrue(res0.content.contains("⚙️版权信息⚙️"), "Actual content: ${res0.content}")
            assertTrue(res0.content.contains("INNER=版权信息"), "Actual content: ${res0.content}")

            // Non-blank extracted ruleContent.title takes precedence over chapterTitle
            val resOverride = runner.getChapterContent(
                source = sourceWithMatchingTitleRule,
                chapterUrl = "https://synthetic.test/ch/override",
                userCtx = UserSourceContext(userId = 3L),
                fetcher = fetcher,
                chapterTitle = "TOC标题",
            )
            assertEquals("HTML标题", resOverride.title)
            assertTrue(resOverride.content.contains("⚙️HTML标题⚙️"), "Actual content: ${resOverride.content}")
            assertTrue(resOverride.content.contains("INNER=HTML标题"), "Actual content: ${resOverride.content}")

            // Genuinely empty title must NOT swallow the nested Rhino TypeError
            val err = assertFailsWith<RhinoExecutionException> {
                runner.getChapterContent(
                    source = sourceWithBlankTitleRule,
                    chapterUrl = "https://synthetic.test/ch/0",
                    userCtx = UserSourceContext(userId = 4L),
                    fetcher = fetcher,
                    chapterTitle = "",
                )
            }
            assertTrue(
                err.message.orEmpty().contains("Nested Rhino evaluation failed"),
                "Expected Nested Rhino evaluation failed, got: ${err.message}",
            )
        }
    }

    @Test
    fun `executeFetch does not retry 429 403 or 503 with Retry-After and preserves Retry-After warning`() {
        val simpleSource = syntheticHtmlSource.copy(
            ruleContent = ContentRule(content = "div.c@text"),
        )
        val retryUrl = """https://synthetic.test/ch/rate,{"retry":2}"""

        BookSourceRunner().use { runner ->
            val attempts429 = AtomicInteger(0)
            val res429 = runner.getChapterContent(
                simpleSource,
                retryUrl,
                UserSourceContext(1L),
                HttpFetcher { req ->
                    attempts429.incrementAndGet()
                    HttpResponseData(
                        finalUrl = req.url,
                        statusCode = 429,
                        headers = mapOf("retry-after" to listOf("15")),
                        body = "Too Many Requests",
                    )
                },
            )
            assertEquals(1, attempts429.get(), "HTTP 429 must not be retried inside executeFetch")
            assertTrue(res429.warnings.any { it.contains("429") && it.contains("retryAfterMs=15000") })

            val attempts403 = AtomicInteger(0)
            val res403 = runner.getChapterContent(
                simpleSource,
                retryUrl,
                UserSourceContext(2L),
                HttpFetcher { req ->
                    attempts403.incrementAndGet()
                    HttpResponseData(
                        finalUrl = req.url,
                        statusCode = 403,
                        body = "Forbidden",
                    )
                },
            )
            assertEquals(1, attempts403.get(), "HTTP 403 must not be retried inside executeFetch")
            assertTrue(res403.warnings.any { it.contains("403") })

            val attempts503WithHeader = AtomicInteger(0)
            val res503 = runner.getChapterContent(
                simpleSource,
                retryUrl,
                UserSourceContext(3L),
                HttpFetcher { req ->
                    attempts503WithHeader.incrementAndGet()
                    HttpResponseData(
                        finalUrl = req.url,
                        statusCode = 503,
                        headers = mapOf("Retry-After" to listOf("20")),
                        body = "Service Unavailable",
                    )
                },
            )
            assertEquals(1, attempts503WithHeader.get(), "HTTP 503 with Retry-After must not be retried inside executeFetch")
            assertTrue(res503.warnings.any { it.contains("503") && it.contains("retryAfterMs=20000") })

            val attempts503Plain = AtomicInteger(0)
            val res503Plain = runner.getChapterContent(
                simpleSource,
                retryUrl,
                UserSourceContext(4L),
                HttpFetcher { req ->
                    if (attempts503Plain.incrementAndGet() < 3) {
                        HttpResponseData(req.url, statusCode = 503, body = "Temporary Unavailable")
                    } else {
                        HttpResponseData(req.url, statusCode = 200, body = "<div class='c'>ok</div>")
                    }
                },
            )
            assertEquals(3, attempts503Plain.get(), "HTTP 503 without Retry-After keeps existing retry behavior")
            assertEquals("ok", res503Plain.content)

            for (spec in listOf(429 to 12_000L, 403 to null, 503 to 8_000L)) {
                val (status, retryAfter) = spec
                val attemptsEx = AtomicInteger(0)
                val thrown = assertFailsWith<HttpStatusException> {
                    runner.getChapterContent(
                        simpleSource,
                        retryUrl,
                        UserSourceContext(10L + status),
                        HttpFetcher { req ->
                            attemptsEx.incrementAndGet()
                            throw HttpStatusException(statusCode = status, url = req.url, retryAfterMs = retryAfter)
                        },
                    )
                }
                assertEquals(1, attemptsEx.get(), "HttpStatusException($status, retryAfter=$retryAfter) must not be retried")
                assertEquals(status, thrown.statusCode)
                assertEquals(retryAfter, thrown.retryAfterMs)
            }

            val attempts502Ex = AtomicInteger(0)
            val recoveredFrom502 = runner.getChapterContent(
                simpleSource,
                retryUrl,
                UserSourceContext(99L),
                HttpFetcher { req ->
                    if (attempts502Ex.incrementAndGet() < 3) {
                        throw HttpStatusException(statusCode = 502, url = req.url)
                    } else {
                        HttpResponseData(req.url, statusCode = 200, body = "<div class='c'>recovered</div>")
                    }
                },
            )
            assertEquals(3, attempts502Ex.get())
            assertEquals("recovered", recoveredFrom502.content)
        }
    }
}
