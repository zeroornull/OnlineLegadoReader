package com.onlinereader.source.model

import kotlinx.serialization.Serializable

@Serializable
data class SearchBookResult(
    val sourceUrl: String,
    val sourceName: String,
    val name: String,
    val author: String = "",
    val bookUrl: String,
    val coverUrl: String? = null,
    val intro: String? = null,
    val kind: String? = null,
    val lastChapter: String? = null,
    val wordCount: String? = null,
    val variable: String? = null,
)

@Serializable
data class BookInfoResult(
    val sourceUrl: String,
    val sourceName: String,
    val bookUrl: String,
    val name: String = "",
    val author: String = "",
    val intro: String = "",
    val kind: String? = null,
    val lastChapter: String? = null,
    val coverUrl: String? = null,
    val tocUrl: String = bookUrl,
    val wordCount: String? = null,
    val variable: String? = null,
)

@Serializable
data class ChapterItem(
    val index: Int,
    val title: String,
    val url: String,
    val isVolume: Boolean = false,
    val isVip: Boolean = false,
    val updateTime: String? = null,
)

@Serializable
data class ChapterContentResult(
    val chapterUrl: String,
    val title: String? = null,
    val content: String,
    val pageCount: Int = 1,
    val warnings: List<String> = emptyList(),
)
