package com.onlinereader.source.bridge

import com.onlinereader.source.http.HttpFetcher
import com.onlinereader.source.http.HttpRequestSpec
import com.onlinereader.source.http.HttpResponseData
import com.onlinereader.source.http.UserSourceContext
import com.onlinereader.source.model.BookSource
import com.onlinereader.source.rhino.RhinoExecutionException
import com.onlinereader.source.rhino.RhinoExecutionState
import com.onlinereader.source.rhino.SandboxAbortError
import com.onlinereader.source.rhino.SandboxedRhinoEngine
import com.onlinereader.source.rule.RuleEvaluator
import com.onlinereader.source.url.UrlTemplateBuilder
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Collections
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Concrete Legado-compatible `java` bridge bound to a single [UserSourceContext] and [HttpFetcher].
 * All HTTP traffic passes through the injected [HttpFetcher] (so SSRF guards & rate limits apply)
 * and all cookies/variables remain strictly scoped to [userCtx].
 */
class DefaultJavaBridge(
    private val bookSource: BookSource,
    private val userCtx: UserSourceContext,
    private val fetcher: HttpFetcher,
    private val compilerCache: RuleCompilerCache,
    private val sourceHash: String,
    @Volatile private var currentContent: Any? = null,
    @Volatile private var currentBaseUrl: String = bookSource.bookSourceUrl,
    private val book: BridgeBook? = null,
    private val maxLogs: Int = 100,
    private val maxLogEntryLength: Int = 2_000,
    private val jsEvaluator: ((script: String, vars: Map<String, Any?>) -> Any?)? = null,
    private val maxHttpCallsPerScript: Int = SandboxedRhinoEngine.DEFAULT_MAX_HTTP_CALLS,
    private val maxCodecInputLength: Int = DEFAULT_MAX_CODEC_INPUT_LENGTH,
    private val logListener: ((String) -> Unit)? = null,
) : JavaBridge {

    init {
        require(maxHttpCallsPerScript >= 0) { "maxHttpCallsPerScript must be >= 0" }
        require(maxCodecInputLength >= 0) { "maxCodecInputLength must be >= 0" }
    }

    private val localHttpCallsUsed = AtomicInteger(0)
    private val logBuffer: MutableList<String> = Collections.synchronizedList(mutableListOf())

    override fun ajax(url: String): String = connect(url).body()

    override fun connect(url: String): BridgeHttpResponse = connect(url, null)

    override fun connect(url: String, headerStr: String?): BridgeHttpResponse {
        val parsed = UrlTemplateBuilder.parse(url)
        if (parsed.malformedOptions) {
            throw IllegalArgumentException("Malformed Legado URL options block in: $url")
        }
        val extraHeaders = LinkedHashMap<String, String>(parsed.headers)
        if (!headerStr.isNullOrBlank()) {
            extraHeaders.putAll(UrlTemplateBuilder.parseHeaderString(headerStr, currentBaseUrl))
        }
        val resolvedUrl = UrlTemplateBuilder.encodeUnsafeUrlChars(
            UrlTemplateBuilder.resolveUrl(currentBaseUrl, parsed.urlTemplate),
        )
        val mergedHeaders = buildRequestHeaders(extraHeaders, resolvedUrl)
        val request = HttpRequestSpec(
            url = resolvedUrl,
            method = parsed.method,
            headers = mergedHeaders,
            body = parsed.bodyTemplate,
            charset = parsed.charset,
            retry = parsed.retry,
            webView = parsed.webView,
            mediaType = parsed.mediaType,
        )
        return executeHttp(request)
    }

    override fun get(url: String, headers: Map<*, *>?): BridgeHttpResponse {
        val resolved = UrlTemplateBuilder.encodeUnsafeUrlChars(UrlTemplateBuilder.resolveUrl(currentBaseUrl, url))
        val mergedHeaders = buildRequestHeaders(convertHeaders(headers), resolved)
        return executeHttp(HttpRequestSpec(url = resolved, method = "GET", headers = mergedHeaders))
    }

    override fun post(url: String, body: String?, headers: Map<*, *>?): BridgeHttpResponse {
        val resolved = UrlTemplateBuilder.encodeUnsafeUrlChars(UrlTemplateBuilder.resolveUrl(currentBaseUrl, url))
        val mergedHeaders = buildRequestHeaders(convertHeaders(headers), resolved)
        return executeHttp(HttpRequestSpec(url = resolved, method = "POST", headers = mergedHeaders, body = body))
    }

    override fun head(url: String, headers: Map<*, *>?): BridgeHttpResponse {
        val resolved = UrlTemplateBuilder.encodeUnsafeUrlChars(UrlTemplateBuilder.resolveUrl(currentBaseUrl, url))
        val mergedHeaders = buildRequestHeaders(convertHeaders(headers), resolved)
        return executeHttp(HttpRequestSpec(url = resolved, method = "HEAD", headers = mergedHeaders))
    }

    override fun base64Encode(value: String): String = base64Encode(value, 0)

    override fun base64Encode(value: String, flags: Int): String {
        requireCodecInputWithinLimit("base64Encode", value)
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        // Android Base64.URL_SAFE == 8
        return if ((flags and 8) != 0) {
            Base64.getUrlEncoder().encodeToString(bytes)
        } else {
            Base64.getEncoder().encodeToString(bytes)
        }
    }

    override fun base64Decode(value: String): String = base64Decode(value, 0)

    override fun base64Decode(value: String, flags: Int): String {
        val decoded = decodeBase64Bytes("base64Decode", value, flags)
        return String(decoded, StandardCharsets.UTF_8)
    }

    override fun base64Decode(value: String, charset: String): String {
        val decoded = decodeBase64Bytes("base64Decode", value, 0)
        return String(decoded, resolveCharset(charset))
    }

    override fun base64DecodeToByteArray(str: String?): ByteArray = base64DecodeToByteArray(str, 0)

    override fun base64DecodeToByteArray(str: String?, flags: Int): ByteArray {
        if (str.isNullOrBlank()) return ByteArray(0)
        return decodeBase64Bytes("base64DecodeToByteArray", str, flags)
    }

    override fun md5Encode(value: String): String {
        requireCodecInputWithinLimit("md5Encode", value)
        val digest = MessageDigest.getInstance("MD5")
            .digest(value.toByteArray(StandardCharsets.UTF_8))
        return toHexLower(digest)
    }

    override fun HMacHex(data: String, algorithm: String, key: String): String =
        toHexLower(computeHmac("HMacHex", data, algorithm, key))

    override fun HMacBase64(data: String, algorithm: String, key: String): String =
        Base64.getEncoder().encodeToString(computeHmac("HMacBase64", data, algorithm, key))

    override fun desEncodeToBase64String(data: String, key: String): String =
        BridgeSymmetricCryptoEngine.desEncodeToBase64String(data, key, null, null, maxCodecInputLength)

    override fun desEncodeToBase64String(data: String, key: String, transformation: String): String =
        BridgeSymmetricCryptoEngine.desEncodeToBase64String(data, key, transformation, null, maxCodecInputLength)

    override fun desEncodeToBase64String(data: String, key: String, transformation: String, iv: String?): String =
        BridgeSymmetricCryptoEngine.desEncodeToBase64String(data, key, transformation, iv, maxCodecInputLength)

    override fun desDecodeToString(data: String, key: String): String =
        BridgeSymmetricCryptoEngine.desDecodeToString(data, key, null, null, maxCodecInputLength)

    override fun desDecodeToString(data: String, key: String, transformation: String): String =
        BridgeSymmetricCryptoEngine.desDecodeToString(data, key, transformation, null, maxCodecInputLength)

    override fun desDecodeToString(data: String, key: String, transformation: String, iv: String?): String =
        BridgeSymmetricCryptoEngine.desDecodeToString(data, key, transformation, iv, maxCodecInputLength)

    override fun createSymmetricCrypto(transformation: String, key: Any?): BridgeSymmetricCrypto =
        BridgeSymmetricCryptoEngine.create(transformation, key, null, maxCodecInputLength)

    override fun createSymmetricCrypto(transformation: String, key: Any?, iv: Any?): BridgeSymmetricCrypto =
        BridgeSymmetricCryptoEngine.create(transformation, key, iv, maxCodecInputLength)

    override fun randomUUID(): String = UUID.randomUUID().toString()

    override fun getWebViewUA(): String = UrlTemplateBuilder.DEFAULT_USER_AGENT

    override fun toast(msg: Any?) {
        val text = msg?.toString().orEmpty()
        if (text.isNotEmpty()) {
            try {
                log("[toast] $text")
            } catch (_: Throwable) {
                // Safe no-op: toast must never fail source execution.
            }
        }
    }

    override fun longToast(msg: Any?) {
        val text = msg?.toString().orEmpty()
        if (text.isNotEmpty()) {
            try {
                log("[longToast] $text")
            } catch (_: Throwable) {
                // Safe no-op: longToast must never fail source execution.
            }
        }
    }

    override fun hexEncodeToString(value: String): String {
        requireCodecInputWithinLimit("hexEncodeToString", value)
        return toHexLower(value.toByteArray(StandardCharsets.UTF_8))
    }

    override fun hexDecodeToString(value: String): String {
        requireCodecInputWithinLimit("hexDecodeToString", value)
        val cleaned = value.trim().replace(" ", "")
        if (cleaned.isEmpty()) return ""
        require(cleaned.length % 2 == 0) { "Hex string length must be even" }
        val bytes = ByteArray(cleaned.length / 2)
        for (i in bytes.indices) {
            val hi = cleaned[i * 2].digitToInt(16)
            val lo = cleaned[i * 2 + 1].digitToInt(16)
            bytes[i] = ((hi shl 4) or lo).toByte()
        }
        return String(bytes, StandardCharsets.UTF_8)
    }

    override fun encodeURI(str: String): String = encodeURI(str, "UTF-8")

    override fun encodeURI(str: String, enc: String): String {
        requireCodecInputWithinLimit("encodeURI", str)
        return URLEncoder.encode(str, resolveCharset(enc))
    }

    override fun decodeURI(str: String): String = decodeURI(str, "UTF-8")

    override fun decodeURI(str: String, enc: String): String {
        requireCodecInputWithinLimit("decodeURI", str)
        return URLDecoder.decode(str, resolveCharset(enc))
    }

    override fun toURL(urlStr: String): BridgeUrl = toURL(urlStr, currentBaseUrl)

    override fun toURL(urlStr: String, baseUrl: String?): BridgeUrl {
        val resolved = UrlTemplateBuilder.resolveUrl(baseUrl ?: currentBaseUrl, urlStr)
        return BridgeUrl(resolved)
    }

    override fun timeFormat(time: Long): String =
        DEFAULT_TIME_FORMATTER.format(Instant.ofEpochMilli(time))

    override fun timeFormatUTC(time: Long, format: String, sh: Int): String =
        DateTimeFormatter.ofPattern(format)
            .withZone(ZoneOffset.ofHours(sh.coerceIn(-12, 14)))
            .format(Instant.ofEpochMilli(time))

    override fun put(key: String, value: String): String {
        userCtx.variableStore.put(key, value)
        return value
    }

    override fun get(key: String): String = userCtx.variableStore.get(key).orEmpty()

    override fun setContent(content: Any?) {
        currentContent = unwrapBridgeNode(content)
    }

    override fun setContent(content: Any?, baseUrl: String?) {
        currentContent = unwrapBridgeNode(content)
        if (!baseUrl.isNullOrBlank()) {
            currentBaseUrl = baseUrl
        }
    }

    override fun getString(ruleStr: String): String =
        evaluator().getString(ruleStr, currentContent, currentBaseUrl, isUrl = false)

    override fun getString(ruleStr: String, isUrl: Boolean): String =
        evaluator().getString(ruleStr, currentContent, currentBaseUrl, isUrl = isUrl)

    override fun getString(ruleStr: String, mContent: Any?): String =
        evaluator().getString(ruleStr, unwrapBridgeNode(mContent), currentBaseUrl, isUrl = false)

    override fun getString(ruleStr: String, mContent: Any?, isUrl: Boolean): String =
        evaluator().getString(ruleStr, unwrapBridgeNode(mContent), currentBaseUrl, isUrl = isUrl)

    override fun getStringList(ruleStr: String): ArrayList<String> =
        ArrayList(evaluator().getStringList(ruleStr, currentContent, currentBaseUrl, isUrl = false))

    override fun getStringList(ruleStr: String, mContent: Any?): ArrayList<String> =
        ArrayList(evaluator().getStringList(ruleStr, unwrapBridgeNode(mContent), currentBaseUrl, isUrl = false))

    override fun getStringList(ruleStr: String, mContent: Any?, isUrl: Boolean): ArrayList<String> =
        ArrayList(evaluator().getStringList(ruleStr, unwrapBridgeNode(mContent), currentBaseUrl, isUrl = isUrl))

    override fun getElements(ruleStr: String): ArrayList<BridgeElement> =
        evaluator().getElements(ruleStr, currentContent, currentBaseUrl)
            .mapTo(ArrayList()) { BridgeNodeRegistry.create(it.asRaw()) }

    override fun getElements(ruleStr: String, mContent: Any?): ArrayList<BridgeElement> =
        evaluator().getElements(ruleStr, unwrapBridgeNode(mContent), currentBaseUrl)
            .mapTo(ArrayList()) { BridgeNodeRegistry.create(it.asRaw()) }

    override fun t2s(text: String): String = userCtx.chineseConverter.t2s(text)

    override fun s2t(text: String): String = userCtx.chineseConverter.s2t(text)

    override fun log(msg: Any?): String {
        val text = msg?.toString().orEmpty().let {
            if (it.length > maxLogEntryLength) it.substring(0, maxLogEntryLength) else it
        }
        synchronized(logBuffer) {
            if (logBuffer.size >= maxLogs) {
                logBuffer.removeAt(0)
            }
            logBuffer.add(text)
        }
        logListener?.invoke(text)
        return text
    }

    override fun getLogs(): ArrayList<String> = synchronized(logBuffer) { ArrayList(logBuffer) }

    override fun webView(html: String?, url: String?, js: String?): String? {
        val webViewFetcher = userCtx.webViewFetcher ?: return null
        val targetUrl = url?.let { UrlTemplateBuilder.resolveUrl(currentBaseUrl, it) } ?: currentBaseUrl
        val effectiveRequest = consumeHttpBudgetAndApplyDeadline(
            HttpRequestSpec(
                url = targetUrl,
                method = "GET",
                headers = buildRequestHeaders(emptyMap(), targetUrl),
                body = html,
                webView = true,
            ),
        )
        val response = webViewFetcher.fetchWithWebView(
            request = effectiveRequest,
            webJs = js,
            sourceRegex = null,
        )
        persistCookies(response)
        return response.decodedBody()
    }

    override fun webViewGetSource(html: String?, url: String?, js: String?, sourceRegex: String?): String? {
        val webViewFetcher = userCtx.webViewFetcher ?: return null
        val targetUrl = url?.let { UrlTemplateBuilder.resolveUrl(currentBaseUrl, it) } ?: currentBaseUrl
        val effectiveRequest = consumeHttpBudgetAndApplyDeadline(
            HttpRequestSpec(
                url = targetUrl,
                method = "GET",
                headers = buildRequestHeaders(emptyMap(), targetUrl),
                body = html,
                webView = true,
            ),
        )
        val response = webViewFetcher.fetchWithWebView(
            request = effectiveRequest,
            webJs = js,
            sourceRegex = sourceRegex,
        )
        persistCookies(response)
        return response.decodedBody()
    }

    private fun executeHttp(request: HttpRequestSpec): BridgeHttpResponse {
        val effectiveRequest = consumeHttpBudgetAndApplyDeadline(request)
        val response = if (effectiveRequest.webView && userCtx.webViewFetcher != null) {
            userCtx.webViewFetcher.fetchWithWebView(effectiveRequest, null, null)
        } else {
            fetcher.fetch(effectiveRequest)
        }
        persistCookies(response)
        return BridgeHttpResponse(
            finalUrl = response.finalUrl,
            statusCode = response.statusCode,
            bodyText = response.decodedBody(effectiveRequest.charset),
            headerMap = response.headers,
        )
    }

    private fun consumeHttpBudgetAndApplyDeadline(request: HttpRequestSpec): HttpRequestSpec {
        val active = RhinoExecutionState.current()
        val counter = active?.httpCallsUsed ?: localHttpCallsUsed
        val limit = if (active != null) {
            minOf(maxHttpCallsPerScript, active.maxHttpCalls)
        } else {
            maxHttpCallsPerScript
        }
        if (counter.get() >= limit || counter.incrementAndGet() > limit) {
            throw RhinoExecutionException(
                "Rhino HTTP call budget exceeded ($limit calls per script execution)",
            )
        }
        if (active == null) return request
        val remainingNanos = active.deadlineNanos - System.nanoTime()
        if (remainingNanos <= 0L || Thread.currentThread().isInterrupted) {
            throw SandboxAbortError("Rhino deadline expired before HTTP call to ${request.url}")
        }
        val remainingMs = TimeUnit.NANOSECONDS.toMillis(remainingNanos)
        val effectiveTimeoutMs = minOf(request.timeoutMs ?: remainingMs, remainingMs).coerceAtLeast(100L)
        return request.copy(timeoutMs = effectiveTimeoutMs)
    }

    private fun requireCodecInputWithinLimit(opName: String, value: String) {
        require(value.length <= maxCodecInputLength) {
            "$opName input exceeds maximum length ($maxCodecInputLength)"
        }
    }

    private fun persistCookies(response: HttpResponseData) {
        if (bookSource.enabledCookieJar) {
            userCtx.cookieStore.mergeSetCookies(response.finalUrl, response.setCookieHeaders())
        }
    }

    private fun buildRequestHeaders(extraHeaders: Map<String, String>, resolvedUrl: String): Map<String, String> {
        val merged = LinkedHashMap<String, String>()
        merged["User-Agent"] = UrlTemplateBuilder.DEFAULT_USER_AGENT

        fun putCaseInsensitive(entries: Map<String, String>) {
            for ((k, v) in entries) {
                val existing = merged.keys.firstOrNull { it.equals(k, ignoreCase = true) }
                if (existing != null && existing != k) merged.remove(existing)
                merged[k] = v
            }
        }

        putCaseInsensitive(UrlTemplateBuilder.parseHeaderString(bookSource.header, currentBaseUrl))
        putCaseInsensitive(UrlTemplateBuilder.parseHeaderString(userCtx.loginHeader, currentBaseUrl))
        putCaseInsensitive(extraHeaders)

        if (bookSource.enabledCookieJar && merged.keys.none { it.equals("Cookie", ignoreCase = true) }) {
            val jarCookie = userCtx.cookieStore.getCookie(resolvedUrl)
            if (jarCookie.isNotEmpty()) merged["Cookie"] = jarCookie
        }
        return merged
    }

    private fun convertHeaders(headers: Map<*, *>?): Map<String, String> {
        if (headers.isNullOrEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        headers.forEach { (k, v) ->
            if (k != null && v != null) {
                out[k.toString()] = v.toString()
            }
        }
        return out
    }

    private fun unwrapBridgeNode(value: Any?): Any? = when (value) {
        is BridgeElement -> BridgeNodeRegistry.unwrap(value)
        else -> value
    }

    private fun evaluator(): RuleEvaluator = RuleEvaluator(
        sourceHash = sourceHash,
        userCtx = userCtx,
        compilerCache = compilerCache,
        jsEvaluator = jsEvaluator,
        baseUrl = currentBaseUrl,
        book = book,
    )

    private fun resolveCharset(name: String): Charset {
        val normalized = when (name.trim().uppercase()) {
            "GB2312", "GBK" -> "GB18030"
            else -> name.trim()
        }
        return runCatching { Charset.forName(normalized) }.getOrDefault(StandardCharsets.UTF_8)
    }

    private fun decodeBase64Bytes(opName: String, value: String, flags: Int): ByteArray {
        requireCodecInputWithinLimit(opName, value)
        val cleaned = value.trim().replace("\r", "").replace("\n", "")
        if (cleaned.isEmpty()) return ByteArray(0)
        return if ((flags and 8) != 0 || cleaned.contains('-') || cleaned.contains('_')) {
            Base64.getUrlDecoder().decode(padBase64(cleaned))
        } else {
            Base64.getDecoder().decode(padBase64(cleaned))
        }
    }

    private fun computeHmac(opName: String, data: String, algorithm: String, key: String): ByteArray {
        requireCodecInputWithinLimit(opName, data)
        requireCodecInputWithinLimit("$opName(key)", key)
        val jcaAlgorithm = resolveHmacAlgorithm(algorithm)
        val keyBytes = key.toByteArray(StandardCharsets.UTF_8)
        require(keyBytes.isNotEmpty()) { "$opName key must not be empty" }
        val mac = Mac.getInstance(jcaAlgorithm)
        mac.init(SecretKeySpec(keyBytes, jcaAlgorithm))
        return mac.doFinal(data.toByteArray(StandardCharsets.UTF_8))
    }

    private fun resolveHmacAlgorithm(rawAlgorithm: String): String {
        val normalized = rawAlgorithm.trim().uppercase()
            .replace("-", "")
            .replace("_", "")
        return ALLOWED_HMAC_ALGORITHMS[normalized]
            ?: throw IllegalArgumentException("Unsupported HMAC algorithm: $rawAlgorithm")
    }

    private fun toHexLower(bytes: ByteArray): String = buildString(bytes.size * 2) {
        for (b in bytes) {
            append(HEX_DIGITS[(b.toInt() ushr 4) and 0x0F])
            append(HEX_DIGITS[b.toInt() and 0x0F])
        }
    }

    private fun padBase64(s: String): String = when (s.length % 4) {
        2 -> "$s=="
        3 -> "$s="
        else -> s
    }

    companion object {
        const val DEFAULT_MAX_CODEC_INPUT_LENGTH: Int = 1_048_576
        private const val HEX_DIGITS = "0123456789abcdef"
        private val ALLOWED_HMAC_ALGORITHMS: Map<String, String> = mapOf(
            "HMACMD5" to "HmacMD5",
            "MD5" to "HmacMD5",
            "HMACSHA1" to "HmacSHA1",
            "SHA1" to "HmacSHA1",
            "HMACSHA224" to "HmacSHA224",
            "SHA224" to "HmacSHA224",
            "HMACSHA256" to "HmacSHA256",
            "SHA256" to "HmacSHA256",
            "HMACSHA384" to "HmacSHA384",
            "SHA384" to "HmacSHA384",
            "HMACSHA512" to "HmacSHA512",
            "SHA512" to "HmacSHA512",
        )
        private val DEFAULT_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm")
            .withZone(ZoneOffset.ofHours(8))
    }
}

class DefaultSourceBridge(
    private val bookSource: BookSource,
    private val userCtx: UserSourceContext,
) : SourceBridge {
    override fun getKey(): String = bookSource.bookSourceUrl
    override fun getBookSourceUrl(): String = bookSource.bookSourceUrl
    override fun getVariable(): String = userCtx.sourceVariable.orEmpty()
    override fun setVariable(variable: String?) {
        userCtx.sourceVariable = variable
    }
    override fun getLoginHeader(): String? = userCtx.loginHeader
    override fun getLoginHeaderMap(): Map<String, String> =
        UrlTemplateBuilder.parseHeaderString(userCtx.loginHeader, bookSource.bookSourceUrl)
    override fun getHeader(): String? = bookSource.header
}

class DefaultCookieBridge(
    private val userCtx: UserSourceContext,
) : CookieBridge {
    override fun getCookie(url: String): String = userCtx.cookieStore.getCookie(url)
    override fun setCookie(url: String, cookie: String) = userCtx.cookieStore.setCookie(url, cookie)
    override fun removeCookie(url: String) = userCtx.cookieStore.removeCookie(url)
}
