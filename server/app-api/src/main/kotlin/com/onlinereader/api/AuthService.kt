package com.onlinereader.api

import at.favre.lib.crypto.bcrypt.BCrypt
import com.github.benmanes.caffeine.cache.Cache
import com.github.benmanes.caffeine.cache.Caffeine
import com.onlinereader.db.ApiKeyRepository
import com.onlinereader.db.InviteCodesTable
import com.onlinereader.db.UsersTable
import com.onlinereader.db.withBootstrapLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.security.MessageDigest
import java.security.SecureRandom
import java.sql.Connection
import java.time.Duration
import java.util.Base64
import java.util.Optional
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class AuthException(val statusCode: Int, message: String) : RuntimeException(message)

data class AuthPrincipal(
    val userId: Long,
    val username: String,
    val role: String,
    val tokenVersion: Int = 0,
    val isApiKey: Boolean = false,
    val apiKeyScopes: Set<String> = emptySet(),
) {
    val isAdmin: Boolean get() = role == "ADMIN" && !isApiKey
    fun hasAnyScope(vararg scopes: String): Boolean {
        if (!isApiKey) return true
        return scopes.any { it in apiKeyScopes }
    }
}

private data class CachedUserAuthState(
    val userId: Long,
    val username: String,
    val role: String,
    val disabled: Boolean,
    val tokenVersion: Int,
    val quotaBytes: Long,
)

class AuthService(
    private val db: Database,
    private val secret: String,
    private val tokenTtlSeconds: Long,
    private val requireInviteCode: Boolean,
    private val defaultQuotaBytes: Long = 200L * 1024 * 1024,
    userStateCacheTtlSeconds: Long = 20L,
    private val apiKeyRepo: ApiKeyRepository? = null,
) {
    private val rng = SecureRandom()

    // Pre-computed valid cost-12 hash used for constant-work verification when a login username does not exist.
    private val dummyBcryptHash: String by lazy(LazyThreadSafetyMode.PUBLICATION) {
        BCrypt.withDefaults().hashToString(12, "dummy-timing-guard-password".toCharArray())
    }

    private val userStateCache: Cache<Long, Optional<CachedUserAuthState>> = Caffeine.newBuilder()
        .maximumSize(10_000L)
        .expireAfterWrite(Duration.ofSeconds(userStateCacheTtlSeconds.coerceAtLeast(1L)))
        .build()

    fun invalidateUserAuthCache(userId: Long) {
        userStateCache.invalidate(userId)
    }

    suspend fun register(req: RegisterRequest): AuthResponse {
        val username = req.username.trim()
        if (!Regex("^[a-zA-Z0-9_\\-]{3,32}$").matches(username)) {
            throw AuthException(400, "Username must be 3-32 characters (letters, digits, _, -)")
        }
        if (req.password.length < 8 || req.password.length > 128) {
            throw AuthException(400, "Password length must be between 8 and 128 characters")
        }

        val hash = withContext(Dispatchers.Default) {
            BCrypt.withDefaults().hashToString(12, req.password.toCharArray())
        }
        val now = System.currentTimeMillis()

        val (profile, tokenVersion) = withContext(Dispatchers.IO) {
            withBootstrapLock(db) {
                val isFirstUser = UsersTable.selectAll().limit(1).firstOrNull() == null

                // Check & atomically redeem invite code BEFORE duplicate-username check (L-3, H-6).
                // If duplicate-username throws 409 below, the transaction rolls back the redemption.
                if (!isFirstUser && requireInviteCode) {
                    val code = req.inviteCode?.trim().orEmpty()
                    if (code.isBlank()) {
                        throw AuthException(403, "Invite code is required for registration")
                    }
                    val conn = (this as JdbcTransaction).connection.connection as Connection
                    val affected = conn.prepareStatement(
                        """
                        UPDATE invite_codes
                        SET used_count = used_count + 1
                        WHERE code = ?
                          AND used_count < max_uses
                          AND (expires_at IS NULL OR expires_at >= ?)
                        """.trimIndent(),
                    ).use { ps ->
                        ps.setString(1, code)
                        ps.setLong(2, now)
                        ps.executeUpdate()
                    }
                    if (affected != 1) {
                        throw AuthException(403, "Invalid, expired, or exhausted invite code")
                    }
                }

                val duplicate = UsersTable.selectAll()
                    .where { UsersTable.username eq username }
                    .firstOrNull()
                if (duplicate != null) {
                    throw AuthException(409, "Username already exists")
                }

                val assignedRole = if (isFirstUser) "ADMIN" else "USER"
                val id = UsersTable.insert {
                    it[UsersTable.username] = username
                    it[UsersTable.passwordHash] = hash
                    it[UsersTable.role] = assignedRole
                    it[UsersTable.quotaBytes] = defaultQuotaBytes
                    it[UsersTable.tokenVersion] = 0
                    it[UsersTable.createdAt] = now
                }[UsersTable.id]

                UserProfile(id = id, username = username, role = assignedRole, quotaBytes = defaultQuotaBytes) to 0
            }
        }

        invalidateUserAuthCache(profile.id)
        return AuthResponse(token = signToken(profile, tokenVersion), user = profile)
    }

    suspend fun login(req: LoginRequest): AuthResponse {
        val username = req.username.trim()
        val row = withContext(Dispatchers.IO) {
            transaction(db) {
                UsersTable.selectAll()
                    .where { UsersTable.username eq username }
                    .firstOrNull()
            }
        }

        val verified = withContext(Dispatchers.Default) {
            if (row == null) {
                BCrypt.verifyer().verify(req.password.toCharArray(), dummyBcryptHash)
                false
            } else {
                BCrypt.verifyer()
                    .verify(req.password.toCharArray(), row[UsersTable.passwordHash])
                    .verified
            }
        }

        if (row == null || !verified) {
            throw AuthException(401, "Invalid username or password")
        }
        // Check disabled only AFTER password verification to avoid account-state oracle (L-3).
        if (row[UsersTable.disabled]) {
            throw AuthException(403, "Account is disabled")
        }

        val profile = UserProfile(
            id = row[UsersTable.id],
            username = row[UsersTable.username],
            role = row[UsersTable.role],
            quotaBytes = row[UsersTable.quotaBytes],
        )
        val tokenVersion = row[UsersTable.tokenVersion]
        return AuthResponse(token = signToken(profile, tokenVersion), user = profile)
    }

    suspend fun changePassword(userId: Long, currentPassword: String, newPassword: String): AuthResponse {
        if (currentPassword.isBlank() || currentPassword.length > 128 || newPassword.isBlank() || newPassword.length !in 8..128) {
            throw AuthException(400, "Password length must be between 8 and 128 characters")
        }
        if (newPassword == currentPassword) {
            throw AuthException(400, "New password must be different from current password")
        }

        val row = withContext(Dispatchers.IO) {
            transaction(db) {
                UsersTable.selectAll()
                    .where { UsersTable.id eq userId }
                    .firstOrNull()
            }
        } ?: throw AuthException(401, "User not found")

        if (row[UsersTable.disabled]) {
            throw AuthException(403, "Account is disabled")
        }

        val currentHash = row[UsersTable.passwordHash]
        val verified = withContext(Dispatchers.Default) {
            BCrypt.verifyer()
                .verify(currentPassword.toCharArray(), currentHash)
                .verified
        }
        if (!verified) {
            throw AuthException(400, "Current password is incorrect")
        }

        val newHash = withContext(Dispatchers.Default) {
            BCrypt.withDefaults().hashToString(12, newPassword.toCharArray())
        }

        val (profile, newTokenVersion) = withContext(Dispatchers.IO) {
            transaction(db) {
                val conn = connection.connection as Connection
                val affected = conn.prepareStatement(
                    """
                    UPDATE users
                    SET password_hash = ?, token_version = token_version + 1
                    WHERE id = ? AND password_hash = ? AND disabled = ?
                    """.trimIndent(),
                ).use { ps ->
                    ps.setString(1, newHash)
                    ps.setLong(2, userId)
                    ps.setString(3, currentHash)
                    ps.setBoolean(4, false)
                    ps.executeUpdate()
                }
                if (affected != 1) {
                    val latest = UsersTable.selectAll()
                        .where { UsersTable.id eq userId }
                        .firstOrNull() ?: throw AuthException(401, "User not found")
                    if (latest[UsersTable.disabled]) {
                        throw AuthException(403, "Account is disabled")
                    }
                    throw AuthException(409, "Password was already updated; please retry")
                }
                val updatedRow = UsersTable.selectAll()
                    .where { UsersTable.id eq userId }
                    .firstOrNull() ?: throw AuthException(401, "User not found")
                val userProfile = UserProfile(
                    id = updatedRow[UsersTable.id],
                    username = updatedRow[UsersTable.username],
                    role = updatedRow[UsersTable.role],
                    quotaBytes = updatedRow[UsersTable.quotaBytes],
                )
                userProfile to updatedRow[UsersTable.tokenVersion]
            }
        }

        invalidateUserAuthCache(userId)
        return AuthResponse(token = signToken(profile, newTokenVersion), user = profile)
    }

    /**
     * Revokes all active session JWTs for [userId] by incrementing `token_version`.
     * Personal API keys are intentionally independent of `token_version`; use
     * [revokeAllKeysForUser] (or [setUserDisabled] to block both) on account compromise.
     */
    suspend fun revokeUserTokens(userId: Long) {
        withContext(Dispatchers.IO) {
            transaction(db) {
                val conn = connection.connection as Connection
                conn.prepareStatement(
                    "UPDATE users SET token_version = token_version + 1 WHERE id = ?",
                ).use { ps ->
                    ps.setLong(1, userId)
                    ps.executeUpdate()
                }
            }
        }
        invalidateUserAuthCache(userId)
    }

    /**
     * Revokes all active personal API keys belonging to [userId] in a single DB transaction.
     * Returns the number of keys revoked.
     */
    suspend fun revokeAllKeysForUser(userId: Long): Int {
        val repo = apiKeyRepo ?: return 0
        return withContext(Dispatchers.IO) {
            repo.revokeAllKeysForUser(userId)
        }
    }

    /**
     * Updates the disabled flag for [userId] and immediately invalidates the auth state cache
     * so both session JWTs and personal API keys are blocked without waiting for cache expiry.
     */
    suspend fun setUserDisabled(userId: Long, disabled: Boolean) {
        withContext(Dispatchers.IO) {
            transaction(db) {
                UsersTable.update({ UsersTable.id eq userId }) {
                    it[UsersTable.disabled] = disabled
                }
            }
        }
        invalidateUserAuthCache(userId)
    }

    suspend fun createInviteCode(admin: AuthPrincipal, req: CreateInviteRequest): InviteCodeDto {
        if (!admin.isAdmin) throw AuthException(403, "Admin role required")
        val maxUses = req.maxUses.coerceIn(1, 1000)
        val raw = ByteArray(12)
        rng.nextBytes(raw)
        val code = Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
        val expiresAt = if (req.ttlHours > 0) System.currentTimeMillis() + req.ttlHours * 3600_000L else null

        withContext(Dispatchers.IO) {
            transaction(db) {
                InviteCodesTable.insert {
                    it[InviteCodesTable.code] = code
                    it[InviteCodesTable.maxUses] = maxUses
                    it[InviteCodesTable.usedCount] = 0
                    it[InviteCodesTable.expiresAt] = expiresAt
                    it[InviteCodesTable.createdBy] = admin.userId
                }
            }
        }
        return InviteCodeDto(code = code, maxUses = maxUses, usedCount = 0, expiresAt = expiresAt)
    }

    suspend fun listInviteCodes(admin: AuthPrincipal): List<InviteCodeDto> {
        if (!admin.isAdmin) throw AuthException(403, "Admin role required")
        return withContext(Dispatchers.IO) {
            transaction(db) {
                InviteCodesTable.selectAll().map {
                    InviteCodeDto(
                        code = it[InviteCodesTable.code],
                        maxUses = it[InviteCodesTable.maxUses],
                        usedCount = it[InviteCodesTable.usedCount],
                        expiresAt = it[InviteCodesTable.expiresAt],
                    )
                }
            }
        }
    }

    suspend fun deleteInviteCode(admin: AuthPrincipal, code: String): Boolean {
        if (!admin.isAdmin) throw AuthException(403, "Admin role required")
        val trimmed = code.trim()
        if (trimmed.isEmpty()) throw AuthException(400, "Invalid invite code")
        return withContext(Dispatchers.IO) {
            transaction(db) {
                InviteCodesTable.deleteWhere { InviteCodesTable.code eq trimmed } > 0
            }
        }
    }

    fun verifyToken(bearerToken: String): AuthPrincipal? {
        val parts = bearerToken.split('.')
        if (parts.size != 2) return null
        val payloadB64 = parts[0]
        val sigBytes = runCatching { Base64.getUrlDecoder().decode(parts[1]) }.getOrNull() ?: return null
        val expectedSig = hmacSha256(payloadB64.toByteArray(Charsets.UTF_8))
        if (!MessageDigest.isEqual(sigBytes, expectedSig)) return null

        val payload = runCatching {
            String(Base64.getUrlDecoder().decode(payloadB64), Charsets.UTF_8)
        }.getOrNull() ?: return null

        val fields = payload.split('|')
        if (fields.size != 5) return null
        val userId = fields[0].toLongOrNull() ?: return null
        val username = fields[1]
        val role = fields[2]
        val exp = fields[3].toLongOrNull() ?: return null
        val tokenVersion = fields[4].toIntOrNull() ?: return null
        if (tokenVersion < 0) return null
        if (exp < System.currentTimeMillis() / 1000L) return null

        return AuthPrincipal(userId = userId, username = username, role = role, tokenVersion = tokenVersion)
    }

    suspend fun authenticateToken(bearerToken: String): AuthPrincipal {
        if (bearerToken.startsWith(ApiKeyRepository.API_KEY_PREFIX)) {
            val repo = apiKeyRepo ?: throw AuthException(401, "API key authentication is not enabled")
            val keyRecord = withContext(Dispatchers.IO) {
                repo.verifyKey(bearerToken, touchLastUsed = true)
            } ?: throw AuthException(401, "Invalid, revoked, or expired API key")
            val state = loadUserAuthState(keyRecord.userId) ?: throw AuthException(401, "User not found")
            if (state.disabled) {
                throw AuthException(403, "Account is disabled")
            }
            // API keys never inherit ADMIN privileges, even when owned by an ADMIN account.
            return AuthPrincipal(
                userId = state.userId,
                username = state.username,
                role = "USER",
                tokenVersion = state.tokenVersion,
                isApiKey = true,
                apiKeyScopes = keyRecord.scopes.map { it.lowercase() }.toSet(),
            )
        }
        val parsed = verifyToken(bearerToken) ?: throw AuthException(401, "Invalid or expired token")
        val state = loadUserAuthState(parsed.userId) ?: throw AuthException(401, "User not found")
        if (state.disabled) {
            throw AuthException(403, "Account is disabled")
        }
        if (state.tokenVersion != parsed.tokenVersion) {
            throw AuthException(401, "Token has been revoked")
        }
        return AuthPrincipal(
            userId = state.userId,
            username = state.username,
            role = state.role,
            tokenVersion = state.tokenVersion,
        )
    }

    private suspend fun loadUserAuthState(userId: Long): CachedUserAuthState? {
        userStateCache.getIfPresent(userId)?.let { return it.orElse(null) }
        val loaded = withContext(Dispatchers.IO) {
            transaction(db) {
                UsersTable.selectAll()
                    .where { UsersTable.id eq userId }
                    .firstOrNull()
                    ?.let { row ->
                        CachedUserAuthState(
                            userId = row[UsersTable.id],
                            username = row[UsersTable.username],
                            role = row[UsersTable.role],
                            disabled = row[UsersTable.disabled],
                            tokenVersion = row[UsersTable.tokenVersion],
                            quotaBytes = row[UsersTable.quotaBytes],
                        )
                    }
            }
        }
        userStateCache.put(userId, Optional.ofNullable(loaded))
        return loaded
    }

    private fun signToken(user: UserProfile, tokenVersion: Int): String {
        val exp = (System.currentTimeMillis() / 1000L) + tokenTtlSeconds
        val payload = "${user.id}|${user.username}|${user.role}|$exp|$tokenVersion"
        val payloadB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray(Charsets.UTF_8))
        val sigB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(hmacSha256(payloadB64.toByteArray(Charsets.UTF_8)))
        return "$payloadB64.$sigB64"
    }

    private fun hmacSha256(data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(data)
    }
}
