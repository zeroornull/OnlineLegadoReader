package com.onlinereader.source.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

@Serializable
enum class SourceScope {
    PUBLIC,
    PRIVATE,
}

/**
 * Legado 3.0 compatible book-source schema.
 */
@Serializable
data class BookSource(
    val bookSourceUrl: String,
    val bookSourceName: String,
    val bookSourceGroup: String? = null,
    val bookSourceType: Int = 0, // 0 = text, 1 = audio, 2 = image, 3 = file
    val enabled: Boolean = true,
    val enabledExplore: Boolean = true,
    val customOrder: Int = 0,
    val weight: Int = 0,
    val header: String? = null,
    val loginUrl: String? = null,
    val loginCheckJs: String? = null,
    val searchUrl: String? = null,
    val exploreUrl: String? = null,
    val ruleSearch: SearchRule? = null,
    val ruleExplore: ExploreRule? = null,
    val ruleBookInfo: BookInfoRule? = null,
    val ruleToc: TocRule? = null,
    val ruleContent: ContentRule? = null,
    val lastUpdateTime: Long = 0L,
    val bookSourceComment: String? = null,
    val jsLib: String? = null,
    val enabledCookieJar: Boolean = true,
    val concurrentRate: String? = null,
) {
    /**
     * Stable SHA-256 hash of the source definition for rule/script compiler cache partitioning.
     */
    fun computeHash(): String {
        val canonical = BookSourceParser.json.encodeToString(serializer(), this)
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(canonical.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}

@Serializable
data class SearchRule(
    val checkKeyWord: String? = null,
    val bookList: String? = null,
    val name: String? = null,
    val author: String? = null,
    val intro: String? = null,
    val kind: String? = null,
    val lastChapter: String? = null,
    val bookUrl: String? = null,
    val coverUrl: String? = null,
    val wordCount: String? = null,
)

@Serializable
data class ExploreRule(
    val bookList: String? = null,
    val name: String? = null,
    val author: String? = null,
    val intro: String? = null,
    val kind: String? = null,
    val lastChapter: String? = null,
    val bookUrl: String? = null,
    val coverUrl: String? = null,
    val wordCount: String? = null,
)

@Serializable
data class BookInfoRule(
    val init: String? = null,
    val name: String? = null,
    val author: String? = null,
    val intro: String? = null,
    val kind: String? = null,
    val lastChapter: String? = null,
    val coverUrl: String? = null,
    val tocUrl: String? = null,
    val wordCount: String? = null,
)

@Serializable
data class TocRule(
    val preUpdateJs: String? = null,
    val chapterList: String? = null,
    val chapterName: String? = null,
    val chapterUrl: String? = null,
    val nextTocUrl: String? = null,
    val isVolume: String? = null,
    val isVip: String? = null,
    val updateTime: String? = null,
)

@Serializable
data class ContentRule(
    val content: String? = null,
    val nextContentUrl: String? = null,
    val replaceRegex: String? = null,
    val webJs: String? = null,
    val sourceRegex: String? = null,
    val title: String? = null,
)

object BookSourceParser {
    val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    fun parseSingle(rawJson: String): BookSource =
        json.decodeFromString(BookSource.serializer(), rawJson)

    fun parseList(rawJson: String): List<BookSource> {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return emptyList()
        return when (val element = json.parseToJsonElement(trimmed)) {
            is JsonArray -> element.map { json.decodeFromJsonElement(BookSource.serializer(), it) }
            is JsonObject -> listOf(json.decodeFromJsonElement(BookSource.serializer(), element))
            else -> throw IllegalArgumentException("Book source JSON must be an object or array")
        }
    }
}
