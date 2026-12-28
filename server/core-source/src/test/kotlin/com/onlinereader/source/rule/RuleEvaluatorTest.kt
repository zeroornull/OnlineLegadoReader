package com.onlinereader.source.rule

import com.onlinereader.source.bridge.BridgeBook
import com.onlinereader.source.bridge.RuleCompilerCache
import com.onlinereader.source.http.UserSourceContext
import com.onlinereader.source.rhino.RhinoExecutionException
import com.onlinereader.source.rhino.RhinoTimeoutException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class RuleEvaluatorTest {
    private val sampleHtml = """
        <!DOCTYPE html>
        <html>
        <body>
            <div id="bar" class="box main">
                <h1 class="title">  示例书名《测试》  </h1>
                <span class="author">作者甲</span>
                <span class="author">作者乙</span>
                <div class="links">
                    <a href="/book/1.html">第一本</a>
                    <a href="/book/2.html">第二本</a>
                    <a href="/book/3.html">第三本</a>
                </div>
                <div class="content">
                    第一段文字<br/>
                    第二段文字
                    <div class="ad">这是广告</div>
                    第三段文字
                </div>
            </div>
            <ul class="list">
                <li class="item header">头部提示</li>
                <li class="item"><a href="/ch/1.html">第1章 开始</a></li>
                <li class="item"><a href="/ch/2.html">第2章 展开</a></li>
                <li class="item"><a href="/ch/3.html">第3章 转折</a></li>
                <li class="item footer">底部提示</li>
            </ul>
            <div class="pager">
                <a href="/list/page2.html">下一页</a>
            </div>
            <div class="titles"><span>甲</span><span>乙</span></div>
            <div class="scores"><span>10</span><span>20</span><span>30</span></div>
        </body>
        </html>
    """.trimIndent()

    private fun newEvaluator(userCtx: UserSourceContext = UserSourceContext(userId = 1L)): RuleEvaluator =
        RuleEvaluator(
            sourceHash = "test-hash",
            userCtx = userCtx,
            compilerCache = RuleCompilerCache(),
            jsEvaluator = { script, _ -> throw AssertionError("Rhino must not be called for non-JS rule: $script") },
            baseUrl = "https://example.com/root/index.html",
        )

    @Test
    fun `evaluates Legado shorthand CSS selectors and attribute extractors`() {
        val eval = newEvaluator()
        assertEquals("示例书名《测试》", eval.getString("class.title@text", sampleHtml))
        assertEquals("作者甲", eval.getString("class.author.0@text", sampleHtml))
        assertEquals("作者乙", eval.getString("class.author.-1@text", sampleHtml))
        assertEquals("https://example.com/book/1.html", eval.getString("tag.a.0@href", sampleHtml, isUrl = true))
        assertEquals("第二本", eval.getString("class.links@tag.a.1@text", sampleHtml))
        assertEquals("作者甲", eval.getString("class.box main@class.author.0@text", sampleHtml))
        assertTrue(eval.getString("id.bar@html", sampleHtml).contains("示例书名"))
        assertEquals("https://example.com/list/page2.html", eval.getString("text.下一页@href", sampleHtml, isUrl = true))
        assertEquals(
            listOf("第一段文字", "第二段文字", "第三段文字"),
            eval.getStringList("class.content@textNodes", sampleHtml),
        )
        assertEquals(
            "第一段文字 第二段文字 第三段文字",
            eval.getString("class.content@ownText", sampleHtml),
        )
        assertEquals("示例书名《测试》", eval.getString("@css:div#bar > h1.title@text", sampleHtml))
    }

    @Test
    fun `supports negative indices exclusions picks and slices`() {
        val eval = newEvaluator()
        assertEquals(
            listOf("第1章 开始", "第2章 展开", "第3章 转折"),
            eval.getStringList("ul.list li!0:-1@text", sampleHtml),
        )
        assertEquals(listOf("底部提示"), eval.getStringList("ul.list li[-1]@text", sampleHtml))
        assertEquals(listOf("头部提示", "第2章 展开"), eval.getStringList("ul.list li[0,2]@text", sampleHtml))
        assertEquals(listOf("第1章 开始", "第3章 转折"), eval.getStringList("ul.list li[1:3:2]@text", sampleHtml))
        assertEquals(listOf("第1章 开始", "第2章 展开", "第3章 转折"), eval.getStringList("ul.list li[!0:-1]@text", sampleHtml))
    }

    @Test
    fun `supports XPath expressions via JsoupXpath`() {
        val eval = newEvaluator()
        assertEquals("示例书名《测试》", eval.getString("//h1[@class='title']/text()", sampleHtml))
        assertEquals(
            listOf("/book/1.html", "/book/2.html", "/book/3.html"),
            eval.getStringList("@XPath://div[@class='links']/a/@href", sampleHtml),
        )
        val elements = eval.getElements("//ul[@class='list']/li/a", sampleHtml)
        assertEquals(3, elements.size)
        assertEquals("第2章 展开", eval.getString(".//text()", elements[1]))
        assertEquals("https://example.com/ch/2.html", eval.getString("./@href", elements[1], isUrl = true))
    }

    @Test
    fun `supports JSONPath templates filters and graceful missing paths`() {
        val json = """
            {
              "data": {
                "items": [
                  {"id": 101, "title": "书A", "author": "作者1", "vip": false, "words": 500},
                  {"id": 102, "title": "书B", "author": "作者2", "vip": true, "words": 900},
                  {"id": 103, "title": "书C", "author": "作者3", "vip": false, "words": 80}
                ]
              }
            }
        """.trimIndent()
        val eval = newEvaluator()
        val items = eval.getElements("$.data.items[*]", json)
        assertEquals(3, items.size)
        assertEquals("书A", eval.getString("$.title", items[0]))
        assertEquals("书A - 作者1", eval.getString("{$.title} - {$.author}", items[0]))
        assertEquals("https://example.com/novel/101.html", eval.getString("/novel/{{$.id}}.html", items[0], isUrl = true))
        assertEquals("", eval.getString("@Json:$.nonexistent.path", json))
        // Filter expression containing `&&` must NOT be split as a Legado combinator.
        assertEquals(listOf("书A"), eval.getStringList("$.data.items[?(@.vip == false && @.words > 100)].title", json))
    }

    @Test
    fun `supports regex AllInOne extraction and ## replacements`() {
        val html = """<ul><li><a href="/a/1.html">第一章</a></li><li><a href="/a/2.html">第二章</a></li></ul>"""
        val eval = newEvaluator()
        val rows = eval.getElements(""":<li><a href="([^"]+)">([^<]+)</a></li>""", html)
        assertEquals(2, rows.size)
        assertEquals("https://example.com/a/1.html", eval.getString("$1", rows[0], isUrl = true))
        assertEquals("第一章", eval.getString("$2", rows[0]))
        assertEquals("第二章", eval.getString(""":<li><a href="/a/2\.html">([^<]+)</a></li>""", html))

        assertEquals("示例书名", eval.getString("""class.title@text##《.*?》##""", sampleHtml))
        assertEquals("示例书名[测试]", eval.getString("""class.title@text##《([^》]+)》##[$1]""", sampleHtml))
        // Trailing `##` (3rd delimiter) means replaceFirst.
        val repeated = "<div>foo foo foo</div>"
        assertEquals("bar foo foo", eval.getString("""div@text##foo##bar##""", repeated))
        assertEquals("bar foo foo", eval.getString("""div@text##foo##bar##first""", repeated))
        assertEquals("bar bar bar", eval.getString("""div@text##foo##bar##false""", repeated))
    }

    @Test
    fun `supports AND OR and interleave combinators and branch vs stage regex replacements`() {
        val eval = newEvaluator()
        assertEquals("作者甲\n作者乙", eval.getString("class.author.0@text&&class.author.1@text", sampleHtml))
        assertEquals("示例书名《测试》", eval.getString("class.missing@text||class.title@text", sampleHtml))
        assertEquals(
            listOf("甲", "10", "乙", "20", "30"),
            eval.getStringList(".titles span@text%%.scores span@text", sampleHtml),
        )
        assertEquals(
            listOf("甲", "10", "乙", "20", "30"),
            eval.getStringList("class.titles@tag.span@text%%class.scores@tag.span@text", sampleHtml),
        )
        assertEquals("示例书名《测试》", eval.getString("class.missing1@text&&class.missing2@text||class.title@text", sampleHtml))
        // Stage-level regex applies after fallback resolution.
        assertEquals("示例书名", eval.getString("class.missing@text||class.title@text##《.*》##", sampleHtml))
        // Branch-level regex applies to its own branch before fallback.
        assertEquals("X", eval.getString("class.title@text##.+##X||class.author.0@text", sampleHtml))
    }

    @Test
    fun `supports @put and @get directives isolated per user`() {
        val user1 = UserSourceContext(userId = 1L)
        val user2 = UserSourceContext(userId = 2L)
        val eval1 = newEvaluator(user1)
        val eval2 = newEvaluator(user2)

        assertEquals(
            "作者甲",
            eval1.getString("""@put:{bookAuthor:"class.author.0@text"}class.author.0@text""", sampleHtml),
        )
        assertEquals("作者甲", eval1.getString("{{@get:{bookAuthor}}}", sampleHtml))
        assertEquals("", eval2.getString("{{@get:{bookAuthor}}}", sampleHtml))
    }

    @Test
    fun `caches parsed rules regexes and JsonPaths keyed by sourceHash`() {
        val cache = RuleCompilerCache()
        val p1 = cache.parseRule("hashA", "class.title@text")
        val p2 = cache.parseRule("hashA", "class.title@text")
        val p3 = cache.parseRule("hashB", "class.title@text")
        assertSame(p1, p2)
        assertTrue(p1 !== p3)
        assertFalse(p1.usesJs)

        val r1 = cache.compileRegex("hashA", "foo\\d+")
        val r2 = cache.compileRegex("hashA", "foo\\d+")
        assertSame(r1, r2)

        val j1 = cache.compileJsonPath("hashA", "$.data.items[*]")
        val j2 = cache.compileJsonPath("hashA", "$.data.items[*]")
        assertSame(j1, j2)
    }

    @Test
    fun `detects non-JS inline templates without flagging Rhino`() {
        assertFalse(RuleParser.parse("/book/{{$.id}}.html").usesJs)
        assertFalse(RuleParser.parse("{{class.book-title@text}}").usesJs)
        assertFalse(RuleParser.parse("{{@get:{token}}}").usesJs)
        assertFalse(RuleParser.parse("{{@css:div.a-b@text}}").usesJs)
        assertTrue(RuleParser.parse("{{java.encodeURI(key)}}").usesJs)
        assertTrue(RuleParser.parse("class.title@text<js>result.trim()</js>").usesJs)
        assertTrue(RuleParser.parse("class.title@text\n@js:result.toUpperCase()").usesJs)
    }

    @Test
    fun `formats HTML to safe clean text and strips scripts and styles`() {
        val dirty = """
            <!-- comment -->
            <style>.x { color: red; }</style>
            <script>alert('xss')</script>
            <iframe src="https://evil.example"></iframe>
            <p>第一段&nbsp;&nbsp;文字<br/>第二段&lt;安全&gt;</p>
            <div>第三段&#8203;文字</div>
        """.trimIndent()
        val cleaned = HtmlTextFormatter.formatToCleanText(dirty)
        assertEquals("第一段 文字\n第二段<安全>\n第三段 文字", cleaned)
        assertFalse(cleaned.contains("alert"))
        assertFalse(cleaned.contains("iframe"))
        assertFalse(cleaned.contains("color: red"))

        val indented = HtmlTextFormatter.formatToCleanText(dirty, indentParagraphs = true)
        assertTrue(indented.startsWith("　　第一段 文字"))

        val sanitized = HtmlTextFormatter.sanitizeHtml("""<p onclick="evil()">Hi</p><script>bad()</script>""")
        assertFalse(sanitized.contains("onclick"))
        assertFalse(sanitized.contains("<script"))
        assertTrue(sanitized.contains("<p>Hi</p>"))
    }

    @Test
    fun `aborts catastrophic backtracking regexes and enforces length caps`() {
        val cache = RuleCompilerCache(defaultRegexTimeoutMs = 120L)
        val eval = RuleEvaluator(
            sourceHash = "redos-hash",
            userCtx = UserSourceContext(userId = 1L),
            compilerCache = cache,
        )
        // Nested quantifier with a later literal 'b' bypasses JDK fast-reject and triggers
        // catastrophic backtracking, verifying InterruptibleCharSequence aborts promptly.
        val evilPattern = "((a+)+)+b"
        val evilInput = "a".repeat(40) + "1b2"

        val startNanos = System.nanoTime()
        assertFailsWith<RegexTimeoutException> {
            eval.applyReplaceRegex(evilInput, "##$evilPattern##x")
        }
        val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
        assertTrue(elapsedMs < 2_000L, "Expected ReDoS abort quickly, took ${elapsedMs}ms")

        assertFailsWith<RegexTimeoutException> {
            eval.getString(":$evilPattern", evilInput)
        }

        // Pattern length cap (> 2,048) and input length cap (> 4 MB)
        val oversizedPattern = "a".repeat(RuleCompilerCache.DEFAULT_MAX_PATTERN_LENGTH + 1)
        assertFailsWith<IllegalArgumentException> {
            cache.compileRegex("cap-hash", oversizedPattern)
        }
        val oversizedInput = "a".repeat(RuleCompilerCache.DEFAULT_MAX_INPUT_LENGTH + 1)
        assertFailsWith<IllegalArgumentException> {
            cache.matcher("cap-hash", "a+", oversizedInput)
        }
        val warnings = mutableListOf<String>()
        assertEquals("keep", eval.applyReplaceRegex("keep", "##$oversizedPattern##x", warnings))
        assertTrue(warnings.any { it.contains("maximum length") })
        assertEquals("", eval.getString(":a+", oversizedInput))

        // Thread interrupt aborts InterruptibleCharSequence immediately
        val seq = InterruptibleCharSequence("abcdef", System.nanoTime() + 60_000_000_000L)
        Thread.currentThread().interrupt()
        try {
            assertFailsWith<RegexTimeoutException> {
                seq[0]
            }
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `supports inline single-brace jsonpath lenient @put bare JSON keys and @get templates`() {
        val json = """
            {
              "data": {
                "list": [
                  {
                    "bookId": "B100",
                    "book_id": 77,
                    "book_name": "<em>示例书名</em>",
                    "title": "备用书名",
                    "description": "这是合成简介",
                    "creation_status": 1,
                    "tagList": ["玄幻", "热血"]
                  },
                  {
                    "bookId": "B101",
                    "book_id": 88,
                    "title": "第二本书",
                    "description": "第二段简介",
                    "creation_status": 0,
                    "tagList": ["科幻"]
                  }
                ]
              }
            }
        """.trimIndent()
        val ctx = UserSourceContext(userId = 1L)
        val eval = newEvaluator(ctx)
        val items = eval.getElements("$.data.list[*]", json)
        assertEquals(2, items.size)

        // Single-brace JSONPath URL interpolation
        assertEquals(
            "https://api.synthetic.test/chapterList?bookid=B100&pageNum=1",
            eval.getString("https://api.synthetic.test/chapterList?bookid={$.bookId}&pageNum=1", items[0], isUrl = true),
        )
        // Double-brace JSONPath arrays and mixed literals
        assertEquals("连载1完本", eval.getString("连载{{$.creation_status}}完本", items[0]))
        assertEquals(listOf("玄幻", "热血"), eval.getStringList("{{$.tagList}}", items[0]))

        // Lenient single-quoted and unquoted @put with bare JSON field names
        assertEquals("这是合成简介", eval.getString("description@put:{'intro':'description'}", items[0]))
        assertEquals("这是合成简介", eval.getString("{{@get:{intro}}}", items[0]))
        assertEquals(
            "示例书名",
            eval.getString("book_name||title@put:{book_id: book_id}##<em>|</em>|《|》", items[0]),
        )
        assertEquals("77", eval.getString("@get:{book_id}", items[0]))
        assertEquals("第二本书", eval.getString("book_name||title@put:{book_id: book_id}##<em>|</em>|《|》", items[1]))
        assertEquals("88", eval.getString("@get:{book_id}", items[1]))

        // Mixed {{@get:{...}}} and {$.field} inside the same URL template
        assertEquals(
            "https://api.synthetic.test/detail?bookid=B101&bid=88",
            eval.getString("https://api.synthetic.test/detail?bookid={$.bookId}&bid={{@get:{book_id}}}", items[1], isUrl = true),
        )
        // Bare @get:{...} inside a URL rule
        assertEquals(
            "https://api.synthetic.test/toc/88",
            eval.getString("https://api.synthetic.test/toc/@get:{book_id}", items[1], isUrl = true),
        )
        // Bare @get:{...} combined with single-brace {$.field}
        assertEquals(
            "https://api.synthetic.test/detail?bookid=B101&bid=88",
            eval.getString("https://api.synthetic.test/detail?bookid={$.bookId}&bid=@get:{book_id}", items[1], isUrl = true),
        )
    }

    @Test
    fun `supports table exclusions txt-list shorthand onclick amp-img odd and webView regex suffix`() {
        val html = """
            <html><body>
                <table id="author">
                    <tbody>
                        <tr><th>标题</th><th>作者</th></tr>
                        <tr><td>书一</td><td>甲</td></tr>
                        <tr><td>书二</td><td>乙</td></tr>
                    </tbody>
                </table>
                <div class="txt-list">
                    <ul>
                        <li>条目一</li>
                        <li>条目二</li>
                        <li>条目三</li>
                    </ul>
                </div>
                <div class="txt-list">
                    <ul>
                        <li>忽略列表</li>
                    </ul>
                </div>
                <table class="grid">
                    <tr class="odd"><td>奇数行内容</td></tr>
                    <tr class="even"><td>偶数行内容</td></tr>
                </table>
                <odd>自定义标签内容</odd>
                <div class="actions">
                    <a id="openBtn" onclick="openBook('9527', '', '')" href="/fallback">打开</a>
                </div>
                <div class="cover">
                    <amp-img src="/img/cover.webp"></amp-img>
                </div>
                <ul class="items">
                    <li>第一项</li>
                    <li>第二项</li>
                    <li>第三项</li>
                    <li>第四项</li>
                </ul>
            </body></html>
        """.trimIndent()
        val eval = newEvaluator()

        // #author@tbody@tr!0 skips header row 0; without !0 returns all 3 rows as elements
        assertEquals(3, eval.getElements("#author@tbody@tr", html).size)
        val rows = eval.getElements("#author@tbody@tr!0", html)
        assertEquals(2, rows.size)
        assertEquals("书一 甲", rows[0].asText())
        assertEquals("书二 乙", rows[1].asText())

        // Comma-separated exclusion !0,2
        assertEquals(listOf("第二项", "第四项"), eval.getStringList("ul.items li!0,2@text", html))

        // class.txt-list.0@tag.li selects items only from the first .txt-list
        assertEquals(3, eval.getElements("class.txt-list.0@tag.li", html).size)
        assertEquals(listOf("条目一", "条目二", "条目三"), eval.getStringList("class.txt-list.0@tag.li@text", html))

        // odd.0@text matches <odd>, class.odd.0@text / tr.odd.0@text match class="odd"
        assertEquals("自定义标签内容", eval.getString("odd.0@text", html))
        assertEquals("奇数行内容", eval.getString("class.odd.0@text", html))
        assertEquals("奇数行内容", eval.getString("tr.odd.0@text", html))

        // @onclick extracts attribute cleanly on the element itself
        val btn = eval.getElements("#openBtn", html).single()
        assertEquals("openBook('9527', '', '')", eval.getString("@onclick", btn))

        // amp-img@src and class.cover@amp-img
        assertEquals(1, eval.getElements("class.cover@amp-img", html).size)
        assertEquals("https://example.com/img/cover.webp", eval.getString("amp-img@src", html, isUrl = true))

        // Trailing ##$##,{'webView': true} appends options cleanly and survives URL resolution
        assertEquals(
            "https://example.com/fallback,{'webView': true}",
            eval.getString("a#openBtn@href##$##,{'webView': true}", html, isUrl = true),
        )
    }

    @Test
    fun `picks first non-blank href for single-URL extraction and preserves curly-quote options`() {
        val multiHrefHtml = """
            <html><body>
                <div class="row">
                    <a href="http://synthetic.test/yt7561/">封面</a>
                    <a href="/yt7561/">书名</a>
                    <a href="/yt7561/9110445.html">最新章</a>
                </div>
                <div class="rel">
                    <a href="/book/10">甲</a>
                    <a href="/book/20">乙</a>
                </div>
            </body></html>
        """.trimIndent()
        val eval = newEvaluator()
        assertEquals(
            "http://synthetic.test/yt7561/",
            eval.getString("div.row a@href", multiHrefHtml, isUrl = true),
        )
        assertEquals(
            "https://example.com/book/10",
            eval.getString("div.rel a@href", multiHrefHtml, isUrl = true),
        )
        assertEquals(
            "https://example.com/book/10,{webView:\u201Ctrue\u201D}",
            eval.getString("div.rel a.0@href##$##,{webView:\u201Ctrue\u201D}", multiHrefHtml, isUrl = true),
        )
    }

    @Test
    fun `findJsInlineTemplates handles regex char classes outer quotes comments blocks and template literals`() {
        val line62 = """if(java.get("原")!=1)lr=(!lr.indexOf("　　")?lr.replace(/>(?!　　|\s*(?:(?:(?:n?b)?s)?p)?;)\s*(?=[^\s<>])/g,">︴"):lr).replace(/((?:[〖【『「（《〈〔［\[(][^〖【『「（《〈〔［\[()］〕〉》）」』】〗\]]*[)］〕〉》）」』】〗\]]\s*)*(?:第?\s*[一二三四五六七八九十百千万〇零0-9]+\s*[章节回話话：:.．,，、]*\s*)?{{n=(t=title.match(/\S+$/)[0].replace(/[*$|?+\\\^\[\](){}/]/g,".?")).replace(/^(正文[^\u4e00-\u9fa5A-Za-z]*|第?[一二三四五六七八九十百千万〇零0-9]+[章节回話话\s：:.．,，、]*)+/,""),n!=t&&/\S/.test(n)?"(?:第?\\s*[一二三四五六七八九十百千万〇零0-9]+\\s*[章节回話话：:.．,，、]*\\s*"+n+"|"+t+")":t}}(?:\s*[〖【『「（《〈〔［\[(][^〖【『「（《〈〔［\[()］〕〉》）」』】〗\]]*[)］〕〉》）」』】〗\]])*)/g,"⚙️$1⚙️")+"📑""""
        val spans = RuleParser.findJsInlineTemplates(line62)
        assertEquals(1, spans.size)
        assertTrue(spans[0].inner.startsWith("n=(t=title.match("))
        assertTrue(spans[0].inner.endsWith("\":t"))

        // Quotes inside an earlier outer regex must NOT hide later {{...}} templates
        val quotedRegexScript = """var q = /["']/g; var r = /pre{{1+2}}post/g;"""
        val quotedSpans = RuleParser.findJsInlineTemplates(quotedRegexScript)
        assertEquals(listOf("1+2"), quotedSpans.map { it.inner })

        // Division operators must NOT open a regex literal
        val divisionScript = """var x = 10 / 2; var y = x / 5; var r = /{{a+b}}/g;"""
        assertEquals(listOf("a+b"), RuleParser.findJsInlineTemplates(divisionScript).map { it.inner })

        // Single-brace nested blocks, catch(e){}}, comments, strings, template literals, and empty {{}} are untouched
        val untouched = """
            if(a){if(b){x=1}}
            try { var o = {a: {b: 1}}; } catch(e){}}
            // {{commentIgnored}}
            /* {{blockCommentIgnored}} */
            var s1 = "{{doubleQuotedIgnored}}";
            var s2 = '{{singleQuotedIgnored}}';
            var s3 = `{{templateIgnored}}`;
            var s4 = `${'$'}{{a:1}.a}`;
            var s5 = {{}};
            var s6 = /[/{{charClassIgnored}}]/g;
        """.trimIndent()
        assertEquals(emptyList(), RuleParser.findJsInlineTemplates(untouched))

        // Inner regex braces/quotes/slashes and nested blocks inside {{...}} balance cleanly
        val complexInner = """var r = /{{var o={a:1}, x="}}", y=/}}/, z=/[*$|?+\\\^\[\](){}/]/g; if(1){if(2){o.a}}}}/g;"""
        val complexSpans = RuleParser.findJsInlineTemplates(complexInner)
        assertEquals(1, complexSpans.size)
        assertTrue(complexSpans[0].inner.endsWith("if(1){if(2){o.a}}"))

        // Non-JS findInlineTemplates still handles XPath // and /* without treating them as comments
        assertEquals(listOf("//div/*"), RuleParser.findInlineTemplates("{{//div/*}}").map { it.inner })
        assertEquals(
            listOf("""title.replace(/[*$|?+\\\^\[\](){}/]/g,".?")"""),
            RuleParser.findInlineTemplates("""{{title.replace(/[*$|?+\\\^\[\](){}/]/g,".?")}}""").map { it.inner },
        )
    }

    @Test
    fun `RuleEvaluator enforces JS inline template count cap length cap and non-reexpansion`() {
        val ctx = UserSourceContext(userId = 1L)
        var calls = 0
        var seenTitle: Any? = null
        val eval = RuleEvaluator(
            sourceHash = "js-tpl-hash",
            userCtx = ctx,
            compilerCache = RuleCompilerCache(),
            jsEvaluator = { script, vars ->
                calls++
                when (script) {
                    "retLiteral" -> {
                        seenTitle = vars["title"]
                        "{{shouldNotRun}}"
                    }
                    "big" -> "x".repeat(RuleEvaluator.MAX_EXPANDED_JS_SCRIPT_LENGTH + 1)
                    else -> script
                }
            },
            baseUrl = "https://example.com",
        )

        // Returned "{{shouldNotRun}}" is spliced verbatim and never re-evaluated
        assertEquals("var r = /{{shouldNotRun}}/;", eval.getString("@js:var r = /{{retLiteral}}/;", "", extraVars = mapOf("title" to "第一章")))
        assertEquals("第一章", seenTitle)
        assertEquals(2, calls)

        // Template count cap (> MAX_JS_TEMPLATES)
        val tooMany = "@js:" + (1..RuleEvaluator.MAX_JS_TEMPLATES + 1).joinToString("+") { "{{$it}}" }
        assertFailsWith<RhinoExecutionException> { eval.getString(tooMany, "") }

        // Expanded script length cap
        assertFailsWith<RhinoExecutionException> { eval.getString("@js:var s = /{{big}}/;", "") }

        // Interrupted thread aborts template expansion immediately
        Thread.currentThread().interrupt()
        try {
            assertFailsWith<RhinoTimeoutException> { eval.getString("@js:var s = /{{1}}/;", "") }
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `nested js inline templates receive identical bindings and current stage baseUrl and result`() {
        val book = BridgeBook(name = "测试书", bookUrl = "https://example.com/book/1")
        val chapter = linkedMapOf("title" to "免费 自序 一个站在近代门槛上的王朝", "url" to "https://example.com/ch/1")
        val capturedVars = mutableListOf<Pair<String, Map<String, Any?>>>()
        val eval = RuleEvaluator(
            sourceHash = "js-bindings-hash",
            userCtx = UserSourceContext(userId = 1L),
            compilerCache = RuleCompilerCache(),
            jsEvaluator = { script, vars ->
                capturedVars.add(script to LinkedHashMap(vars))
                when (script) {
                    "probe()" -> "OK"
                    "result" -> vars["result"]
                    else -> script
                }
            },
            baseUrl = "https://example.com/current-page",
            book = book,
        )

        val extraVars = mapOf(
            "title" to "免费 自序 一个站在近代门槛上的王朝",
            "chapter" to chapter,
            "page" to 2,
            "key" to "测试",
            "baseUrl" to "https://stale.example.com",
            "result" to "stale-result",
            "java" to "stub-java",
            "source" to "stub-source",
            "cookie" to "stub-cookie",
            "cache" to "stub-cache",
        )
        val rendered = eval.getString(
            ruleStr = "@js:var a={{probe()}};var u={{baseUrl}};var r={{result}};a+'|'+u+'|'+r",
            content = "live-content",
            baseUrl = "https://example.com/current-page",
            extraVars = extraVars,
        )

        assertEquals(
            "var a=OK;var u=https://example.com/current-page;var r=live-content;a+'|'+u+'|'+r",
            rendered,
        )
        val nested = capturedVars.first { it.first == "probe()" }.second
        val outer = capturedVars.last().second
        val expectedKeys = setOf(
            "result", "baseUrl", "title", "chapter", "book", "source", "page", "key", "java", "cookie", "cache",
        )
        assertTrue(nested.keys.containsAll(expectedKeys), "Missing nested keys: ${expectedKeys - nested.keys}")
        assertEquals(outer, nested)
        assertEquals("live-content", nested["result"])
        assertEquals("https://example.com/current-page", nested["baseUrl"])
        assertEquals("免费 自序 一个站在近代门槛上的王朝", nested["title"])
        assertEquals(chapter, nested["chapter"])
        assertSame(book, nested["book"])
    }
}
