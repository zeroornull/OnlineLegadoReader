package com.onlinereader.api

import kotlinx.serialization.Serializable

@Serializable
data class ErrorResponse(
    val error: String,
    val detail: String? = null,
)

@Serializable
data class HealthResponse(
    val status: String,
    val version: String,
    val dbType: String,
    val timestamp: Long,
)

@Serializable
data class RegisterRequest(
    val username: String,
    val password: String,
    val inviteCode: String? = null,
)

@Serializable
data class LoginRequest(
    val username: String,
    val password: String,
)

@Serializable
data class UserProfile(
    val id: Long,
    val username: String,
    val role: String,
    val quotaBytes: Long,
)

@Serializable
data class AuthResponse(
    val token: String,
    val user: UserProfile,
)

@Serializable
data class CreateInviteRequest(
    val maxUses: Int = 1,
    val ttlHours: Long = 72,
)

@Serializable
data class InviteCodeDto(
    val code: String,
    val maxUses: Int,
    val usedCount: Int,
    val expiresAt: Long?,
)

@Serializable
data class CreateSourceRequest(
    val scope: String = "PRIVATE", // PUBLIC (ADMIN only) | PRIVATE
    val sourceUrl: String,
    val name: String,
    val groupName: String? = null,
    val rawJson: String,
    val enabled: Boolean = true,
)

@Serializable
data class ImportSourcesRequest(
    val scope: String = "PRIVATE",
    val rawJson: String,
)

@Serializable
data class ImportSourcesResult(
    val imported: Int,
    val skipped: Int,
    val failed: Int,
    val sources: List<BookSourceDto>,
)

@Serializable
data class BookSourceDto(
    val id: Long,
    val scope: String,
    val ownerId: Long?,
    val sourceUrl: String,
    val name: String,
    val groupName: String?,
    val enabled: Boolean,
    val healthScore: Double,
    val avgLatencyMs: Int,
    val failStreak: Int,
    val updatedAt: Long,
)

@Serializable
data class BookSourceDetailDto(
    val id: Long,
    val scope: String,
    val ownerId: Long?,
    val sourceUrl: String,
    val name: String,
    val groupName: String?,
    val enabled: Boolean,
    val healthScore: Double,
    val avgLatencyMs: Int,
    val failStreak: Int,
    val updatedAt: Long,
    val rawJson: String,
)

@Serializable
data class BookshelfItemDto(
    val bookId: Long,
    val name: String,
    val author: String,
    val type: String,
    val groupName: String,
    val progressChapterIdx: Int,
    val progressCfi: String?,
    val progressPct: Double,
    val progressTextPos: Int,
    val lastReadAt: Long,
    val hasUpdate: Boolean,
    val coverUrl: String? = null,
    val latestChapter: String? = null,
    val sourceId: Long? = null,
    val intro: String? = null,
)

@Serializable
data class AddBookshelfRequest(
    val bookId: Long? = null,
    val sourceId: Long? = null,
    val bookUrl: String? = null,
    val name: String = "",
    val author: String = "",
    val coverUrl: String? = null,
    val intro: String? = null,
    val latestChapter: String? = null,
    val groupName: String = "default",
)

@Serializable
data class UpdateProgressRequest(
    val bookId: Long,
    val chapterIdx: Int = 0,
    val cfi: String? = null,
    val pct: Double = 0.0,
    val textPos: Int = 0,
)

@Serializable
data class BookDetailDto(
    val id: Long,
    val type: String,
    val name: String,
    val author: String,
    val sourceId: Long? = null,
    val bookUrl: String? = null,
    val coverUrl: String? = null,
    val intro: String? = null,
    val latestChapter: String? = null,
    val chapterCount: Int? = null,
    val updatedAt: Long,
)

@Serializable
data class ChapterMetaDto(
    val index: Int,
    val title: String,
    val url: String? = null,
    val startLine: Int? = null,
    val endLine: Int? = null,
    val isVip: Boolean = false,
)

@Serializable
data class ChapterContentDto(
    val index: Int,
    val title: String,
    val content: String,
    val paragraphs: List<String> = emptyList(),
    val sourceName: String? = null,
    val cached: Boolean = false,
)

@Serializable
data class LocalBookDto(
    val id: Long,
    val type: String,
    val name: String,
    val author: String,
    val fileSize: Long,
    val updatedAt: Long,
    val coverUrl: String? = null,
)

@Serializable
data class TxtChapterMetaDto(
    val index: Int,
    val title: String,
    val startLine: Int = 0,
    val endLine: Int = 0,
    val byteStart: Long = 0L,
    val byteEnd: Long = 0L,
    val charCount: Int = 0,
)

@Serializable
data class TxtChapterContentResponse(
    val index: Int,
    val title: String,
    val content: String,
    val paragraphs: List<String> = emptyList(),
    val charCount: Int = 0,
    val byteStart: Long = 0L,
    val byteEnd: Long = 0L,
)

@Serializable
data class BookmarkDto(
    val id: Long,
    val bookId: Long,
    val chapterIdx: Int,
    val locator: String,
    val excerpt: String? = null,
    val note: String? = null,
    val createdAt: Long,
)

@Serializable
data class CreateBookmarkRequest(
    val chapterIdx: Int,
    val locator: String,
    val excerpt: String? = null,
    val note: String? = null,
)

@Serializable
data class SearchResultDto(
    val bookId: Long? = null,
    val sourceId: Long? = null,
    val sourceName: String,
    val sourceScope: String? = null,
    val bookUrl: String? = null,
    val name: String,
    val author: String = "",
    val coverUrl: String? = null,
    val intro: String? = null,
    val latestChapter: String? = null,
    val kind: String? = null,
    val latencyMs: Long? = null,
    val healthScore: Double? = null,
)

@Serializable
data class SearchStatusEventDto(
    val query: String? = null,
    val activeSources: Int? = null,
    val sourceName: String? = null,
    val sourceId: Long? = null,
    val latencyMs: Long? = null,
    val message: String? = null,
    val error: String? = null,
)

@Serializable
data class SearchDoneEventDto(
    val query: String,
    val resultCount: Int,
    val elapsedMs: Long,
    val totalSources: Int = 0,
    val succeededSources: Int = 0,
    val failedSources: Int = 0,
    val skippedSources: Int = 0,
)
