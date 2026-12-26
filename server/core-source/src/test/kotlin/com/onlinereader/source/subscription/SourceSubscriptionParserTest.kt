package com.onlinereader.source.subscription

import com.onlinereader.source.model.BookSource
import com.onlinereader.source.model.SearchRule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class SourceSubscriptionParserTest {

    private fun src(
        url: String,
        name: String,
        group: String? = null,
        searchUrl: String? = "/search?q={{key}}",
        lastUpdateTime: Long = 100L,
    ): BookSource = BookSource(
        bookSourceUrl = url,
        bookSourceName = name,
        bookSourceGroup = group,
        searchUrl = searchUrl,
        ruleSearch = SearchRule(bookList = "div.item", name = "a@text", bookUrl = "a@href"),
        lastUpdateTime = lastUpdateTime,
    )

    @Test
    fun `computes deterministic add update unchanged and removed diff with policy guard`() {
        val unchanged = src("https://same.test", "Same")
        val beforeUpdate = src("https://update.test", "Old Name", group = "G1", lastUpdateTime = 100L)
        val removed = src("https://removed.test", "Removed")

        val payload = """
            [
              {"bookSourceUrl": "https://added.test", "bookSourceName": "Added"},
              {"bookSourceUrl": "https://same.test", "bookSourceName": "Same", "searchUrl": "/search?q={{key}}", "ruleSearch": {"bookList": "div.item", "name": "a@text", "bookUrl": "a@href"}, "lastUpdateTime": 100},
              {"bookSourceUrl": "https://update.test", "bookSourceName": "New Name", "bookSourceGroup": "G2", "searchUrl": "/search?q={{key}}", "ruleSearch": {"bookList": "div.item", "name": "a@text", "bookUrl": "a@href"}, "lastUpdateTime": 200}
            ]
        """.trimIndent()

        val diffDefault = SourceSubscriptionParser.diff(
            existing = listOf(removed, beforeUpdate, unchanged),
            rawJson = payload,
        )

        assertEquals(listOf("https://added.test"), diffDefault.added.map { it.bookSourceUrl })
        assertEquals(listOf("https://same.test"), diffDefault.unchanged.map { it.bookSourceUrl })
        assertEquals(listOf("https://removed.test"), diffDefault.removed.map { it.bookSourceUrl })
        assertTrue(diffDefault.deletable.isEmpty(), "Removed sources must never be auto-deleted by default")
        assertEquals(0, diffDefault.invalidCount)
        assertTrue(diffDefault.errors.isEmpty())

        assertEquals(1, diffDefault.updated.size)
        val updatedEntry = diffDefault.updated.single()
        assertEquals("https://update.test", updatedEntry.bookSourceUrl)
        assertNotEquals(updatedEntry.previousHash, updatedEntry.newHash)
        assertEquals(listOf("bookSourceName", "bookSourceGroup", "lastUpdateTime"), updatedEntry.changedFields)

        val diffAllowDelete = SourceSubscriptionParser.diff(
            existing = listOf(removed, beforeUpdate, unchanged),
            rawJson = payload,
            policy = SubscriptionDiffPolicy(autoDeleteRemoved = true),
        )
        assertEquals(listOf("https://removed.test"), diffAllowDelete.deletable.map { it.bookSourceUrl })
    }

    @Test
    fun `parses single object JSON deduplicates duplicate URLs and isolates invalid entries`() {
        val singleObj = """{"bookSourceUrl": "https://single.test", "bookSourceName": "Single"}"""
        val singleDiff = SourceSubscriptionParser.diff(emptyList(), singleObj)
        assertEquals(1, singleDiff.added.size)
        assertEquals("https://single.test", singleDiff.added.single().bookSourceUrl)
        assertEquals(0, singleDiff.invalidCount)

        val mixedPayload = """
            [
              {"bookSourceUrl": "https://dup.test ", "bookSourceName": "First"},
              {"bookSourceUrl": "https://dup.test", "bookSourceName": "Second"},
              {"bookSourceUrl": "javascript:alert(1)", "bookSourceName": "Evil"},
              {"bookSourceUrl": "http://insecure.test", "bookSourceName": "HttpOnly"},
              {"bookSourceUrl": "https://no-name.test", "bookSourceName": "   "},
              "bad-entry",
              {"bookSourceUrl": "https://z.test", "bookSourceName": "Z"},
              {"bookSourceUrl": "https://a.test", "bookSourceName": "A"}
            ]
        """.trimIndent()

        val result = SourceSubscriptionParser.parse(
            rawJson = mixedPayload,
            config = SubscriptionParseConfig(allowHttpUrls = false),
        )
        assertEquals(listOf("https://a.test", "https://dup.test", "https://z.test"), result.sources.map { it.bookSourceUrl })
        assertEquals("Second", result.sources.first { it.bookSourceUrl == "https://dup.test" }.bookSourceName)
        assertEquals(4, result.invalidCount)
        assertEquals(4, result.errors.size)
    }

    @Test
    fun `handles malformed top-level JSON and non-container values cleanly`() {
        val badSyntax = SourceSubscriptionParser.parse("{not-json")
        assertTrue(badSyntax.sources.isEmpty())
        assertEquals(1, badSyntax.invalidCount)
        assertEquals(-1, badSyntax.errors.single().index)

        val primitive = SourceSubscriptionParser.parse("12345")
        assertTrue(primitive.sources.isEmpty())
        assertEquals(1, primitive.invalidCount)
        assertEquals(-1, primitive.errors.single().index)

        val blank = SourceSubscriptionParser.parse("   ")
        assertTrue(blank.sources.isEmpty())
        assertEquals(0, blank.invalidCount)
    }

    @Test
    fun `rejects oversized payloads by byte size and entry count`() {
        val multibyte = """{"bookSourceUrl":"https://big.test","bookSourceName":"汉字汉字汉字"}"""
        assertFailsWith<SubscriptionPayloadTooLargeException> {
            SourceSubscriptionParser.parse(
                rawJson = multibyte,
                config = SubscriptionParseConfig(maxBytes = 40),
            )
        }

        val threeItems = """
            [
              {"bookSourceUrl":"https://1.test","bookSourceName":"1"},
              {"bookSourceUrl":"https://2.test","bookSourceName":"2"},
              {"bookSourceUrl":"https://3.test","bookSourceName":"3"}
            ]
        """.trimIndent()
        assertFailsWith<SubscriptionPayloadTooLargeException> {
            SourceSubscriptionParser.diff(
                existing = emptyList(),
                rawJson = threeItems,
                config = SubscriptionParseConfig(maxSources = 2),
            )
        }
    }
}
