package com.onlinereader.db

import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

data class ApiKeyRecord(
    val id: Long,
    val userId: Long,
    val name: String,
    val keyPrefix: String,
    val scopes: List<String>,
    val lastUsedAt: Long?,
    val expiresAt: Long?,
    val revoked: Boolean,
    val createdAt: Long,
)

data class CreatedApiKey(
    val key: ApiKeyRecord,
    val plaintextKey: String,
) {
    override fun toString(): String = "CreatedApiKey(key=$key, plaintextKey=[REDACTED])"
}

/**
 * Manages scoped personal API keys backed by [ApiKeysTable].
 *
 * Only a lowercase SHA-256 hex hash and a short display prefix (`or_live_xxxx`) are persisted.
 * Plaintext keys (`or_live_<32 random bytes base64url>`) are returned once from [createKey].
 */
class ApiKeyRepository(
    private val database: Database,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val secureRandom = SecureRandom()

    fun createKey(
        userId: Long,
        name: String,
        scopes: Collection<String>,
        expiresAt: Long? = null,
    ): CreatedApiKey {
        val cleanName = name.trim()
        require(cleanName.isNotEmpty() && cleanName.length <= MAX_NAME_LENGTH) {
            "API key name must be between 1 and $MAX_NAME_LENGTH characters."
        }
        val normalizedScopes = normalizeScopes(scopes)
        val serializedScopes = normalizedScopes.joinToString(",")
        require(serializedScopes.length <= MAX_SCOPES_LENGTH) {
            "Serialized API key scopes exceed $MAX_SCOPES_LENGTH characters."
        }

        val now = clock()
        require(expiresAt == null || expiresAt > now) {
            "API key expiresAt must be in the future."
        }

        val randomBytes = ByteArray(RANDOM_BYTES_LENGTH)
        secureRandom.nextBytes(randomBytes)
        val secretPart = try {
            Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes)
        } finally {
            randomBytes.fill(0)
        }

        val plaintextKey = API_KEY_PREFIX + secretPart
        val keyPrefix = API_KEY_PREFIX + secretPart.take(DISPLAY_PREFIX_RANDOM_CHARS)
        val keyHash = hashKey(plaintextKey)

        val insertedId = transaction(database) {
            ApiKeysTable.insert {
                it[ApiKeysTable.userId] = userId
                it[ApiKeysTable.name] = cleanName
                it[ApiKeysTable.keyPrefix] = keyPrefix
                it[ApiKeysTable.keyHash] = keyHash
                it[ApiKeysTable.scopes] = serializedScopes
                it[ApiKeysTable.lastUsedAt] = null
                it[ApiKeysTable.expiresAt] = expiresAt
                it[ApiKeysTable.revoked] = false
                it[ApiKeysTable.createdAt] = now
            }[ApiKeysTable.id]
        }

        val record = ApiKeyRecord(
            id = insertedId,
            userId = userId,
            name = cleanName,
            keyPrefix = keyPrefix,
            scopes = normalizedScopes,
            lastUsedAt = null,
            expiresAt = expiresAt,
            revoked = false,
            createdAt = now,
        )
        return CreatedApiKey(key = record, plaintextKey = plaintextKey)
    }

    /**
     * Verifies [rawKey] using constant-time SHA-256 digest comparison.
     *
     * Returns the active [ApiKeyRecord] (without checking `users.disabled`; callers should enforce
     * user status policy) or `null` if unknown, malformed, revoked, or expired.
     *
     * When [touchLastUsed] is true, `last_used_at` is updated only if it is currently `null` or at
     * least [touchMinIntervalMs] milliseconds have elapsed since the stored timestamp, avoiding
     * unnecessary SQLite write-lock contention on frequent API-key reads.
     */
    fun verifyKey(
        rawKey: String,
        touchLastUsed: Boolean = true,
        touchMinIntervalMs: Long = DEFAULT_TOUCH_MIN_INTERVAL_MS,
    ): ApiKeyRecord? {
        require(touchMinIntervalMs >= 0L) {
            "touchMinIntervalMs must be non-negative."
        }
        if (rawKey.isEmpty() || rawKey.length > MAX_PLAINTEXT_KEY_LENGTH || !rawKey.startsWith(API_KEY_PREFIX)) {
            return null
        }

        val computedHashBytes = sha256Bytes(rawKey)
        val computedHashHex = toHex(computedHashBytes)
        val now = clock()

        return transaction(database) {
            val row = ApiKeysTable
                .selectAll()
                .where { ApiKeysTable.keyHash eq computedHashHex }
                .singleOrNull()

            val storedHashBytes = row?.get(ApiKeysTable.keyHash)?.let(::hexToBytesOrNull) ?: DUMMY_HASH_BYTES
            val hashMatches = MessageDigest.isEqual(computedHashBytes, storedHashBytes)
            if (row == null || !hashMatches) {
                return@transaction null
            }

            if (row[ApiKeysTable.revoked]) {
                return@transaction null
            }
            val expiresAt = row[ApiKeysTable.expiresAt]
            if (expiresAt != null && expiresAt <= now) {
                return@transaction null
            }

            val recordId = row[ApiKeysTable.id]
            val existingLastUsedAt = row[ApiKeysTable.lastUsedAt]
            val shouldTouch = touchLastUsed && (
                existingLastUsedAt == null || now - existingLastUsedAt >= touchMinIntervalMs
                )
            val finalLastUsedAt = if (shouldTouch) {
                val updated = ApiKeysTable.update({
                    (ApiKeysTable.id eq recordId) and (ApiKeysTable.revoked eq false)
                }) {
                    it[lastUsedAt] = now
                }
                if (updated == 0) {
                    return@transaction null
                }
                now
            } else {
                existingLastUsedAt
            }

            toRecord(row, overrideLastUsedAt = finalLastUsedAt)
        }
    }

    fun listKeys(userId: Long): List<ApiKeyRecord> =
        transaction(database) {
            ApiKeysTable
                .selectAll()
                .where { ApiKeysTable.userId eq userId }
                .orderBy(ApiKeysTable.createdAt to SortOrder.DESC, ApiKeysTable.id to SortOrder.DESC)
                .map { toRecord(it) }
        }

    fun revokeKey(userId: Long, keyId: Long): Boolean =
        transaction(database) {
            ApiKeysTable.update({
                (ApiKeysTable.id eq keyId) and
                    (ApiKeysTable.userId eq userId) and
                    (ApiKeysTable.revoked eq false)
            }) {
                it[revoked] = true
            } > 0
        }

    /**
     * Revokes all currently active API keys belonging to [userId] in a single transaction.
     *
     * Returns the number of keys transitioned from active to revoked.
     */
    fun revokeAllKeysForUser(userId: Long): Int =
        transaction(database) {
            ApiKeysTable.update({
                (ApiKeysTable.userId eq userId) and (ApiKeysTable.revoked eq false)
            }) {
                it[revoked] = true
            }
        }

    private fun toRecord(row: ResultRow, overrideLastUsedAt: Long? = row[ApiKeysTable.lastUsedAt]): ApiKeyRecord =
        ApiKeyRecord(
            id = row[ApiKeysTable.id],
            userId = row[ApiKeysTable.userId],
            name = row[ApiKeysTable.name],
            keyPrefix = row[ApiKeysTable.keyPrefix],
            scopes = row[ApiKeysTable.scopes]
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() },
            lastUsedAt = overrideLastUsedAt,
            expiresAt = row[ApiKeysTable.expiresAt],
            revoked = row[ApiKeysTable.revoked],
            createdAt = row[ApiKeysTable.createdAt],
        )

    private fun normalizeScopes(scopes: Collection<String>): List<String> {
        val normalized = LinkedHashSet<String>()
        for (raw in scopes) {
            val cleaned = raw.trim().lowercase()
            if (cleaned.isEmpty()) continue
            require(SCOPE_REGEX.matches(cleaned)) {
                "Invalid API key scope format."
            }
            normalized.add(cleaned)
        }
        require(normalized.isNotEmpty()) {
            "API key must grant at least one scope."
        }
        return normalized.toList()
    }

    companion object {
        const val API_KEY_PREFIX: String = "or_live_"
        const val RANDOM_BYTES_LENGTH: Int = 32
        const val DISPLAY_PREFIX_RANDOM_CHARS: Int = 4
        const val MAX_NAME_LENGTH: Int = 128
        const val MAX_SCOPES_LENGTH: Int = 512
        const val DEFAULT_TOUCH_MIN_INTERVAL_MS: Long = 60_000L

        private const val SHA256_BYTES_LENGTH: Int = 32
        private const val MAX_PLAINTEXT_KEY_LENGTH: Int = 256
        private val DUMMY_HASH_BYTES: ByteArray = ByteArray(SHA256_BYTES_LENGTH)
        private val SCOPE_REGEX = Regex("^[a-z0-9:._-]+$")
        private val HEX_CHARS = "0123456789abcdef".toCharArray()

        fun hashKey(rawKey: String): String = toHex(sha256Bytes(rawKey))

        private fun sha256Bytes(input: String): ByteArray =
            MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))

        private fun toHex(bytes: ByteArray): String {
            val out = CharArray(bytes.size * 2)
            for (i in bytes.indices) {
                val v = bytes[i].toInt() and 0xFF
                out[i * 2] = HEX_CHARS[v ushr 4]
                out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
            }
            return String(out)
        }

        private fun hexToBytesOrNull(hex: String): ByteArray? {
            if (hex.length != SHA256_BYTES_LENGTH * 2) return null
            val out = ByteArray(SHA256_BYTES_LENGTH)
            for (i in out.indices) {
                val hi = hex[i * 2].digitToIntOrNull(16) ?: return null
                val lo = hex[i * 2 + 1].digitToIntOrNull(16) ?: return null
                out[i] = ((hi shl 4) or lo).toByte()
            }
            return out
        }
    }
}
