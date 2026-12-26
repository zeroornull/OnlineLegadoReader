package com.onlinereader.db

import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SecretCipherTest {
    @Test
    fun `encrypts and decrypts with base64, url-safe base64, and hex keys`() {
        val rawKey = ByteArray(32) { i -> ((i * 37 + 19) xor (i shl 3)).toByte() }
        val stdB64 = Base64.getEncoder().encodeToString(rawKey)
        val urlB64Unpadded = Base64.getUrlEncoder().withoutPadding().encodeToString(rawKey)
        val hexLower = rawKey.joinToString("") { "%02x".format(it) }
        val hexUpper = hexLower.uppercase()

        val cipherStd = SecretCipher.fromEncodedKey(stdB64)
        val cipherUrl = SecretCipher.fromEncodedKey(urlB64Unpadded)
        val cipherHexLower = SecretCipher.fromEncodedKey(hexLower)
        val cipherHexUpper = SecretCipher.fromEncodedKey(hexUpper)

        val plaintext = """{"session":"abc=123; 中文=测试"}"""
        val aad = SecretCipher.buildStateAad(userId = 42L, sourceId = 7L, field = "cookies")
        val envelope = cipherStd.encrypt(plaintext, aad)

        assertTrue(SecretCipher.isEncryptedEnvelope(envelope))
        assertTrue(envelope.startsWith("v1:"))
        assertFalse(envelope.contains("abc=123"))
        assertEquals(plaintext, cipherStd.decrypt(envelope, aad))
        assertEquals(plaintext, cipherUrl.decrypt(envelope, aad))
        assertEquals(plaintext, cipherHexLower.decrypt(envelope, aad))
        assertEquals(plaintext, cipherHexUpper.decrypt(envelope, aad))
    }

    @Test
    fun `supports empty plaintext and empty aad`() {
        val cipher = SecretCipher.fromEncodedKey(SecretCipher.generateKeyBase64())
        val env = cipher.encrypt("")
        assertTrue(SecretCipher.isEncryptedEnvelope(env))
        assertEquals("", cipher.decrypt(env))
        assertFalse(cipher.toString().contains("=="))
    }

    @Test
    fun `uses a unique random IV on every encrypt call`() {
        val cipher = SecretCipher.fromEncodedKey(SecretCipher.generateKeyBase64())
        val plaintext = "sid=same-value"
        val aad = "1:2:cookies"

        val first = cipher.encrypt(plaintext, aad)
        val second = cipher.encrypt(plaintext, aad)

        assertNotEquals(first, second)
        assertNotEquals(first.split(':')[1], second.split(':')[1])
        assertEquals(plaintext, cipher.decrypt(first, aad))
        assertEquals(plaintext, cipher.decrypt(second, aad))
    }

    @Test
    fun `fails decryption with wrong key`() {
        val cipherA = SecretCipher.fromEncodedKey(SecretCipher.generateKeyBase64())
        val cipherB = SecretCipher.fromEncodedKey(SecretCipher.generateKeyBase64())

        val envelope = cipherA.encrypt("secret-cookie", "1:10:cookies")
        assertFailsWith<SecretDecryptionException> {
            cipherB.decrypt(envelope, "1:10:cookies")
        }
    }

    @Test
    fun `fails decryption on tampered ciphertext, tampered IV, or malformed envelope`() {
        val cipher = SecretCipher.fromEncodedKey(SecretCipher.generateKeyBase64())
        val aad = "1:10:cookies"
        val envelope = cipher.encrypt("secret-cookie-value", aad)
        val parts = envelope.split(':')

        val ctBytes = Base64.getDecoder().decode(parts[2])
        ctBytes[0] = (ctBytes[0].toInt() xor 0x01).toByte()
        val tamperedCt = "${parts[0]}:${parts[1]}:${Base64.getEncoder().encodeToString(ctBytes)}"

        val ivBytes = Base64.getDecoder().decode(parts[1])
        ivBytes[0] = (ivBytes[0].toInt() xor 0x80).toByte()
        val tamperedIv = "${parts[0]}:${Base64.getEncoder().encodeToString(ivBytes)}:${parts[2]}"

        val wrongVersion = "v2:${parts[1]}:${parts[2]}"
        val shortCt = "v1:${parts[1]}:${Base64.getEncoder().encodeToString(ByteArray(8))}"
        val shortIv = "v1:${Base64.getEncoder().encodeToString(ByteArray(8))}:${parts[2]}"

        listOf(tamperedCt, tamperedIv, wrongVersion, shortCt, shortIv, "not-an-envelope", "v1:only-two", "v1:bad!:bad!").forEach { bad ->
            assertFailsWith<SecretDecryptionException>("Expected failure for: $bad") {
                cipher.decrypt(bad, aad)
            }
        }
    }

    @Test
    fun `fails decryption on AAD mismatch across user, source, or field`() {
        val cipher = SecretCipher.fromEncodedKey(SecretCipher.generateKeyBase64())
        val originalAad = SecretCipher.buildStateAad(userId = 1L, sourceId = 10L, field = "cookies")
        val envelope = cipher.encrypt("user-1-cookie", originalAad)

        assertFailsWith<SecretDecryptionException> {
            cipher.decrypt(envelope, SecretCipher.buildStateAad(userId = 2L, sourceId = 10L, field = "cookies"))
        }
        assertFailsWith<SecretDecryptionException> {
            cipher.decrypt(envelope, SecretCipher.buildStateAad(userId = 1L, sourceId = 11L, field = "cookies"))
        }
        assertFailsWith<SecretDecryptionException> {
            cipher.decrypt(envelope, SecretCipher.buildStateAad(userId = 1L, sourceId = 10L, field = "login_header"))
        }
        assertFailsWith<SecretDecryptionException> {
            cipher.decrypt(envelope)
        }
    }

    @Test
    fun `rejects missing, placeholder, malformed, and weak keys`() {
        val allZerosHex = "0".repeat(64)
        val repeatedByteHex = "ab".repeat(32)
        val repeatedHalfHex = "0123456789abcdef".repeat(4)
        val sequentialHex = (0 until 32).joinToString("") { "%02x".format(it) }
        val sixteenBytesB64 = Base64.getEncoder().encodeToString(ByteArray(16) { (it * 13 + 7).toByte() })
        val fortyEightBytesB64 = Base64.getEncoder().encodeToString(ByteArray(48) { (it * 13 + 7).toByte() })
        val nonCanonicalPad = SecretCipher.generateKeyBase64().let { key ->
            // Change last base64 char before '=' to alter unused trailing 2 padding bits
            val chars = key.toCharArray()
            val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
            val idx = alphabet.indexOf(chars[42])
            chars[42] = alphabet[idx xor 1]
            String(chars)
        }
        val mixedAlphabet = "AbCdEfGhIjKlMnOpQrStUvWxYz012345+7890-_123A="

        val badKeys = listOf(
            "",
            "   ",
            "secret",
            "changeme",
            "replace-with-a-random-32-byte-key",
            "your-key-goes-here-1234567890123456",
            "<put-key-here>",
            "plain-32-char-password-is-not-ok",
            "short",
            sixteenBytesB64,
            fortyEightBytesB64,
            "a".repeat(62),
            mixedAlphabet,
            nonCanonicalPad,
            allZerosHex,
            Base64.getEncoder().encodeToString(ByteArray(32)),
            repeatedByteHex,
            repeatedHalfHex,
            sequentialHex,
            "abcd ef01" + "0".repeat(55),
        )

        badKeys.forEach { bad ->
            assertFailsWith<SecretKeyConfigurationException>("Expected rejection for key: '$bad'") {
                SecretCipher.fromEncodedKey(bad)
            }
        }

        assertFailsWith<SecretKeyConfigurationException> {
            SecretCipher.fromKeyBytes(ByteArray(16))
        }
        assertFailsWith<SecretKeyConfigurationException> {
            SecretCipher.fromKeyBytes(ByteArray(32))
        }
    }

    @Test
    fun `rejects keys matching AUTH_SECRET across encodings`() {
        val rawKey = ByteArray(32) { i -> ((i * 53 + 11) xor 0x5A).toByte() }
        val stdB64 = Base64.getEncoder().encodeToString(rawKey)
        val unpaddedUrlB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(rawKey)
        val hex = rawKey.joinToString("") { "%02x".format(it) }

        assertFailsWith<SecretKeyConfigurationException> {
            SecretCipher.fromEncodedKey(stdB64, authSecret = stdB64)
        }
        assertFailsWith<SecretKeyConfigurationException> {
            SecretCipher.fromEncodedKey(hex, authSecret = stdB64)
        }
        assertFailsWith<SecretKeyConfigurationException> {
            SecretCipher.fromEncodedKey(stdB64, authSecret = unpaddedUrlB64)
        }

        val rawAscii = "Xy9!kQ2#mP7\$vL4&nR8*wT1^zC6@hJ3%"
        assertEquals(32, rawAscii.toByteArray(Charsets.UTF_8).size)
        val b64OfAscii = Base64.getEncoder().encodeToString(rawAscii.toByteArray(Charsets.UTF_8))
        assertFailsWith<SecretKeyConfigurationException> {
            SecretCipher.fromEncodedKey(b64OfAscii, authSecret = rawAscii)
        }
    }

    @Test
    fun `fromEnv requires key and fromEnvOrNull fails fast on invalid key`() {
        assertFailsWith<SecretKeyConfigurationException> {
            SecretCipher.fromEnv(emptyMap())
        }
        assertNull(SecretCipher.fromEnvOrNull(emptyMap()))
        assertNull(SecretCipher.fromEnvOrNull(mapOf(SecretCipher.ENV_VAR_NAME to "   ")))

        assertFailsWith<SecretKeyConfigurationException> {
            SecretCipher.fromEnvOrNull(mapOf(SecretCipher.ENV_VAR_NAME to "replace-with-key"))
        }

        val key = SecretCipher.generateKeyBase64()
        val authSecret = SecretCipher.generateKeyBase64()
        val cipher = SecretCipher.fromEnv(
            mapOf(
                SecretCipher.ENV_VAR_NAME to key,
                SecretCipher.AUTH_SECRET_ENV_VAR to authSecret,
            ),
        )
        val ct = cipher.encrypt("hello", "1:1:cookies")
        assertEquals("hello", cipher.decrypt(ct, "1:1:cookies"))
        assertFalse(cipher.toString().contains(key))
    }
}
