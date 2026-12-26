package com.onlinereader.crawler

import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

data class FetchResult(
    val finalUrl: String,
    val statusCode: Int,
    val contentType: String?,
    val body: ByteArray,
)

/**
 * Shared HTTP client factory with DNS-level SSRF guard and per-hop redirect validation.
 */
class SafeHttpClient(
    private val maxRedirects: Int = 5,
    connectTimeoutSeconds: Long = 5,
    readTimeoutSeconds: Long = 10,
    private val userAgent: String = "online-reader/0.1 (+self-hosted)",
) {
    val client: OkHttpClient = OkHttpClient.Builder()
        .dns(SafeDns())
        .followRedirects(false)
        .followSslRedirects(false)
        .connectionPool(ConnectionPool(32, 5, TimeUnit.MINUTES))
        .connectTimeout(connectTimeoutSeconds, TimeUnit.SECONDS)
        .readTimeout(readTimeoutSeconds, TimeUnit.SECONDS)
        .callTimeout(connectTimeoutSeconds + readTimeoutSeconds, TimeUnit.SECONDS)
        .build()

    fun fetch(url: String, headers: Map<String, String> = emptyMap(), maxBodyBytes: Int = 4 * 1024 * 1024): FetchResult {
        var currentUri = SsrfGuard.validateUrlSyntax(url)
        var hops = 0

        while (true) {
            val reqBuilder = Request.Builder()
                .url(currentUri.toString())
                .header("User-Agent", userAgent)
            headers.forEach { (k, v) -> reqBuilder.header(k, v) }

            client.newCall(reqBuilder.build()).execute().use { response ->
                if (response.code in 300..399) {
                    val location = response.header("Location")
                        ?: throw IOException("Redirect without Location header from $currentUri")
                    if (hops >= maxRedirects) {
                        throw IOException("Exceeded max redirects ($maxRedirects) starting from $url")
                    }
                    hops++
                    val resolved = currentUri.resolve(location)
                    currentUri = SsrfGuard.validateUrlSyntax(resolved.toString())
                    return@use
                }

                val bodyBytes = response.body.byteStream().use { input ->
                    val buffer = ByteArray(8192)
                    val out = java.io.ByteArrayOutputStream()
                    var total = 0
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        total += read
                        if (total > maxBodyBytes) {
                            throw IOException("Response body exceeded limit of $maxBodyBytes bytes")
                        }
                        out.write(buffer, 0, read)
                    }
                    out.toByteArray()
                }

                return FetchResult(
                    finalUrl = currentUri.toString(),
                    statusCode = response.code,
                    contentType = response.header("Content-Type"),
                    body = bodyBytes,
                )
            }
        }
    }
}
