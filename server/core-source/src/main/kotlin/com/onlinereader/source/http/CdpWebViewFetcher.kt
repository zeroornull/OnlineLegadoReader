package com.onlinereader.source.http

import com.onlinereader.source.rule.InterruptibleCharSequence
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.regex.Pattern

open class CdpException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

class CdpTimeoutException(message: String, cause: Throwable? = null) : CdpException(message, cause)

class CdpBodyTooLargeException(message: String) : CdpException(message)

/**
 * Headless Chromium DevTools Protocol (CDP) implementation of [WebViewFetcher] built purely
 * on JDK 25's `java.net.http.HttpClient` + `java.net.http.WebSocket` (no Selenium/Playwright).
 *
 * Security & resource guardrails:
 * - Rejects non-`http`/`https` target URLs and invokes [urlValidator] BEFORE any CDP call
 *   (so `app-api` can plug in `SsrfGuard.validateUrl(url, allowPrivateHosts = false)`).
 * - Also checks document redirect targets reported via `Network.requestWillBeSent` against
 *   the same policy. For full subresource isolation, deploy Chromium behind an egress-restricted network.
 * - Enforces a single hard deadline (`minOf(request.timeoutMs ?: defaultTimeoutMs, maxTimeoutMs)`)
 *   across target creation, WebSocket handshake, navigation, load event, and JS evaluation.
 * - Always closes the created target tab (`/json/close/{id}`) in `finally`.
 * - Caps WebSocket frame buffer size and decoded UTF-8 response body bytes ([maxBodyBytes]).
 */
class CdpWebViewFetcher(
    cdpEndpoint: String,
    private val defaultTimeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val maxTimeoutMs: Long = MAX_TIMEOUT_MS,
    private val maxBodyBytes: Int = DEFAULT_MAX_BODY_BYTES,
    private val urlValidator: (String) -> Unit = {},
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofMillis(defaultTimeoutMs.coerceIn(100L, maxTimeoutMs.coerceAtLeast(100L))))
        .build(),
    private val closeTimeoutMs: Long = DEFAULT_CLOSE_TIMEOUT_MS,
    private val sourceRegexTimeoutMs: Long = DEFAULT_SOURCE_REGEX_TIMEOUT_MS,
) : WebViewFetcher {

    private val baseEndpoint: String
    private val maxWsMessageChars: Int

    init {
        val trimmed = cdpEndpoint.trim().trimEnd('/')
        val uri = runCatching { URI(trimmed) }.getOrNull()
            ?: throw IllegalArgumentException("Invalid CDP endpoint URL: $cdpEndpoint")
        val scheme = uri.scheme?.lowercase()
        require(scheme == "http" || scheme == "https") {
            "CDP endpoint must use http or https scheme: $cdpEndpoint"
        }
        require(!uri.host.isNullOrBlank()) {
            "CDP endpoint must specify a host: $cdpEndpoint"
        }
        require(defaultTimeoutMs > 0L) { "defaultTimeoutMs must be > 0" }
        require(maxTimeoutMs > 0L) { "maxTimeoutMs must be > 0" }
        require(maxBodyBytes > 0) { "maxBodyBytes must be > 0" }
        require(closeTimeoutMs > 0L) { "closeTimeoutMs must be > 0" }
        require(sourceRegexTimeoutMs > 0L) { "sourceRegexTimeoutMs must be > 0" }
        baseEndpoint = trimmed
        // Allow JSON escaping overhead over maxBodyBytes without letting frames grow unboundedly.
        maxWsMessageChars = (maxBodyBytes.toLong() * 2L + 65_536L)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
    }

    override fun fetchWithWebView(
        request: HttpRequestSpec,
        webJs: String?,
        sourceRegex: String?,
    ): HttpResponseData {
        // 1. Validate target URL BEFORE contacting CDP at all.
        val validatedTargetUrl = validateTargetUrl(request.url)

        val compiledSourceRegex = sourceRegex?.takeIf { it.isNotBlank() }?.let { raw ->
            require(raw.length <= MAX_SOURCE_REGEX_LENGTH) {
                "sourceRegex exceeds maximum length ($MAX_SOURCE_REGEX_LENGTH)"
            }
            Pattern.compile(raw)
        }

        val effectiveTimeoutMs = minOf(request.timeoutMs ?: defaultTimeoutMs, maxTimeoutMs)
        if (effectiveTimeoutMs <= 0L) {
            throw CdpTimeoutException("WebView deadline expired before CDP request (timeoutMs=$effectiveTimeoutMs)")
        }
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(effectiveTimeoutMs)

        // 2. Open an isolated blank tab via CDP HTTP API.
        val target = createTarget(deadlineNanos)
        var webSocket: WebSocket? = null
        var hadError = false
        try {
            val wsUri = validateWsUrl(target.webSocketDebuggerUrl)
            val session = CdpSession(
                initialUrl = validatedTargetUrl,
                sourceRegex = compiledSourceRegex,
                sourceRegexTimeoutMs = sourceRegexTimeoutMs,
                maxMessageChars = maxWsMessageChars,
                urlValidator = ::validateTargetUrl,
            )

            val wsTimeoutMs = remainingMillis(deadlineNanos)
            webSocket = awaitFuture(
                httpClient.newWebSocketBuilder()
                    .connectTimeout(Duration.ofMillis(wsTimeoutMs))
                    .buildAsync(wsUri, session),
                deadlineNanos,
                "CDP WebSocket connect timed out",
            )
            session.attach(webSocket)

            // 3. Enable Page and Network domains before navigation so load events & redirects are observed.
            session.sendCommand("Page.enable", JsonObject(emptyMap()), deadlineNanos)
            session.sendCommand("Network.enable", JsonObject(emptyMap()), deadlineNanos)

            val filteredHeaders = filterExtraHeaders(request.headers)
            if (filteredHeaders.isNotEmpty()) {
                val headersObj = buildJsonObject {
                    filteredHeaders.forEach { (k, v) -> put(k, v) }
                }
                session.sendCommand(
                    "Network.setExtraHTTPHeaders",
                    buildJsonObject { put("headers", headersObj) },
                    deadlineNanos,
                )
            }

            // 4. Load raw HTML if explicitly provided on GET (java.webView(html, url, js)), else navigate.
            val rawHtmlOverride = request.body?.takeIf {
                request.method.equals("GET", ignoreCase = true) && it.isNotEmpty()
            }
            if (rawHtmlOverride != null) {
                val frameTree = session.sendCommand("Page.getFrameTree", JsonObject(emptyMap()), deadlineNanos)
                val frameId = (frameTree["frameTree"] as? JsonObject)
                    ?.let { it["frame"] as? JsonObject }
                    ?.stringOrNull("id")
                    ?: throw CdpException("CDP Page.getFrameTree missing frame.id")
                session.sendCommand(
                    "Page.setDocumentContent",
                    buildJsonObject {
                        put("frameId", frameId)
                        put("html", rawHtmlOverride)
                    },
                    deadlineNanos,
                )
            } else {
                val navResult = session.sendCommand(
                    "Page.navigate",
                    buildJsonObject { put("url", validatedTargetUrl) },
                    deadlineNanos,
                )
                navResult.stringOrNull("errorText")?.takeIf { it.isNotBlank() }?.let { err ->
                    throw CdpException("CDP navigation failed: $err")
                }
                session.awaitLoadEvent(deadlineNanos)
            }

            session.rethrowIfNavigationFailed()

            // 5. Evaluate optional webJs after load.
            val jsResultString = if (!webJs.isNullOrBlank()) {
                val evalObj = session.sendCommand(
                    "Runtime.evaluate",
                    buildJsonObject {
                        put("expression", webJs)
                        put("returnByValue", true)
                        put("awaitPromise", true)
                    },
                    deadlineNanos,
                )
                session.rethrowIfNavigationFailed()
                extractEvalString(evalObj)
            } else {
                null
            }

            // 6. Determine response payload (sourceRegex capture hint vs JS return string vs DOM HTML).
            val bodyText = if (compiledSourceRegex != null) {
                val captured = session.matchedSourceUrl.get()
                if (captured != null) {
                    captured
                } else {
                    val domHtml = evaluateDomHtml(session, deadlineNanos)
                    matchRegexSafe(compiledSourceRegex, domHtml, sourceRegexTimeoutMs).orEmpty()
                }
            } else {
                jsResultString ?: evaluateDomHtml(session, deadlineNanos)
            }

            // 7. Enforce hard body byte cap.
            val bodyBytes = bodyText.toByteArray(StandardCharsets.UTF_8)
            if (bodyBytes.size > maxBodyBytes) {
                throw CdpBodyTooLargeException(
                    "WebView response body (${bodyBytes.size} bytes) exceeds maximum of $maxBodyBytes bytes",
                )
            }

            val finalUrl = evaluateLocationHref(session, deadlineNanos)
                ?.takeIf { it.isNotBlank() && it != "about:blank" }
                ?: validatedTargetUrl

            return HttpResponseData(
                finalUrl = finalUrl,
                statusCode = session.documentStatusCode.get() ?: 200,
                headers = session.documentHeaders(),
                body = bodyText,
                bodyBytes = bodyBytes,
                contentType = session.documentContentType.get() ?: "text/html; charset=UTF-8",
            )
        } catch (e: Throwable) {
            hadError = true
            throw e
        } finally {
            closeWebSocketQuietly(webSocket, hadError)
            closeTargetQuietly(target.id)
        }
    }

    private fun validateTargetUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        val uri = runCatching { URI(trimmed) }.getOrNull()
            ?: throw IllegalArgumentException("Invalid WebView target URL: $rawUrl")
        val scheme = uri.scheme?.lowercase()
        require(scheme == "http" || scheme == "https") {
            "WebView target URL must use http or https scheme: $rawUrl"
        }
        require(!uri.host.isNullOrBlank()) {
            "WebView target URL must specify a host: $rawUrl"
        }
        urlValidator(trimmed)
        return trimmed
    }

    private fun validateWsUrl(rawWsUrl: String): URI {
        val uri = runCatching { URI(rawWsUrl.trim()) }.getOrNull()
            ?: throw CdpException("Invalid CDP webSocketDebuggerUrl: $rawWsUrl")
        val scheme = uri.scheme?.lowercase()
        if (scheme != "ws" && scheme != "wss") {
            throw CdpException("CDP webSocketDebuggerUrl must use ws or wss scheme: $rawWsUrl")
        }
        if (uri.host.isNullOrBlank()) {
            throw CdpException("CDP webSocketDebuggerUrl missing host: $rawWsUrl")
        }
        return uri
    }

    private fun createTarget(deadlineNanos: Long): CdpTarget {
        val targetUri = URI.create("$baseEndpoint/json/new?about:blank")
        val putReq = HttpRequest.newBuilder(targetUri)
            .version(HttpClient.Version.HTTP_1_1)
            .timeout(Duration.ofMillis(remainingMillis(deadlineNanos)))
            .PUT(HttpRequest.BodyPublishers.noBody())
            .build()
        var response = awaitFuture(
            httpClient.sendAsync(putReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)),
            deadlineNanos,
            "CDP /json/new timed out",
        )
        // Older Chromium builds only accept GET on /json/new.
        if (response.statusCode() == 405) {
            val getReq = HttpRequest.newBuilder(targetUri)
                .version(HttpClient.Version.HTTP_1_1)
                .timeout(Duration.ofMillis(remainingMillis(deadlineNanos)))
                .GET()
                .build()
            response = awaitFuture(
                httpClient.sendAsync(getReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)),
                deadlineNanos,
                "CDP /json/new timed out",
            )
        }
        if (response.statusCode() !in 200..299) {
            throw CdpException("CDP /json/new failed with HTTP ${response.statusCode()}")
        }
        val obj = runCatching { json.parseToJsonElement(response.body()).jsonObject }.getOrNull()
            ?: throw CdpException("CDP /json/new returned invalid JSON")
        val id = obj.stringOrNull("id")?.takeIf { it.isNotBlank() }
            ?: throw CdpException("CDP /json/new response missing target id")
        val wsUrl = obj.stringOrNull("webSocketDebuggerUrl")?.takeIf { it.isNotBlank() }
            ?: throw CdpException("CDP /json/new response missing webSocketDebuggerUrl")
        return CdpTarget(id = id, webSocketDebuggerUrl = wsUrl)
    }

    private fun evaluateDomHtml(session: CdpSession, deadlineNanos: Long): String {
        val evalObj = session.sendCommand(
            "Runtime.evaluate",
            buildJsonObject {
                put("expression", "document.documentElement ? document.documentElement.outerHTML : ''")
                put("returnByValue", true)
            },
            deadlineNanos,
        )
        return extractEvalString(evalObj).orEmpty()
    }

    private fun evaluateLocationHref(session: CdpSession, deadlineNanos: Long): String? {
        val remaining = deadlineNanos - System.nanoTime()
        if (remaining <= 0L) return null
        return runCatching {
            val evalObj = session.sendCommand(
                "Runtime.evaluate",
                buildJsonObject {
                    put("expression", "location.href")
                    put("returnByValue", true)
                },
                deadlineNanos,
            )
            extractEvalString(evalObj)
        }.getOrNull()
    }

    private fun extractEvalString(evalResponse: JsonObject): String? {
        val exception = evalResponse["exceptionDetails"] as? JsonObject
        if (exception != null) {
            val text = exception.stringOrNull("text") ?: "JavaScript exception"
            throw CdpException("CDP Runtime.evaluate error: $text")
        }
        val resultObj = evalResponse["result"] as? JsonObject ?: return null
        val value = resultObj["value"] ?: return null
        return when (value) {
            is JsonNull -> null
            is JsonPrimitive -> if (value.isString) value.content else null
            else -> value.toString()
        }
    }

    private fun closeWebSocketQuietly(webSocket: WebSocket?, abortImmediately: Boolean) {
        if (webSocket == null) return
        runCatching {
            if (abortImmediately) {
                webSocket.abort()
            } else {
                val closeFuture = webSocket.sendClose(WebSocket.NORMAL_CLOSURE, "done")
                val wasInterrupted = Thread.interrupted()
                try {
                    closeFuture.get(minOf(closeTimeoutMs, 500L), TimeUnit.MILLISECONDS)
                } catch (_: Throwable) {
                    webSocket.abort()
                } finally {
                    if (wasInterrupted) Thread.currentThread().interrupt()
                }
            }
        }.onFailure {
            runCatching { webSocket.abort() }
        }
    }

    private fun closeTargetQuietly(targetId: String) {
        val wasInterrupted = Thread.interrupted()
        try {
            val encodedId = URLEncoder.encode(targetId, StandardCharsets.UTF_8).replace("+", "%20")
            val closeReq = HttpRequest.newBuilder(URI.create("$baseEndpoint/json/close/$encodedId"))
                .version(HttpClient.Version.HTTP_1_1)
                .timeout(Duration.ofMillis(closeTimeoutMs))
                .GET()
                .build()
            httpClient.sendAsync(closeReq, HttpResponse.BodyHandlers.discarding())
                .get(closeTimeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            // Best-effort tab cleanup; never mask the primary error.
        } finally {
            if (wasInterrupted) Thread.currentThread().interrupt()
        }
    }

    private fun filterExtraHeaders(headers: Map<String, String>): Map<String, String> {
        if (headers.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for ((k, v) in headers) {
            if (k.lowercase() !in FORBIDDEN_EXTRA_HEADERS) {
                out[k] = v
            }
        }
        return out
    }

    private data class CdpTarget(
        val id: String,
        val webSocketDebuggerUrl: String,
    )

    private class CdpSession(
        private val initialUrl: String,
        private val sourceRegex: Pattern?,
        private val sourceRegexTimeoutMs: Long,
        private val maxMessageChars: Int,
        private val urlValidator: (String) -> String,
    ) : WebSocket.Listener {

        private val nextId = AtomicInteger(1)
        private val pending = ConcurrentHashMap<Int, CompletableFuture<JsonObject>>()
        private val loadEvent = CompletableFuture<Unit>()
        private val frameFailure = AtomicReference<Throwable?>(null)
        private val frameBuffer = StringBuilder()

        @Volatile
        private var ws: WebSocket? = null

        val matchedSourceUrl = AtomicReference<String?>(null)
        val documentStatusCode = AtomicReference<Int?>(null)
        val documentContentType = AtomicReference<String?>(null)
        private val rawDocumentHeaders = ConcurrentHashMap<String, List<String>>()

        fun attach(webSocket: WebSocket) {
            ws = webSocket
        }

        fun documentHeaders(): Map<String, List<String>> = LinkedHashMap(rawDocumentHeaders)

        fun rethrowIfNavigationFailed() {
            frameFailure.get()?.let { throw it }
        }

        fun sendCommand(method: String, params: JsonObject, deadlineNanos: Long): JsonObject {
            frameFailure.get()?.let { throw it }
            val socket = ws ?: throw CdpException("CDP WebSocket is not connected")
            val id = nextId.getAndIncrement()
            val future = CompletableFuture<JsonObject>()
            pending[id] = future

            val payload = buildJsonObject {
                put("id", id)
                put("method", method)
                put("params", params)
            }.toString()

            return try {
                awaitFuture(socket.sendText(payload, true), deadlineNanos, "CDP sendText timed out for $method")
                val response = awaitFuture(future, deadlineNanos, "CDP command '$method' timed out")
                val errorObj = response["error"] as? JsonObject
                if (errorObj != null) {
                    val code = (errorObj["code"] as? JsonPrimitive)?.intOrNull
                    val msg = errorObj.stringOrNull("message") ?: "Unknown CDP error"
                    throw CdpException("CDP command '$method' failed ($code): $msg")
                }
                (response["result"] as? JsonObject) ?: JsonObject(emptyMap())
            } finally {
                pending.remove(id)
            }
        }

        fun awaitLoadEvent(deadlineNanos: Long) {
            awaitFuture(loadEvent, deadlineNanos, "Timed out waiting for CDP Page.loadEventFired")
        }

        override fun onOpen(webSocket: WebSocket) {
            webSocket.request(1)
        }

        override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
            if (frameBuffer.length.toLong() + data.length.toLong() > maxMessageChars.toLong()) {
                val err = CdpBodyTooLargeException(
                    "CDP WebSocket message exceeded maximum allowed size ($maxMessageChars chars)",
                )
                failAll(err)
                webSocket.abort()
                return null
            }
            frameBuffer.append(data)
            if (last) {
                val rawMessage = frameBuffer.toString()
                frameBuffer.setLength(0)
                handleMessage(rawMessage)
            }
            webSocket.request(1)
            return null
        }

        override fun onError(webSocket: WebSocket, error: Throwable) {
            failAll(CdpException("CDP WebSocket error: ${error.message ?: error::class.simpleName}", error))
        }

        override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String?): CompletionStage<*>? {
            failAll(CdpException("CDP WebSocket closed unexpectedly (status=$statusCode, reason=${reason.orEmpty()})"))
            return null
        }

        private fun handleMessage(rawMessage: String) {
            val obj = runCatching { json.parseToJsonElement(rawMessage).jsonObject }.getOrNull() ?: return
            val id = (obj["id"] as? JsonPrimitive)?.intOrNull
            if (id != null) {
                pending.remove(id)?.complete(obj)
                return
            }

            val method = obj.stringOrNull("method") ?: return
            val params = obj["params"] as? JsonObject ?: JsonObject(emptyMap())
            when (method) {
                "Page.loadEventFired" -> loadEvent.complete(Unit)
                "Network.requestWillBeSent" -> handleRequestWillBeSent(params)
                "Network.responseReceived" -> handleResponseReceived(params)
            }
        }

        private fun handleRequestWillBeSent(params: JsonObject) {
            val reqObj = params["request"] as? JsonObject ?: return
            val url = reqObj.stringOrNull("url")?.takeIf { it.isNotBlank() } ?: return
            val type = params.stringOrNull("type")

            if (type == "Document" && url != "about:blank" && url != initialUrl) {
                try {
                    urlValidator(url)
                } catch (e: Throwable) {
                    failAll(e)
                    ws?.abort()
                    return
                }
            }
            if (sourceRegex != null && matchedSourceUrl.get() == null) {
                if (matchesRegexSafe(sourceRegex, url, sourceRegexTimeoutMs)) {
                    matchedSourceUrl.compareAndSet(null, url)
                }
            }
        }

        private fun handleResponseReceived(params: JsonObject) {
            val respObj = params["response"] as? JsonObject ?: return
            val type = params.stringOrNull("type")
            val url = respObj.stringOrNull("url").orEmpty()

            if (type == "Document") {
                (respObj["status"] as? JsonPrimitive)?.intOrNull?.let { documentStatusCode.set(it) }
                respObj.stringOrNull("mimeType")?.takeIf { it.isNotBlank() }?.let { documentContentType.set(it) }
                val headersObj = respObj["headers"] as? JsonObject
                if (headersObj != null) {
                    for ((k, v) in headersObj) {
                        val strVal = (v as? JsonPrimitive)?.content ?: v.toString()
                        rawDocumentHeaders[k] = listOf(strVal)
                        if (k.equals("Content-Type", ignoreCase = true) && strVal.isNotBlank()) {
                            documentContentType.set(strVal)
                        }
                    }
                }
            }

            if (sourceRegex != null && url.isNotEmpty() && matchedSourceUrl.get() == null) {
                if (matchesRegexSafe(sourceRegex, url, sourceRegexTimeoutMs)) {
                    matchedSourceUrl.compareAndSet(null, url)
                }
            }
        }

        private fun failAll(error: Throwable) {
            frameFailure.compareAndSet(null, error)
            loadEvent.completeExceptionally(error)
            val iterator = pending.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                entry.value.completeExceptionally(error)
                iterator.remove()
            }
        }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 15_000L
        const val MAX_TIMEOUT_MS: Long = 30_000L
        const val DEFAULT_MAX_BODY_BYTES: Int = 4 * 1024 * 1024
        const val DEFAULT_CLOSE_TIMEOUT_MS: Long = 2_000L
        const val DEFAULT_SOURCE_REGEX_TIMEOUT_MS: Long = 250L
        private const val MAX_SOURCE_REGEX_LENGTH: Int = 2_048

        private val FORBIDDEN_EXTRA_HEADERS = setOf(
            "host",
            "content-length",
            "connection",
            "keep-alive",
            "transfer-encoding",
            "upgrade",
            "proxy-connection",
            "te",
            "trailer",
            "accept-encoding",
        )

        private val json: Json = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

        private fun remainingMillis(deadlineNanos: Long): Long {
            val remainingNanos = deadlineNanos - System.nanoTime()
            if (remainingNanos <= 0L) {
                throw CdpTimeoutException("WebView CDP request deadline exceeded")
            }
            return TimeUnit.NANOSECONDS.toMillis(remainingNanos).coerceAtLeast(1L)
        }

        private fun <T> awaitFuture(
            future: CompletableFuture<T>,
            deadlineNanos: Long,
            timeoutMessage: String,
        ): T {
            val waitMs = remainingMillis(deadlineNanos)
            return try {
                future.get(waitMs, TimeUnit.MILLISECONDS)
            } catch (e: TimeoutException) {
                future.cancel(true)
                throw CdpTimeoutException(timeoutMessage, e)
            } catch (e: ExecutionException) {
                when (val cause = e.cause) {
                    is CdpException -> throw cause
                    is IllegalArgumentException -> throw cause
                    is SecurityException -> throw cause
                    is RuntimeException -> throw cause
                    else -> throw CdpException(cause?.message ?: timeoutMessage, cause)
                }
            }
        }

        private fun matchesRegexSafe(pattern: Pattern, input: CharSequence, timeoutMs: Long): Boolean = try {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            pattern.matcher(InterruptibleCharSequence(input, deadline)).find()
        } catch (_: Throwable) {
            false
        }

        private fun matchRegexSafe(pattern: Pattern, input: CharSequence, timeoutMs: Long): String? = try {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            val matcher = pattern.matcher(InterruptibleCharSequence(input, deadline))
            if (!matcher.find()) null
            else if (matcher.groupCount() >= 1) matcher.group(1) else matcher.group(0)
        } catch (_: Throwable) {
            null
        }

        private fun JsonObject.stringOrNull(key: String): String? {
            val el: JsonElement = this[key] ?: return null
            return when (el) {
                is JsonNull -> null
                is JsonPrimitive -> if (el.isString || el.content != "null") el.content else null
                else -> null
            }
        }
    }
}
