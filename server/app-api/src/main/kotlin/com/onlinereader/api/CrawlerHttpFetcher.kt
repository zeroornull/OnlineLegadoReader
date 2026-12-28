package com.onlinereader.api

import com.onlinereader.crawler.HostCircuitOpenException
import com.onlinereader.crawler.HostRateLimiter
import com.onlinereader.crawler.SafeHttpClient
import com.onlinereader.crawler.SsrfBlockedException
import com.onlinereader.crawler.SsrfGuard
import com.onlinereader.source.http.CharsetDecoderUtil
import com.onlinereader.source.http.HttpFetcher
import com.onlinereader.source.http.HttpRequestSpec
import com.onlinereader.source.http.HttpResponseData
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.SocketTimeoutException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Carries per-source Legado `concurrentRate` bounds into [CrawlerHttpFetcher] without altering
 * `core-source`'s synchronous [HttpFetcher] contract.
 *
 * Implements [ThreadContextElement] so values installed via `withContext(SourceRateLimitContext(...))`
 * propagate across `runInterruptible(Dispatchers.IO)` and are restored cleanly when the call ends.
 */
class SourceRateLimitContext(
    val minIntervalMs: Long,
    val burstCapacity: Int,
) : AbstractCoroutineContextElement(Key), ThreadContextElement<SourceRateLimitContext?> {
    init {
        require(minIntervalMs >= 0L) { "minIntervalMs must be >= 0" }
        require(burstCapacity >= 1) { "burstCapacity must be >= 1" }
    }

    override fun updateThreadContext(context: CoroutineContext): SourceRateLimitContext? {
        val previous = currentThreadLocal.get()
        currentThreadLocal.set(this)
        return previous
    }

    override fun restoreThreadContext(context: CoroutineContext, oldState: SourceRateLimitContext?) {
        if (oldState == null) {
            currentThreadLocal.remove()
        } else {
            currentThreadLocal.set(oldState)
        }
    }

    companion object Key : CoroutineContext.Key<SourceRateLimitContext> {
        private val currentThreadLocal = ThreadLocal<SourceRateLimitContext?>()

        fun current(): SourceRateLimitContext? = currentThreadLocal.get()
    }
}

/**
 * Bridges `core-source`'s synchronous [HttpFetcher] contract onto `core-crawler`'s
 * SSRF-hardened [SafeHttpClient] and per-host [HostRateLimiter].
 *
 * Supports GET, POST, and HEAD requests, propagates custom headers, POST body/mediaType
 * (capped at [maxPostBodyBytes]), enforces per-hop redirect permits/circuit checks,
 * honors remaining caller deadlines (aborting cleanly when `timeoutMs <= 0`),
 * preserves raw `bodyBytes` and multi-value response headers (including `Set-Cookie`),
 * and leaves charset decoding to [HttpResponseData.decodedBody].
 */
class CrawlerHttpFetcher(
    private val httpClient: SafeHttpClient,
    private val rateLimiter: HostRateLimiter,
    private val defaultTimeoutMs: Long = 15_000L,
    private val maxTimeoutMs: Long = 15_000L,
    private val maxPostBodyBytes: Int = DEFAULT_MAX_POST_BODY_BYTES,
) : HttpFetcher {

    init {
        require(defaultTimeoutMs > 0L) { "defaultTimeoutMs must be > 0" }
        require(maxTimeoutMs > 0L) { "maxTimeoutMs must be > 0" }
        require(maxPostBodyBytes > 0) { "maxPostBodyBytes must be > 0" }
    }

    override fun fetch(request: HttpRequestSpec): HttpResponseData {
        val rawTimeoutMs = request.timeoutMs ?: defaultTimeoutMs
        if (rawTimeoutMs <= 0L) {
            throw SocketTimeoutException("Request deadline expired before fetch (timeoutMs=$rawTimeoutMs)")
        }
        val timeoutMs = rawTimeoutMs.coerceAtMost(maxTimeoutMs)

        val method = request.method.trim().uppercase().ifEmpty { "GET" }
        require(method in ALLOWED_METHODS) { "Unsupported HTTP method: $method" }

        val bodyBytes = if (method == "POST" && request.body != null) {
            val rawBody = request.body!!
            if (rawBody.length > maxPostBodyBytes) {
                throw IllegalArgumentException(
                    "Outbound POST body exceeds maximum size of $maxPostBodyBytes bytes",
                )
            }
            val charset = CharsetDecoderUtil.resolveCharset(request.charset) ?: Charsets.UTF_8
            val encoded = rawBody.toByteArray(charset)
            if (encoded.size > maxPostBodyBytes) {
                throw IllegalArgumentException(
                    "Outbound POST body (${encoded.size} bytes) exceeds maximum size of $maxPostBodyBytes bytes",
                )
            }
            encoded
        } else {
            null
        }

        val validatedUri = SsrfGuard.validateUrl(
            request.url,
            allowPrivateHosts = httpClient.allowPrivateHosts,
            allowBenchmarkFakeIp = httpClient.allowBenchmarkFakeIp,
        )
        val host = validatedUri.host?.lowercase()
            ?: throw SsrfBlockedException("Missing host in URL: ${request.url}")

        val contentType = request.mediaType?.takeIf { it.isNotBlank() }
            ?: request.headers.entries.firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }?.value
            ?: if (method == "POST") DEFAULT_POST_MEDIA_TYPE else null

        val override = SourceRateLimitContext.current()

        return runBlocking {
            withTimeout(timeoutMs) {
                rateLimiter.withPermit(
                    host = host,
                    minIntervalOverrideMs = override?.minIntervalMs,
                    burstOverride = override?.burstCapacity,
                ) {
                    try {
                        val startedNs = System.nanoTime()
                        val result = httpClient.fetchAsync(
                            url = validatedUri.toString(),
                            headers = request.headers,
                            method = method,
                            requestBody = bodyBytes,
                            requestContentType = contentType,
                            perHopPermit = { hopHost ->
                                rateLimiter.ensureCircuitClosed(hopHost)
                                rateLimiter.acquireToken(
                                    host = hopHost,
                                    minIntervalOverrideMs = override?.minIntervalMs,
                                    burstOverride = override?.burstCapacity,
                                )
                            },
                        )
                        val elapsedMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)
                        val response = HttpResponseData(
                            finalUrl = result.finalUrl,
                            statusCode = result.statusCode,
                            headers = result.headers,
                            body = "",
                            bodyBytes = result.body,
                            contentType = result.contentType,
                        )
                        val retryAfterMs = response.retryAfterMs
                        when {
                            result.statusCode == 429 ||
                                result.statusCode == 403 ||
                                (result.statusCode == 503 && retryAfterMs != null) -> {
                                rateLimiter.recordRateLimit(
                                    host = host,
                                    retryAfterMs = retryAfterMs,
                                    statusCode = result.statusCode,
                                )
                            }
                            result.statusCode in 200..399 -> {
                                rateLimiter.recordSuccess(host = host, latencyMs = elapsedMs)
                            }
                        }
                        response
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (se: SsrfBlockedException) {
                        throw se
                    } catch (hce: HostCircuitOpenException) {
                        throw hce
                    } catch (e: Exception) {
                        SsrfGuard.unwrapSsrfException(e)?.let { throw it }
                        rateLimiter.recordFailure(host)
                        throw e
                    }
                }
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_POST_BODY_BYTES: Int = 1024 * 1024 // 1 MiB
        private val ALLOWED_METHODS = setOf("GET", "POST", "HEAD")
        private const val DEFAULT_POST_MEDIA_TYPE = "application/x-www-form-urlencoded; charset=UTF-8"
    }
}
