package com.onlinereader.source.bridge

import com.github.benmanes.caffeine.cache.Caffeine
import com.jayway.jsonpath.JsonPath
import com.onlinereader.source.rhino.RhinoExecutionState
import com.onlinereader.source.rhino.SandboxAbortError
import com.onlinereader.source.rule.InterruptibleCharSequence
import com.onlinereader.source.rule.ParsedRule
import com.onlinereader.source.rule.RegexTimeoutException
import com.onlinereader.source.rule.RuleParser
import com.onlinereader.source.url.UrlTemplateBuilder
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.select.Elements
import java.net.URI
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.security.GeneralSecurityException
import java.time.Duration
import java.util.Base64
import java.util.WeakHashMap
import java.util.concurrent.TimeUnit
import java.util.regex.Matcher
import java.util.regex.Pattern
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Safe HTTP response wrapper exposed to Rhino scripts from `java.connect` / `java.get` / `java.post`.
 * Lives inside `com.onlinereader.source.bridge` so SandboxClassShutter allows script calls.
 */
class BridgeHttpResponse(
    val finalUrl: String,
    val statusCode: Int,
    private val bodyText: String,
    private val headerMap: Map<String, List<String>> = emptyMap(),
) {
    fun url(): String = finalUrl
    fun code(): Int = statusCode
    fun body(): String = bodyText
    fun raw(): String = bodyText
    fun headers(): Map<String, List<String>> = LinkedHashMap(headerMap)
    fun header(name: String): String? =
        headerMap.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()
    override fun toString(): String = bodyText
}

/**
 * Safe read-only URL wrapper exposed to Rhino scripts from `java.toURL(...)`.
 * Never exposes `java.net.URL.openStream()` / socket access.
 */
class BridgeUrl(val fullUrl: String) {
    private val parsed: URI? = runCatching { URI(fullUrl) }.getOrNull()

    fun getProtocol(): String = parsed?.scheme.orEmpty()
    fun getHost(): String = parsed?.host.orEmpty()
    fun getPort(): Int = parsed?.port ?: -1
    fun getPath(): String = parsed?.rawPath.orEmpty()
    fun getQuery(): String? = parsed?.rawQuery
    fun getRef(): String? = parsed?.rawFragment
    fun getFile(): String {
        val p = getPath()
        val q = getQuery()
        return if (q.isNullOrEmpty()) p else "$p?$q"
    }
    fun toExternalForm(): String = fullUrl
    override fun toString(): String = fullUrl
}

/**
 * Non-allowlisted constructor token preventing untrusted Rhino scripts from directly
 * instantiating [BridgeElement] wrappers.
 */
internal object BridgeNodeToken

/**
 * Non-allowlisted identity registry holding raw Jsoup nodes off [BridgeElement]'s JVM
 * surface so no `getRawNode*` getter is ever exposed to Rhino reflection (L-2).
 */
internal object BridgeNodeRegistry {
    private val lock = Any()
    private val nodes = WeakHashMap<BridgeElement, Any>()

    fun create(rawNode: Any?): BridgeElement {
        val wrapper = BridgeElement(rawNode, BridgeNodeToken)
        if (rawNode != null) {
            synchronized(lock) {
                nodes[wrapper] = rawNode
            }
        }
        return wrapper
    }

    fun unwrap(element: BridgeElement): Any? = synchronized(lock) {
        nodes[element]
    }

    /**
     * Parses untrusted HTML into a sandboxed [BridgeElement] without exposing real
     * `org.jsoup.Jsoup` to Rhino or performing any network/file I/O.
     */
    fun parseHtml(html: String, baseUri: String, maxHtmlLength: Int): BridgeElement {
        require(html.length <= maxHtmlLength) {
            "Jsoup.parse HTML input exceeds maximum length ($maxHtmlLength)"
        }
        require(baseUri.length <= MAX_BASE_URI_LENGTH) {
            "Jsoup.parse baseUri exceeds maximum length ($MAX_BASE_URI_LENGTH)"
        }
        val doc = Jsoup.parse(html, baseUri)
        return create(doc)
    }

    private const val MAX_BASE_URI_LENGTH = 8_192
}

/**
 * Safe DOM element wrapper exposed to Rhino scripts from `java.getElements(...)`.
 * Prevents untrusted scripts from accessing arbitrary Jsoup internals directly.
 */
class BridgeElement internal constructor(
    private val rawNode: Any?,
    @Suppress("UNUSED_PARAMETER") token: BridgeNodeToken,
) {
    private val element: Element? = rawNode as? Element

    fun text(): String = when {
        element != null -> element.text()
        rawNode == null -> ""
        else -> rawNode.toString()
    }

    fun ownText(): String = element?.ownText() ?: text()

    fun html(): String = element?.html() ?: text()

    fun outerHtml(): String = element?.outerHtml() ?: text()

    fun attr(name: String): String = when {
        element == null -> ""
        name.equals("text", ignoreCase = true) -> element.text()
        name.equals("ownText", ignoreCase = true) -> element.ownText()
        name.equals("html", ignoreCase = true) -> element.html()
        name.equals("outerHtml", ignoreCase = true) || name.equals("all", ignoreCase = true) -> element.outerHtml()
        else -> element.attr(name)
    }

    fun hasAttr(name: String): Boolean = when {
        element == null -> false
        else -> element.hasAttr(name)
    }

    fun tagName(): String = element?.tagName().orEmpty()

    fun select(cssQuery: String): ArrayList<BridgeElement> {
        val el = element ?: return ArrayList()
        return el.select(cssQuery).mapTo(ArrayList()) { BridgeNodeRegistry.create(it) }
    }

    fun selectFirst(cssQuery: String): BridgeElement? =
        element?.selectFirst(cssQuery)?.let { BridgeNodeRegistry.create(it) }

    fun children(): ArrayList<BridgeElement> {
        val el = element ?: return ArrayList()
        return el.children().mapTo(ArrayList()) { BridgeNodeRegistry.create(it) }
    }

    fun parent(): BridgeElement? = element?.parent()?.let { BridgeNodeRegistry.create(it) }

    fun parents(): ArrayList<BridgeElement> {
        val el = element ?: return ArrayList()
        return el.parents().mapTo(ArrayList()) { BridgeNodeRegistry.create(it) }
    }

    fun sameNode(other: Any?): Boolean {
        if (other !is BridgeElement) return false
        val selfRaw = BridgeNodeRegistry.unwrap(this) ?: return false
        val otherRaw = BridgeNodeRegistry.unwrap(other) ?: return false
        return selfRaw === otherRaw
    }

    override fun toString(): String = when {
        element != null -> element.outerHtml()
        rawNode is Elements -> rawNode.outerHtml()
        rawNode == null -> ""
        else -> rawNode.toString()
    }
}

/**
 * Non-allowlisted constructor token preventing untrusted Rhino scripts from directly
 * instantiating [BridgeSymmetricCrypto] wrappers.
 */
internal object BridgeCryptoToken

/**
 * Non-allowlisted symmetric crypto engine holding validated key/IV material off
 * [BridgeSymmetricCrypto]'s JVM surface so no raw `Cipher`, `SecretKeySpec`, or key/IV
 * getters are ever exposed to Rhino scripts.
 */
internal object BridgeSymmetricCryptoEngine {
    private const val HEX_DIGITS = "0123456789abcdef"
    private const val MAX_TRANSFORMATION_LENGTH = 64
    private const val MAX_CHARSET_NAME_LENGTH = 64
    private const val DEFAULT_DES_TRANSFORMATION = "DES/ECB/PKCS5Padding"

    private data class AlgorithmSpec(
        val canonicalName: String,
        val blockSize: Int,
        val validKeySizes: Set<Int>,
        val ivSize: Int,
    )

    private data class TransformationSpec(
        val algorithm: AlgorithmSpec,
        val mode: String,
        val jcaTransformation: String,
        val zeroPadding: Boolean,
    )

    private class CryptoState(
        val spec: TransformationSpec,
        val keyBytes: ByteArray,
        val ivBytes: ByteArray?,
        val maxInputLength: Int,
    )

    private val ALLOWED_ALGORITHMS = mapOf(
        "AES" to AlgorithmSpec(
            canonicalName = "AES",
            blockSize = 16,
            validKeySizes = setOf(16, 24, 32),
            ivSize = 16,
        ),
        "DES" to AlgorithmSpec(
            canonicalName = "DES",
            blockSize = 8,
            validKeySizes = setOf(8),
            ivSize = 8,
        ),
        "DESEDE" to AlgorithmSpec(
            canonicalName = "DESede",
            blockSize = 8,
            validKeySizes = setOf(16, 24),
            ivSize = 8,
        ),
    )

    private val ALLOWED_MODES = setOf("ECB", "CBC")

    private val ALLOWED_PADDINGS = mapOf(
        "PKCS5PADDING" to ("PKCS5Padding" to false),
        "PKCS7PADDING" to ("PKCS5Padding" to false),
        "NOPADDING" to ("NoPadding" to false),
        "ZEROPADDING" to ("NoPadding" to true),
    )

    private val lock = Any()
    private val states = WeakHashMap<BridgeSymmetricCrypto, CryptoState>()

    fun create(
        transformation: String,
        key: Any?,
        iv: Any?,
        maxInputLength: Int,
        requireDesOnly: Boolean = false,
    ): BridgeSymmetricCrypto {
        val state = buildState(transformation, key, iv, maxInputLength, requireDesOnly)
        val wrapper = BridgeSymmetricCrypto(BridgeCryptoToken)
        synchronized(lock) {
            states[wrapper] = state
        }
        return wrapper
    }

    fun desEncodeToBase64String(
        data: String,
        key: String,
        transformation: String?,
        iv: String?,
        maxInputLength: Int,
    ): String {
        val effectiveTransform = transformation?.takeIf { it.isNotBlank() } ?: DEFAULT_DES_TRANSFORMATION
        val state = buildState(effectiveTransform, key, iv, maxInputLength, requireDesOnly = true)
        val inputBytes = requireStringBytes("desEncodeToBase64String", data, StandardCharsets.UTF_8, maxInputLength)
        return Base64.getEncoder().encodeToString(doCipher(state, Cipher.ENCRYPT_MODE, inputBytes))
    }

    fun desDecodeToString(
        data: String,
        key: String,
        transformation: String?,
        iv: String?,
        maxInputLength: Int,
    ): String {
        val effectiveTransform = transformation?.takeIf { it.isNotBlank() } ?: DEFAULT_DES_TRANSFORMATION
        val state = buildState(effectiveTransform, key, iv, maxInputLength, requireDesOnly = true)
        val cipherBytes = decodeBase64Bytes("desDecodeToString", data, maxInputLength)
        return String(doCipher(state, Cipher.DECRYPT_MODE, cipherBytes), StandardCharsets.UTF_8)
    }

    fun encrypt(wrapper: BridgeSymmetricCrypto, data: Any?, charsetName: String?): ByteArray {
        val state = stateOf(wrapper)
        val plainBytes = toPlainBytes("encrypt", data, charsetName, state.maxInputLength)
        return doCipher(state, Cipher.ENCRYPT_MODE, plainBytes)
    }

    fun encryptBase64(wrapper: BridgeSymmetricCrypto, data: Any?, charsetName: String?): String {
        val state = stateOf(wrapper)
        val plainBytes = toPlainBytes("encryptBase64", data, charsetName, state.maxInputLength)
        return Base64.getEncoder().encodeToString(doCipher(state, Cipher.ENCRYPT_MODE, plainBytes))
    }

    fun encryptHex(wrapper: BridgeSymmetricCrypto, data: Any?, charsetName: String?): String {
        val state = stateOf(wrapper)
        val plainBytes = toPlainBytes("encryptHex", data, charsetName, state.maxInputLength)
        return toHexLower(doCipher(state, Cipher.ENCRYPT_MODE, plainBytes))
    }

    fun decrypt(wrapper: BridgeSymmetricCrypto, data: Any?): ByteArray {
        val state = stateOf(wrapper)
        val cipherBytes = toCipherBytes("decrypt", data, state.maxInputLength, allowHex = true)
        return doCipher(state, Cipher.DECRYPT_MODE, cipherBytes)
    }

    fun decryptStr(wrapper: BridgeSymmetricCrypto, data: Any?, charsetName: String?): String {
        val state = stateOf(wrapper)
        val cipherBytes = toCipherBytes("decryptStr", data, state.maxInputLength, allowHex = true)
        val charset = resolveCharset(charsetName)
        return String(doCipher(state, Cipher.DECRYPT_MODE, cipherBytes), charset)
    }

    fun decryptBase64(wrapper: BridgeSymmetricCrypto, data: Any?, charsetName: String?): String {
        val state = stateOf(wrapper)
        val str = data as? String
            ?: throw IllegalArgumentException("decryptBase64 expects a Base64 String")
        val cipherBytes = decodeBase64Bytes("decryptBase64", str, state.maxInputLength)
        val charset = resolveCharset(charsetName)
        return String(doCipher(state, Cipher.DECRYPT_MODE, cipherBytes), charset)
    }

    private fun stateOf(wrapper: BridgeSymmetricCrypto): CryptoState = synchronized(lock) {
        states[wrapper] ?: throw IllegalStateException("SymmetricCrypto instance is not initialized")
    }

    private fun buildState(
        transformation: String,
        key: Any?,
        iv: Any?,
        maxInputLength: Int,
        requireDesOnly: Boolean,
    ): CryptoState {
        val spec = parseTransformation(transformation)
        if (requireDesOnly && spec.algorithm.canonicalName != "DES") {
            throw IllegalArgumentException("DES transformation required, got: $transformation")
        }
        val rawKey = toRawBytes("key", key, maxInputLength)
        require(rawKey.size in spec.algorithm.validKeySizes) {
            "Invalid ${spec.algorithm.canonicalName} key length: ${rawKey.size} bytes (expected ${spec.algorithm.validKeySizes.sorted()})"
        }
        val keyBytes = if (spec.algorithm.canonicalName == "DESede" && rawKey.size == 16) {
            // Expand 2-key 3DES (K1 || K2) to 24 bytes (K1 || K2 || K1) for SunJCE DESede.
            ByteArray(24).also { expanded ->
                System.arraycopy(rawKey, 0, expanded, 0, 16)
                System.arraycopy(rawKey, 0, expanded, 16, 8)
            }
        } else {
            rawKey
        }

        val ivBytes = if (spec.mode == "CBC") {
            if (iv == null) {
                throw IllegalArgumentException("IV is required for ${spec.algorithm.canonicalName}/${spec.mode}")
            }
            val parsedIv = toRawBytes("iv", iv, maxInputLength)
            require(parsedIv.size == spec.algorithm.ivSize) {
                "Invalid ${spec.algorithm.canonicalName} IV length: ${parsedIv.size} bytes (expected ${spec.algorithm.ivSize})"
            }
            parsedIv
        } else {
            if (iv != null) {
                // Validate type and size cap even for ECB so oversized IV inputs cannot OOM.
                toRawBytes("iv", iv, maxInputLength)
            }
            null
        }
        return CryptoState(
            spec = spec,
            keyBytes = keyBytes,
            ivBytes = ivBytes,
            maxInputLength = maxInputLength,
        )
    }

    private fun parseTransformation(raw: String): TransformationSpec {
        require(raw.length <= MAX_TRANSFORMATION_LENGTH) {
            "Cipher transformation exceeds maximum length ($MAX_TRANSFORMATION_LENGTH)"
        }
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) { "Cipher transformation must not be empty" }
        val parts = trimmed.split('/')
        val (algRaw, modeRaw, paddingRaw) = when (parts.size) {
            1 -> Triple(parts[0].trim(), "ECB", "PKCS5Padding")
            3 -> Triple(parts[0].trim(), parts[1].trim(), parts[2].trim())
            else -> throw IllegalArgumentException("Unsupported cipher transformation: $raw")
        }
        val algorithm = ALLOWED_ALGORITHMS[algRaw.uppercase()]
            ?: throw IllegalArgumentException("Unsupported cipher algorithm: $raw")
        val mode = modeRaw.uppercase()
        if (mode !in ALLOWED_MODES) {
            throw IllegalArgumentException("Unsupported cipher mode: $raw")
        }
        val (jcaPadding, zeroPadding) = ALLOWED_PADDINGS[paddingRaw.uppercase()]
            ?: throw IllegalArgumentException("Unsupported cipher padding: $raw")
        return TransformationSpec(
            algorithm = algorithm,
            mode = mode,
            jcaTransformation = "${algorithm.canonicalName}/$mode/$jcaPadding",
            zeroPadding = zeroPadding,
        )
    }

    private fun doCipher(state: CryptoState, opMode: Int, input: ByteArray): ByteArray {
        val blockSize = state.spec.algorithm.blockSize
        val prepared = when {
            state.spec.zeroPadding && opMode == Cipher.ENCRYPT_MODE -> {
                if (input.isEmpty()) return ByteArray(0)
                zeroPad(input, blockSize)
            }
            state.spec.zeroPadding && opMode == Cipher.DECRYPT_MODE -> {
                if (input.isEmpty()) return ByteArray(0)
                input
            }
            state.spec.jcaTransformation.endsWith("/NoPadding") -> {
                require(input.size % blockSize == 0) {
                    "Input length (${input.size}) must be a multiple of block size ($blockSize) for NoPadding"
                }
                input
            }
            else -> input
        }
        return try {
            val cipher = Cipher.getInstance(state.spec.jcaTransformation)
            val keySpec = SecretKeySpec(state.keyBytes, state.spec.algorithm.canonicalName)
            if (state.ivBytes != null) {
                cipher.init(opMode, keySpec, IvParameterSpec(state.ivBytes))
            } else {
                cipher.init(opMode, keySpec)
            }
            val output = cipher.doFinal(prepared)
            if (state.spec.zeroPadding && opMode == Cipher.DECRYPT_MODE) zeroUnpad(output) else output
        } catch (e: GeneralSecurityException) {
            throw IllegalArgumentException("Symmetric crypto operation failed (${state.spec.algorithm.canonicalName}/${state.spec.mode})", e)
        }
    }

    private fun zeroPad(bytes: ByteArray, blockSize: Int): ByteArray {
        val rem = bytes.size % blockSize
        if (rem == 0) return bytes
        return bytes.copyOf(bytes.size + (blockSize - rem))
    }

    private fun zeroUnpad(bytes: ByteArray): ByteArray {
        var end = bytes.size
        while (end > 0 && bytes[end - 1].toInt() == 0) end--
        return if (end == bytes.size) bytes else bytes.copyOf(end)
    }

    private fun toRawBytes(opName: String, value: Any?, maxInputLength: Int): ByteArray = when (value) {
        is ByteArray -> {
            require(value.size <= maxInputLength) {
                "$opName input exceeds maximum length ($maxInputLength)"
            }
            value.copyOf()
        }
        is String -> {
            require(value.length <= maxInputLength) {
                "$opName input exceeds maximum length ($maxInputLength)"
            }
            value.toByteArray(StandardCharsets.UTF_8)
        }
        else -> throw IllegalArgumentException("$opName must be a String or ByteArray")
    }

    private fun toPlainBytes(opName: String, data: Any?, charsetName: String?, maxInputLength: Int): ByteArray = when (data) {
        is ByteArray -> {
            require(data.size <= maxInputLength) {
                "$opName input exceeds maximum length ($maxInputLength)"
            }
            data
        }
        is String -> requireStringBytes(opName, data, resolveCharset(charsetName), maxInputLength)
        else -> throw IllegalArgumentException("$opName expects a String or ByteArray")
    }

    private fun toCipherBytes(opName: String, data: Any?, maxInputLength: Int, allowHex: Boolean): ByteArray = when (data) {
        is ByteArray -> {
            require(data.size <= maxInputLength) {
                "$opName input exceeds maximum length ($maxInputLength)"
            }
            data
        }
        is String -> {
            require(data.length <= maxInputLength) {
                "$opName input exceeds maximum length ($maxInputLength)"
            }
            val cleaned = data.trim().replace("\r", "").replace("\n", "")
            when {
                cleaned.isEmpty() -> ByteArray(0)
                allowHex && isEvenHex(cleaned) -> decodeHex(cleaned)
                else -> decodeBase64Cleaned(cleaned)
            }
        }
        else -> throw IllegalArgumentException("$opName expects a String or ByteArray")
    }

    private fun requireStringBytes(opName: String, value: String, charset: Charset, maxInputLength: Int): ByteArray {
        require(value.length <= maxInputLength) {
            "$opName input exceeds maximum length ($maxInputLength)"
        }
        return value.toByteArray(charset)
    }

    private fun decodeBase64Bytes(opName: String, value: String, maxInputLength: Int): ByteArray {
        require(value.length <= maxInputLength) {
            "$opName input exceeds maximum length ($maxInputLength)"
        }
        val cleaned = value.trim().replace("\r", "").replace("\n", "")
        if (cleaned.isEmpty()) return ByteArray(0)
        return decodeBase64Cleaned(cleaned)
    }

    private fun decodeBase64Cleaned(cleaned: String): ByteArray =
        if (cleaned.contains('-') || cleaned.contains('_')) {
            Base64.getUrlDecoder().decode(padBase64(cleaned))
        } else {
            Base64.getDecoder().decode(padBase64(cleaned))
        }

    private fun padBase64(s: String): String = when (s.length % 4) {
        2 -> "$s=="
        3 -> "$s="
        else -> s
    }

    private fun isEvenHex(s: String): Boolean {
        if (s.length % 2 != 0) return false
        for (ch in s) {
            val isHex = (ch in '0'..'9') || (ch in 'a'..'f') || (ch in 'A'..'F')
            if (!isHex) return false
        }
        return true
    }

    private fun decodeHex(hex: String): ByteArray {
        val bytes = ByteArray(hex.length / 2)
        for (i in bytes.indices) {
            val hi = hex[i * 2].digitToInt(16)
            val lo = hex[i * 2 + 1].digitToInt(16)
            bytes[i] = ((hi shl 4) or lo).toByte()
        }
        return bytes
    }

    private fun toHexLower(bytes: ByteArray): String = buildString(bytes.size * 2) {
        for (b in bytes) {
            append(HEX_DIGITS[(b.toInt() ushr 4) and 0x0F])
            append(HEX_DIGITS[b.toInt() and 0x0F])
        }
    }

    private fun resolveCharset(name: String?): Charset {
        if (name.isNullOrBlank()) return StandardCharsets.UTF_8
        require(name.length <= MAX_CHARSET_NAME_LENGTH) {
            "Charset name exceeds maximum length ($MAX_CHARSET_NAME_LENGTH)"
        }
        val normalized = when (name.trim().uppercase()) {
            "GB2312", "GBK" -> "GB18030"
            else -> name.trim()
        }
        return runCatching { Charset.forName(normalized) }.getOrDefault(StandardCharsets.UTF_8)
    }
}

/**
 * Sandboxed symmetric crypto wrapper returned by `java.createSymmetricCrypto(...)`.
 * Exposes only allowlisted encrypt/decrypt operations and never exposes raw JCA objects or keys.
 */
class BridgeSymmetricCrypto internal constructor(
    @Suppress("UNUSED_PARAMETER") token: BridgeCryptoToken,
) {
    fun encryptBase64(data: Any?): String = BridgeSymmetricCryptoEngine.encryptBase64(this, data, null)
    fun encryptBase64(data: Any?, charset: String): String =
        BridgeSymmetricCryptoEngine.encryptBase64(this, data, charset)

    fun encryptHex(data: Any?): String = BridgeSymmetricCryptoEngine.encryptHex(this, data, null)
    fun encryptHex(data: Any?, charset: String): String =
        BridgeSymmetricCryptoEngine.encryptHex(this, data, charset)

    fun encrypt(data: Any?): ByteArray = BridgeSymmetricCryptoEngine.encrypt(this, data, null)
    fun encrypt(data: Any?, charset: String): ByteArray =
        BridgeSymmetricCryptoEngine.encrypt(this, data, charset)

    fun decryptStr(data: Any?): String = BridgeSymmetricCryptoEngine.decryptStr(this, data, null)
    fun decryptStr(data: Any?, charset: String): String =
        BridgeSymmetricCryptoEngine.decryptStr(this, data, charset)

    fun decryptBase64(data: Any?): String = BridgeSymmetricCryptoEngine.decryptBase64(this, data, null)
    fun decryptBase64(data: Any?, charset: String): String =
        BridgeSymmetricCryptoEngine.decryptBase64(this, data, charset)

    fun decrypt(data: Any?): ByteArray = BridgeSymmetricCryptoEngine.decrypt(this, data)

    override fun toString(): String = "BridgeSymmetricCrypto"
}

/**
 * Safe book object exposed to Rhino scripts as `book`, storing variables strictly per-user.
 */
class BridgeBook(
    var name: String = "",
    var author: String = "",
    var bookUrl: String = "",
    var tocUrl: String = "",
    var origin: String = "",
    var originName: String = "",
    private val variableGetter: (String) -> String = { "" },
    private val variablePutter: (String, String) -> Unit = { _, _ -> },
) {
    fun getVariable(key: String): String = variableGetter(key)
    fun putVariable(key: String, value: Any?): String {
        val str = value?.toString().orEmpty()
        variablePutter(key, str)
        return str
    }
}

/**
 * Legado-compatible JS bridge contracts injected into sandboxed Rhino executions.
 * Concrete implementations bind per-user isolated cookies/variables and SSRF-checked HTTP calls.
 *
 * Original 6 abstract methods are preserved for backwards compatibility; rich Legado helpers
 * are provided as default methods and overridden by [DefaultJavaBridge].
 */
interface JavaBridge {
    fun ajax(url: String): String
    fun base64Encode(value: String): String
    fun base64Decode(value: String): String
    fun md5Encode(value: String): String
    fun put(key: String, value: String): String
    fun get(key: String): String

    fun connect(url: String): BridgeHttpResponse =
        BridgeHttpResponse(finalUrl = url, statusCode = 200, bodyText = ajax(url))

    fun connect(url: String, headerStr: String?): BridgeHttpResponse = connect(url)

    fun get(url: String, headers: Map<*, *>?): BridgeHttpResponse = connect(url)

    fun post(url: String, body: String?, headers: Map<*, *>?): BridgeHttpResponse =
        throw UnsupportedOperationException("POST is not implemented by this JavaBridge")

    fun head(url: String, headers: Map<*, *>?): BridgeHttpResponse =
        throw UnsupportedOperationException("HEAD is not implemented by this JavaBridge")

    fun base64Encode(value: String, flags: Int): String = base64Encode(value)
    fun base64Decode(value: String, flags: Int): String = base64Decode(value)
    fun base64Decode(value: String, charset: String): String = base64Decode(value)
    fun base64DecodeToByteArray(str: String?): ByteArray = ByteArray(0)
    fun base64DecodeToByteArray(str: String?, flags: Int): ByteArray = base64DecodeToByteArray(str)

    fun md5Encode16(value: String): String {
        val full = md5Encode(value)
        return if (full.length >= 24) full.substring(8, 24) else full
    }

    fun HMacHex(data: String, algorithm: String, key: String): String =
        throw UnsupportedOperationException("HMacHex is not implemented by this JavaBridge")

    fun HMacBase64(data: String, algorithm: String, key: String): String =
        throw UnsupportedOperationException("HMacBase64 is not implemented by this JavaBridge")

    fun desEncodeToBase64String(data: String, key: String): String =
        throw UnsupportedOperationException("desEncodeToBase64String is not implemented by this JavaBridge")

    fun desEncodeToBase64String(data: String, key: String, transformation: String): String =
        throw UnsupportedOperationException("desEncodeToBase64String is not implemented by this JavaBridge")

    fun desEncodeToBase64String(data: String, key: String, transformation: String, iv: String?): String =
        throw UnsupportedOperationException("desEncodeToBase64String is not implemented by this JavaBridge")

    fun desDecodeToString(data: String, key: String): String =
        throw UnsupportedOperationException("desDecodeToString is not implemented by this JavaBridge")

    fun desDecodeToString(data: String, key: String, transformation: String): String =
        throw UnsupportedOperationException("desDecodeToString is not implemented by this JavaBridge")

    fun desDecodeToString(data: String, key: String, transformation: String, iv: String?): String =
        throw UnsupportedOperationException("desDecodeToString is not implemented by this JavaBridge")

    fun createSymmetricCrypto(transformation: String, key: Any?): BridgeSymmetricCrypto =
        throw UnsupportedOperationException("createSymmetricCrypto is not implemented by this JavaBridge")

    fun createSymmetricCrypto(transformation: String, key: Any?, iv: Any?): BridgeSymmetricCrypto =
        throw UnsupportedOperationException("createSymmetricCrypto is not implemented by this JavaBridge")

    fun randomUUID(): String = java.util.UUID.randomUUID().toString()

    fun getWebViewUA(): String = UrlTemplateBuilder.DEFAULT_USER_AGENT

    fun toast(msg: Any?): Unit = Unit
    fun longToast(msg: Any?): Unit = Unit

    fun hexEncodeToString(value: String): String =
        throw UnsupportedOperationException("hexEncodeToString is not implemented by this JavaBridge")

    fun hexDecodeToString(value: String): String =
        throw UnsupportedOperationException("hexDecodeToString is not implemented by this JavaBridge")

    fun encodeURI(str: String): String = str
    fun encodeURI(str: String, enc: String): String = encodeURI(str)
    fun decodeURI(str: String): String = str
    fun decodeURI(str: String, enc: String): String = decodeURI(str)

    fun toURL(urlStr: String): BridgeUrl = BridgeUrl(urlStr)
    fun toURL(urlStr: String, baseUrl: String?): BridgeUrl = BridgeUrl(urlStr)

    fun timeFormat(time: Long): String = time.toString()
    fun timeFormatUTC(time: Long, format: String, sh: Int): String = time.toString()

    fun setContent(content: Any?): Unit = Unit
    fun setContent(content: Any?, baseUrl: String?): Unit = setContent(content)

    fun getString(ruleStr: String): String = ""
    fun getString(ruleStr: String, isUrl: Boolean): String = getString(ruleStr)
    fun getString(ruleStr: String, mContent: Any?): String = ""
    fun getString(ruleStr: String, mContent: Any?, isUrl: Boolean): String = getString(ruleStr, mContent)

    fun getStringList(ruleStr: String): ArrayList<String> = ArrayList()
    fun getStringList(ruleStr: String, mContent: Any?): ArrayList<String> = ArrayList()
    fun getStringList(ruleStr: String, mContent: Any?, isUrl: Boolean): ArrayList<String> = getStringList(ruleStr, mContent)

    fun getElements(ruleStr: String): ArrayList<BridgeElement> = ArrayList()
    fun getElements(ruleStr: String, mContent: Any?): ArrayList<BridgeElement> = ArrayList()

    fun t2s(text: String): String = text
    fun s2t(text: String): String = text

    fun log(msg: Any?): String = msg?.toString().orEmpty()
    fun getLogs(): ArrayList<String> = ArrayList()

    fun webView(html: String?, url: String?, js: String?): String? = null
    fun webViewGetSource(html: String?, url: String?, js: String?, sourceRegex: String?): String? = null
}

interface SourceBridge {
    fun getKey(): String
    fun getBookSourceUrl(): String = getKey()
    fun getVariable(): String
    fun setVariable(variable: String?)
    fun getLoginHeader(): String?
    fun getLoginHeaderMap(): Map<String, String> = emptyMap()
    fun getHeader(): String? = null
}

interface CookieBridge {
    fun getCookie(url: String): String
    fun setCookie(url: String, cookie: String)
    fun removeCookie(url: String)
}

interface CacheBridge {
    fun get(key: String): String?
    fun put(key: String, value: String, ttlSeconds: Long = 300)
    fun delete(key: String)
}

/**
 * Delegating wrappers living inside `com.onlinereader.source.bridge` so Rhino's
 * ClassShutter sees only these safe bridge classes and never exposes arbitrary implementation types.
 */
class SafeJavaBridge(private val delegate: JavaBridge) : JavaBridge by delegate
class SafeSourceBridge(private val delegate: SourceBridge) : SourceBridge by delegate
class SafeCookieBridge(private val delegate: CookieBridge) : CookieBridge by delegate
class SafeCacheBridge(private val delegate: CacheBridge) : CacheBridge by delegate {
    fun put(key: String, value: String) = delegate.put(key, value, 300)
}

data class SourceExecutionContext(
    val java: JavaBridge? = null,
    val source: SourceBridge? = null,
    val cookie: CookieBridge? = null,
    val cache: CacheBridge? = null,
    val variables: Map<String, Any?> = emptyMap(),
)

/**
 * Pre-compiled regex / parsed rule / JSONPath metadata cache keyed by sourceHash + expression.
 * Enforces pattern length, input length, and deadline-aware [InterruptibleCharSequence] wrapping
 * for rule regex execution (H-2).
 */
class RuleCompilerCache(
    maxEntries: Long = 4_096,
    expireAfterAccess: Duration = Duration.ofMinutes(30),
    val maxPatternLength: Int = DEFAULT_MAX_PATTERN_LENGTH,
    val maxInputLength: Int = DEFAULT_MAX_INPUT_LENGTH,
    val defaultRegexTimeoutMs: Long = DEFAULT_REGEX_TIMEOUT_MS,
) {
    init {
        require(maxPatternLength >= 1) { "maxPatternLength must be >= 1" }
        require(maxInputLength >= 1) { "maxInputLength must be >= 1" }
        require(defaultRegexTimeoutMs >= 1L) { "defaultRegexTimeoutMs must be >= 1" }
    }

    private val regexCache = Caffeine.newBuilder()
        .maximumSize(maxEntries)
        .expireAfterAccess(expireAfterAccess)
        .build<String, Pattern>()

    private val parsedRuleCache = Caffeine.newBuilder()
        .maximumSize(maxEntries)
        .expireAfterAccess(expireAfterAccess)
        .build<String, ParsedRule>()

    private val jsonPathCache = Caffeine.newBuilder()
        .maximumSize(maxEntries)
        .expireAfterAccess(expireAfterAccess)
        .build<String, JsonPath>()

    fun compileRegex(sourceHash: String, pattern: String, flags: Int = 0): Pattern {
        require(pattern.length <= maxPatternLength) {
            "Regex pattern exceeds maximum length ($maxPatternLength)"
        }
        val key = "$sourceHash:$flags:$pattern"
        return regexCache.get(key) { Pattern.compile(pattern, flags) }
    }

    /**
     * Returns a [Matcher] over an [InterruptibleCharSequence] bounded by both [timeoutMs]
     * and any enclosing Rhino execution deadline, rejecting oversized patterns or inputs.
     */
    fun matcher(
        sourceHash: String,
        pattern: String,
        input: CharSequence,
        flags: Int = 0,
        timeoutMs: Long = defaultRegexTimeoutMs,
    ): Matcher {
        require(timeoutMs >= 1L) { "timeoutMs must be >= 1" }
        require(input.length <= maxInputLength) {
            "Regex input exceeds maximum length ($maxInputLength)"
        }
        val compiled = compileRegex(sourceHash, pattern, flags)
        val now = System.nanoTime()
        val localDeadline = now + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        val active = RhinoExecutionState.current()
        val rhinoDeadline = active?.deadlineNanos
        val effectiveDeadline = if (rhinoDeadline != null) minOf(localDeadline, rhinoDeadline) else localDeadline
        if (active != null && (now > rhinoDeadline!! || Thread.currentThread().isInterrupted)) {
            throw SandboxAbortError("Rhino script execution timed out before regex evaluation")
        }
        if (now > effectiveDeadline || Thread.currentThread().isInterrupted) {
            throw RegexTimeoutException("Regex execution exceeded deadline")
        }
        val onAbort: (() -> Throwable?)? = if (active != null) {
            {
                if (active.isDeadlineExceeded() || Thread.currentThread().isInterrupted) {
                    SandboxAbortError("Rhino script execution timed out during regex evaluation")
                } else {
                    null
                }
            }
        } else {
            null
        }
        return compiled.matcher(InterruptibleCharSequence(input, effectiveDeadline, onAbort))
    }

    fun parseRule(sourceHash: String, rawRule: String, allowReversePrefix: Boolean = false): ParsedRule {
        val key = "$sourceHash:$allowReversePrefix:$rawRule"
        return parsedRuleCache.get(key) { RuleParser.parse(rawRule, allowReversePrefix) }
    }

    fun compileJsonPath(sourceHash: String, expression: String): JsonPath {
        val key = "$sourceHash:$expression"
        return jsonPathCache.get(key) { JsonPath.compile(expression) }
    }

    fun invalidateAll() {
        regexCache.invalidateAll()
        parsedRuleCache.invalidateAll()
        jsonPathCache.invalidateAll()
    }

    companion object {
        const val DEFAULT_MAX_PATTERN_LENGTH: Int = 2_048
        const val DEFAULT_MAX_INPUT_LENGTH: Int = 4 * 1024 * 1024
        const val DEFAULT_REGEX_TIMEOUT_MS: Long = 250L
    }
}
