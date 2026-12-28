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
data class ChangePasswordRequest(
    val currentPassword: String,
    val newPassword: String,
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
    val lastCheckedAt: Long? = null,
    val lastCheckStatus: String? = null,
    val lastCheckError: String? = null,
    val lastCheckLatencyMs: Int? = null,
    val consecutiveCheckFailures: Int = 0,
    val autoDisabledAt: Long? = null,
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
    val lastCheckedAt: Long? = null,
    val lastCheckStatus: String? = null,
    val lastCheckError: String? = null,
    val lastCheckLatencyMs: Int? = null,
    val consecutiveCheckFailures: Int = 0,
    val autoDisabledAt: Long? = null,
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
    val fallbackUsed: Boolean = false,
    val fallbackSourceName: String? = null,
    val fallbackReason: String? = null,
    val originalSourceName: String? = null,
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
    val poolTotal: Int = totalSources,
    val offset: Int = 0,
    val remainingSources: Int = 0,
    val hasMore: Boolean = false,
    val nextOffset: Int? = null,
    val timedOutBudget: Boolean = false,
    val cached: Boolean = false,
)

@Serializable
data class DebugSourceRequest(
    val stage: String = "FULL", // FULL | SEARCH | EXPLORE | BOOK_INFO | TOC | CONTENT
    val keyword: String? = null,
    val url: String? = null,
    val page: Int = 1,
)

@Serializable
data class DebugStepDto(
    val stage: String,
    val stepName: String,
    val ok: Boolean,
    val elapsedMs: Long,
    val requestMethod: String,
    val requestUrl: String,
    val statusCode: Int? = null,
    val detectedCharset: String? = null,
    val rawPreview: String = "",
    val extractedSummary: String? = null,
    val matchedCount: Int? = null,
    val sampleItems: List<String> = emptyList(),
    val jsLogs: List<String> = emptyList(),
    val errorMessage: String? = null,
)

@Serializable
data class DebugSourceResponse(
    val sourceId: Long,
    val sourceName: String,
    val ok: Boolean,
    val steps: List<DebugStepDto>,
    val truncated: Boolean = false,
    val totalBytes: Int = 0,
    val extractedSummary: String? = null,
)

@Serializable
data class ExploreCategoryDto(
    val title: String,
    val url: String,
    val isHeader: Boolean,
)

@Serializable
data class ExploreCategoriesResponse(
    val sourceId: Long,
    val categories: List<ExploreCategoryDto>,
)

@Serializable
data class ExploreBookResultDto(
    val sourceId: Long,
    val sourceName: String,
    val bookUrl: String,
    val name: String,
    val author: String = "",
    val coverUrl: String? = null,
    val intro: String? = null,
    val latestChapter: String? = null,
)

@Serializable
data class SubscriptionDto(
    val id: Long,
    val scope: String,
    val ownerId: Long? = null,
    val name: String,
    val subscriptionUrl: String,
    val enabled: Boolean,
    val syncIntervalMinutes: Int,
    val lastSyncedAt: Long? = null,
    val lastStatus: String? = null,
    val lastError: String? = null,
    val lastAddedCount: Int = 0,
    val lastUpdatedCount: Int = 0,
)

@Serializable
data class CreateSubscriptionRequest(
    val scope: String = "PRIVATE",
    val name: String,
    val subscriptionUrl: String,
    val enabled: Boolean = true,
    val syncIntervalMinutes: Int = 360,
)

@Serializable
data class UpdateSubscriptionRequest(
    val name: String? = null,
    val subscriptionUrl: String? = null,
    val enabled: Boolean? = null,
    val syncIntervalMinutes: Int? = null,
)

@Serializable
data class SyncSubscriptionResponse(
    val subscription: SubscriptionDto,
    val added: Int,
    val updated: Int,
    val unchanged: Int,
    val removedCandidates: Int,
    val invalidCount: Int,
)

@Serializable
data class ApiKeyDto(
    val id: Long,
    val name: String,
    val keyPrefix: String,
    val scopes: List<String>,
    val lastUsedAt: Long? = null,
    val expiresAt: Long? = null,
    val revoked: Boolean,
    val createdAt: Long,
)

@Serializable
data class CreateApiKeyRequest(
    val name: String,
    val scopes: List<String>? = null,
    val ttlDays: Int? = null,
)

@Serializable
data class CreateApiKeyResponse(
    val apiKey: ApiKeyDto,
    val plaintextKey: String,
)

@Serializable
data class SourceStateSummaryDto(
    val sourceId: Long,
    val configured: Boolean,
    val hasCookies: Boolean,
    val hasLoginHeader: Boolean,
    val cookieKeys: List<String> = emptyList(),
    val variableKeys: List<String> = emptyList(),
    val updatedAt: Long? = null,
)

@Serializable
data class UpdateSourceStateRequest(
    val cookies: String? = null,
    val loginHeader: String? = null,
    val variables: Map<String, String>? = null,
)

@Serializable
data class SwitchCandidatesRequest(
    val keyword: String? = null,
)

@Serializable
data class SwitchCandidateDto(
    val sourceId: Long,
    val sourceName: String,
    val bookUrl: String,
    val name: String,
    val author: String = "",
    val coverUrl: String? = null,
    val latestChapter: String? = null,
    val healthScore: Double,
    val avgLatencyMs: Double,
    val matchRank: Int,
)

@Serializable
data class SwitchCandidatesResponse(
    val candidates: List<SwitchCandidateDto>,
)

@Serializable
data class SwitchSourceRequest(
    val sourceId: Long,
    val bookUrl: String,
    val latestChapter: String? = null,
    val migrateAnnotations: Boolean = true,
)

@Serializable
data class CheckUpdateItemDto(
    val bookId: Long,
    val status: String,
    val latestChapter: String? = null,
    val chapterCount: Int? = null,
    val error: String? = null,
)

@Serializable
data class CheckUpdatesResponse(
    val checked: Int,
    val updated: Int,
    val skipped: Int,
    val failed: Int,
    val items: List<CheckUpdateItemDto>,
)

@Serializable
data class CacheStatsDto(
    val l1HitCount: Long,
    val l1MissCount: Long,
    val l1EvictionCount: Long,
    val l2HitCount: Long,
    val l2MissCount: Long,
    val l2EntryCount: Int,
    val l2TotalBytes: Long,
    val tocL1HitCount: Long,
    val tocL1MissCount: Long,
)

@Serializable
data class SourceHealthDto(
    val sourceId: String,
    val successCount: Long,
    val failureCount: Long,
    val failStreak: Int,
    val timeoutCount: Long,
    val avgLatencyMs: Double,
    val p50LatencyMs: Long,
    val p95LatencyMs: Long,
    val healthScore: Double,
    val circuitState: String,
    val circuitOpenUntilMs: Long,
)

@Serializable
data class ActiveEnvDiagnosticsDto(
    val dbType: String,
    val webviewEnabled: Boolean,
    val encryptedStateEnabled: Boolean,
)

@Serializable
data class AdminDiagnosticsResponse(
    val cache: CacheStatsDto,
    val sources: List<SourceHealthDto>,
    val activeEnv: ActiveEnvDiagnosticsDto,
)

// ---------- Phase 3 DTOs ----------

@Serializable
data class HighlightDto(
    val id: Long,
    val bookId: Long,
    val chapterIdx: Int,
    val startLocator: String,
    val endLocator: String? = null,
    val excerpt: String,
    val note: String? = null,
    val color: String,
    val createdAt: Long,
    val updatedAt: Long,
)

@Serializable
data class CreateHighlightRequest(
    val chapterIdx: Int,
    val startLocator: String,
    val endLocator: String? = null,
    val excerpt: String,
    val note: String? = null,
    val color: String = "amber",
)

@Serializable
data class ReadingStatsHeartbeatRequest(
    val bookId: Long,
    val deltaSeconds: Int,
    val deltaChapters: Int = 0,
    val deltaChars: Long = 0L,
)

@Serializable
data class ReadingStatsDailyDto(
    val date: String,
    val durationSeconds: Long,
    val chaptersRead: Long,
    val charsRead: Long,
)

@Serializable
data class ReadingStatsTopBookDto(
    val bookId: Long,
    val title: String,
    val author: String,
    val durationSeconds: Long,
    val chaptersRead: Long,
)

@Serializable
data class ReadingStatsSummaryDto(
    val totalSeconds: Long,
    val totalChapters: Long,
    val totalChars: Long,
    val streakDays: Int,
    val activeBooks: Int,
    val daily: List<ReadingStatsDailyDto>,
    val topBooks: List<ReadingStatsTopBookDto>,
)

@Serializable
data class GcOrphanBooksRequest(
    val olderThanDays: Int = 30,
)

@Serializable
data class GcOrphanBooksResponse(
    val deletedCount: Int,
    val remainingOrphans: Long,
)

@Serializable
data class MigrateLegacyStateResponse(
    val migratedCount: Int,
    val remainingCount: Int,
)

// ---------- Phase 4: Book Source Probe & Automation DTOs ----------

@Serializable
data class SourceProbeRequest(
    val scope: String = "PRIVATE",
    val sourceIds: List<Long>? = null,
    val keyword: String? = null,
    val autoDisable: Boolean = true,
    val failureThreshold: Int? = null,
)

@Serializable
data class SourceProbeSingleRequest(
    val keyword: String? = null,
    val autoDisable: Boolean = true,
    val failureThreshold: Int? = null,
)

@Serializable
data class SourceProbeItemDto(
    val sourceId: Long,
    val sourceName: String,
    val status: String,
    val matchedCount: Int,
    val latencyMs: Long,
    val error: String? = null,
    val consecutiveFailures: Int,
    val autoDisabled: Boolean,
    val enabled: Boolean,
)

@Serializable
data class SourceProbeResponse(
    val total: Int,
    val ok: Int,
    val empty: Int,
    val timeout: Int,
    val ssrfBlocked: Int,
    val error: Int,
    val autoDisabledCount: Int,
    val elapsedMs: Long,
    val items: List<SourceProbeItemDto>,
)

@Serializable
data class SourceProbeSummaryDto(
    val total: Int,
    val enabled: Int,
    val autoDisabled: Int,
    val healthy: Int,
    val failing: Int,
    val neverChecked: Int,
)

@Serializable
data class SourceAutomationStatusDto(
    val autoSyncEnabled: Boolean,
    val autoProbeEnabled: Boolean,
    val autoProbeIntervalHours: Int,
    val autoProbeFailureThreshold: Int,
    val lastProbeAt: Long? = null,
    val lastSyncTickAt: Long? = null,
)

@Serializable
data class FullPoolProbeRequest(
    val scope: String = "PRIVATE",
    val keyword: String? = null,
    val autoDisable: Boolean = true,
    val failureThreshold: Int? = null,
    val chunkSize: Int? = null,
    val statuses: List<String>? = null,
    val recoveryOnly: Boolean = false,
)

@Serializable
data class FullPoolProbeCancelRequest(
    val scope: String = "PRIVATE",
)

@Serializable
data class FullPoolProbeStatusDto(
    val scopeKey: String,
    val jobId: String,
    val running: Boolean,
    val cancelled: Boolean,
    val total: Int,
    val processed: Int,
    val ok: Int,
    val empty: Int,
    val timeout: Int,
    val ssrfBlocked: Int,
    val error: Int,
    val autoDisabledCount: Int,
    val startedAt: Long,
    val finishedAt: Long? = null,
    val errorMessage: String? = null,
)

// ---------- Phase 5: Silent Fallback & Offline Archive DTOs ----------

@Serializable
data class ArchiveBookRequest(
    val format: String = "EPUB",
    val maxChapters: Int = 200,
)

@Serializable
data class ArchiveBookResponse(
    val localBook: LocalBookDto,
    val archivedChapters: Int,
    val skippedChapters: Int,
    val failedChapters: Int,
    val fallbackChapters: Int,
    val format: String,
)

// ---------- Phase 7: In-Place Offline Book Cache DTOs ----------

@Serializable
data class StartBookCacheRequest(
    val startIndex: Int = 0,
    val mode: String = "AFTER",
    val count: Int? = null,
    val chapterIndices: List<Int>? = null,
)

@Serializable
data class BookCacheJobStatusDto(
    val jobKey: String,
    val jobId: String,
    val running: Boolean,
    val cancelled: Boolean,
    val total: Int,
    val processed: Int,
    val cached: Int,
    val skipped: Int,
    val failed: Int,
    val startedAt: Long,
    val finishedAt: Long? = null,
    val errorMessage: String? = null,
    val currentConcurrency: Int = 0,
    val rateLimited: Boolean = false,
    val cooldownRemainingMs: Long = 0L,
    val failedIndices: List<Int> = emptyList(),
)

@Serializable
data class BookCacheStatusResponse(
    val bookId: Long,
    val cachedCount: Int,
    val pinnedCount: Int,
    val totalCount: Int,
    val job: BookCacheJobStatusDto? = null,
)

@Serializable
data class ClearBookCacheResponse(
    val unpinnedCount: Int,
)
