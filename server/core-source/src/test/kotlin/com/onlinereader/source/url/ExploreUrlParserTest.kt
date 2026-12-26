package com.onlinereader.source.url

import com.onlinereader.source.http.HttpFetcher
import com.onlinereader.source.http.HttpResponseData
import com.onlinereader.source.http.UserSourceContext
import com.onlinereader.source.model.BookSource
import com.onlinereader.source.model.ExploreRule
import com.onlinereader.source.runner.BookSourceRunner
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ExploreUrlParserTest {

    @Test
    fun `parses JSON array exploreUrl with styles headers and invalid entries filtered`() {
        val raw = """
            [
              {"title": "热门榜单", "url": "", "style": {"layout_flexGrow": 1, "layout_flexBasisPercent": 1, "layout_wrapBefore": true}},
              {"title": "玄幻", "url": "https://example.com/sort/1?p={{page}}", "style": {"layout_flexGrow": 1, "layout_flexBasisPercent": 0.25, "unknownKey": "ignored"}},
              {"title": "都市", "url": null},
              {"title": "", "url": "https://example.com/skip"},
              {"title": "XSS", "url": "javascript:alert(1)"},
              "not-an-object",
              {"title": "科幻", "url": "/sort/sci-fi/{{page}}"}
            ]
        """.trimIndent()

        val categories = ExploreUrlParser.parse(raw)
        assertEquals(4, categories.size)

        assertEquals("热门榜单", categories[0].title)
        assertEquals("", categories[0].url)
        assertTrue(categories[0].isHeader)
        assertNotNull(categories[0].style)
        assertEquals(1.0, categories[0].style!!.layout_flexGrow)
        assertEquals(1.0, categories[0].style!!.layout_flexBasisPercent)
        assertEquals(true, categories[0].style!!.layout_wrapBefore)

        assertEquals("玄幻", categories[1].title)
        assertEquals("https://example.com/sort/1?p={{page}}", categories[1].url)
        assertFalse(categories[1].isHeader)
        assertEquals(0.25, categories[1].style!!.layout_flexBasisPercent)

        assertEquals("都市", categories[2].title)
        assertTrue(categories[2].isHeader)

        assertEquals("科幻", categories[3].title)
        assertEquals("/sort/sci-fi/{{page}}", categories[3].url)
        assertFalse(categories[3].isHeader)
    }

    @Test
    fun `parses newline and double-ampersand delimited exploreUrl syntax`() {
        val raw = """
            频道分类::
            玄幻::https://example.com/xuanhuan/{{page}}&&都市::https://example.com/dushi/{{page}}
            
            malformed-no-delimiter
            ::https://example.com/missing-title
            Evil::javascript:void(0)
            历史::https://example.com/api,{"method":"POST","body":"a=1&&b=2"}&&军事::/mil/{{page}}
        """.trimIndent()

        val categories = ExploreUrlParser.parse(raw)
        assertEquals(5, categories.size)

        assertEquals("频道分类", categories[0].title)
        assertTrue(categories[0].isHeader)

        assertEquals("玄幻", categories[1].title)
        assertEquals("https://example.com/xuanhuan/{{page}}", categories[1].url)
        assertFalse(categories[1].isHeader)

        assertEquals("都市", categories[2].title)
        assertEquals("https://example.com/dushi/{{page}}", categories[2].url)

        assertEquals("历史", categories[3].title)
        assertEquals("""https://example.com/api,{"method":"POST","body":"a=1&&b=2"}""", categories[3].url)

        assertEquals("军事", categories[4].title)
        assertEquals("/mil/{{page}}", categories[4].url)
    }

    @Test
    fun `ignores blank malformed JSON and JS exploreUrl cleanly`() {
        assertTrue(ExploreUrlParser.parse(null).isEmpty())
        assertTrue(ExploreUrlParser.parse("   \n\t  ").isEmpty())
        assertTrue(ExploreUrlParser.parse("[{\"title\":\"broken").isEmpty())
        assertTrue(ExploreUrlParser.parse("@js: 'a::b && c::d'").isEmpty())
        assertTrue(ExploreUrlParser.parse("<js>return []</js>").isEmpty())
    }

    @Test
    fun `integrates with BookSourceRunner parseExploreCategories and explore overload`() {
        val source = BookSource(
            bookSourceUrl = "https://explore.synthetic.test",
            bookSourceName = "Explore Test",
            exploreUrl = """
                推荐分组::
                仙侠::/explore/xianxia?page={{page}}
            """.trimIndent(),
            ruleExplore = ExploreRule(
                bookList = "div.item",
                name = "a@text",
                author = "span.author@text",
                bookUrl = "a@href",
            ),
        )

        var fetchCount = 0
        val fetcher = HttpFetcher { req ->
            fetchCount++
            assertEquals("https://explore.synthetic.test/explore/xianxia?page=2", req.url)
            HttpResponseData(
                finalUrl = req.url,
                statusCode = 200,
                body = """<div class="item"><a href="/b/1">问剑</a><span class="author">作者甲</span></div>""",
            )
        }

        BookSourceRunner().use { runner ->
            val categories = runner.parseExploreCategories(source)
            assertEquals(2, categories.size)
            assertTrue(categories[0].isHeader)

            val ctx = UserSourceContext(userId = 1L)
            val headerResults = runner.explore(source, categories[0], page = 1, userCtx = ctx, fetcher = fetcher)
            assertTrue(headerResults.isEmpty())
            assertEquals(0, fetchCount, "Header category must not trigger HTTP request")

            val books = runner.explore(source, categories[1], page = 2, userCtx = ctx, fetcher = fetcher)
            assertEquals(1, books.size)
            assertEquals("问剑", books[0].name)
            assertEquals("作者甲", books[0].author)
            assertEquals("https://explore.synthetic.test/b/1", books[0].bookUrl)
            assertEquals(1, fetchCount)
            assertFalse(runner.rhinoCreated)
        }
    }
}
