package com.onlinereader.source.http

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CdpWebViewFetcherTest {

    private val publicIp = InetAddress.getByAddress("public.example.test", byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34.toByte()))
    private val publicDns: (String) -> List<InetAddress> = { host ->
        when (host.lowercase()) {
            "rebind.example.test" -> listOf(InetAddress.getByAddress(host, byteArrayOf(127, 0, 0, 1)))
            "metadata.example.test" -> listOf(InetAddress.getByAddress(host, byteArrayOf(169.toByte(), 254.toByte(), 169.toByte(), 254.toByte())))
            "cgnat.example.test" -> listOf(InetAddress.getByAddress(host, byteArrayOf(100, 64, 0, 1)))
            else -> listOf(publicIp)
        }
    }

    @Test
    fun `navigates evaluates webJs and returns rendered HTML and closes tab`() {
        MockCdpServer(
            domHtml = "<html><body><h1>Rendered</h1></body></html>",
            webJsResult = "EXTRACTED_BY_JS",
            responseStatus = 201,
        ).use { server ->
            val fetcher = CdpWebViewFetcher(
                cdpEndpoint = server.httpBaseUrl,
                defaultTimeoutMs = 5_000L,
                addressResolver = publicDns,
            )

            // With webJs returning a string
            val jsResp = fetcher.fetchWithWebView(
                request = HttpRequestSpec(
                    url = "https://public.example.test/chapter/1",
                    headers = mapOf("X-Custom" to "val1", "Host" to "ignored.example"),
                ),
                webJs = "window.__extract()",
                sourceRegex = null,
            )
            assertEquals("EXTRACTED_BY_JS", jsResp.body)
            assertEquals("EXTRACTED_BY_JS", jsResp.decodedBody())
            assertEquals(201, jsResp.statusCode)
            assertEquals("https://public.example.test/chapter/1", jsResp.finalUrl)
            assertTrue(server.commandsSeen.contains("Page.enable"))
            assertTrue(server.commandsSeen.contains("Network.enable"))
            assertTrue(server.commandsSeen.contains("Fetch.enable"))
            assertTrue(server.commandsSeen.contains("Browser.setDownloadBehavior"))
            assertTrue(server.commandsSeen.contains("Network.setExtraHTTPHeaders"))
            assertTrue(server.commandsSeen.contains("Page.getFrameTree"))
            assertTrue(server.commandsSeen.contains("Page.navigate"))
            assertTrue(server.commandsSeen.contains("Runtime.evaluate"))
            assertEquals(1, server.createdTabs.get())
            assertEquals(listOf("tab-1"), server.closedTabs.toList())

            // Without webJs -> returns DOM HTML
            val htmlResp = fetcher.fetchWithWebView(
                request = HttpRequestSpec(url = "https://public.example.test/chapter/2"),
                webJs = null,
                sourceRegex = null,
            )
            assertEquals("<html><body><h1>Rendered</h1></body></html>", htmlResp.body)
            assertEquals(2, server.createdTabs.get())
            assertEquals(listOf("tab-1", "tab-2"), server.closedTabs.toList())
        }
    }

    @Test
    fun `captures sourceRegex from network events and falls back to GET on HTTP 405`() {
        MockCdpServer(
            rejectPutWith405 = true,
            extraNetworkUrl = "https://cdn.example.test/media/stream-42.m3u8",
            domHtml = "<html><body>player</body></html>",
        ).use { server ->
            val fetcher = CdpWebViewFetcher(
                cdpEndpoint = server.httpBaseUrl,
                addressResolver = publicDns,
            )
            val resp = fetcher.fetchWithWebView(
                request = HttpRequestSpec(url = "https://public.example.test/audio/1"),
                webJs = null,
                sourceRegex = """https://cdn\.example\.test/.*\.m3u8""",
            )
            assertEquals("https://cdn.example.test/media/stream-42.m3u8", resp.body)
            assertEquals(listOf("tab-1"), server.closedTabs.toList())
        }
    }

    @Test
    fun `blocks disallowed scheme and urlValidator rejection before calling CDP`() {
        MockCdpServer().use { server ->
            val blocked = mutableListOf<String>()
            val fetcher = CdpWebViewFetcher(
                cdpEndpoint = server.httpBaseUrl,
                urlValidator = { url ->
                    if (url.contains("internal.local")) {
                        blocked.add(url)
                        throw SecurityException("SSRF blocked: $url")
                    }
                },
                addressResolver = publicDns,
            )

            assertFailsWith<IllegalArgumentException> {
                fetcher.fetchWithWebView(HttpRequestSpec(url = "file:///etc/passwd"), null, null)
            }
            assertFailsWith<IllegalArgumentException> {
                fetcher.fetchWithWebView(HttpRequestSpec(url = "javascript:alert(1)"), null, null)
            }
            assertFailsWith<IllegalArgumentException> {
                fetcher.fetchWithWebView(HttpRequestSpec(url = "chrome://settings"), null, null)
            }
            assertFailsWith<SecurityException> {
                fetcher.fetchWithWebView(HttpRequestSpec(url = "http://127.0.0.1:8080/admin"), null, null)
            }
            assertFailsWith<SecurityException> {
                fetcher.fetchWithWebView(HttpRequestSpec(url = "http://127.0.0.1:9222/json/list"), null, null)
            }
            assertFailsWith<SecurityException> {
                fetcher.fetchWithWebView(HttpRequestSpec(url = "http://internal.local/secret"), null, null)
            }
            assertEquals(listOf("http://internal.local/secret"), blocked)
            assertEquals(0, server.createdTabs.get(), "CDP /json/new must never be called for blocked URLs")
        }
    }

    @Test
    fun `blocks redirect target rejected by urlValidator and closes tab`() {
        MockCdpServer(
            redirectDocumentUrl = "http://169.254.169.254/latest/meta-data/",
        ).use { server ->
            val fetcher = CdpWebViewFetcher(
                cdpEndpoint = server.httpBaseUrl,
                urlValidator = { url ->
                    if (url.contains("169.254.169.254")) {
                        throw SecurityException("Redirect blocked: $url")
                    }
                },
                addressResolver = publicDns,
            )

            val ex = assertFailsWith<SecurityException> {
                fetcher.fetchWithWebView(HttpRequestSpec(url = "https://public.example.test/redir"), null, null)
            }
            assertTrue(ex.message.orEmpty().contains("169.254.169.254"))
            assertEquals(listOf("tab-1"), server.closedTabs.toList())
        }
    }

    @Test
    fun `scopes sensitive headers strictly to exact initial origin and strips them cross-origin`() {
        val pausedRequests = listOf(
            PausedReq(
                requestId = "req-same",
                url = "https://PUBLIC.EXAMPLE.TEST:443/api/chapter",
                resourceType = "XHR",
                frameId = "frame-1",
                headers = mapOf("Accept" to "application/json"),
            ),
            PausedReq(
                requestId = "req-cross",
                url = "https://cdn.example.test/tracker.js",
                resourceType = "Script",
                frameId = "frame-1",
                headers = mapOf(
                    "Authorization" to "Bearer leaked-browser-tok",
                    "Proxy-Authorization" to "Basic dXNlcjpwYXNz",
                    "Cookie" to "sid=leaked-cookie",
                    "X-Api-Key" to "leaked-api-key",
                    "Referer" to "https://public.example.test/private?token=1",
                    "Accept" to "*/*",
                ),
            ),
            PausedReq(
                requestId = "req-diff-port",
                url = "https://public.example.test:8443/api/other",
                resourceType = "Fetch",
                frameId = "frame-1",
                headers = mapOf(
                    "Authorization" to "Bearer port-mismatch",
                    "Accept" to "*/*",
                ),
            ),
            PausedReq(
                requestId = "req-diff-scheme",
                url = "http://public.example.test/api/downgrade",
                resourceType = "Fetch",
                frameId = "frame-1",
                headers = mapOf(
                    "Cookie" to "sid=downgrade-cookie",
                    "Accept" to "*/*",
                ),
            ),
        )
        MockCdpServer(
            pausedRequests = pausedRequests,
            waitForPausedDecisions = true,
        ).use { server ->
            val fetcher = CdpWebViewFetcher(
                cdpEndpoint = server.httpBaseUrl,
                defaultTimeoutMs = 5_000L,
                addressResolver = publicDns,
            )

            fetcher.fetchWithWebView(
                request = HttpRequestSpec(
                    url = "https://public.example.test/chapter/1",
                    headers = mapOf(
                        "Authorization" to "Bearer top-secret",
                        "Proxy-Authorization" to "Basic YWRtaW46cGFzcw==",
                        "Cookie" to "sid=origin-session",
                        "X-Api-Key" to "api-key-origin",
                        "Referer" to "https://public.example.test/",
                        "X-Custom" to "safe-header",
                    ),
                ),
                webJs = null,
                sourceRegex = null,
            )

            // Sensitive headers must NEVER be passed to global Network.setExtraHTTPHeaders.
            val extraHeadersParams = server.commandParamsFor("Network.setExtraHTTPHeaders").single()["headers"]!!.jsonObject
            assertEquals("safe-header", (extraHeadersParams["X-Custom"] as JsonPrimitive).content)
            assertNull(extraHeadersParams["Authorization"])
            assertNull(extraHeadersParams["Proxy-Authorization"])
            assertNull(extraHeadersParams["Cookie"])
            assertNull(extraHeadersParams["X-Api-Key"])
            assertNull(extraHeadersParams["Referer"])

            // Same normalized origin (case + default port 443) receives origin-scoped headers.
            val sameHeaders = server.continuedHeadersFor("req-same")
            assertNotNull(sameHeaders)
            assertEquals("Bearer top-secret", sameHeaders["Authorization"])
            assertEquals("Basic YWRtaW46cGFzcw==", sameHeaders["Proxy-Authorization"])
            assertEquals("sid=origin-session", sameHeaders["Cookie"])
            assertEquals("api-key-origin", sameHeaders["X-Api-Key"])
            assertEquals("https://public.example.test/", sameHeaders["Referer"])
            assertEquals("application/json", sameHeaders["Accept"])

            // Cross-origin request has all sensitive headers + Referer stripped.
            val crossHeaders = server.continuedHeadersFor("req-cross")
            assertNotNull(crossHeaders)
            assertNull(crossHeaders["Authorization"])
            assertNull(crossHeaders["Proxy-Authorization"])
            assertNull(crossHeaders["Cookie"])
            assertNull(crossHeaders["X-Api-Key"])
            assertNull(crossHeaders["Referer"])
            assertEquals("*/*", crossHeaders["Accept"])

            // Different port and scheme are NOT same origin.
            val diffPortHeaders = server.continuedHeadersFor("req-diff-port")
            assertNotNull(diffPortHeaders)
            assertNull(diffPortHeaders["Authorization"])
            assertNull(diffPortHeaders["Cookie"])
            assertNull(diffPortHeaders["X-Api-Key"])

            val diffSchemeHeaders = server.continuedHeadersFor("req-diff-scheme")
            assertNotNull(diffSchemeHeaders)
            assertNull(diffSchemeHeaders["Cookie"])
            assertNull(diffSchemeHeaders["Authorization"])
            assertEquals(listOf("tab-1"), server.closedTabs.toList())
        }
    }

    @Test
    fun `fetch requestPaused blocks DNS rebinding file scheme self-CDP and malicious subresource XHR`() {
        val pausedSubresources = listOf(
            PausedReq("r-rebind", "https://rebind.example.test/api", "XHR", "frame-1"),
            PausedReq("r-meta", "http://metadata.example.test/latest/meta-data/", "Fetch", "frame-1"),
            PausedReq("r-cgnat", "http://cgnat.example.test/internal", "Image", "frame-1"),
            PausedReq("r-file", "file:///etc/passwd", "SubFrame", "subframe-1"),
            PausedReq("r-cdp", "http://127.0.0.1:9222/json/list", "XHR", "frame-1"),
            PausedReq("r-ws", "ws://127.0.0.1:9222/devtools/browser", "WebSocket", "frame-1"),
            PausedReq("r-chrome", "chrome://version", "Other", "frame-1"),
            PausedReq("r-ok", "https://public.example.test/ok.js", "Script", "frame-1"),
        )
        MockCdpServer(
            pausedRequests = pausedSubresources,
            waitForPausedDecisions = true,
            domHtml = "<html><body>safe-rendered</body></html>",
        ).use { server ->
            val fetcher = CdpWebViewFetcher(
                cdpEndpoint = server.httpBaseUrl,
                defaultTimeoutMs = 5_000L,
                addressResolver = publicDns,
            )

            val resp = fetcher.fetchWithWebView(
                request = HttpRequestSpec(url = "https://public.example.test/page"),
                webJs = null,
                sourceRegex = null,
            )
            assertEquals("<html><body>safe-rendered</body></html>", resp.body)

            val failed = server.failedRequestIds.toSet()
            assertEquals(
                setOf("r-rebind", "r-meta", "r-cgnat", "r-file", "r-cdp", "r-ws", "r-chrome"),
                failed,
            )
            assertTrue(server.failedRequestReasons.values.all { it == "BlockedByClient" })
            assertTrue(server.continuedRequestIds.contains("r-ok"))
            assertEquals(listOf("tab-1"), server.closedTabs.toList())
        }

        // Main-frame Document DNS rebinding fails the navigation itself with SecurityException + Fetch.failRequest.
        MockCdpServer(
            pausedRequests = listOf(
                PausedReq("r-main-rebind", "https://rebind.example.test/evil", "Document", "frame-1"),
            ),
            waitForPausedDecisions = true,
        ).use { server ->
            val fetcher = CdpWebViewFetcher(
                cdpEndpoint = server.httpBaseUrl,
                defaultTimeoutMs = 5_000L,
                addressResolver = publicDns,
            )
            assertFailsWith<SecurityException> {
                fetcher.fetchWithWebView(
                    request = HttpRequestSpec(url = "https://public.example.test/start"),
                    webJs = null,
                    sourceRegex = null,
                )
            }
            assertTrue(server.failedRequestIds.contains("r-main-rebind"))
            assertEquals("BlockedByClient", server.failedRequestReasons["r-main-rebind"])
            assertEquals(listOf("tab-1"), server.closedTabs.toList())
        }
    }

    @Test
    fun `validateWsUrl rejects mismatched host or port relative to cdpEndpoint`() {
        MockCdpServer(
            wsUrlOverride = { _, port -> "ws://other.example.test:$port/devtools/page/tab-1" },
        ).use { server ->
            val fetcher = CdpWebViewFetcher(
                cdpEndpoint = server.httpBaseUrl,
                addressResolver = publicDns,
            )
            val ex = assertFailsWith<CdpException> {
                fetcher.fetchWithWebView(HttpRequestSpec(url = "https://public.example.test/p"), null, null)
            }
            assertTrue(ex.message.orEmpty().contains("does not match cdpEndpoint"))
            assertEquals(listOf("tab-1"), server.closedTabs.toList())
        }

        MockCdpServer(
            wsUrlOverride = { _, port -> "ws://127.0.0.1:${port + 1}/devtools/page/tab-1" },
        ).use { server ->
            val fetcher = CdpWebViewFetcher(
                cdpEndpoint = server.httpBaseUrl,
                addressResolver = publicDns,
            )
            val ex = assertFailsWith<CdpException> {
                fetcher.fetchWithWebView(HttpRequestSpec(url = "https://public.example.test/p"), null, null)
            }
            assertTrue(ex.message.orEmpty().contains("does not match cdpEndpoint"))
            assertEquals(listOf("tab-1"), server.closedTabs.toList())
        }
    }

    @Test
    fun `subframe Document response does not overwrite main-frame status contentType or headers`() {
        MockCdpServer(
            responseStatus = 200,
            subframeDocumentResponse = SubframeResp(
                frameId = "iframe-99",
                url = "https://cdn.example.test/embed",
                status = 503,
                mimeType = "text/plain",
                headers = mapOf("Content-Type" to "text/plain; charset=ISO-8859-1", "X-Subframe" to "spoof"),
            ),
        ).use { server ->
            val fetcher = CdpWebViewFetcher(
                cdpEndpoint = server.httpBaseUrl,
                addressResolver = publicDns,
            )
            val resp = fetcher.fetchWithWebView(
                request = HttpRequestSpec(url = "https://public.example.test/main"),
                webJs = null,
                sourceRegex = null,
            )
            assertEquals(200, resp.statusCode)
            assertEquals("text/html; charset=UTF-8", resp.contentType)
            assertNull(resp.header("X-Subframe"))
            assertEquals(listOf("tab-1"), server.closedTabs.toList())
        }
    }

    @Test
    fun `maxConcurrentTabs semaphore bounds concurrent sessions and fails fast on timeout`() {
        val enteredFirst = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        MockCdpServer(
            onNavigateHook = {
                enteredFirst.countDown()
                releaseFirst.await(5, TimeUnit.SECONDS)
            },
        ).use { server ->
            val fetcher = CdpWebViewFetcher(
                cdpEndpoint = server.httpBaseUrl,
                defaultTimeoutMs = 5_000L,
                maxConcurrentTabs = 1,
                addressResolver = publicDns,
            )
            val pool = Executors.newFixedThreadPool(2)
            try {
                val firstFuture = pool.submit<HttpResponseData> {
                    fetcher.fetchWithWebView(HttpRequestSpec(url = "https://public.example.test/first"), null, null)
                }
                assertTrue(enteredFirst.await(3, TimeUnit.SECONDS), "First request must enter navigation")

                val ex = assertFailsWith<CdpTimeoutException> {
                    fetcher.fetchWithWebView(
                        HttpRequestSpec(url = "https://public.example.test/second", timeoutMs = 200L),
                        null,
                        null,
                    )
                }
                assertTrue(ex.message.orEmpty().contains("concurrency limit"))
                assertEquals(1, server.createdTabs.get(), "Second request must not create a tab while permit is held")

                releaseFirst.countDown()
                assertEquals(200, firstFuture.get(5, TimeUnit.SECONDS).statusCode)

                // Permit must be released in finally so a subsequent request succeeds.
                val third = fetcher.fetchWithWebView(HttpRequestSpec(url = "https://public.example.test/third"), null, null)
                assertEquals(200, third.statusCode)
                assertEquals(2, server.createdTabs.get())
                assertEquals(listOf("tab-1", "tab-2"), server.closedTabs.toList())
            } finally {
                releaseFirst.countDown()
                pool.shutdownNow()
            }
        }
    }

    @Test
    fun `enforces timeout and closes tab on stall and JS error`() {
        MockCdpServer(emitLoadEvent = false).use { server ->
            val fetcher = CdpWebViewFetcher(
                cdpEndpoint = server.httpBaseUrl,
                defaultTimeoutMs = 300L,
                addressResolver = publicDns,
            )
            assertFailsWith<CdpTimeoutException> {
                fetcher.fetchWithWebView(HttpRequestSpec(url = "https://public.example.test/slow"), null, null)
            }
            assertEquals(listOf("tab-1"), server.closedTabs.toList())
        }

        MockCdpServer(throwJsException = true).use { server ->
            val fetcher = CdpWebViewFetcher(
                cdpEndpoint = server.httpBaseUrl,
                defaultTimeoutMs = 5_000L,
                addressResolver = publicDns,
            )
            assertFailsWith<CdpException> {
                fetcher.fetchWithWebView(
                    HttpRequestSpec(url = "https://public.example.test/jserr"),
                    webJs = "throw new Error('boom')",
                    sourceRegex = null,
                )
            }
            assertEquals(listOf("tab-1"), server.closedTabs.toList())
        }
    }

    @Test
    fun `enforces maxBodyBytes cap and closes tab`() {
        MockCdpServer(domHtml = "<html>${"x".repeat(4_096)}</html>").use { server ->
            val fetcher = CdpWebViewFetcher(
                cdpEndpoint = server.httpBaseUrl,
                maxBodyBytes = 1_024,
                addressResolver = publicDns,
            )
            assertFailsWith<CdpBodyTooLargeException> {
                fetcher.fetchWithWebView(
                    HttpRequestSpec(url = "https://public.example.test/huge"),
                    webJs = null,
                    sourceRegex = null,
                )
            }
            assertEquals(listOf("tab-1"), server.closedTabs.toList())
        }
    }

    @Test
    fun `uses Page setDocumentContent for raw HTML override and intercepts subresource SSRF`() {
        MockCdpServer(
            emitLoadEvent = false,
            domHtml = "<html><body>updated-from-html</body></html>",
            pausedRequests = listOf(
                PausedReq("r-inline-ssrf", "http://169.254.169.254/latest/meta-data/", "Image", "frame-1"),
            ),
            waitForPausedDecisions = true,
        ).use { server ->
            val fetcher = CdpWebViewFetcher(
                cdpEndpoint = server.httpBaseUrl,
                defaultTimeoutMs = 3_000L,
                addressResolver = publicDns,
            )
            val resp = fetcher.fetchWithWebView(
                request = HttpRequestSpec(
                    url = "https://public.example.test/inline",
                    body = "<html><body><img src='http://169.254.169.254/latest/meta-data/'>seed</body></html>",
                ),
                webJs = null,
                sourceRegex = null,
            )
            assertEquals("<html><body>updated-from-html</body></html>", resp.body)
            assertTrue(server.commandsSeen.contains("Fetch.enable"))
            assertTrue(server.commandsSeen.contains("Page.getFrameTree"))
            assertTrue(server.commandsSeen.contains("Page.setDocumentContent"))
            assertTrue(server.failedRequestIds.contains("r-inline-ssrf"))
            assertEquals("BlockedByClient", server.failedRequestReasons["r-inline-ssrf"])
            assertEquals(listOf("tab-1"), server.closedTabs.toList())
        }
    }

    @Test
    fun `defaultValidateAddresses rejects private CGNAT link-local ULA and IPv4-mapped IPv6`() {
        val blockedLiterals = listOf(
            "127.0.0.1",
            "10.0.0.1",
            "172.16.0.1",
            "192.168.1.1",
            "100.64.0.1",
            "169.254.169.254",
            "0.0.0.0",
            "224.0.0.1",
            "::1",
            "fc00::1",
            "fd00:ec2::254",
            "fe80::1",
        )
        for (ip in blockedLiterals) {
            val addr = InetAddress.ofLiteral(ip)
            assertFailsWith<SecurityException>("Expected $ip to be rejected") {
                CdpWebViewFetcher.defaultValidateAddresses("test.host", listOf(addr))
            }
        }
        val mappedLoopback = InetAddress.getByAddress(
            "mapped.test",
            byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 127, 0, 0, 1),
        )
        assertFalse(CdpWebViewFetcher.isPublicAddress(mappedLoopback))
        assertTrue(CdpWebViewFetcher.isPublicAddress(publicIp))
    }

    private data class PausedReq(
        val requestId: String,
        val url: String,
        val resourceType: String,
        val frameId: String,
        val headers: Map<String, String> = emptyMap(),
    )

    private data class SubframeResp(
        val frameId: String,
        val url: String,
        val status: Int,
        val mimeType: String,
        val headers: Map<String, String>,
    )

    /**
     * Single-port loopback mock CDP server implementing HTTP `/json/new`, `/json/close/{id}`,
     * and RFC 6455 WebSocket frames on the same host & port (matching real Chromium CDP).
     */
    private class MockCdpServer(
        private val domHtml: String = "<html><body>default</body></html>",
        private val webJsResult: String? = null,
        private val responseStatus: Int = 200,
        private val emitLoadEvent: Boolean = true,
        private val rejectPutWith405: Boolean = false,
        private val extraNetworkUrl: String? = null,
        private val redirectDocumentUrl: String? = null,
        private val throwJsException: Boolean = false,
        private val pausedRequests: List<PausedReq> = emptyList(),
        private val waitForPausedDecisions: Boolean = false,
        private val subframeDocumentResponse: SubframeResp? = null,
        private val wsUrlOverride: ((tabId: String, port: Int) -> String)? = null,
        private val onNavigateHook: (() -> Unit)? = null,
    ) : Closeable {
        private val json = Json { ignoreUnknownKeys = true }
        private val executor = Executors.newCachedThreadPool()
        private val serverSocket = ServerSocket(0, 32, InetAddress.getLoopbackAddress())
        val port: Int = serverSocket.localPort

        val createdTabs = AtomicInteger(0)
        val closedTabs: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val commandsSeen: MutableList<String> = Collections.synchronizedList(mutableListOf())
        private val recordedCommands: MutableList<Pair<String, JsonObject>> = Collections.synchronizedList(mutableListOf())
        private val continuedHeadersByReq: MutableMap<String, Map<String, String>> = Collections.synchronizedMap(mutableMapOf())
        val continuedRequestIds: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val failedRequestIds: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val failedRequestReasons: MutableMap<String, String> = Collections.synchronizedMap(mutableMapOf())

        val httpBaseUrl: String = "http://127.0.0.1:$port"

        @Volatile
        private var closed = false

        init {
            executor.submit { acceptLoop() }
        }

        fun commandParamsFor(method: String): List<JsonObject> =
            recordedCommands.filter { it.first == method }.map { it.second }

        fun continuedHeadersFor(requestId: String): Map<String, String>? =
            continuedHeadersByReq[requestId]

        private fun acceptLoop() {
            while (!closed) {
                val socket = try {
                    serverSocket.accept()
                } catch (_: Throwable) {
                    break
                }
                executor.submit { handleConnection(socket) }
            }
        }

        private fun handleConnection(socket: Socket) {
            socket.use { s ->
                val input = s.getInputStream()
                val output = s.getOutputStream()
                val reqHead = readHttpRequestHead(input) ?: return
                val isWsUpgrade = reqHead.headers["upgrade"]?.equals("websocket", ignoreCase = true) == true
                if (isWsUpgrade) {
                    handleWebSocket(reqHead.headers, input, output)
                } else {
                    handleHttp(reqHead.method, reqHead.path, output)
                }
            }
        }

        private fun handleHttp(method: String, rawPath: String, output: OutputStream) {
            val path = rawPath.substringBefore('?')
            when {
                path == "/json/new" -> {
                    if (rejectPutWith405 && method == "PUT") {
                        writeHttpResponse(output, 405, "Method Not Allowed", ByteArray(0))
                        return
                    }
                    val id = "tab-${createdTabs.incrementAndGet()}"
                    val wsUrl = wsUrlOverride?.invoke(id, port) ?: "ws://127.0.0.1:$port/devtools/page/$id"
                    val payload = """{"id":"$id","webSocketDebuggerUrl":"$wsUrl"}"""
                        .toByteArray(StandardCharsets.UTF_8)
                    writeHttpResponse(output, 200, "OK", payload, "application/json")
                }
                path.startsWith("/json/close/") -> {
                    val id = path.removePrefix("/json/close/")
                    closedTabs.add(id)
                    writeHttpResponse(output, 200, "OK", "Target is closing".toByteArray(StandardCharsets.UTF_8))
                }
                else -> {
                    writeHttpResponse(output, 404, "Not Found", ByteArray(0))
                }
            }
        }

        private fun writeHttpResponse(
            output: OutputStream,
            status: Int,
            reason: String,
            body: ByteArray,
            contentType: String = "text/plain",
        ) {
            val header = buildString {
                append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
                append("Content-Type: ").append(contentType).append("\r\n")
                append("Content-Length: ").append(body.size).append("\r\n")
                append("Connection: close\r\n\r\n")
            }
            output.write(header.toByteArray(StandardCharsets.ISO_8859_1))
            if (body.isNotEmpty()) output.write(body)
            output.flush()
        }

        private fun handleWebSocket(headers: Map<String, String>, input: InputStream, output: OutputStream) {
            val wsKey = headers["sec-websocket-key"] ?: return
            val accept = Base64.getEncoder().encodeToString(
                MessageDigest.getInstance("SHA-1")
                    .digest("${wsKey}258EAFA5-E914-47DA-95CA-C5AB0DC85B11".toByteArray(StandardCharsets.ISO_8859_1)),
            )
            val response = buildString {
                append("HTTP/1.1 101 Switching Protocols\r\n")
                append("Upgrade: websocket\r\n")
                append("Connection: Upgrade\r\n")
                append("Sec-WebSocket-Accept: ").append(accept).append("\r\n\r\n")
            }
            output.write(response.toByteArray(StandardCharsets.ISO_8859_1))
            output.flush()

            var currentUrl = "about:blank"
            val writeLock = Any()
            val pendingDecisions = if (waitForPausedDecisions && pausedRequests.isNotEmpty()) {
                CountDownLatch(pausedRequests.size)
            } else {
                null
            }
            var emitLoadAfterDecisions = false
            var deferredEvalResponse: String? = null
            var decisionsStarted = false

            fun sendText(text: String) {
                synchronized(writeLock) {
                    writeWsFrame(output, 0x1, text.toByteArray(StandardCharsets.UTF_8))
                }
            }

            fun flushDeferredIfReady() {
                if (pendingDecisions?.count == 0L) {
                    if (emitLoadAfterDecisions) {
                        emitLoadAfterDecisions = false
                        sendText("""{"method":"Page.loadEventFired","params":{"timestamp":1.0}}""")
                    }
                    deferredEvalResponse?.let { resp ->
                        deferredEvalResponse = null
                        sendText(resp)
                    }
                }
            }

            fun emitPausedRequests() {
                if (decisionsStarted || pausedRequests.isEmpty()) return
                decisionsStarted = true
                for (req in pausedRequests) {
                    val event = buildJsonObject {
                        put("method", "Fetch.requestPaused")
                        put(
                            "params",
                            buildJsonObject {
                                put("requestId", req.requestId)
                                put("resourceType", req.resourceType)
                                put("frameId", req.frameId)
                                put(
                                    "request",
                                    buildJsonObject {
                                        put("url", req.url)
                                        put(
                                            "headers",
                                            buildJsonObject {
                                                req.headers.forEach { (k, v) -> put(k, v) }
                                            },
                                        )
                                    },
                                )
                            },
                        )
                    }
                    sendText(event.toString())
                }
            }

            while (!closed) {
                val frame = readWsFrame(input) ?: break
                when (frame.opcode) {
                    0x8 -> {
                        synchronized(writeLock) {
                            writeWsFrame(output, 0x8, ByteArray(0))
                        }
                        break
                    }
                    0x9 -> {
                        synchronized(writeLock) {
                            writeWsFrame(output, 0xA, frame.payload)
                        }
                    }
                    0x1 -> {
                        val msg = String(frame.payload, StandardCharsets.UTF_8)
                        val req = json.parseToJsonElement(msg).jsonObject
                        val id = (req["id"] as? JsonPrimitive)?.intOrNull ?: continue
                        val method = (req["method"] as? JsonPrimitive)?.content.orEmpty()
                        val params = req["params"] as? JsonObject ?: JsonObject(emptyMap())
                        commandsSeen.add(method)
                        recordedCommands.add(method to params)

                        when (method) {
                            "Page.enable",
                            "Network.enable",
                            "Fetch.enable",
                            "Browser.setDownloadBehavior",
                            "Target.setDiscoverTargets",
                            "Network.setExtraHTTPHeaders",
                            -> {
                                sendText("""{"id":$id,"result":{}}""")
                            }
                            "Page.setDocumentContent" -> {
                                sendText("""{"id":$id,"result":{}}""")
                                emitPausedRequests()
                            }
                            "Fetch.continueRequest" -> {
                                val reqId = (params["requestId"] as? JsonPrimitive)?.content.orEmpty()
                                continuedRequestIds.add(reqId)
                                val hdrArr = params["headers"] as? JsonArray
                                if (hdrArr != null) {
                                    val parsed = LinkedHashMap<String, String>()
                                    for (el in hdrArr.jsonArray) {
                                        val obj = el.jsonObject
                                        val name = (obj["name"] as? JsonPrimitive)?.content ?: continue
                                        val value = (obj["value"] as? JsonPrimitive)?.content.orEmpty()
                                        parsed[name] = value
                                    }
                                    continuedHeadersByReq[reqId] = parsed
                                }
                                sendText("""{"id":$id,"result":{}}""")
                                pendingDecisions?.countDown()
                                flushDeferredIfReady()
                            }
                            "Fetch.failRequest" -> {
                                val reqId = (params["requestId"] as? JsonPrimitive)?.content.orEmpty()
                                val reason = (params["errorReason"] as? JsonPrimitive)?.content.orEmpty()
                                failedRequestIds.add(reqId)
                                failedRequestReasons[reqId] = reason
                                sendText("""{"id":$id,"result":{}}""")
                                pendingDecisions?.countDown()
                                flushDeferredIfReady()
                            }
                            "Page.getFrameTree" -> {
                                sendText("""{"id":$id,"result":{"frameTree":{"frame":{"id":"frame-1"}}}}""")
                            }
                            "Page.navigate" -> {
                                onNavigateHook?.invoke()
                                currentUrl = (params["url"] as? JsonPrimitive)?.content ?: currentUrl
                                sendText("""{"id":$id,"result":{"frameId":"frame-1"}}""")
                                if (redirectDocumentUrl != null) {
                                    val redirEvent = buildJsonObject {
                                        put("method", "Network.requestWillBeSent")
                                        put(
                                            "params",
                                            buildJsonObject {
                                                put("type", "Document")
                                                put("frameId", "frame-1")
                                                put("request", buildJsonObject { put("url", redirectDocumentUrl) })
                                            },
                                        )
                                    }
                                    sendText(redirEvent.toString())
                                }
                                val respEvent = buildJsonObject {
                                    put("method", "Network.responseReceived")
                                    put(
                                        "params",
                                        buildJsonObject {
                                            put("type", "Document")
                                            put("frameId", "frame-1")
                                            put(
                                                "response",
                                                buildJsonObject {
                                                    put("url", currentUrl)
                                                    put("status", responseStatus)
                                                    put("mimeType", "text/html")
                                                    put(
                                                        "headers",
                                                        buildJsonObject {
                                                            put("Content-Type", "text/html; charset=UTF-8")
                                                        },
                                                    )
                                                },
                                            )
                                        },
                                    )
                                }
                                sendText(respEvent.toString())
                                if (subframeDocumentResponse != null) {
                                    val subEvent = buildJsonObject {
                                        put("method", "Network.responseReceived")
                                        put(
                                            "params",
                                            buildJsonObject {
                                                put("type", "Document")
                                                put("frameId", subframeDocumentResponse.frameId)
                                                put(
                                                    "response",
                                                    buildJsonObject {
                                                        put("url", subframeDocumentResponse.url)
                                                        put("status", subframeDocumentResponse.status)
                                                        put("mimeType", subframeDocumentResponse.mimeType)
                                                        put(
                                                            "headers",
                                                            buildJsonObject {
                                                                subframeDocumentResponse.headers.forEach { (k, v) -> put(k, v) }
                                                            },
                                                        )
                                                    },
                                                )
                                            },
                                        )
                                    }
                                    sendText(subEvent.toString())
                                }
                                if (extraNetworkUrl != null) {
                                    val mediaEvent = buildJsonObject {
                                        put("method", "Network.requestWillBeSent")
                                        put(
                                            "params",
                                            buildJsonObject {
                                                put("type", "Media")
                                                put("frameId", "frame-1")
                                                put("request", buildJsonObject { put("url", extraNetworkUrl) })
                                            },
                                        )
                                    }
                                    sendText(mediaEvent.toString())
                                }
                                emitPausedRequests()
                                if (emitLoadEvent) {
                                    if (pendingDecisions != null && pendingDecisions.count > 0L) {
                                        emitLoadAfterDecisions = true
                                    } else {
                                        sendText("""{"method":"Page.loadEventFired","params":{"timestamp":1.0}}""")
                                    }
                                }
                            }
                            "Runtime.evaluate" -> {
                                val expr = (params["expression"] as? JsonPrimitive)?.content.orEmpty()
                                val resp = when {
                                    expr == "location.href" -> buildJsonObject {
                                        put("id", id)
                                        put(
                                            "result",
                                            buildJsonObject {
                                                put(
                                                    "result",
                                                    buildJsonObject {
                                                        put("type", "string")
                                                        put("value", currentUrl)
                                                    },
                                                )
                                            },
                                        )
                                    }
                                    expr.contains("document.documentElement") -> buildJsonObject {
                                        put("id", id)
                                        put(
                                            "result",
                                            buildJsonObject {
                                                put(
                                                    "result",
                                                    buildJsonObject {
                                                        put("type", "string")
                                                        put("value", domHtml)
                                                    },
                                                )
                                            },
                                        )
                                    }
                                    throwJsException -> buildJsonObject {
                                        put("id", id)
                                        put(
                                            "result",
                                            buildJsonObject {
                                                put(
                                                    "exceptionDetails",
                                                    buildJsonObject {
                                                        put("text", "Uncaught Error: boom")
                                                    },
                                                )
                                            },
                                        )
                                    }
                                    else -> buildJsonObject {
                                        put("id", id)
                                        put(
                                            "result",
                                            buildJsonObject {
                                                put(
                                                    "result",
                                                    buildJsonObject {
                                                        put("type", if (webJsResult != null) "string" else "undefined")
                                                        if (webJsResult != null) put("value", webJsResult)
                                                    },
                                                )
                                            },
                                        )
                                    }
                                }
                                if (pendingDecisions != null && pendingDecisions.count > 0L) {
                                    deferredEvalResponse = resp.toString()
                                } else {
                                    sendText(resp.toString())
                                }
                            }
                            else -> sendText("""{"id":$id,"result":{}}""")
                        }
                    }
                }
            }
        }

        private data class HttpRequestHead(
            val method: String,
            val path: String,
            val headers: Map<String, String>,
        )

        private data class WsFrame(val opcode: Int, val payload: ByteArray)

        private fun readHttpRequestHead(input: InputStream): HttpRequestHead? {
            val out = ByteArrayOutputStream()
            var state = 0
            while (true) {
                val b = input.read()
                if (b == -1) return null
                out.write(b)
                state = when {
                    b == '\r'.code && state == 0 -> 1
                    b == '\n'.code && state == 1 -> 2
                    b == '\r'.code && state == 2 -> 3
                    b == '\n'.code && state == 3 -> break
                    else -> 0
                }
            }
            val lines = out.toString(StandardCharsets.ISO_8859_1).split("\r\n")
            val requestLineParts = lines.firstOrNull()?.split(' ').orEmpty()
            if (requestLineParts.size < 2) return null
            val headers = LinkedHashMap<String, String>()
            for (i in 1 until lines.size) {
                val line = lines[i]
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                }
            }
            return HttpRequestHead(requestLineParts[0], requestLineParts[1], headers)
        }

        private fun readWsFrame(input: InputStream): WsFrame? {
            val b0 = input.read()
            if (b0 == -1) return null
            val b1 = input.read()
            if (b1 == -1) return null
            val opcode = b0 and 0x0F
            val masked = (b1 and 0x80) != 0
            var length = (b1 and 0x7F).toLong()
            if (length == 126L) {
                val hi = input.read()
                val lo = input.read()
                if (hi == -1 || lo == -1) return null
                length = ((hi shl 8) or lo).toLong()
            } else if (length == 127L) {
                length = 0L
                repeat(8) {
                    val v = input.read()
                    if (v == -1) return null
                    length = (length shl 8) or v.toLong()
                }
            }
            val mask = if (masked) readExact(input, 4) else null
            val payload = readExact(input, length.toInt())
            if (mask != null) {
                for (i in payload.indices) {
                    payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
                }
            }
            return WsFrame(opcode, payload)
        }

        private fun readExact(input: InputStream, count: Int): ByteArray {
            val buf = ByteArray(count)
            var offset = 0
            while (offset < count) {
                val n = input.read(buf, offset, count - offset)
                if (n < 0) throw EOFException("Unexpected EOF reading WS frame")
                offset += n
            }
            return buf
        }

        private fun writeWsFrame(output: OutputStream, opcode: Int, payload: ByteArray) {
            output.write(0x80 or (opcode and 0x0F))
            when {
                payload.size <= 125 -> output.write(payload.size)
                payload.size <= 65_535 -> {
                    output.write(126)
                    output.write((payload.size ushr 8) and 0xFF)
                    output.write(payload.size and 0xFF)
                }
                else -> {
                    output.write(127)
                    val len = payload.size.toLong()
                    for (shift in 56 downTo 0 step 8) {
                        output.write(((len ushr shift) and 0xFFL).toInt())
                    }
                }
            }
            output.write(payload)
            output.flush()
        }

        override fun close() {
            closed = true
            try {
                serverSocket.close()
            } catch (_: Throwable) {
                // Ignore shutdown errors.
            }
            executor.shutdownNow()
        }
    }
}
