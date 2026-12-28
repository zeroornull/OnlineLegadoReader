package com.onlinereader.source.http

import org.mozilla.universalchardet.UniversalDetector
import java.io.IOException
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

const val MIN_RETRY_AFTER_MS: Long = 1_000L
const val MAX_RETRY_AFTER_MS: Long = 120_000L

/**
 * Parses an HTTP `Retry-After` header value (integer delta-seconds or RFC-1123 HTTP-date)
 * into milliseconds clamped to `[MIN_RETRY_AFTER_MS, MAX_RETRY_AFTER_MS]` (`1_000L..120_000L`).
 *
 * Returns `null` for blank, non-positive, past, or malformed values.
 */
fun parseRetryAfterMs(headerValue: String?, nowMs: Long = System.currentTimeMillis()): Long? {
    val trimmed = headerValue?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (trimmed.all { it in '0'..'9' }) {
        val seconds = trimmed.toLongOrNull() ?: return null
        if (seconds <= 0L) return null
        val millis = if (seconds > Long.MAX_VALUE / 1_000L) Long.MAX_VALUE else seconds * 1_000L
        return millis.coerceIn(MIN_RETRY_AFTER_MS, MAX_RETRY_AFTER_MS)
    }
    return runCatching {
        val targetMs = ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME)
            .toInstant()
            .toEpochMilli()
        val deltaMs = targetMs - nowMs
        if (deltaMs <= 0L) null else deltaMs.coerceIn(MIN_RETRY_AFTER_MS, MAX_RETRY_AFTER_MS)
    }.getOrNull()
}

/**
 * Typed exception carrying an upstream HTTP status code and optional parsed `Retry-After` delay
 * so callers (such as rate limiters and offline cache runners) can apply backoff instead of
 * rapid-retrying rate-limited responses.
 */
open class HttpStatusException(
    val statusCode: Int,
    val url: String,
    val retryAfterMs: Long? = null,
    message: String = buildString {
        append("HTTP ").append(statusCode).append(" for ").append(url)
        if (retryAfterMs != null) {
            append(" (retryAfterMs=").append(retryAfterMs).append(')')
        }
    },
    cause: Throwable? = null,
) : IOException(message, cause)

/**
 * Outbound HTTP request specification produced by Legado URL template expansion.
 * Implemented outside core-source (e.g. via core-crawler's SafeHttpClient + HostRateLimiter)
 * to avoid circular module dependencies.
 */
data class HttpRequestSpec(
    val url: String,
    val method: String = "GET",
    val headers: Map<String, String> = emptyMap(),
    val body: String? = null,
    val charset: String? = null,
    val retry: Int = 0,
    val webView: Boolean = false,
    val mediaType: String? = null,
    val timeoutMs: Long? = null,
)

data class HttpResponseData(
    val finalUrl: String,
    val statusCode: Int = 200,
    val headers: Map<String, List<String>> = emptyMap(),
    val body: String = "",
    val bodyBytes: ByteArray? = null,
    val contentType: String? = null,
) {
    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()

    fun headerValues(name: String): List<String> =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value.orEmpty()

    fun setCookieHeaders(): List<String> = headerValues("Set-Cookie")

    /**
     * Parsed `Retry-After` delay in milliseconds (case-insensitive header lookup), or `null`
     * when absent, past, non-positive, or malformed.
     */
    val retryAfterMs: Long?
        get() = retryAfterMs(System.currentTimeMillis())

    fun retryAfterMs(nowMs: Long): Long? =
        headerValues("Retry-After").firstNotNullOfOrNull { parseRetryAfterMs(it, nowMs) }

    fun decodedBody(preferredCharset: String? = null): String {
        if (body.isNotEmpty() || bodyBytes == null) return body
        return CharsetDecoderUtil.decode(bodyBytes, preferredCharset, contentType ?: header("Content-Type"))
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is HttpResponseData) return false
        return finalUrl == other.finalUrl &&
            statusCode == other.statusCode &&
            headers == other.headers &&
            body == other.body &&
            contentType == other.contentType &&
            (bodyBytes contentEquals other.bodyBytes)
    }

    override fun hashCode(): Int {
        var result = finalUrl.hashCode()
        result = 31 * result + statusCode
        result = 31 * result + headers.hashCode()
        result = 31 * result + body.hashCode()
        result = 31 * result + (bodyBytes?.contentHashCode() ?: 0)
        result = 31 * result + (contentType?.hashCode() ?: 0)
        return result
    }
}

fun interface HttpFetcher {
    fun fetch(request: HttpRequestSpec): HttpResponseData
}

/**
 * Optional hook for future headless Chromium (CDP) sidecar handling Legado webView sources.
 */
fun interface WebViewFetcher {
    fun fetchWithWebView(
        request: HttpRequestSpec,
        webJs: String?,
        sourceRegex: String?,
    ): HttpResponseData
}

object CharsetDecoderUtil {
    private val contentTypeCharsetRegex = Regex("""charset\s*=\s*["']?([A-Za-z0-9._-]+)["']?""", RegexOption.IGNORE_CASE)
    private val metaCharsetRegex = Regex("""<meta[^>]+charset\s*=\s*["']?([A-Za-z0-9._-]+)["']?""", RegexOption.IGNORE_CASE)

    fun decode(bytes: ByteArray, preferredCharset: String? = null, contentType: String? = null): String {
        if (bytes.isEmpty()) return ""
        val charset = resolveEffectiveCharset(bytes, preferredCharset, contentType)
        return String(bytes, charset).removePrefix("\uFEFF")
    }

    fun resolveEffectiveCharset(
        bytes: ByteArray,
        preferredCharset: String? = null,
        contentType: String? = null,
    ): Charset = resolveCharset(preferredCharset)
        ?: extractCharsetFromHeader(contentType)?.let(::resolveCharset)
        ?: extractCharsetFromHead(bytes)?.let(::resolveCharset)
        ?: detectCharset(bytes)
        ?: StandardCharsets.UTF_8

    fun detectCharsetName(
        bytes: ByteArray,
        preferredCharset: String? = null,
        contentType: String? = null,
    ): String = if (bytes.isEmpty()) {
        (resolveCharset(preferredCharset) ?: extractCharsetFromHeader(contentType)?.let(::resolveCharset) ?: StandardCharsets.UTF_8).name()
    } else {
        resolveEffectiveCharset(bytes, preferredCharset, contentType).name()
    }

    fun resolveCharset(name: String?): Charset? {
        val cleaned = name?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val normalized = when (cleaned.uppercase()) {
            "GB2312", "GBK" -> "GB18030"
            else -> cleaned
        }
        return runCatching { Charset.forName(normalized) }.getOrNull()
    }

    private fun extractCharsetFromHeader(contentType: String?): String? {
        if (contentType.isNullOrBlank()) return null
        return contentTypeCharsetRegex.find(contentType)?.groupValues?.getOrNull(1)
    }

    private fun extractCharsetFromHead(bytes: ByteArray): String? {
        val head = String(bytes, 0, minOf(bytes.size, 2048), StandardCharsets.ISO_8859_1)
        return metaCharsetRegex.find(head)?.groupValues?.getOrNull(1)
    }

    private fun detectCharset(bytes: ByteArray): Charset? {
        val detector = UniversalDetector(null)
        detector.handleData(bytes, 0, minOf(bytes.size, 65_536))
        detector.dataEnd()
        val detected = detector.detectedCharset
        detector.reset()
        return resolveCharset(detected)
    }
}
