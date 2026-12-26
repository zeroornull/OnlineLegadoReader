package com.onlinereader.source.http

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CdpWebViewFetcherTest {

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
            assertTrue(server.commandsSeen.contains("Network.setExtraHTTPHeaders"))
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
            val fetcher = CdpWebViewFetcher(cdpEndpoint = server.httpBaseUrl)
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
                    if (url.contains("127.0.0.1") || url.contains("internal.local")) {
                        blocked.add(url)
                        throw SecurityException("SSRF blocked: $url")
                    }
                },
            )

            assertFailsWith<IllegalArgumentException> {
                fetcher.fetchWithWebView(HttpRequestSpec(url = "file:///etc/passwd"), null, null)
            }
            assertFailsWith<IllegalArgumentException> {
                fetcher.fetchWithWebView(HttpRequestSpec(url = "javascript:alert(1)"), null, null)
            }
            assertFailsWith<SecurityException> {
                fetcher.fetchWithWebView(HttpRequestSpec(url = "http://127.0.0.1:8080/admin"), null, null)
            }
            assertEquals(listOf("http://127.0.0.1:8080/admin"), blocked)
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
            )

            val ex = assertFailsWith<SecurityException> {
                fetcher.fetchWithWebView(HttpRequestSpec(url = "https://public.example.test/redir"), null, null)
            }
            assertTrue(ex.message.orEmpty().contains("169.254.169.254"))
            assertEquals(listOf("tab-1"), server.closedTabs.toList())
        }
    }

    @Test
    fun `enforces timeout and closes tab on stall and JS error`() {
        MockCdpServer(emitLoadEvent = false).use { server ->
            val fetcher = CdpWebViewFetcher(
                cdpEndpoint = server.httpBaseUrl,
                defaultTimeoutMs = 300L,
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
    fun `uses Page setDocumentContent for raw HTML override without waiting on load event`() {
        MockCdpServer(
            emitLoadEvent = false,
            domHtml = "<html><body>updated-from-html</body></html>",
        ).use { server ->
            val fetcher = CdpWebViewFetcher(cdpEndpoint = server.httpBaseUrl, defaultTimeoutMs = 3_000L)
            val resp = fetcher.fetchWithWebView(
                request = HttpRequestSpec(
                    url = "https://public.example.test/inline",
                    body = "<html><body>seed</body></html>",
                ),
                webJs = null,
                sourceRegex = null,
            )
            assertEquals("<html><body>updated-from-html</body></html>", resp.body)
            assertTrue(server.commandsSeen.contains("Page.getFrameTree"))
            assertTrue(server.commandsSeen.contains("Page.setDocumentContent"))
            assertEquals(listOf("tab-1"), server.closedTabs.toList())
        }
    }

    /**
     * Minimal loopback mock CDP server implementing HTTP `/json/new`, `/json/close/{id}`,
     * and RFC 6455 WebSocket frames using only JDK standard libraries.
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
    ) : Closeable {
        private val json = Json { ignoreUnknownKeys = true }
        private val executor = Executors.newCachedThreadPool()
        private val httpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        private val wsServerSocket = ServerSocket(0, 16, InetAddress.getLoopbackAddress())

        val createdTabs = AtomicInteger(0)
        val closedTabs: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val commandsSeen: MutableList<String> = Collections.synchronizedList(mutableListOf())

        val httpBaseUrl: String = "http://127.0.0.1:${httpServer.address.port}"
        private val wsBaseUrl: String = "ws://127.0.0.1:${wsServerSocket.localPort}"

        @Volatile
        private var closed = false

        init {
            httpServer.createContext("/json/new") { ex ->
                if (rejectPutWith405 && ex.requestMethod == "PUT") {
                    ex.sendResponseHeaders(405, -1)
                    ex.close()
                    return@createContext
                }
                val id = "tab-${createdTabs.incrementAndGet()}"
                val payload = """{"id":"$id","webSocketDebuggerUrl":"$wsBaseUrl/devtools/page/$id"}"""
                    .toByteArray(StandardCharsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, payload.size.toLong())
                ex.responseBody.use { it.write(payload) }
            }
            httpServer.createContext("/json/close/") { ex ->
                val id = ex.requestURI.path.removePrefix("/json/close/")
                closedTabs.add(id)
                val payload = "Target is closing".toByteArray(StandardCharsets.UTF_8)
                ex.sendResponseHeaders(200, payload.size.toLong())
                ex.responseBody.use { it.write(payload) }
            }
            httpServer.executor = executor
            httpServer.start()

            executor.submit { acceptWebSockets() }
        }

        private fun acceptWebSockets() {
            while (!closed) {
                val socket = try {
                    wsServerSocket.accept()
                } catch (_: Throwable) {
                    break
                }
                executor.submit { handleWebSocket(socket) }
            }
        }

        private fun handleWebSocket(socket: Socket) {
            socket.use { s ->
                val input = s.getInputStream()
                val output = s.getOutputStream()
                val headers = readHttpUpgradeHeaders(input) ?: return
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
                fun sendText(text: String) {
                    synchronized(writeLock) {
                        writeWsFrame(output, 0x1, text.toByteArray(StandardCharsets.UTF_8))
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

                            when (method) {
                                "Page.enable", "Network.enable", "Network.setExtraHTTPHeaders", "Page.setDocumentContent" -> {
                                    sendText("""{"id":$id,"result":{}}""")
                                }
                                "Page.getFrameTree" -> {
                                    sendText("""{"id":$id,"result":{"frameTree":{"frame":{"id":"frame-1"}}}}""")
                                }
                                "Page.navigate" -> {
                                    currentUrl = (params["url"] as? JsonPrimitive)?.content ?: currentUrl
                                    sendText("""{"id":$id,"result":{"frameId":"frame-1"}}""")
                                    if (redirectDocumentUrl != null) {
                                        val redirEvent = buildJsonObject {
                                            put("method", "Network.requestWillBeSent")
                                            put("params", buildJsonObject {
                                                put("type", "Document")
                                                put("request", buildJsonObject { put("url", redirectDocumentUrl) })
                                            })
                                        }
                                        sendText(redirEvent.toString())
                                    }
                                    val respEvent = buildJsonObject {
                                        put("method", "Network.responseReceived")
                                        put("params", buildJsonObject {
                                            put("type", "Document")
                                            put("response", buildJsonObject {
                                                put("url", currentUrl)
                                                put("status", responseStatus)
                                                put("mimeType", "text/html")
                                                put("headers", buildJsonObject {
                                                    put("Content-Type", "text/html; charset=UTF-8")
                                                })
                                            })
                                        })
                                    }
                                    sendText(respEvent.toString())
                                    if (extraNetworkUrl != null) {
                                        val mediaEvent = buildJsonObject {
                                            put("method", "Network.requestWillBeSent")
                                            put("params", buildJsonObject {
                                                put("type", "Media")
                                                put("request", buildJsonObject { put("url", extraNetworkUrl) })
                                            })
                                        }
                                        sendText(mediaEvent.toString())
                                    }
                                    if (emitLoadEvent) {
                                        sendText("""{"method":"Page.loadEventFired","params":{"timestamp":1.0}}""")
                                    }
                                }
                                "Runtime.evaluate" -> {
                                    val expr = (params["expression"] as? JsonPrimitive)?.content.orEmpty()
                                    val resp = when {
                                        expr == "location.href" -> buildJsonObject {
                                            put("id", id)
                                            put("result", buildJsonObject {
                                                put("result", buildJsonObject {
                                                    put("type", "string")
                                                    put("value", currentUrl)
                                                })
                                            })
                                        }
                                        expr.contains("document.documentElement") -> buildJsonObject {
                                            put("id", id)
                                            put("result", buildJsonObject {
                                                put("result", buildJsonObject {
                                                    put("type", "string")
                                                    put("value", domHtml)
                                                })
                                            })
                                        }
                                        throwJsException -> buildJsonObject {
                                            put("id", id)
                                            put("result", buildJsonObject {
                                                put("exceptionDetails", buildJsonObject {
                                                    put("text", "Uncaught Error: boom")
                                                })
                                            })
                                        }
                                        else -> buildJsonObject {
                                            put("id", id)
                                            put("result", buildJsonObject {
                                                put("result", buildJsonObject {
                                                    put("type", if (webJsResult != null) "string" else "undefined")
                                                    if (webJsResult != null) put("value", webJsResult)
                                                })
                                            })
                                        }
                                    }
                                    sendText(resp.toString())
                                }
                                else -> sendText("""{"id":$id,"result":{}}""")
                            }
                        }
                    }
                }
            }
        }

        private data class WsFrame(val opcode: Int, val payload: ByteArray)

        private fun readHttpUpgradeHeaders(input: InputStream): Map<String, String>? {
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
            val headers = LinkedHashMap<String, String>()
            for (i in 1 until lines.size) {
                val line = lines[i]
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                }
            }
            return headers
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
            runCatching { httpServer.stop(0) }
            runCatching { wsServerSocket.close() }
            executor.shutdownNow()
        }
    }
}
