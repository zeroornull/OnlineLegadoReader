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
data class LocalBookDto(
    val id: Long,
    val type: String,
    val name: String,
    val author: String,
    val fileSize: Long,
    val updatedAt: Long,
)

@Serializable
data class TxtChapterContentResponse(
    val index: Int,
    val title: String,
    val content: String,
)
