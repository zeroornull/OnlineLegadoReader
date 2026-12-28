package com.onlinereader.source.url

import com.onlinereader.source.http.UserSourceContext
import com.onlinereader.source.model.BookSource
import java.net.URLEncoder
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UrlTemplateBuilderTest {
    private val source = BookSource(
        bookSourceUrl = "https://example.com",
        bookSourceName = "Test Source",
        header = """{"Referer":"https://example.com/","X-Source":"src-val"}""",
    )

    @Test
    fun `builds GET search request with URL-encoded key and page without JS`() {
        val ctx = UserSourceContext(userId = 1L)
        val req = UrlTemplateBuilder.buildRequest(
            rawTemplate = "/search?q={{key}}&p={{page}}",
            source = source,
            userCtx = ctx,
            keyword = "凡人修仙",
            page = 2,
            jsEvaluator = { _, _ -> throw AssertionError("JS must not be invoked") },
        )
        val expectedKey = URLEncoder.encode("凡人修仙", StandardCharsets.UTF_8)
        assertEquals("https://example.com/search?q=$expectedKey&p=2", req.url)
        assertEquals("GET", req.method)
        assertEquals("https://example.com/", req.headers["Referer"])
    }

    @Test
    fun `parses POST options JSON with GBK charset retry webView and header precedence`() {
        val ctx = UserSourceContext(
            userId = 1L,
            loginHeader = """{"Authorization":"Bearer user-tok","X-Source":"login-override"}""",
        )
        ctx.cookieStore.setCookie("https://example.com", "sid=abc123")
        ctx.variableStore.put("csrf", "tok99")

        val template = """https://example.com/api/search,{"method":"POST","body":"k={{key}}&p={{page}}&csrf={{@get:{csrf}}}","headers":{"X-Source":"req-override","Content-Type":"application/x-www-form-urlencoded"},"charset":"gbk","retry":2,"webView":true,"type":"application/x-www-form-urlencoded"}"""
        val req = UrlTemplateBuilder.buildRequest(
            rawTemplate = template,
            source = source,
            userCtx = ctx,
            keyword = "测试",
            page = 3,
            jsEvaluator = { _, _ -> throw AssertionError("JS must not be invoked") },
        )
        val expectedGbk = URLEncoder.encode("测试", Charset.forName("GB18030"))
        assertEquals("POST", req.method)
        assertEquals("k=$expectedGbk&p=3&csrf=tok99", req.body)
        assertEquals("gbk", req.charset)
        assertEquals(2, req.retry)
        assertTrue(req.webView)
        assertEquals("Bearer user-tok", req.headers["Authorization"])
        assertEquals("req-override", req.headers["X-Source"])
        assertEquals("sid=abc123", req.headers["Cookie"])
    }

    @Test
    fun `handles page options JSON body escaping and simple page arithmetic without JS`() {
        val ctx = UserSourceContext(userId = 1L)
        val page1 = UrlTemplateBuilder.buildRequest(
            rawTemplate = "https://example.com/list<,/page/{{page}}>.html",
            source = source,
            userCtx = ctx,
            page = 1,
            jsEvaluator = { _, _ -> throw AssertionError("JS must not be invoked") },
        )
        val page2 = UrlTemplateBuilder.buildRequest(
            rawTemplate = "https://example.com/list<,/page/{{page}}>.html",
            source = source,
            userCtx = ctx,
            page = 2,
            jsEvaluator = { _, _ -> throw AssertionError("JS must not be invoked") },
        )
        assertEquals("https://example.com/list.html", page1.url)
        assertEquals("https://example.com/list/page/2.html", page2.url)

        val jsonPost = UrlTemplateBuilder.buildRequest(
            rawTemplate = """https://example.com/api,{"method":"POST","body":{"q":"{{key}}","offset":{{page - 1}}},"type":"application/json"}""",
            source = source,
            userCtx = ctx,
            keyword = """a"b""",
            page = 4,
            jsEvaluator = { _, _ -> throw AssertionError("JS must not be invoked") },
        )
        assertEquals("""{"q":"a\"b","offset":3}""", jsonPost.body)
    }

    @Test
    fun `expands @js URL templates when present`() {
        val ctx = UserSourceContext(userId = 1L)
        val req = UrlTemplateBuilder.buildRequest(
            rawTemplate = "@js:'https://example.com/s?p=' + (page * 10) + '&k=' + key",
            source = source,
            userCtx = ctx,
            keyword = "hello",
            page = 2,
            jsEvaluator = { script, vars ->
                assertTrue(script.contains("page * 10"))
                "https://example.com/s?p=${(vars["page"] as Int) * 10}&k=${vars["key"]}"
            },
        )
        assertEquals("https://example.com/s?p=20&k=hello", req.url)
    }

    @Test
    fun `resolves relative and protocol-relative URLs and rejects javascript URLs`() {
        assertEquals("https://example.com/book/1.html", UrlTemplateBuilder.resolveUrl("https://example.com/dir/index.html", "/book/1.html"))
        assertEquals("https://example.com/dir/page2.html", UrlTemplateBuilder.resolveUrl("https://example.com/dir/index.html", "page2.html"))
        assertEquals("https://cdn.example.com/cover.jpg", UrlTemplateBuilder.resolveUrl("https://example.com/", "//cdn.example.com/cover.jpg"))
        assertEquals("", UrlTemplateBuilder.resolveUrl("https://example.com/", "javascript:alert(1)"))
    }

    @Test
    fun `omits Cookie header when enabledCookieJar is false`() {
        val noJar = source.copy(enabledCookieJar = false)
        val ctx = UserSourceContext(userId = 1L)
        ctx.cookieStore.setCookie("https://example.com", "sid=secret")
        val req = UrlTemplateBuilder.buildRequest("/book/1", noJar, ctx)
        assertFalse(req.headers.keys.any { it.equals("Cookie", ignoreCase = true) })
    }

    @Test
    fun `parses single-quoted URL options multiline headers escaped slashes and charset typos`() {
        val singleQuoteHeaderSource = BookSource(
            bookSourceUrl = "http://www.synthetic.test#md-yc",
            bookSourceName = "Single Quote Source",
            header = "{\n\t'User-Agent': \"TestUA/1.0 (Synthetic)\",\n\t'Referer': 'https:\\/\\/synthetic.test\\/',\n}",
        )
        val ctx = UserSourceContext(userId = 1L)

        // Single-quoted lowercase POST options with GB2312 charset encoding (剑 -> %BD%A3, NOT UTF-8 %E5%89%91)
        val postReq = UrlTemplateBuilder.buildRequest(
            rawTemplate = "/modules/article/search.php,{'method':'post','body':'searchtype=articlename&searchkey={{key}}','charset':'gb2312',}",
            source = singleQuoteHeaderSource,
            userCtx = ctx,
            keyword = "剑",
            jsEvaluator = { _, _ -> throw AssertionError("JS must not be invoked") },
        )
        assertEquals("http://www.synthetic.test/modules/article/search.php", postReq.url)
        assertEquals("POST", postReq.method)
        assertEquals("searchtype=articlename&searchkey=%BD%A3", postReq.body)
        assertFalse(postReq.body.orEmpty().contains("%E5%89%91"))
        assertEquals("gb2312", postReq.charset)
        assertEquals("TestUA/1.0 (Synthetic)", postReq.headers["User-Agent"])
        assertEquals("https://synthetic.test/", postReq.headers["Referer"])

        // Single-quoted GET options with GBK query encoding and unquoted keys
        val getReq = UrlTemplateBuilder.buildRequest(
            rawTemplate = "/search_0_{{page}}.html?t=1&k={{key}},{charset: 'gbk'}",
            source = singleQuoteHeaderSource,
            userCtx = ctx,
            keyword = "剑",
            page = 2,
            jsEvaluator = { _, _ -> throw AssertionError("JS must not be invoked") },
        )
        assertEquals("http://www.synthetic.test/search_0_2.html?t=1&k=%BD%A3", getReq.url)
        assertEquals("GET", getReq.method)

        // Malformed 'charset': 'UTF-8"' typo parsed cleanly without throwing or leaking trailing quote
        val typoParsed = UrlTemplateBuilder.parse("""/search.html,{'method': 'POST','body': 's={{key}}','charset': 'UTF-8"'}""")
        assertEquals("/search.html", typoParsed.urlTemplate)
        assertEquals("POST", typoParsed.method)
        assertEquals("s={{key}}", typoParsed.bodyTemplate)
        assertEquals("UTF-8", typoParsed.charset)

        // Single-quoted multiline header string containing nested double quotes and escaped slash
        val parsedHeaders = UrlTemplateBuilder.parseHeaderString(
            "{\n\t'User-Agent': \"Mozilla/5.0 (Synthetic)\",\n\t'X-Ref': 'https:\\/\\/a.test\\/p',\n}",
        )
        assertEquals("Mozilla/5.0 (Synthetic)", parsedHeaders["User-Agent"])
        assertEquals("https://a.test/p", parsedHeaders["X-Ref"])

        // Nested single-quoted headers string inside options JSON
        val nestedHeaders = UrlTemplateBuilder.parse(
            """/api,{'method':'POST','body':'a=1','headers':"{'X-Nested':'ok','Accept':'text\/plain'}"}""",
        )
        assertEquals("ok", nestedHeaders.headers["X-Nested"])
        assertEquals("text/plain", nestedHeaders.headers["Accept"])

        // Non-options braces after comma must not be mis-parsed as options JSON
        val notOptions = UrlTemplateBuilder.parse("https://example.com/item,{1,2}")
        assertEquals("https://example.com/item,{1,2}", notOptions.urlTemplate)
    }

    @Test
    fun `strips hash fragment on baseUrl resolution and preserves trailing options suffix`() {
        assertEquals(
            "http://www.synthetic.test/search",
            UrlTemplateBuilder.resolveUrl("http://www.synthetic.test#md-yc", "/search"),
        )
        assertEquals(
            "http://www.synthetic.test/book/1,{'webView': true}",
            UrlTemplateBuilder.resolveUrl("http://www.synthetic.test#md-yc", "/book/1,{'webView': true}"),
        )
        assertEquals(
            "https://example.com/book/42,{'webView': true}",
            UrlTemplateBuilder.resolveUrl("https://example.com/search?k=1", "book/42,{'webView': true}"),
        )
        assertEquals("", UrlTemplateBuilder.resolveUrl("https://example.com/", "javascript:void(0),{'webView': true}"))
    }

    @Test
    fun `expands source bookSourceUrl and inline JS expressions in URL prefix`() {
        val ctx = UserSourceContext(userId = 1L)
        val noJsReq = UrlTemplateBuilder.buildRequest(
            rawTemplate = "{{source.bookSourceUrl}}/search?query={{key}}&page={{page}}",
            source = source,
            userCtx = ctx,
            keyword = "星河",
            page = 3,
            jsEvaluator = { _, _ -> throw AssertionError("JS must not be invoked for plain source.bookSourceUrl") },
        )
        val encoded = URLEncoder.encode("星河", StandardCharsets.UTF_8)
        assertEquals("https://example.com/search?query=$encoded&page=3", noJsReq.url)

        val jsPrefixReq = UrlTemplateBuilder.buildRequest(
            rawTemplate = "{{url=source.getKey(); url + '/s?k=' + key}},{'method':'POST','body':'p={{page}}'}",
            source = source,
            userCtx = ctx,
            keyword = "test",
            page = 2,
            jsEvaluator = { script, vars ->
                assertTrue(script.contains("source.getKey()"))
                "https://example.com/s?k=${vars["key"]}"
            },
        )
        assertEquals("https://example.com/s?k=test", jsPrefixReq.url)
        assertEquals("POST", jsPrefixReq.method)
        assertEquals("p=2", jsPrefixReq.body)
    }

    @Test
    fun `handles missing comma angle bracket curly quote unbraced and malformed-typo option blocks`() {
        val ctx = UserSourceContext(userId = 1L)
        val noJs: (String, Map<String, Any?>) -> Any? = { _, _ -> throw AssertionError("JS must not be invoked") }

        // Missing comma before multiline JSON options block
        val missingComma = UrlTemplateBuilder.buildRequest(
            rawTemplate = "https://synthetic.test/Content/Search?k=%E5%89%91&q=0{\n  \"charset\": \"UTF-8\"\n}",
            source = source,
            userCtx = ctx,
            keyword = "剑",
            jsEvaluator = noJs,
        )
        assertEquals("https://synthetic.test/Content/Search?k=%E5%89%91&q=0", missingComma.url)
        assertEquals("UTF-8", missingComma.charset)
        assertEquals("GET", missingComma.method)

        // Angle-bracket option block `,<...>`
        val angleReq = UrlTemplateBuilder.buildRequest(
            rawTemplate = "https://synthetic.test/search.html?name=%E5%89%91,<\n  \"charset\": \"utf-8\"\n>",
            source = source,
            userCtx = ctx,
            keyword = "剑",
            jsEvaluator = noJs,
        )
        assertEquals("https://synthetic.test/search.html?name=%E5%89%91", angleReq.url)
        assertEquals("utf-8", angleReq.charset)
        assertEquals(
            "https://example.com/search.html,<\n  \"charset\": \"utf-8\"\n>",
            UrlTemplateBuilder.resolveUrl("https://example.com", "/search.html,<\n  \"charset\": \"utf-8\"\n>"),
        )

        // Curly-quote option block `{webView:“true”}` (absolute and relative resolution)
        val curlyReq = UrlTemplateBuilder.buildRequest(
            rawTemplate = "https://synthetic.test/73/73549/21356938.html,{webView:\u201Ctrue\u201D}",
            source = source,
            userCtx = ctx,
            jsEvaluator = noJs,
        )
        assertEquals("https://synthetic.test/73/73549/21356938.html", curlyReq.url)
        assertTrue(curlyReq.webView)
        assertEquals(
            "https://example.com/73/73549/21356938.html,{webView:\u201Ctrue\u201D}",
            UrlTemplateBuilder.resolveUrl("https://example.com", "/73/73549/21356938.html,{webView:\u201Ctrue\u201D}"),
        )

        // Unbraced trailing `,"method": "POST"`
        val unbracedReq = UrlTemplateBuilder.buildRequest(
            rawTemplate = """https://synthetic.test/read/search/,"method": "POST"""",
            source = source,
            userCtx = ctx,
            jsEvaluator = noJs,
        )
        assertEquals("https://synthetic.test/read/search/", unbracedReq.url)
        assertEquals("POST", unbracedReq.method)

        // Multiline trailing options block with `"id"="search-form"` typo
        val typoBodyReq = UrlTemplateBuilder.buildRequest(
            rawTemplate = "https://synthetic.test/plus/search.php?q=%E5%89%91,\n{\"body\": \"id\"=\"search-form\"}",
            source = source,
            userCtx = ctx,
            jsEvaluator = noJs,
        )
        assertEquals("https://synthetic.test/plus/search.php?q=%E5%89%91", typoBodyReq.url)
        assertEquals("id=search-form", typoBodyReq.body)

        // Multiline trailing options block missing comma between lines
        val missingLineComma = UrlTemplateBuilder.buildRequest(
            rawTemplate = "https://synthetic.test/s,\n{\n  \"method\": \"POST\"\n  \"charset\": \"gbk\"\n}",
            source = source,
            userCtx = ctx,
            jsEvaluator = noJs,
        )
        assertEquals("https://synthetic.test/s", missingLineComma.url)
        assertEquals("POST", missingLineComma.method)
        assertEquals("gbk", missingLineComma.charset)

        // Genuinely corrupted trailing Legado options block throws IllegalArgumentException
        assertFailsWith<IllegalArgumentException> {
            UrlTemplateBuilder.buildRequest(
                rawTemplate = """https://synthetic.test/search,{"method": broken""",
                source = source,
                userCtx = ctx,
                jsEvaluator = noJs,
            )
        }
    }

    @Test
    fun `encodes raw JSON and spaces in query string without stripping data param or double encoding`() {
        val ctx = UserSourceContext(userId = 1L)
        val noJs: (String, Map<String, Any?>) -> Any? = { _, _ -> throw AssertionError("JS must not be invoked") }

        val jsonQueryReq = UrlTemplateBuilder.buildRequest(
            rawTemplate = """https://synthetic.test/boxnovel/cors?t=1&data={"word":"%E5%89%91","fromaction":"search","pageNum":1}""",
            source = source,
            userCtx = ctx,
            jsEvaluator = noJs,
        )
        assertEquals(
            "https://synthetic.test/boxnovel/cors?t=1&data=%7B%22word%22:%22%E5%89%91%22,%22fromaction%22:%22search%22,%22pageNum%22:1%7D",
            jsonQueryReq.url,
        )

        // Even when a raw JSON query value mentions "method", it must not be split as an option block
        val jsonMethodReq = UrlTemplateBuilder.buildRequest(
            rawTemplate = """https://synthetic.test/api?data={"word":"ok","method":"search"}""",
            source = source,
            userCtx = ctx,
            jsEvaluator = noJs,
        )
        assertEquals(
            "https://synthetic.test/api?data=%7B%22word%22:%22ok%22,%22method%22:%22search%22%7D",
            jsonMethodReq.url,
        )
        assertEquals("GET", jsonMethodReq.method)

        // Spaces in query string are percent-encoded cleanly
        val spaceQueryReq = UrlTemplateBuilder.buildRequest(
            rawTemplate = "https://synthetic.test/web/sl?keyword=%E5%89%91 site:sub.synthetic.test",
            source = source,
            userCtx = ctx,
            jsEvaluator = noJs,
        )
        assertEquals(
            "https://synthetic.test/web/sl?keyword=%E5%89%91%20site:sub.synthetic.test",
            spaceQueryReq.url,
        )
        // Host spaces must NOT be silently encoded
        assertFailsWith<IllegalArgumentException> {
            UrlTemplateBuilder.buildRequest(
                rawTemplate = "https://bad host.synthetic.test/search?q=1",
                source = source,
                userCtx = ctx,
                jsEvaluator = noJs,
            )
        }
    }

    @Test
    fun `rejects unexpanded templates and malformed http URLs while leaving data scheme and private IPs to SSRF guard`() {
        val ctx = UserSourceContext(userId = 1L)
        val noJs: (String, Map<String, Any?>) -> Any? = { _, _ -> throw AssertionError("JS must not be invoked") }

        // Unexpanded {{$.id}} throws clear IllegalArgumentException without invoking JS
        val jsonPathErr = assertFailsWith<IllegalArgumentException> {
            UrlTemplateBuilder.buildRequest(
                rawTemplate = "https://synthetic.test/web/books/detail?id={{$.id}}",
                source = source,
                userCtx = ctx,
                jsEvaluator = noJs,
            )
        }
        assertTrue(jsonPathErr.message.orEmpty().contains("{{$.id}}"))

        // Unexpanded {{...}} returned by JS evaluator also throws clear IllegalArgumentException
        assertFailsWith<IllegalArgumentException> {
            UrlTemplateBuilder.buildRequest(
                rawTemplate = "https://synthetic.test/web/books/detail?id={{customExpr()}}",
                source = source,
                userCtx = ctx,
                jsEvaluator = { _, _ -> "{{$.id}}" },
            )
        }

        // Control chars, missing host, and blank URL throw IllegalArgumentException (distinct from SSRF)
        assertFailsWith<IllegalArgumentException> {
            UrlTemplateBuilder.buildRequest("https://synthetic.test/a\nb", source, ctx, jsEvaluator = noJs)
        }
        assertFailsWith<IllegalArgumentException> {
            UrlTemplateBuilder.buildRequest("http:///missing-host", source, ctx, jsEvaluator = noJs)
        }
        assertFailsWith<IllegalArgumentException> {
            UrlTemplateBuilder.buildRequest("   ", source, ctx, jsEvaluator = noJs)
        }

        // data: scheme and non-public IP literals pass through untouched so SsrfGuard still blocks them
        val dataReq = UrlTemplateBuilder.buildRequest(
            rawTemplate = "data:text/html,<p>synthetic</p>",
            source = source,
            userCtx = ctx,
            jsEvaluator = noJs,
        )
        assertEquals("data:text/html,<p>synthetic</p>", dataReq.url)

        val loopbackReq = UrlTemplateBuilder.buildRequest(
            rawTemplate = "http://127.0.0.1:8080/internal",
            source = source,
            userCtx = ctx,
            jsEvaluator = noJs,
        )
        assertEquals("http://127.0.0.1:8080/internal", loopbackReq.url)
    }

    @Test
    fun `selects first non-blank line for multiline URLs while preserving multiline option suffixes`() {
        assertEquals(
            "http://synthetic.test/yt7561/",
            UrlTemplateBuilder.resolveUrl(
                "http://synthetic.test",
                "http://synthetic.test/yt7561/\n/yt7561/\n/yt7561/9110445.html",
            ),
        )
        assertEquals(
            "https://example.com/yt7561/9110445.html",
            UrlTemplateBuilder.resolveUrl(
                "https://example.com",
                "\n  \n/yt7561/9110445.html\n/yt7561/other.html",
            ),
        )
        assertEquals(
            "https://example.com/book/42,{\n  \"webView\": true\n}",
            UrlTemplateBuilder.resolveUrl(
                "https://example.com",
                "/book/42,{\n  \"webView\": true\n}",
            ),
        )
    }

    @Test
    fun `strips single-quoted webView option block on bare origin and path variants while keeping blocked schemes intact`() {
        val ctx = UserSourceContext(userId = 1L)
        val noJs: (String, Map<String, Any?>) -> Any? = { _, _ -> throw AssertionError("JS must not be invoked") }

        // Bare origin with single-quoted webView option block (matches live #823 failure)
        val bareOriginReq = UrlTemplateBuilder.buildRequest(
            rawTemplate = "https://wap.ishubao.org,{'webView': true}",
            source = source,
            userCtx = ctx,
            jsEvaluator = noJs,
        )
        assertEquals("https://wap.ishubao.org", bareOriginReq.url)
        assertTrue(bareOriginReq.webView)
        assertEquals("GET", bareOriginReq.method)

        // Bare origin with whitespace/newlines around comma and inside options
        val spacedBareReq = UrlTemplateBuilder.buildRequest(
            rawTemplate = "https://wap.ishubao.org \n , {\n  'webView': 'true'\n}",
            source = source,
            userCtx = ctx,
            jsEvaluator = noJs,
        )
        assertEquals("https://wap.ishubao.org", spacedBareReq.url)
        assertTrue(spacedBareReq.webView)

        // Bare origin with explicit port and missing comma before JSON options
        val portBareReq = UrlTemplateBuilder.buildRequest(
            rawTemplate = "https://wap.ishubao.org:8443,{'webView': true}",
            source = source,
            userCtx = ctx,
            jsEvaluator = noJs,
        )
        assertEquals("https://wap.ishubao.org:8443", portBareReq.url)
        assertTrue(portBareReq.webView)

        val noCommaBareReq = UrlTemplateBuilder.buildRequest(
            rawTemplate = "https://wap.ishubao.org{\"charset\":\"UTF-8\"}",
            source = source,
            userCtx = ctx,
            jsEvaluator = noJs,
        )
        assertEquals("https://wap.ishubao.org", noCommaBareReq.url)
        assertEquals("UTF-8", noCommaBareReq.charset)

        // Bare origin with trailing slash or path
        val slashReq = UrlTemplateBuilder.buildRequest(
            rawTemplate = "https://wap.ishubao.org/,{'webView': true}",
            source = source,
            userCtx = ctx,
            jsEvaluator = noJs,
        )
        assertEquals("https://wap.ishubao.org/", slashReq.url)
        assertTrue(slashReq.webView)

        val pathReq = UrlTemplateBuilder.buildRequest(
            rawTemplate = "https://wap.ishubao.org/book/123,{'webView': true}",
            source = source,
            userCtx = ctx,
            jsEvaluator = noJs,
        )
        assertEquals("https://wap.ishubao.org/book/123", pathReq.url)
        assertTrue(pathReq.webView)

        // resolveUrl preserves valid option suffix on bare origin
        assertEquals(
            "https://wap.ishubao.org,{'webView': true}",
            UrlTemplateBuilder.resolveUrl("https://wap.ishubao.org", "https://wap.ishubao.org,{'webView': true}"),
        )

        // Malformed bare-origin options block fails cleanly instead of leaking into URL
        assertFailsWith<IllegalArgumentException> {
            UrlTemplateBuilder.buildRequest(
                rawTemplate = "https://wap.ishubao.org,{'webView': broken",
                source = source,
                userCtx = ctx,
                jsEvaluator = noJs,
            )
        }

        // Unexpanded {{$.id}} directly after bare origin still rejected
        assertFailsWith<IllegalArgumentException> {
            UrlTemplateBuilder.buildRequest(
                rawTemplate = "https://wap.ishubao.org{{$.id}}",
                source = source,
                userCtx = ctx,
                jsEvaluator = noJs,
            )
        }

        // data:, file:, javascript:, and loopback IPs remain untouched/blocked as expected
        assertEquals(
            "data:text/html,<p>blocked</p>",
            UrlTemplateBuilder.buildRequest("data:text/html,<p>blocked</p>", source, ctx, jsEvaluator = noJs).url,
        )
        assertEquals(
            "file:///etc/passwd",
            UrlTemplateBuilder.buildRequest("file:///etc/passwd", source, ctx, jsEvaluator = noJs).url,
        )
        assertEquals("", UrlTemplateBuilder.resolveUrl("https://wap.ishubao.org", "javascript:alert(1),{'webView': true}"))
        val loopbackWithOpt = UrlTemplateBuilder.buildRequest(
            rawTemplate = "http://127.0.0.1:8080,{'webView': true}",
            source = source,
            userCtx = ctx,
            jsEvaluator = noJs,
        )
        assertEquals("http://127.0.0.1:8080", loopbackWithOpt.url)
    }
}
