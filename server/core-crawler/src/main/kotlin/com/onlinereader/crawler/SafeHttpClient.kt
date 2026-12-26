package com.onlinereader.crawler

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.mozilla.universalchardet.UniversalDetector
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class ResponseBodyTooLargeException(message: String) : IOException(message)

/**
 * Charset detection and decoding helper supporting UTF-8, GBK, GB2312, and GB18030
 * via Content-Type header, BOM, HTML <meta> sniff, and juniversalchardet fallback.
 */
object CharsetSniffer {
    private val contentTypeCharsetRegex = Regex("""charset\s*=\s*["']?([A-Za-z0-9._-]+)["']?""", RegexOption.IGNORE_CASE)
    private val metaCharsetRegex = Regex("""<meta\b[^>]*\bcharset\s*=\s*["']?([A-Za-z0-9._-]+)["']?""", RegexOption.IGNORE_CASE)
    private val metaHttpEquivRegex = Regex(
        """<meta\b[^>]*http-equiv\s*=\s*["']?content-type["']?[^>]*content\s*=\s*["'][^"']*charset\s*=\s*([A-Za-z0-9._-]+)""",
        RegexOption.IGNORE_CASE,
    )
    private val metaContentFirstRegex = Regex(
        """<meta\b[^>]*content\s*=\s*["'][^"']*charset\s*=\s*([A-Za-z0-9._-]+)[^"']*["'][^>]*http-equiv\s*=\s*["']?content-type["']?""",
        RegexOption.IGNORE_CASE,
    )

    val GB18030: Charset = Charset.forName("GB18030")

    fun resolveCharsetOrNull(name: String?): Charset? {
        val raw = name?.trim()?.trim('"', '\'') ?: return null
        if (raw.isEmpty()) return null
        val normalized = when (raw.lowercase()) {
            "gbk", "gb2312", "gb_2312", "gb_2312-80", "x-gbk", "cp936", "ms936", "csgb2312" -> "GB18030"
            "utf8" -> "UTF-8"
            else -> raw
        }
        return try {
            Charset.forName(normalized)
        } catch (_: Exception) {
            null
        }
    }

    fun detectCharset(
        body: ByteArray,
        contentType: String? = null,
        explicitCharset: String? = null,
    ): Charset {
        resolveCharsetOrNull(explicitCharset)?.let { return it }
        detectBomCharset(body)?.let { return it }
        extractHeaderCharset(contentType)?.let { return it }
        extractHtmlMetaCharset(body)?.let { return it }
        detectUniversalCharset(body)?.let { return it }

        if (isValidUtf8(body)) {
            return Charsets.UTF_8
        }
        return GB18030
    }

    fun decode(
        body: ByteArray,
        contentType: String? = null,
        explicitCharset: String? = null,
    ): String {
        val charset = detectCharset(body, contentType, explicitCharset)
        return decodeWithCharset(body, charset)
    }

    fun decodeWithCharset(body: ByteArray, charset: Charset): String {
        if (body.isEmpty()) return ""
        val offset = when {
            charset == Charsets.UTF_8 && body.size >= 3 &&
                (body[0].toInt() and 0xFF) == 0xEF &&
                (body[1].toInt() and 0xFF) == 0xBB &&
                (body[2].toInt() and 0xFF) == 0xBF -> 3
            charset == Charsets.UTF_16BE && body.size >= 2 &&
                (body[0].toInt() and 0xFF) == 0xFE &&
                (body[1].toInt() and 0xFF) == 0xFF -> 2
            charset == Charsets.UTF_16LE && body.size >= 2 &&
                (body[0].toInt() and 0xFF) == 0xFF &&
                (body[1].toInt() and 0xFF) == 0xFE -> 2
            else -> 0
        }
        return String(body, offset, body.size - offset, charset)
    }

    private fun detectBomCharset(body: ByteArray): Charset? {
        if (body.size >= 3 &&
            (body[0].toInt() and 0xFF) == 0xEF &&
            (body[1].toInt() and 0xFF) == 0xBB &&
            (body[2].toInt() and 0xFF) == 0xBF
        ) {
            return Charsets.UTF_8
        }
        if (body.size >= 2) {
            val b0 = body[0].toInt() and 0xFF
            val b1 = body[1].toInt() and 0xFF
            if (b0 == 0xFE && b1 == 0xFF) return Charsets.UTF_16BE
            if (b0 == 0xFF && b1 == 0xFE) return Charsets.UTF_16LE
        }
        return null
    }

    private fun extractHeaderCharset(contentType: String?): Charset? {
        if (contentType.isNullOrBlank()) return null
        val match = contentTypeCharsetRegex.find(contentType) ?: return null
        return resolveCharsetOrNull(match.groupValues[1])
    }

    private fun extractHtmlMetaCharset(body: ByteArray): Charset? {
        if (body.isEmpty()) return null
        val headLen = minOf(body.size, 8192)
        val asciiHead = String(body, 0, headLen, Charsets.ISO_8859_1)
        val candidate = metaHttpEquivRegex.find(asciiHead)?.groupValues?.get(1)
            ?: metaContentFirstRegex.find(asciiHead)?.groupValues?.get(1)
            ?: metaCharsetRegex.find(asciiHead)?.groupValues?.get(1)
            ?: return null
        return resolveCharsetOrNull(candidate)
    }

    private fun detectUniversalCharset(body: ByteArray): Charset? {
        if (body.isEmpty()) return null
        val detector = UniversalDetector(null)
        val sampleLen = minOf(body.size, 65_536)
        detector.handleData(body, 0, sampleLen)
        detector.dataEnd()
        val detected = detector.detectedCharset
        detector.reset()
        return resolveCharsetOrNull(detected)
    }

    private fun isValidUtf8(body: ByteArray): Boolean {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(body))
            true
        } catch (_: CharacterCodingException) {
            false
        }
    }
}

data class FetchResult(
    val finalUrl: String,
    val statusCode: Int,
    val contentType: String?,
    val body: ByteArray,
    val headers: Map<String, List<String>> = emptyMap(),
    val detectedCharset: String = CharsetSniffer.detectCharset(body, contentType).name(),
) {
    fun bodyAsString(overrideCharset: String? = null): String {
        val charset = CharsetSniffer.resolveCharsetOrNull(overrideCharset)
            ?: CharsetSniffer.resolveCharsetOrNull(detectedCharset)
            ?: CharsetSniffer.detectCharset(body, contentType)
        return CharsetSniffer.decodeWithCharset(body, charset)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FetchResult) return false
        return finalUrl == other.finalUrl &&
            statusCode == other.statusCode &&
            contentType == other.contentType &&
            body.contentEquals(other.body) &&
            headers == other.headers &&
            detectedCharset == other.detectedCharset
    }

    override fun hashCode(): Int {
        var result = finalUrl.hashCode()
        result = 31 * result + statusCode
        result = 31 * result + (contentType?.hashCode() ?: 0)
        result = 31 * result + body.contentHashCode()
        result = 31 * result + headers.hashCode()
        result = 31 * result + detectedCharset.hashCode()
        return result
    }
}

/**
 * Shared HTTP client factory with DNS-level SSRF guard, per-hop redirect validation,
 * bounded HTTP/2 Keep-Alive connection pool, response byte cap, and charset-aware decoding.
 *
 * [allowPrivateHosts] defaults to `false` and should ONLY be enabled in deterministic
 * localhost unit tests.
 */
class SafeHttpClient(
    private val maxRedirects: Int = 5,
    connectTimeoutSeconds: Long = 5,
    readTimeoutSeconds: Long = 10,
    private val userAgent: String = "online-reader/0.1 (+self-hosted)",
    writeTimeoutSeconds: Long = readTimeoutSeconds,
    callTimeoutSeconds: Long = connectTimeoutSeconds + readTimeoutSeconds,
    maxIdleConnections: Int = 32,
    keepAliveDurationSeconds: Long = 300,
    private val defaultMaxBodyBytes: Int = 4 * 1024 * 1024,
    dns: Dns = Dns.SYSTEM,
    val allowPrivateHosts: Boolean = false,
    interceptors: List<Interceptor> = emptyList(),
) : AutoCloseable {

    init {
        require(maxRedirects >= 0) { "maxRedirects must be >= 0" }
        require(maxIdleConnections >= 0) { "maxIdleConnections must be >= 0" }
        require(keepAliveDurationSeconds > 0L) { "keepAliveDurationSeconds must be > 0" }
        require(defaultMaxBodyBytes > 0) { "defaultMaxBodyBytes must be > 0" }
    }

    val client: OkHttpClient = OkHttpClient.Builder()
        .dns(SafeDns(delegate = dns, allowPrivateHosts = allowPrivateHosts))
        .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
        .followRedirects(false)
        .followSslRedirects(false)
        .connectionPool(ConnectionPool(maxIdleConnections, keepAliveDurationSeconds, TimeUnit.SECONDS))
        .connectTimeout(connectTimeoutSeconds, TimeUnit.SECONDS)
        .readTimeout(readTimeoutSeconds, TimeUnit.SECONDS)
        .writeTimeout(writeTimeoutSeconds, TimeUnit.SECONDS)
        .callTimeout(callTimeoutSeconds, TimeUnit.SECONDS)
        .apply {
            interceptors.forEach { addInterceptor(it) }
        }
        .build()

    fun fetch(
        url: String,
        headers: Map<String, String> = emptyMap(),
        maxBodyBytes: Int = defaultMaxBodyBytes,
        method: String = "GET",
        requestBody: ByteArray? = null,
        requestContentType: String? = null,
        hostGuard: ((host: String) -> Unit)? = null,
    ): FetchResult {
        require(maxBodyBytes > 0) { "maxBodyBytes must be positive" }
        var currentUri = SsrfGuard.validateUrl(url, allowPrivateHosts)
        var currentMethod = method.uppercase()
        var currentBody = requestBody
        var currentHeaders = headers
        var hops = 0

        while (true) {
            val request = buildRequest(currentUri, currentMethod, currentHeaders, currentBody, requestContentType)
            var nextRedirect: RedirectState? = null
            client.newCall(request).execute().use { response ->
                val redirect = nextRedirectState(
                    originalUrl = url,
                    currentUri = currentUri,
                    currentMethod = currentMethod,
                    currentHeaders = currentHeaders,
                    currentBody = currentBody,
                    hops = hops,
                    response = response,
                )
                if (redirect != null) {
                    nextRedirect = redirect
                } else {
                    return readFetchResult(currentUri, response, maxBodyBytes)
                }
            }
            val redirect = nextRedirect!!
            // Run redirect host guard after closing the previous response so no connection is held.
            hostGuard?.invoke(redirect.nextUri.host.lowercase())
            currentUri = redirect.nextUri
            currentMethod = redirect.nextMethod
            currentHeaders = redirect.nextHeaders
            currentBody = redirect.nextBody
            hops = redirect.nextHops
        }
    }

    suspend fun fetchAsync(
        url: String,
        headers: Map<String, String> = emptyMap(),
        maxBodyBytes: Int = defaultMaxBodyBytes,
        method: String = "GET",
        requestBody: ByteArray? = null,
        requestContentType: String? = null,
        perHopPermit: (suspend (host: String) -> Unit)? = null,
    ): FetchResult {
        require(maxBodyBytes > 0) { "maxBodyBytes must be positive" }
        var currentUri = SsrfGuard.validateUrl(url, allowPrivateHosts)
        var currentMethod = method.uppercase()
        var currentBody = requestBody
        var currentHeaders = headers
        var hops = 0

        while (true) {
            val request = buildRequest(currentUri, currentMethod, currentHeaders, currentBody, requestContentType)
            val call = client.newCall(request)
            val response = call.awaitResponse()
            var nextRedirect: RedirectState? = null
            val result = try {
                response.use { resp ->
                    val redirect = nextRedirectState(
                        originalUrl = url,
                        currentUri = currentUri,
                        currentMethod = currentMethod,
                        currentHeaders = currentHeaders,
                        currentBody = currentBody,
                        hops = hops,
                        response = resp,
                    )
                    if (redirect != null) {
                        nextRedirect = redirect
                        null
                    } else {
                        withContext(Dispatchers.IO) {
                            readFetchResult(currentUri, resp, maxBodyBytes) {
                                coroutineContext.ensureActive()
                            }
                        }
                    }
                }
            } catch (ce: CancellationException) {
                call.cancel()
                throw ce
            }
            if (result != null) {
                return result
            }
            val redirect = nextRedirect!!
            // Run per-hop permit/guard after closing the previous response so no connection is held.
            perHopPermit?.invoke(redirect.nextUri.host.lowercase())
            currentUri = redirect.nextUri
            currentMethod = redirect.nextMethod
            currentHeaders = redirect.nextHeaders
            currentBody = redirect.nextBody
            hops = redirect.nextHops
        }
    }

    override fun close() {
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    private data class RedirectState(
        val nextUri: URI,
        val nextMethod: String,
        val nextHeaders: Map<String, String>,
        val nextBody: ByteArray?,
        val nextHops: Int,
    )

    private fun buildRequest(
        uri: URI,
        method: String,
        headers: Map<String, String>,
        body: ByteArray?,
        contentType: String?,
    ): Request {
        val builder = Request.Builder()
            .url(uri.toString())
            .header("User-Agent", userAgent)
        headers.forEach { (k, v) -> builder.header(k, v) }

        val okBody = when {
            body != null -> body.toRequestBody(contentType?.toMediaTypeOrNull())
            method in setOf("POST", "PUT", "PATCH") -> ByteArray(0).toRequestBody(contentType?.toMediaTypeOrNull())
            else -> null
        }
        builder.method(method, okBody)
        return builder.build()
    }

    private fun nextRedirectState(
        originalUrl: String,
        currentUri: URI,
        currentMethod: String,
        currentHeaders: Map<String, String>,
        currentBody: ByteArray?,
        hops: Int,
        response: Response,
    ): RedirectState? {
        if (response.code !in REDIRECT_STATUS_CODES) return null
        val location = response.header("Location")
            ?: throw IOException("Redirect (${response.code}) without Location header from $currentUri")
        if (hops >= maxRedirects) {
            throw IOException("Exceeded max redirects ($maxRedirects) starting from $originalUrl")
        }
        val resolved = try {
            currentUri.resolve(location.trim())
        } catch (e: Exception) {
            throw SsrfBlockedException("Malformed redirect Location '$location' from $currentUri")
        }
        val validatedNext = SsrfGuard.validateUrl(resolved.toString(), allowPrivateHosts)

        val sameOrigin = currentUri.scheme.equals(validatedNext.scheme, ignoreCase = true) &&
            currentUri.host.equals(validatedNext.host, ignoreCase = true) &&
            effectivePort(currentUri) == effectivePort(validatedNext)
        val preserveMethod = response.code == 307 || response.code == 308
        val nextMethod = if (preserveMethod || currentMethod == "HEAD") currentMethod else "GET"
        val nextBody = if (preserveMethod) currentBody else null

        val filteredHeaders = currentHeaders.filterKeys { key ->
            val dropCrossOrigin = !sameOrigin && (
                key.equals("Authorization", ignoreCase = true) ||
                    key.equals("Proxy-Authorization", ignoreCase = true) ||
                    key.equals("Cookie", ignoreCase = true) ||
                    key.equals("Host", ignoreCase = true) ||
                    key.equals("X-Api-Key", ignoreCase = true) ||
                    key.equals("Referer", ignoreCase = true)
                )
            val dropBodyHeader = !preserveMethod && nextMethod == "GET" && (
                key.equals("Content-Type", ignoreCase = true) ||
                    key.equals("Content-Length", ignoreCase = true) ||
                    key.equals("Transfer-Encoding", ignoreCase = true)
                )
            !dropCrossOrigin && !dropBodyHeader
        }

        return RedirectState(
            nextUri = validatedNext,
            nextMethod = nextMethod,
            nextHeaders = filteredHeaders,
            nextBody = nextBody,
            nextHops = hops + 1,
        )
    }

    private fun readFetchResult(
        uri: URI,
        response: Response,
        maxBodyBytes: Int,
        checkActive: () -> Unit = {},
    ): FetchResult {
        val responseBody = response.body
        val declaredLength = responseBody.contentLength()
        if (declaredLength > maxBodyBytes) {
            throw ResponseBodyTooLargeException(
                "Response Content-Length ($declaredLength) exceeded limit of $maxBodyBytes bytes for $uri",
            )
        }

        val bodyBytes = responseBody.byteStream().use { input ->
            val buffer = ByteArray(8192)
            val initialSize = if (declaredLength in 1..65_536) declaredLength.toInt() else 8192
            val out = ByteArrayOutputStream(initialSize)
            var total = 0
            while (true) {
                checkActive()
                val read = input.read(buffer)
                if (read == -1) break
                total += read
                if (total > maxBodyBytes) {
                    throw ResponseBodyTooLargeException(
                        "Response body exceeded limit of $maxBodyBytes bytes for $uri",
                    )
                }
                out.write(buffer, 0, read)
            }
            out.toByteArray()
        }

        val contentType = response.header("Content-Type")
        val charset = CharsetSniffer.detectCharset(bodyBytes, contentType).name()
        return FetchResult(
            finalUrl = uri.toString(),
            statusCode = response.code,
            contentType = contentType,
            body = bodyBytes,
            headers = response.headers.toMultimap(),
            detectedCharset = charset,
        )
    }

    companion object {
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)
    }

    private fun effectivePort(uri: URI): Int = when {
        uri.port != -1 -> uri.port
        uri.scheme.equals("https", ignoreCase = true) -> 443
        else -> 80
    }

    private suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation {
            cancel()
        }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) {
                    cont.resumeWithException(e)
                }
            }

            override fun onResponse(call: Call, response: Response) {
                if (cont.isActive) {
                    cont.resume(response)
                } else {
                    response.close()
                }
            }
        })
    }
}
