package com.onlinereader.api

import at.favre.lib.crypto.bcrypt.BCrypt
import com.onlinereader.db.InviteCodesTable
import com.onlinereader.db.UsersTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class AuthException(val statusCode: Int, message: String) : RuntimeException(message)

data class AuthPrincipal(
    val userId: Long,
    val username: String,
    val role: String,
) {
    val isAdmin: Boolean get() = role == "ADMIN"
}

class AuthService(
    private val db: Database,
    private val secret: String,
    private val tokenTtlSeconds: Long,
    private val requireInviteCode: Boolean,
    private val defaultQuotaBytes: Long = 200L * 1024 * 1024,
) {
    private val rng = SecureRandom()

    fun register(req: RegisterRequest): AuthResponse {
        val username = req.username.trim()
        if (!Regex("^[a-zA-Z0-9_\\-]{3,32}$").matches(username)) {
            throw AuthException(400, "Username must be 3-32 characters (letters, digits, _, -)")
        }
        if (req.password.length < 8 || req.password.length > 128) {
            throw AuthException(400, "Password length must be between 8 and 128 characters")
        }

        val hash = BCrypt.withDefaults().hashToString(12, req.password.toCharArray())
        val now = System.currentTimeMillis()

        val profile = transaction(db) {
            val existingUserCount = UsersTable.selectAll().count()
            val isFirstUser = existingUserCount == 0L

            val duplicate = UsersTable.selectAll()
                .where { UsersTable.username eq username }
                .firstOrNull()
            if (duplicate != null) {
                throw AuthException(409, "Username already exists")
            }

            if (!isFirstUser && requireInviteCode) {
                val code = req.inviteCode?.trim().orEmpty()
                if (code.isBlank()) {
                    throw AuthException(403, "Invite code is required for registration")
                }
                val invite = InviteCodesTable.selectAll()
                    .where { InviteCodesTable.code eq code }
                    .firstOrNull()
                    ?: throw AuthException(403, "Invalid invite code")

                val expiresAt = invite[InviteCodesTable.expiresAt]
                if (expiresAt != null && expiresAt < now) {
                    throw AuthException(403, "Invite code has expired")
                }
                val used = invite[InviteCodesTable.usedCount]
                val maxUses = invite[InviteCodesTable.maxUses]
                if (used >= maxUses) {
                    throw AuthException(403, "Invite code has reached its usage limit")
                }
                InviteCodesTable.update({ InviteCodesTable.code eq code }) {
                    it[usedCount] = used + 1
                }
            }

            val assignedRole = if (isFirstUser) "ADMIN" else "USER"
            val id = UsersTable.insert {
                it[UsersTable.username] = username
                it[UsersTable.passwordHash] = hash
                it[UsersTable.role] = assignedRole
                it[UsersTable.quotaBytes] = defaultQuotaBytes
                it[UsersTable.createdAt] = now
            }[UsersTable.id]

            UserProfile(id = id, username = username, role = assignedRole, quotaBytes = defaultQuotaBytes)
        }

        return AuthResponse(token = signToken(profile), user = profile)
    }

    fun login(req: LoginRequest): AuthResponse {
        val username = req.username.trim()
        val row = transaction(db) {
            UsersTable.selectAll()
                .where { UsersTable.username eq username }
                .firstOrNull()
        } ?: throw AuthException(401, "Invalid username or password")

        if (row[UsersTable.disabled]) {
            throw AuthException(403, "Account is disabled")
        }

        val verified = BCrypt.verifyer()
            .verify(req.password.toCharArray(), row[UsersTable.passwordHash])
            .verified
        if (!verified) {
            throw AuthException(401, "Invalid username or password")
        }

        val profile = UserProfile(
            id = row[UsersTable.id],
            username = row[UsersTable.username],
            role = row[UsersTable.role],
            quotaBytes = row[UsersTable.quotaBytes],
        )
        return AuthResponse(token = signToken(profile), user = profile)
    }

    fun createInviteCode(admin: AuthPrincipal, req: CreateInviteRequest): InviteCodeDto {
        if (!admin.isAdmin) throw AuthException(403, "Admin role required")
        val maxUses = req.maxUses.coerceIn(1, 1000)
        val raw = ByteArray(12)
        rng.nextBytes(raw)
        val code = Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
        val expiresAt = if (req.ttlHours > 0) System.currentTimeMillis() + req.ttlHours * 3600_000L else null

        transaction(db) {
            InviteCodesTable.insert {
                it[InviteCodesTable.code] = code
                it[InviteCodesTable.maxUses] = maxUses
                it[InviteCodesTable.usedCount] = 0
                it[InviteCodesTable.expiresAt] = expiresAt
                it[InviteCodesTable.createdBy] = admin.userId
            }
        }
        return InviteCodeDto(code = code, maxUses = maxUses, usedCount = 0, expiresAt = expiresAt)
    }

    fun listInviteCodes(admin: AuthPrincipal): List<InviteCodeDto> {
        if (!admin.isAdmin) throw AuthException(403, "Admin role required")
        return transaction(db) {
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

    fun deleteInviteCode(admin: AuthPrincipal, code: String): Boolean {
        if (!admin.isAdmin) throw AuthException(403, "Admin role required")
        val trimmed = code.trim()
        if (trimmed.isEmpty()) throw AuthException(400, "Invalid invite code")
        return transaction(db) {
            InviteCodesTable.deleteWhere { InviteCodesTable.code eq trimmed } > 0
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
        if (fields.size != 4) return null
        val userId = fields[0].toLongOrNull() ?: return null
        val username = fields[1]
        val role = fields[2]
        val exp = fields[3].toLongOrNull() ?: return null
        if (exp < System.currentTimeMillis() / 1000L) return null

        return AuthPrincipal(userId = userId, username = username, role = role)
    }

    private fun signToken(user: UserProfile): String {
        val exp = (System.currentTimeMillis() / 1000L) + tokenTtlSeconds
        val payload = "${user.id}|${user.username}|${user.role}|$exp"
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
