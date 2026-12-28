package com.onlinereader.source.url

import com.onlinereader.source.http.UserSourceContext
import com.onlinereader.source.model.BookSource
import java.net.URLEncoder
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import kotlin.test.Test
import kotlin.test.assertEquals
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
}
