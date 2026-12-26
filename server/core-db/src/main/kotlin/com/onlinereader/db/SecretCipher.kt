package com.onlinereader.db

import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

open class SecretCipherException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

class SecretKeyConfigurationException(message: String, cause: Throwable? = null) :
    SecretCipherException(message, cause)

class SecretDecryptionException(message: String, cause: Throwable? = null) :
    SecretCipherException(message, cause)

/**
 * AEAD AES-256-GCM secret box using JDK `javax.crypto` with per-write random 96-bit IVs,
 * 128-bit authentication tags, versioned envelopes (`v1:<b64iv>:<b64ct>`), and optional AAD binding.
 *
 * Thread-safe: each operation instantiates its own [Cipher] and never logs keys or plaintext.
 */
class SecretCipher private constructor(keyBytes: ByteArray) {
    private val secretKey: SecretKeySpec = SecretKeySpec(keyBytes.copyOf(), ALGORITHM)
    private val secureRandom: SecureRandom = SecureRandom()

    fun encrypt(plaintext: String, aad: ByteArray = EMPTY_AAD): String {
        val iv = ByteArray(IV_BYTES)
        secureRandom.nextBytes(iv)
        val plaintextBytes = plaintext.toByteArray(Charsets.UTF_8)
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(TAG_BITS, iv))
            if (aad.isNotEmpty()) {
                cipher.updateAAD(aad)
            }
            val ciphertext = cipher.doFinal(plaintextBytes)
            val encoder = Base64.getEncoder()
            "$ENVELOPE_VERSION:${encoder.encodeToString(iv)}:${encoder.encodeToString(ciphertext)}"
        } catch (ex: GeneralSecurityException) {
            throw SecretCipherException("Failed to encrypt secret value.", ex)
        } finally {
            plaintextBytes.fill(0)
        }
    }

    fun encrypt(plaintext: String, aad: String): String =
        encrypt(plaintext, aad.toByteArray(Charsets.UTF_8))

    fun decrypt(envelope: String, aad: ByteArray = EMPTY_AAD): String {
        val parts = envelope.split(':')
        if (parts.size != 3) {
            throw SecretDecryptionException("Malformed encrypted secret envelope.")
        }
        val version = parts[0]
        if (version != ENVELOPE_VERSION) {
            throw SecretDecryptionException("Unsupported encrypted secret envelope version.")
        }

        val iv: ByteArray
        val ciphertext: ByteArray
        try {
            val decoder = Base64.getDecoder()
            iv = decoder.decode(parts[1])
            ciphertext = decoder.decode(parts[2])
        } catch (ex: IllegalArgumentException) {
            throw SecretDecryptionException("Malformed Base64 payload in encrypted secret envelope.", ex)
        }

        if (iv.size != IV_BYTES) {
            throw SecretDecryptionException("Invalid IV length in encrypted secret envelope.")
        }
        if (ciphertext.size < TAG_BYTES) {
            throw SecretDecryptionException("Encrypted secret ciphertext is truncated.")
        }

        var plaintextBytes: ByteArray? = null
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(TAG_BITS, iv))
            if (aad.isNotEmpty()) {
                cipher.updateAAD(aad)
            }
            plaintextBytes = cipher.doFinal(ciphertext)
            String(plaintextBytes, Charsets.UTF_8)
        } catch (ex: AEADBadTagException) {
            throw SecretDecryptionException("Encrypted secret failed authentication (wrong key, tampered data, or AAD mismatch).", ex)
        } catch (ex: GeneralSecurityException) {
            throw SecretDecryptionException("Failed to decrypt secret value.", ex)
        } finally {
            plaintextBytes?.fill(0)
        }
    }

    fun decrypt(envelope: String, aad: String): String =
        decrypt(envelope, aad.toByteArray(Charsets.UTF_8))

    override fun toString(): String = "SecretCipher(version=$ENVELOPE_VERSION, algorithm=$TRANSFORMATION)"

    companion object {
        const val ALGORITHM: String = "AES"
        const val TRANSFORMATION: String = "AES/GCM/NoPadding"
        const val KEY_BYTES: Int = 32
        const val IV_BYTES: Int = 12
        const val TAG_BITS: Int = 128
        const val TAG_BYTES: Int = TAG_BITS / 8
        const val ENVELOPE_VERSION: String = "v1"
        const val ENV_VAR_NAME: String = "SOURCE_STATE_ENC_KEY"
        const val AUTH_SECRET_ENV_VAR: String = "AUTH_SECRET"

        private const val MIN_DISTINCT_KEY_BYTES: Int = 8
        private val EMPTY_AAD: ByteArray = ByteArray(0)
        private val HEX_KEY_REGEX = Regex("^[0-9a-fA-F]{64}$")
        private val STD_BASE64_KEY_REGEX = Regex("^[A-Za-z0-9+/]{43}=?$")
        private val URL_BASE64_KEY_REGEX = Regex("^[A-Za-z0-9_-]{43}=?$")

        private val KNOWN_PLACEHOLDER_EXACT = setOf(
            "secret",
            "password",
            "changeme",
            "todo",
            "key",
            "enc-key",
            "encryption-key",
            "change-me-please",
            "change-me-to-a-long-random-secret-in-production",
            "replace-with-a-random-32-byte-key",
            "replace-with-a-random-32-char-secret",
            "replace-with-a-random-secret",
        )

        private val KNOWN_PLACEHOLDER_PREFIXES = listOf(
            "change-me",
            "changeme",
            "change_me",
            "replace-with",
            "replace_with",
            "your-secret",
            "your_secret",
            "your-key",
            "your_key",
            "example-secret",
            "example_secret",
            "example-key",
            "example_key",
            "default-secret",
            "default_secret",
            "default-key",
            "default_key",
            "placeholder",
            "dev-secret",
            "dev_secret",
            "dev-key",
            "dev_key",
            "test-key",
            "test_key",
            "secret-key",
            "secret_key",
            "<",
        )

        fun buildStateAad(userId: Long, sourceId: Long, field: String): String {
            require(field.isNotBlank()) { "AAD field name must not be blank." }
            return "$userId:$sourceId:$field"
        }

        fun isEncryptedEnvelope(value: String): Boolean {
            val parts = value.split(':')
            return parts.size == 3 && parts[0] == ENVELOPE_VERSION && parts[1].isNotEmpty() && parts[2].isNotEmpty()
        }

        fun generateKeyBase64(): String {
            val key = ByteArray(KEY_BYTES)
            SecureRandom().nextBytes(key)
            return try {
                Base64.getEncoder().encodeToString(key)
            } finally {
                key.fill(0)
            }
        }

        fun fromKeyBytes(keyBytes: ByteArray): SecretCipher {
            if (keyBytes.size != KEY_BYTES) {
                throw SecretKeyConfigurationException(
                    "$ENV_VAR_NAME must decode to exactly $KEY_BYTES bytes (got ${keyBytes.size}).",
                )
            }
            validateKeyEntropy(keyBytes)
            val copy = keyBytes.copyOf()
            return try {
                SecretCipher(copy)
            } finally {
                copy.fill(0)
            }
        }

        fun fromEncodedKey(encodedKey: String, authSecret: String? = null): SecretCipher {
            val trimmed = encodedKey.trim()
            if (trimmed.isEmpty()) {
                throw SecretKeyConfigurationException(
                    "$ENV_VAR_NAME is not configured; provide a $KEY_BYTES-byte Base64 or 64-hex key " +
                        "(e.g. `openssl rand -base64 32`).",
                )
            }
            if (isPlaceholderValue(trimmed)) {
                throw SecretKeyConfigurationException(
                    "$ENV_VAR_NAME must not use a placeholder value; provide a dedicated random $KEY_BYTES-byte key.",
                )
            }
            if (trimmed.any { it.isWhitespace() }) {
                throw SecretKeyConfigurationException(
                    "$ENV_VAR_NAME must not contain embedded whitespace.",
                )
            }

            val trimmedAuthSecret = authSecret?.trim().orEmpty()
            if (trimmedAuthSecret.isNotEmpty() &&
                constantTimeEquals(trimmed.toByteArray(Charsets.UTF_8), trimmedAuthSecret.toByteArray(Charsets.UTF_8))
            ) {
                throw SecretKeyConfigurationException(
                    "$ENV_VAR_NAME must be distinct from $AUTH_SECRET_ENV_VAR.",
                )
            }

            val keyBytes = decodeStrictKey(trimmed)
            try {
                if (trimmedAuthSecret.isNotEmpty() && matchesAuthSecretBytes(keyBytes, trimmedAuthSecret)) {
                    throw SecretKeyConfigurationException(
                        "$ENV_VAR_NAME must be distinct from $AUTH_SECRET_ENV_VAR.",
                    )
                }
                validateKeyEntropy(keyBytes)
                return SecretCipher(keyBytes)
            } finally {
                keyBytes.fill(0)
            }
        }

        fun fromEnv(env: Map<String, String> = System.getenv()): SecretCipher {
            val rawKey = env[ENV_VAR_NAME].orEmpty()
            return fromEncodedKey(rawKey, authSecret = env[AUTH_SECRET_ENV_VAR])
        }

        /**
         * Returns `null` only when [ENV_VAR_NAME] is absent or blank.
         * If the variable is set to a weak, placeholder, malformed, or reused key, this still throws
         * [SecretKeyConfigurationException] so misconfigurations fail fast.
         */
        fun fromEnvOrNull(env: Map<String, String> = System.getenv()): SecretCipher? {
            val rawKey = env[ENV_VAR_NAME]?.trim().orEmpty()
            if (rawKey.isEmpty()) return null
            return fromEncodedKey(rawKey, authSecret = env[AUTH_SECRET_ENV_VAR])
        }

        private fun isPlaceholderValue(value: String): Boolean {
            val lower = value.lowercase()
            if (lower in KNOWN_PLACEHOLDER_EXACT) return true
            if (KNOWN_PLACEHOLDER_PREFIXES.any { lower.startsWith(it) }) return true
            return false
        }

        private fun decodeStrictKey(value: String): ByteArray {
            if (HEX_KEY_REGEX.matches(value)) {
                return decodeHex(value)
            }

            val isUrlSafe = URL_BASE64_KEY_REGEX.matches(value)
            val isStandard = STD_BASE64_KEY_REGEX.matches(value)
            if (isUrlSafe || isStandard) {
                val useUrl = isUrlSafe && (value.contains('-') || value.contains('_'))
                val decoded = try {
                    if (useUrl) {
                        Base64.getUrlDecoder().decode(value)
                    } else {
                        Base64.getDecoder().decode(value)
                    }
                } catch (ex: IllegalArgumentException) {
                    throw SecretKeyConfigurationException(
                        "$ENV_VAR_NAME is not valid Base64 or 64-character hex.",
                        ex,
                    )
                }
                if (decoded.size != KEY_BYTES) {
                    decoded.fill(0)
                    throw SecretKeyConfigurationException(
                        "$ENV_VAR_NAME must decode to exactly $KEY_BYTES bytes.",
                    )
                }
                val canonical = if (useUrl) {
                    if (value.endsWith('=')) {
                        Base64.getUrlEncoder().encodeToString(decoded)
                    } else {
                        Base64.getUrlEncoder().withoutPadding().encodeToString(decoded)
                    }
                } else {
                    if (value.endsWith('=')) {
                        Base64.getEncoder().encodeToString(decoded)
                    } else {
                        Base64.getEncoder().withoutPadding().encodeToString(decoded)
                    }
                }
                if (canonical != value) {
                    decoded.fill(0)
                    throw SecretKeyConfigurationException(
                        "$ENV_VAR_NAME contains non-canonical Base64 padding bits.",
                    )
                }
                return decoded
            }

            throw SecretKeyConfigurationException(
                "$ENV_VAR_NAME must be a dedicated $KEY_BYTES-byte key encoded as 64 hex chars or Base64 " +
                    "(e.g. `openssl rand -base64 32`).",
            )
        }

        private fun validateKeyEntropy(keyBytes: ByteArray) {
            val distinctCount = keyBytes.toSet().size
            if (distinctCount < MIN_DISTINCT_KEY_BYTES) {
                throw SecretKeyConfigurationException(
                    "$ENV_VAR_NAME has insufficient entropy; generate a random $KEY_BYTES-byte key.",
                )
            }
            if (keyBytes.copyOfRange(0, KEY_BYTES / 2).contentEquals(keyBytes.copyOfRange(KEY_BYTES / 2, KEY_BYTES))) {
                throw SecretKeyConfigurationException(
                    "$ENV_VAR_NAME must not repeat a shorter byte pattern; generate a random $KEY_BYTES-byte key.",
                )
            }
            val firstStride = (keyBytes[1].toInt() - keyBytes[0].toInt()) and 0xFF
            var constantStride = true
            for (i in 2 until keyBytes.size) {
                if (((keyBytes[i].toInt() - keyBytes[i - 1].toInt()) and 0xFF) != firstStride) {
                    constantStride = false
                    break
                }
            }
            if (constantStride) {
                throw SecretKeyConfigurationException(
                    "$ENV_VAR_NAME must not be a sequential byte pattern; generate a random $KEY_BYTES-byte key.",
                )
            }
        }

        private fun matchesAuthSecretBytes(keyBytes: ByteArray, authSecret: String): Boolean {
            val authUtf8 = authSecret.toByteArray(Charsets.UTF_8)
            if (authUtf8.size == KEY_BYTES && constantTimeEquals(keyBytes, authUtf8)) {
                return true
            }
            val decodedAuth = tryDecodeKeyQuietly(authSecret) ?: return false
            return try {
                constantTimeEquals(keyBytes, decodedAuth)
            } finally {
                decodedAuth.fill(0)
            }
        }

        private fun tryDecodeKeyQuietly(value: String): ByteArray? =
            try {
                if (HEX_KEY_REGEX.matches(value)) {
                    decodeHex(value)
                } else if (STD_BASE64_KEY_REGEX.matches(value)) {
                    Base64.getDecoder().decode(value).takeIf { it.size == KEY_BYTES }
                } else if (URL_BASE64_KEY_REGEX.matches(value)) {
                    Base64.getUrlDecoder().decode(value).takeIf { it.size == KEY_BYTES }
                } else {
                    null
                }
            } catch (_: IllegalArgumentException) {
                null
            }

        private fun decodeHex(hex: String): ByteArray {
            val out = ByteArray(hex.length / 2)
            for (i in out.indices) {
                val hi = hex[i * 2].digitToInt(16)
                val lo = hex[i * 2 + 1].digitToInt(16)
                out[i] = ((hi shl 4) or lo).toByte()
            }
            return out
        }

        private fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean =
            MessageDigest.isEqual(a, b)
    }
}
