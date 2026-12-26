package com.onlinereader.source.model

import kotlinx.serialization.Serializable

@Serializable
enum class SourceScope {
    PUBLIC,
    PRIVATE,
}

/**
 * Legado 3.0 compatible book-source schema (subset ready for full engine porting).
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
)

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
)

@Serializable
data class ContentRule(
    val content: String? = null,
    val nextContentUrl: String? = null,
    val replaceRegex: String? = null,
    val webJs: String? = null,
    val sourceRegex: String? = null,
)
