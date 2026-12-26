package com.onlinereader.api

import com.onlinereader.crawler.HostRateLimiter
import com.onlinereader.crawler.SafeHttpClient
import com.onlinereader.crawler.SsrfBlockedException
import com.onlinereader.crawler.SsrfGuard
import com.onlinereader.source.http.CharsetDecoderUtil
import com.onlinereader.source.http.HttpFetcher
import com.onlinereader.source.http.HttpRequestSpec
import com.onlinereader.source.http.HttpResponseData
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Bridges `core-source`'s synchronous [HttpFetcher] contract onto `core-crawler`'s
 * SSRF-hardened [SafeHttpClient] and per-host [HostRateLimiter].
 *
 * Supports GET, POST, and HEAD requests, propagates custom headers, POST body/mediaType,
 * preserves raw `bodyBytes` and multi-value response headers (including `Set-Cookie`),
 * and leaves charset decoding to [HttpResponseData.decodedBody].
 */
class CrawlerHttpFetcher(
    private val httpClient: SafeHttpClient,
    private val rateLimiter: HostRateLimiter,
    private val defaultTimeoutMs: Long = 15_000L,
    private val maxTimeoutMs: Long = 15_000L,
    private val minTimeoutMs: Long = 500L,
) : HttpFetcher {

    override fun fetch(request: HttpRequestSpec): HttpResponseData {
        val method = request.method.trim().uppercase().ifEmpty { "GET" }
        require(method in ALLOWED_METHODS) { "Unsupported HTTP method: $method" }

        val validatedUri = SsrfGuard.validateUrl(request.url, allowPrivateHosts = httpClient.allowPrivateHosts)
        val host = validatedUri.host?.lowercase()
            ?: throw SsrfBlockedException("Missing host in URL: ${request.url}")

        val bodyBytes = if (method == "POST" && request.body != null) {
            val charset = CharsetDecoderUtil.resolveCharset(request.charset) ?: Charsets.UTF_8
            request.body!!.toByteArray(charset)
        } else {
            null
        }

        val contentType = request.mediaType?.takeIf { it.isNotBlank() }
            ?: request.headers.entries.firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }?.value
            ?: if (method == "POST") DEFAULT_POST_MEDIA_TYPE else null

        val timeoutMs = (request.timeoutMs ?: defaultTimeoutMs).coerceIn(minTimeoutMs, maxTimeoutMs)

        return runBlocking {
            withTimeout(timeoutMs) {
                rateLimiter.withPermit(host) {
                    try {
                        val result = httpClient.fetchAsync(
                            url = validatedUri.toString(),
                            headers = request.headers,
                            method = method,
                            requestBody = bodyBytes,
                            requestContentType = contentType,
                        )
                        rateLimiter.recordSuccess(host)
                        HttpResponseData(
                            finalUrl = result.finalUrl,
                            statusCode = result.statusCode,
                            headers = result.headers,
                            body = "",
                            bodyBytes = result.body,
                            contentType = result.contentType,
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (se: SsrfBlockedException) {
                        throw se
                    } catch (e: Exception) {
                        rateLimiter.recordFailure(host)
                        throw e
                    }
                }
            }
        }
    }

    private companion object {
        val ALLOWED_METHODS = setOf("GET", "POST", "HEAD")
        const val DEFAULT_POST_MEDIA_TYPE = "application/x-www-form-urlencoded; charset=UTF-8"
    }
}
