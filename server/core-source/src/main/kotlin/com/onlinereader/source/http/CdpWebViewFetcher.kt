package com.onlinereader.source.http

import com.onlinereader.source.rule.InterruptibleCharSequence
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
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
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.regex.Pattern

open class CdpException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

class CdpTimeoutException(message: String, cause: Throwable? = null) : CdpException(message, cause)

class CdpBodyTooLargeException(message: String) : CdpException(message)

private class CdpCommandException(val code: Int?, message: String) : CdpException(message)

/**
 * Headless Chromium DevTools Protocol (CDP) implementation of [WebViewFetcher] built purely
 * on JDK 25's `java.net.http.HttpClient` + `java.net.http.WebSocket` (no Selenium/Playwright).
 *
 * Security & resource guardrails:
 * - Rejects non-`http`/`https` target URLs, userinfo, control chars, self-CDP endpoint access,
 *   [urlValidator] rejections, and non-public/rebinding DNS addresses via [addressResolver] +
 *   [addressValidator] BEFORE any CDP call.
 * - Enables `Fetch.enable` (`urlPattern = "*"`, `requestStage = "Request"`) to intercept ALL
 *   resource types (Document, SubFrame, XHR, Fetch, Script, Image, WebSocket, Stylesheet, Other),
 *   failing disallowed schemes, private/rebinding IPs, and self-CDP access with `BlockedByClient`.
 * - Scopes sensitive headers (`Authorization`, `Proxy-Authorization`, `Cookie`, `X-Api-Key`,
 *   `Referer`, and related auth/token/secret headers) strictly to the exact initial target origin
 *   via `Fetch.continueRequest` (never via global `Network.setExtraHTTPHeaders`), and strips them
 *   on cross-origin requests.
 * - Verifies `webSocketDebuggerUrl` host (case-insensitive) and effective port match `cdpEndpoint`
 *   (and requires `wss` when `cdpEndpoint` uses `https`).
 * - Tracks main `frameId` so subframe `Document` responses cannot overwrite main-frame metadata.
 * - Disables downloads (`Browser.setDownloadBehavior = deny`) and closes unexpected popup targets
 *   opened by this tab.
 * - Bounds concurrent tab sessions with a [Semaphore] ([maxConcurrentTabs]) and enforces a single
 *   hard deadline (`minOf(request.timeoutMs ?: defaultTimeoutMs, maxTimeoutMs)`) across permit
 *   acquisition, target creation, WebSocket handshake, navigation, load event, and JS evaluation.
 * - Always closes the created target tab (`/json/close/{id}`) in `finally`, including best-effort
 *   cleanup if `/json/new` finishes after a timeout.
 * - For defense in depth against TOCTOU DNS rebinding between CDP interception and Chromium's own
 *   socket connect, deploy Chromium behind an egress-restricted network as well.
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
    private val addressResolver: (String) -> List<InetAddress> = { host -> InetAddress.getAllByName(host).toList() },
    private val addressValidator: (String, List<InetAddress>) -> Unit = ::defaultValidateAddresses,
    private val maxConcurrentTabs: Int = DEFAULT_MAX_CONCURRENT_TABS,
) : WebViewFetcher {

    private val baseEndpoint: String
    private val cdpScheme: String
    private val cdpHost: String
    private val cdpEffectivePort: Int
    private val maxWsMessageChars: Int
    private val tabSemaphore: Semaphore

    init {
        val trimmed = cdpEndpoint.trim().trimEnd('/')
        val uri = runCatching { URI(trimmed) }.getOrNull()
            ?: throw IllegalArgumentException("Invalid CDP endpoint URL: $cdpEndpoint")
        val scheme = uri.scheme?.lowercase()
        require(scheme == "http" || scheme == "https") {
            "CDP endpoint must use http or https scheme: $cdpEndpoint"
        }
        val rawHost = uri.host?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("CDP endpoint must specify a host: $cdpEndpoint")
        require(uri.port == -1 || uri.port in 1..65535) {
            "CDP endpoint port is invalid: $cdpEndpoint"
        }
        require(defaultTimeoutMs > 0L) { "defaultTimeoutMs must be > 0" }
        require(maxTimeoutMs > 0L) { "maxTimeoutMs must be > 0" }
        require(maxBodyBytes > 0) { "maxBodyBytes must be > 0" }
        require(closeTimeoutMs > 0L) { "closeTimeoutMs must be > 0" }
        require(sourceRegexTimeoutMs > 0L) { "sourceRegexTimeoutMs must be > 0" }
        require(maxConcurrentTabs >= 1) { "maxConcurrentTabs must be >= 1" }
        baseEndpoint = trimmed
        cdpScheme = scheme
        cdpHost = normalizeHost(rawHost)
        cdpEffectivePort = effectivePort(scheme, uri.port)
        // Allow JSON escaping overhead over maxBodyBytes without letting frames grow unboundedly.
        maxWsMessageChars = (maxBodyBytes.toLong() * 2L + 65_536L)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
        tabSemaphore = Semaphore(maxConcurrentTabs, true)
    }

    override fun fetchWithWebView(
        request: HttpRequestSpec,
        webJs: String?,
        sourceRegex: String?,
    ): HttpResponseData {
        // 1. Validate target URL (scheme, userinfo, self-CDP, urlValidator, DNS) BEFORE acquiring a tab or calling CDP.
        val validatedTargetUrl = validateTargetUrl(request.url)
        val initialOrigin = parseOrigin(validatedTargetUrl)
            ?: throw IllegalArgumentException("Invalid WebView target origin: ${request.url}")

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

        // 2. Partition request headers so sensitive headers are NEVER sent via global Network.setExtraHTTPHeaders.
        val partitionedHeaders = partitionHeaders(request.headers)

        // 3. Bound concurrent tab sessions with a semaphore within the remaining deadline.
        val acquireTimeoutMs = remainingMillis(deadlineNanos)
        val acquired = try {
            tabSemaphore.tryAcquire(acquireTimeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CdpTimeoutException("Interrupted waiting for WebView tab permit", e)
        }
        if (!acquired) {
            throw CdpTimeoutException(
                "WebView concurrency limit reached ($maxConcurrentTabs active tabs); no permit within ${acquireTimeoutMs}ms",
            )
        }

        try {
            // 4. Open an isolated blank tab via CDP HTTP API.
            val target = createTarget(deadlineNanos)
            var webSocket: WebSocket? = null
            var session: CdpSession? = null
            var hadError = false
            try {
                val wsUri = validateWsUrl(target.webSocketDebuggerUrl)
                val activeSession = CdpSession(
                    mainTargetId = target.id,
                    initialUrl = validatedTargetUrl,
                    initialOrigin = initialOrigin,
                    originScopedHeaders = partitionedHeaders.originScoped,
                    sourceRegex = compiledSourceRegex,
                    sourceRegexTimeoutMs = sourceRegexTimeoutMs,
                    maxMessageChars = maxWsMessageChars,
                    interceptUrlValidator = ::validateInterceptedUrl,
                    addressValidator = addressValidator,
                )
                session = activeSession

                val wsTimeoutMs = remainingMillis(deadlineNanos)
                webSocket = awaitFuture(
                    httpClient.newWebSocketBuilder()
                        .connectTimeout(Duration.ofMillis(wsTimeoutMs))
                        .buildAsync(wsUri, activeSession),
                    deadlineNanos,
                    "CDP WebSocket connect timed out",
                )
                activeSession.attach(webSocket)

                // 5. Enable Page, Network, and full Request-stage Fetch interception BEFORE navigation/content load.
                activeSession.sendCommand("Page.enable", JsonObject(emptyMap()), deadlineNanos)
                activeSession.sendCommand("Network.enable", JsonObject(emptyMap()), deadlineNanos)
                activeSession.sendCommand(
                    "Fetch.enable",
                    buildJsonObject {
                        put(
                            "patterns",
                            buildJsonArray {
                                add(
                                    buildJsonObject {
                                        put("urlPattern", "*")
                                        put("requestStage", "Request")
                                    },
                                )
                            },
                        )
                    },
                    deadlineNanos,
                )

                // Deny downloads and watch for unexpected popup targets spawned by this tab.
                sendOptionalCommand(
                    activeSession,
                    "Browser.setDownloadBehavior",
                    buildJsonObject { put("behavior", "deny") },
                    deadlineNanos,
                )
                sendOptionalCommand(
                    activeSession,
                    "Target.setDiscoverTargets",
                    buildJsonObject { put("discover", true) },
                    deadlineNanos,
                )

                if (partitionedHeaders.globalExtra.isNotEmpty()) {
                    val headersObj = buildJsonObject {
                        partitionedHeaders.globalExtra.forEach { (k, v) -> put(k, v) }
                    }
                    activeSession.sendCommand(
                        "Network.setExtraHTTPHeaders",
                        buildJsonObject { put("headers", headersObj) },
                        deadlineNanos,
                    )
                }

                // 6. Track main frameId BEFORE navigation so subframe Document responses cannot spoof metadata.
                val frameTree = activeSession.sendCommand("Page.getFrameTree", JsonObject(emptyMap()), deadlineNanos)
                val mainFrameId = (frameTree["frameTree"] as? JsonObject)
                    ?.let { it["frame"] as? JsonObject }
                    ?.stringOrNull("id")
                    ?.takeIf { it.isNotBlank() }
                    ?: throw CdpException("CDP Page.getFrameTree missing frame.id")
                activeSession.setMainFrameId(mainFrameId)

                // 7. Load raw HTML if explicitly provided on GET (java.webView(html, url, js)), else navigate.
                val rawHtmlOverride = request.body?.takeIf {
                    request.method.equals("GET", ignoreCase = true) && it.isNotEmpty()
                }
                if (rawHtmlOverride != null) {
                    activeSession.sendCommand(
                        "Page.setDocumentContent",
                        buildJsonObject {
                            put("frameId", mainFrameId)
                            put("html", rawHtmlOverride)
                        },
                        deadlineNanos,
                    )
                } else {
                    val navResult = activeSession.sendCommand(
                        "Page.navigate",
                        buildJsonObject { put("url", validatedTargetUrl) },
                        deadlineNanos,
                    )
                    navResult.stringOrNull("frameId")?.takeIf { it.isNotBlank() }?.let {
                        activeSession.setMainFrameId(it)
                    }
                    activeSession.rethrowIfNavigationFailed()
                    navResult.stringOrNull("errorText")?.takeIf { it.isNotBlank() }?.let { err ->
                        throw CdpException("CDP navigation failed: $err")
                    }
                    activeSession.awaitLoadEvent(deadlineNanos)
                }

                activeSession.rethrowIfNavigationFailed()

                // 8. Evaluate optional webJs after load.
                val jsResultString = if (!webJs.isNullOrBlank()) {
                    val evalObj = activeSession.sendCommand(
                        "Runtime.evaluate",
                        buildJsonObject {
                            put("expression", webJs)
                            put("returnByValue", true)
                            put("awaitPromise", true)
                        },
                        deadlineNanos,
                    )
                    activeSession.rethrowIfNavigationFailed()
                    extractEvalString(evalObj)
                } else {
                    null
                }

                // 9. Determine response payload (sourceRegex capture hint vs JS return string vs DOM HTML).
                val bodyText = if (compiledSourceRegex != null) {
                    val captured = activeSession.matchedSourceUrl.get()
                    if (captured != null) {
                        captured
                    } else {
                        val domHtml = evaluateDomHtml(activeSession, deadlineNanos)
                        matchRegexSafe(compiledSourceRegex, domHtml, sourceRegexTimeoutMs).orEmpty()
                    }
                } else {
                    jsResultString ?: evaluateDomHtml(activeSession, deadlineNanos)
                }

                // 10. Enforce hard body byte cap.
                val bodyBytes = bodyText.toByteArray(StandardCharsets.UTF_8)
                if (bodyBytes.size > maxBodyBytes) {
                    throw CdpBodyTooLargeException(
                        "WebView response body (${bodyBytes.size} bytes) exceeds maximum of $maxBodyBytes bytes",
                    )
                }

                val finalUrl = evaluateLocationHref(activeSession, deadlineNanos)
                    ?.takeIf { it.isNotBlank() && it != "about:blank" }
                    ?: validatedTargetUrl

                return HttpResponseData(
                    finalUrl = finalUrl,
                    statusCode = activeSession.documentStatusCode.get() ?: 200,
                    headers = activeSession.documentHeaders(),
                    body = bodyText,
                    bodyBytes = bodyBytes,
                    contentType = activeSession.documentContentType.get() ?: "text/html; charset=UTF-8",
                )
            } catch (e: Throwable) {
                hadError = true
                throw e
            } finally {
                session?.close()
                closeWebSocketQuietly(webSocket, hadError)
                closeTargetQuietly(target.id)
            }
        } finally {
            tabSemaphore.release()
        }
    }

    private fun sendOptionalCommand(
        session: CdpSession,
        method: String,
        params: JsonObject,
        deadlineNanos: Long,
    ) {
        try {
            session.sendCommand(method, params, deadlineNanos)
        } catch (e: CdpCommandException) {
            // Older/embedded Chromium targets may reject browser-level commands on a page session.
            if (e.code != CDP_METHOD_NOT_FOUND && e.code != CDP_INVALID_PARAMS) {
                throw e
            }
        }
    }

    private fun validateTargetUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || containsControlChars(trimmed)) {
            throw IllegalArgumentException("Invalid WebView target URL: $rawUrl")
        }
        val uri = runCatching { URI(trimmed) }.getOrNull()
            ?: throw IllegalArgumentException("Invalid WebView target URL: $rawUrl")
        val scheme = uri.scheme?.lowercase()
        require(scheme == "http" || scheme == "https") {
            "WebView target URL must use http or https scheme: $rawUrl"
        }
        if (uri.rawUserInfo != null) {
            throw SecurityException("WebView target URL must not contain userinfo: $rawUrl")
        }
        val rawHost = uri.host?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("WebView target URL must specify a host: $rawUrl")
        require(uri.port == -1 || uri.port in 1..65535) {
            "WebView target URL port is invalid: $rawUrl"
        }
        validateHostPortAndAddresses(trimmed, scheme, rawHost, uri.port)
        return trimmed
    }

    private fun validateInterceptedUrl(
        rawUrl: String,
        resourceType: String?,
        isMainFrame: Boolean,
    ) {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || containsControlChars(trimmed)) {
            throw SecurityException("Blocked malformed WebView request URL: $rawUrl")
        }
        if (trimmed.equals("about:blank", ignoreCase = true) &&
            isMainFrame &&
            (resourceType == null || resourceType.equals("Document", ignoreCase = true))
        ) {
            return
        }
        val uri = runCatching { URI(trimmed) }.getOrNull()
            ?: throw SecurityException("Blocked invalid WebView request URL: $rawUrl")
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            throw SecurityException("Blocked disallowed WebView URL scheme '${scheme.orEmpty()}': $rawUrl")
        }
        if (uri.rawUserInfo != null) {
            throw SecurityException("Blocked WebView request URL containing userinfo: $rawUrl")
        }
        val rawHost = uri.host?.takeIf { it.isNotBlank() }
            ?: throw SecurityException("Blocked WebView request URL missing host: $rawUrl")
        if (uri.port != -1 && uri.port !in 1..65535) {
            throw SecurityException("Blocked WebView request URL with invalid port: $rawUrl")
        }
        validateHostPortAndAddresses(trimmed, scheme, rawHost, uri.port)
    }

    private fun validateHostPortAndAddresses(
        url: String,
        scheme: String,
        rawHost: String,
        rawPort: Int,
    ) {
        val normalizedHost = normalizeHost(rawHost)
        val port = effectivePort(scheme, rawPort)
        if (normalizedHost == cdpHost && port == cdpEffectivePort) {
            throw SecurityException("Blocked request targeting CDP endpoint $cdpHost:$cdpEffectivePort")
        }
        urlValidator(url)
        if ('%' in normalizedHost) {
            throw SecurityException("Blocked scoped IPv6 literal host: $rawHost")
        }
        val ipv4Bytes = parsePosixIpv4OrNull(normalizedHost)
        if (ipv4Bytes != null) {
            val addr = InetAddress.getByAddress(normalizedHost, ipv4Bytes)
            addressValidator(normalizedHost, listOf(addr))
            return
        }
        val literal = parseIpLiteralOrNull(normalizedHost)
        if (literal != null) {
            addressValidator(normalizedHost, listOf(literal))
            return
        }
        val resolved = try {
            addressResolver(normalizedHost)
        } catch (e: SecurityException) {
            throw e
        } catch (e: CdpException) {
            throw e
        } catch (e: IllegalArgumentException) {
            throw e
        } catch (e: Throwable) {
            throw SecurityException("DNS resolution failed for host $normalizedHost: ${e.message ?: e::class.simpleName}", e)
        }
        addressValidator(normalizedHost, resolved)
    }

    internal fun validateWsUrl(rawWsUrl: String): URI {
        val uri = runCatching { URI(rawWsUrl.trim()) }.getOrNull()
            ?: throw CdpException("Invalid CDP webSocketDebuggerUrl: $rawWsUrl")
        val scheme = uri.scheme?.lowercase()
        if (scheme != "ws" && scheme != "wss") {
            throw CdpException("CDP webSocketDebuggerUrl must use ws or wss scheme: $rawWsUrl")
        }
        if (cdpScheme == "https" && scheme != "wss") {
            throw CdpException("CDP webSocketDebuggerUrl must use wss when cdpEndpoint uses https: $rawWsUrl")
        }
        if (uri.rawUserInfo != null) {
            throw CdpException("CDP webSocketDebuggerUrl must not contain userinfo: $rawWsUrl")
        }
        val rawHost = uri.host?.takeIf { it.isNotBlank() }
            ?: throw CdpException("CDP webSocketDebuggerUrl missing host: $rawWsUrl")
        val wsHost = normalizeHost(rawHost)
        val wsPort = effectivePort(scheme, uri.port)
        if (wsHost != cdpHost || wsPort != cdpEffectivePort) {
            throw CdpException(
                "CDP webSocketDebuggerUrl origin ($wsHost:$wsPort) does not match cdpEndpoint ($cdpHost:$cdpEffectivePort)",
            )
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
        var response = awaitTargetCreateResponse(
            httpClient.sendAsync(putReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)),
            deadlineNanos,
        )
        // Older Chromium builds only accept GET on /json/new.
        if (response.statusCode() == 405) {
            val getReq = HttpRequest.newBuilder(targetUri)
                .version(HttpClient.Version.HTTP_1_1)
                .timeout(Duration.ofMillis(remainingMillis(deadlineNanos)))
                .GET()
                .build()
            response = awaitTargetCreateResponse(
                httpClient.sendAsync(getReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)),
                deadlineNanos,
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
            ?: run {
                closeTargetQuietly(id)
                throw CdpException("CDP /json/new response missing webSocketDebuggerUrl")
            }
        return CdpTarget(id = id, webSocketDebuggerUrl = wsUrl)
    }

    private fun awaitTargetCreateResponse(
        future: CompletableFuture<HttpResponse<String>>,
        deadlineNanos: Long,
    ): HttpResponse<String> {
        val waitMs = remainingMillis(deadlineNanos)
        return try {
            future.get(waitMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            // Do not cancel the HTTP future: if Chromium already opened the tab, close it best-effort when the reply arrives.
            future.whenComplete { resp, err ->
                if (err == null && resp != null && resp.statusCode() in 200..299) {
                    val lateId = runCatching {
                        json.parseToJsonElement(resp.body()).jsonObject.stringOrNull("id")?.takeIf { it.isNotBlank() }
                    }.getOrNull()
                    if (lateId != null) {
                        closeTargetAsync(lateId)
                    }
                }
            }
            throw CdpTimeoutException("CDP /json/new timed out", e)
        } catch (e: ExecutionException) {
            when (val cause = e.cause) {
                is CdpException -> throw cause
                is IllegalArgumentException -> throw cause
                is SecurityException -> throw cause
                is RuntimeException -> throw cause
                else -> throw CdpException(cause?.message ?: "CDP /json/new failed", cause)
            }
        }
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
        try {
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
        } catch (_: Throwable) {
            try {
                webSocket.abort()
            } catch (_: Throwable) {
                // Best-effort abort.
            }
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

    private fun closeTargetAsync(targetId: String) {
        try {
            val encodedId = URLEncoder.encode(targetId, StandardCharsets.UTF_8).replace("+", "%20")
            val closeReq = HttpRequest.newBuilder(URI.create("$baseEndpoint/json/close/$encodedId"))
                .version(HttpClient.Version.HTTP_1_1)
                .timeout(Duration.ofMillis(closeTimeoutMs))
                .GET()
                .build()
            httpClient.sendAsync(closeReq, HttpResponse.BodyHandlers.discarding())
        } catch (_: Throwable) {
            // Best-effort async cleanup after /json/new timeout race.
        }
    }

    private data class PartitionedHeaders(
        val globalExtra: Map<String, String>,
        val originScoped: Map<String, String>,
    )

    private fun partitionHeaders(headers: Map<String, String>): PartitionedHeaders {
        if (headers.isEmpty()) return PartitionedHeaders(emptyMap(), emptyMap())
        val globalExtra = LinkedHashMap<String, String>()
        val originScoped = LinkedHashMap<String, String>()
        for ((k, v) in headers) {
            if (containsControlChars(k) || containsControlChars(v)) {
                throw IllegalArgumentException("Header name or value contains control characters")
            }
            val lower = k.lowercase()
            if (lower in FORBIDDEN_EXTRA_HEADERS) continue
            if (isOriginScopedHeader(lower)) {
                originScoped[k] = v
            } else {
                globalExtra[k] = v
            }
        }
        return PartitionedHeaders(globalExtra, originScoped)
    }

    private data class CdpTarget(
        val id: String,
        val webSocketDebuggerUrl: String,
    )

    private class CdpSession(
        private val mainTargetId: String,
        private val initialUrl: String,
        private val initialOrigin: HttpOrigin,
        private val originScopedHeaders: Map<String, String>,
        private val sourceRegex: Pattern?,
        private val sourceRegexTimeoutMs: Long,
        private val maxMessageChars: Int,
        private val interceptUrlValidator: (url: String, resourceType: String?, isMainFrame: Boolean) -> Unit,
        private val addressValidator: (String, List<InetAddress>) -> Unit,
    ) : WebSocket.Listener {

        private val nextId = AtomicInteger(1)
        private val pending = ConcurrentHashMap<Int, CompletableFuture<JsonObject>>()
        private val loadEvent = CompletableFuture<Unit>()
        private val frameFailure = AtomicReference<Throwable?>(null)
        private val mainFrameId = AtomicReference<String?>(null)
        private val frameBuffer = StringBuilder()
        private val closed = AtomicBoolean(false)
        private val sendChain = AtomicReference<CompletableFuture<Unit>>(CompletableFuture.completedFuture(Unit))

        private val workerCounter = AtomicInteger(1)
        private val interceptionExecutor = ThreadPoolExecutor(
            INTERCEPTION_THREADS,
            INTERCEPTION_THREADS,
            0L,
            TimeUnit.MILLISECONDS,
            LinkedBlockingQueue(MAX_PENDING_INTERCEPTIONS),
            { runnable ->
                Thread(runnable, "cdp-intercept-${workerCounter.getAndIncrement()}").apply { isDaemon = true }
            },
        ) { runnable, _ ->
            // Fail closed on overload rather than dropping or growing unboundedly.
            if (runnable is InterceptionTask) {
                failPausedRequest(runnable.requestId)
            }
        }

        @Volatile
        private var ws: WebSocket? = null

        val matchedSourceUrl = AtomicReference<String?>(null)
        val documentStatusCode = AtomicReference<Int?>(null)
        val documentContentType = AtomicReference<String?>(null)
        private val rawDocumentHeaders = ConcurrentHashMap<String, List<String>>()

        fun attach(webSocket: WebSocket) {
            ws = webSocket
        }

        fun setMainFrameId(frameId: String) {
            mainFrameId.compareAndSet(null, frameId)
        }

        fun close() {
            if (closed.compareAndSet(false, true)) {
                interceptionExecutor.shutdownNow()
            }
        }

        fun documentHeaders(): Map<String, List<String>> = LinkedHashMap(rawDocumentHeaders)

        fun rethrowIfNavigationFailed() {
            frameFailure.get()?.let { throw it }
        }

        fun sendCommand(method: String, params: JsonObject, deadlineNanos: Long): JsonObject {
            frameFailure.get()?.let { throw it }
            if (ws == null) throw CdpException("CDP WebSocket is not connected")
            val id = nextId.getAndIncrement()
            val future = CompletableFuture<JsonObject>()
            pending[id] = future

            val payload = buildJsonObject {
                put("id", id)
                put("method", method)
                put("params", params)
            }.toString()

            return try {
                enqueueSend(payload) { err ->
                    if (err != null) {
                        pending.remove(id)?.completeExceptionally(
                            CdpException("CDP sendText failed for $method: ${err.message ?: err::class.simpleName}", err),
                        )
                    }
                }
                val response = awaitFuture(future, deadlineNanos, "CDP command '$method' timed out")
                val errorObj = response["error"] as? JsonObject
                if (errorObj != null) {
                    val code = (errorObj["code"] as? JsonPrimitive)?.intOrNull
                    val msg = errorObj.stringOrNull("message") ?: "Unknown CDP error"
                    throw CdpCommandException(code, "CDP command '$method' failed ($code): $msg")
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
                "Fetch.requestPaused" -> handleRequestPaused(params)
                "Network.requestWillBeSent" -> handleRequestWillBeSent(params)
                "Network.responseReceived" -> handleResponseReceived(params)
                "Target.targetCreated" -> handleTargetCreated(params)
            }
        }

        private fun handleRequestPaused(params: JsonObject) {
            val requestId = params.stringOrNull("requestId")?.takeIf { it.isNotBlank() } ?: return
            if (closed.get()) return
            val task = InterceptionTask(requestId) {
                if (closed.get()) return@InterceptionTask
                processRequestPaused(requestId, params)
            }
            try {
                interceptionExecutor.execute(task)
            } catch (_: Throwable) {
                failPausedRequest(requestId)
            }
        }

        private fun processRequestPaused(requestId: String, params: JsonObject) {
            val reqObj = params["request"] as? JsonObject
            val url = reqObj?.stringOrNull("url")?.takeIf { it.isNotBlank() }
            if (url == null) {
                failPausedRequest(requestId)
                return
            }
            val resourceType = params.stringOrNull("resourceType")
            val frameId = params.stringOrNull("frameId")
            val isMainFrame = isMainFrameEvent(frameId)
            val isMainDocument = isMainFrame && (resourceType == null || resourceType.equals("Document", ignoreCase = true))

            try {
                interceptUrlValidator(url, resourceType, isMainFrame)
            } catch (e: Throwable) {
                if (isMainDocument) {
                    // Record error immediately so Page.navigate sees the exact exception, then flush Fetch.failRequest before failing futures.
                    frameFailure.compareAndSet(null, e)
                    failPausedRequest(requestId) { failAll(e) }
                } else {
                    failPausedRequest(requestId)
                }
                return
            }

            if (sourceRegex != null && matchedSourceUrl.get() == null) {
                if (matchesRegexSafe(sourceRegex, url, sourceRegexTimeoutMs)) {
                    matchedSourceUrl.compareAndSet(null, url)
                }
            }

            val reqHeaders = extractRequestHeaders(reqObj["headers"] as? JsonObject)
            val reqOrigin = parseOrigin(url)
            val continueHeaders = buildContinueHeaders(reqOrigin, reqHeaders)
            val continueParams = buildJsonObject {
                put("requestId", requestId)
                if (continueHeaders != null) {
                    put(
                        "headers",
                        buildJsonArray {
                            continueHeaders.forEach { (k, v) ->
                                add(
                                    buildJsonObject {
                                        put("name", k)
                                        put("value", v)
                                    },
                                )
                            }
                        },
                    )
                }
            }
            sendFireAndForget("Fetch.continueRequest", continueParams)
        }

        private fun buildContinueHeaders(
            reqOrigin: HttpOrigin?,
            existingHeaders: LinkedHashMap<String, String>,
        ): List<Pair<String, String>>? {
            if (reqOrigin != null && reqOrigin == initialOrigin) {
                if (originScopedHeaders.isEmpty()) return null
                val merged = LinkedHashMap<String, String>()
                val overrideKeys = originScopedHeaders.keys.map { it.lowercase() }.toSet()
                for ((k, v) in existingHeaders) {
                    if (k.lowercase() !in overrideKeys) {
                        merged[k] = v
                    }
                }
                for ((k, v) in originScopedHeaders) {
                    merged[k] = v
                }
                return merged.entries.map { it.key to it.value }
            }

            // Cross-origin (or non-HTTP like about:blank): strip all sensitive/origin-scoped headers incl. Referer.
            var strippedAny = false
            val filtered = ArrayList<Pair<String, String>>(existingHeaders.size)
            for ((k, v) in existingHeaders) {
                if (isOriginScopedHeader(k.lowercase())) {
                    strippedAny = true
                } else {
                    filtered.add(k to v)
                }
            }
            return if (strippedAny) filtered else null
        }

        private fun handleRequestWillBeSent(params: JsonObject) {
            val reqObj = params["request"] as? JsonObject ?: return
            val url = reqObj.stringOrNull("url")?.takeIf { it.isNotBlank() } ?: return
            val type = params.stringOrNull("type")
            val frameId = params.stringOrNull("frameId")
            val isMainFrame = isMainFrameEvent(frameId)

            if (type == "Document" && isMainFrame && !url.equals("about:blank", ignoreCase = true) && url != initialUrl) {
                try {
                    interceptUrlValidator(url, type, true)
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
            val frameId = params.stringOrNull("frameId")
            val isMainFrame = isMainFrameEvent(frameId)
            val url = respObj.stringOrNull("url").orEmpty()

            // Defense in depth against TOCTOU DNS rebinding if Chromium reports the connected peer IP.
            val remoteIp = respObj.stringOrNull("remoteIPAddress")?.trim()?.takeIf { it.isNotEmpty() }
            if (remoteIp != null) {
                val normalizedIp = normalizeHost(remoteIp)
                val literal = parseIpLiteralOrNull(normalizedIp)
                if (literal != null) {
                    try {
                        addressValidator(normalizedIp, listOf(literal))
                    } catch (e: Throwable) {
                        if (type == "Document" && isMainFrame) {
                            failAll(e)
                            ws?.abort()
                        }
                        return
                    }
                }
            }

            if (type == "Document" && isMainFrame) {
                (respObj["status"] as? JsonPrimitive)?.intOrNull?.let { documentStatusCode.set(it) }
                respObj.stringOrNull("mimeType")?.takeIf { it.isNotBlank() }?.let { documentContentType.set(it) }
                val headersObj = respObj["headers"] as? JsonObject
                if (headersObj != null) {
                    rawDocumentHeaders.clear()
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

        private fun handleTargetCreated(params: JsonObject) {
            val targetInfo = params["targetInfo"] as? JsonObject ?: return
            val createdId = targetInfo.stringOrNull("targetId")?.takeIf { it.isNotBlank() } ?: return
            val openerId = targetInfo.stringOrNull("openerId")
            if (createdId != mainTargetId && openerId == mainTargetId) {
                sendFireAndForget(
                    "Target.closeTarget",
                    buildJsonObject { put("targetId", createdId) },
                )
            }
        }

        private fun isMainFrameEvent(frameId: String?): Boolean {
            val knownMain = mainFrameId.get()
            return when {
                knownMain == null -> true
                frameId == null -> false
                else -> frameId == knownMain
            }
        }

        private fun failPausedRequest(requestId: String, onSent: (() -> Unit)? = null) {
            val params = buildJsonObject {
                put("requestId", requestId)
                put("errorReason", "BlockedByClient")
            }
            sendFireAndForget("Fetch.failRequest", params, onSent)
        }

        private fun sendFireAndForget(method: String, params: JsonObject, onSent: (() -> Unit)? = null) {
            val id = nextId.getAndIncrement()
            val payload = buildJsonObject {
                put("id", id)
                put("method", method)
                put("params", params)
            }.toString()
            enqueueSend(payload) { onSent?.invoke() }
        }

        private fun enqueueSend(payload: String, onComplete: ((Throwable?) -> Unit)? = null) {
            val socket = ws ?: run {
                onComplete?.invoke(CdpException("CDP WebSocket is not connected"))
                return
            }
            val next = CompletableFuture<Unit>()
            val prev = sendChain.getAndSet(next)
            prev.whenComplete { _, _ ->
                if (closed.get() && onComplete == null) {
                    next.complete(Unit)
                    return@whenComplete
                }
                try {
                    socket.sendText(payload, true).whenComplete { _, err ->
                        onComplete?.invoke(err)
                        next.complete(Unit)
                    }
                } catch (e: Throwable) {
                    onComplete?.invoke(e)
                    next.complete(Unit)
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

        private class InterceptionTask(
            val requestId: String,
            private val action: () -> Unit,
        ) : Runnable {
            override fun run() = action()
        }
    }

    private data class HttpOrigin(
        val scheme: String,
        val host: String,
        val port: Int,
    )

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 15_000L
        const val MAX_TIMEOUT_MS: Long = 30_000L
        const val DEFAULT_MAX_BODY_BYTES: Int = 4 * 1024 * 1024
        const val DEFAULT_CLOSE_TIMEOUT_MS: Long = 2_000L
        const val DEFAULT_SOURCE_REGEX_TIMEOUT_MS: Long = 250L
        const val DEFAULT_MAX_CONCURRENT_TABS: Int = 4
        private const val MAX_SOURCE_REGEX_LENGTH: Int = 2_048
        private const val INTERCEPTION_THREADS: Int = 4
        private const val MAX_PENDING_INTERCEPTIONS: Int = 256
        private const val CDP_METHOD_NOT_FOUND: Int = -32601
        private const val CDP_INVALID_PARAMS: Int = -32602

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

        private val ORIGIN_SCOPED_HEADERS = setOf(
            "authorization",
            "proxy-authorization",
            "cookie",
            "cookie2",
            "x-api-key",
            "api-key",
            "apikey",
            "api_key",
            "x-access-key",
            "x-auth-token",
            "referer",
        )

        private val ORIGIN_SCOPED_SUBSTRINGS = listOf(
            "authorization",
            "proxy-auth",
            "cookie",
            "api-key",
            "apikey",
            "api_key",
            "access-key",
            "x-auth",
            "token",
            "secret",
            "password",
            "passwd",
            "app-key",
            "x-sig",
            "signature",
        )

        private val json: Json = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

        private fun isOriginScopedHeader(lowerName: String): Boolean =
            lowerName in ORIGIN_SCOPED_HEADERS || ORIGIN_SCOPED_SUBSTRINGS.any { it in lowerName }

        private fun containsControlChars(text: String): Boolean =
            text.any { it.code in 0..0x1F || it.code == 0x7F }

        private fun normalizeHost(rawHost: String): String =
            rawHost.removePrefix("[").removeSuffix("]").trimEnd('.').lowercase()

        private fun effectivePort(scheme: String, port: Int): Int =
            if (port > 0) port else when (scheme) {
                "http", "ws" -> 80
                "https", "wss" -> 443
                else -> -1
            }

        private fun parseOrigin(rawUrl: String): HttpOrigin? {
            val uri = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return null
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme != "http" && scheme != "https") return null
            val rawHost = uri.host?.takeIf { it.isNotBlank() } ?: return null
            val port = effectivePort(scheme, uri.port)
            if (port !in 1..65535) return null
            return HttpOrigin(scheme, normalizeHost(rawHost), port)
        }

        private fun extractRequestHeaders(headersObj: JsonObject?): LinkedHashMap<String, String> {
            val out = LinkedHashMap<String, String>()
            if (headersObj == null) return out
            for ((k, v) in headersObj) {
                val strVal = (v as? JsonPrimitive)?.content ?: continue
                if (!containsControlChars(k) && !containsControlChars(strVal)) {
                    out[k] = strVal
                }
            }
            return out
        }

        /**
         * Default SSRF address validator rejecting non-public IPv4 and IPv6 addresses:
         * loopback, RFC1918 private, CGNAT (`100.64.0.0/10`), link-local (`169.254.0.0/16`, `fe80::/10`),
         * ULA (`fc00::/7`), deprecated site-local (`fec0::/10`), multicast, unspecified, reserved,
         * documentation, benchmarking, Teredo, 6to4, NAT64, and IPv4-mapped/translated/compatible IPv6.
         */
        fun defaultValidateAddresses(host: String, addresses: List<InetAddress>) {
            if (addresses.isEmpty()) {
                throw SecurityException("DNS returned no addresses for host: $host")
            }
            for (addr in addresses) {
                if (!isPublicAddress(addr)) {
                    throw SecurityException("Blocked non-public address ${addr.hostAddress} for host $host")
                }
            }
        }

        internal fun isPublicAddress(address: InetAddress): Boolean {
            if (address.isAnyLocalAddress ||
                address.isLoopbackAddress ||
                address.isLinkLocalAddress ||
                address.isSiteLocalAddress ||
                address.isMulticastAddress
            ) {
                return false
            }
            val raw = address.address
            return when (address) {
                is Inet4Address -> isPublicIpv4(raw)
                is Inet6Address -> isPublicIpv6(raw)
                else -> false
            }
        }

        private fun isPublicIpv4(bytes: ByteArray): Boolean {
            if (bytes.size != 4) return false
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            val b2 = bytes[2].toInt() and 0xFF
            return when {
                b0 == 0 -> false
                b0 == 10 -> false
                b0 == 100 && b1 in 64..127 -> false
                b0 == 127 -> false
                b0 == 169 && b1 == 254 -> false
                b0 == 172 && b1 in 16..31 -> false
                b0 == 192 && b1 == 0 && b2 == 0 -> false
                b0 == 192 && b1 == 0 && b2 == 2 -> false
                b0 == 192 && b1 == 88 && b2 == 99 -> false
                b0 == 192 && b1 == 168 -> false
                b0 == 198 && b1 in 18..19 -> false
                b0 == 198 && b1 == 51 && b2 == 100 -> false
                b0 == 203 && b1 == 0 && b2 == 113 -> false
                b0 >= 224 -> false
                else -> true
            }
        }

        private fun isPublicIpv6(bytes: ByteArray): Boolean {
            if (bytes.size != 16) return false
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            val b2 = bytes[2].toInt() and 0xFF
            val b3 = bytes[3].toInt() and 0xFF
            val b4 = bytes[4].toInt() and 0xFF
            val b5 = bytes[5].toInt() and 0xFF

            val first15Zero = (0 until 15).all { bytes[it].toInt() == 0 }
            if (first15Zero && ((bytes[15].toInt() and 0xFF) == 0 || (bytes[15].toInt() and 0xFF) == 1)) {
                return false
            }
            if ((b0 and 0xFE) == 0xFC) return false
            if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return false
            if (b0 == 0xFE && (b1 and 0xC0) == 0xC0) return false
            if (b0 == 0xFF) return false
            if (b0 == 0x01 && b1 == 0x00 && (2 until 8).all { bytes[it].toInt() == 0 }) return false
            if (b0 == 0x20 && b1 == 0x01 && b2 == 0x0D && b3 == 0xB8) return false
            if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00) return false
            if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x02 && b4 == 0x00 && b5 == 0x00) return false

            // IPv4-mapped IPv6 ::ffff:0:0/96
            if ((0 until 10).all { bytes[it].toInt() == 0 } &&
                (bytes[10].toInt() and 0xFF) == 0xFF &&
                (bytes[11].toInt() and 0xFF) == 0xFF
            ) {
                return isPublicIpv4(bytes.copyOfRange(12, 16))
            }
            // IPv4-translated ::ffff:0:0:0/96
            if ((0 until 8).all { bytes[it].toInt() == 0 } &&
                (bytes[8].toInt() and 0xFF) == 0xFF &&
                (bytes[9].toInt() and 0xFF) == 0xFF &&
                bytes[10].toInt() == 0 &&
                bytes[11].toInt() == 0
            ) {
                return isPublicIpv4(bytes.copyOfRange(12, 16))
            }
            // IPv4-compatible ::/96
            if ((0 until 12).all { bytes[it].toInt() == 0 }) {
                return isPublicIpv4(bytes.copyOfRange(12, 16))
            }
            // NAT64 well-known 64:ff9b::/96 and local-use 64:ff9b:1::/48
            if (b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B && (4 until 12).all { bytes[it].toInt() == 0 }) {
                return isPublicIpv4(bytes.copyOfRange(12, 16))
            }
            if (b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B && b4 == 0x00 && b5 == 0x01) {
                return false
            }
            // 6to4 2002::/16
            if (b0 == 0x20 && b1 == 0x02) {
                return isPublicIpv4(bytes.copyOfRange(2, 6))
            }
            return true
        }

        private fun parseIpLiteralOrNull(normalizedHost: String): InetAddress? = try {
            InetAddress.ofLiteral(normalizedHost)
        } catch (_: IllegalArgumentException) {
            null
        }

        private fun parsePosixIpv4OrNull(host: String): ByteArray? {
            val parts = host.split('.')
            if (parts.isEmpty() || parts.size > 4 || parts.any { it.isEmpty() }) return null
            val values = LongArray(parts.size)
            for (i in parts.indices) {
                val part = parts[i]
                val parsed = when {
                    part.startsWith("0x", ignoreCase = true) -> {
                        val digits = part.substring(2)
                        if (digits.isEmpty() || digits.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) {
                            return null
                        }
                        digits.toLongOrNull(16) ?: return null
                    }
                    part.length > 1 && part[0] == '0' -> {
                        if (part.any { it !in '0'..'7' }) return null
                        part.toLongOrNull(8) ?: return null
                    }
                    else -> {
                        if (part.any { it !in '0'..'9' }) return null
                        part.toLongOrNull(10) ?: return null
                    }
                }
                values[i] = parsed
            }
            val lastIdx = values.lastIndex
            for (i in 0 until lastIdx) {
                if (values[i] !in 0L..255L) return null
            }
            val maxTail = when (values.size) {
                1 -> 0xFFFFFFFFL
                2 -> 0xFFFFFFL
                3 -> 0xFFFFL
                else -> 0xFFL
            }
            if (values[lastIdx] !in 0L..maxTail) return null
            var addr = values[lastIdx]
            for (i in 0 until lastIdx) {
                addr = addr or (values[i] shl (8 * (3 - i)))
            }
            return byteArrayOf(
                ((addr ushr 24) and 0xFF).toByte(),
                ((addr ushr 16) and 0xFF).toByte(),
                ((addr ushr 8) and 0xFF).toByte(),
                (addr and 0xFF).toByte(),
            )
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
