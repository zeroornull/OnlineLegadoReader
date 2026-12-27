package com.onlinereader.crawler

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import okhttp3.Credentials
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.Charset
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SafeHttpClientTest {
    private val gb18030: Charset = Charset.forName("GB18030")

    @Test
    fun `blocks redirect hops targeting loopback, CGNAT, mapped IPv6, and non-http schemes`() {
        val targets = listOf(
            "http://127.0.0.1:8080/internal",
            "http://100.64.0.1/metadata",
            "http://[fd00:ec2::254]/latest/meta-data/",
            "http://[::ffff:127.0.0.1]/secret",
            "file:///etc/passwd",
            "gopher://example.com:6379/_INFO",
        )

        for (target in targets) {
            val interceptor = Interceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(302)
                    .message("Found")
                    .header("Location", target)
                    .body(ByteArray(0).toResponseBody(null))
                    .build()
            }
            SafeHttpClient(
                allowPrivateHosts = false,
                interceptors = listOf(interceptor),
            ).use { http ->
                assertFailsWith<SsrfBlockedException>("Expected redirect to $target to be blocked") {
                    http.fetch("https://public.example.com/start")
                }
            }
        }
    }

    @Test
    fun `follows local redirect hops when allowPrivateHosts is enabled, strips auth cross-origin, and enforces maxRedirects`() {
        val serverA = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val serverB = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val portA = serverA.address.port
        val portB = serverB.address.port
        val seenAuthOnB = AtomicReference<String?>("UNSET")
        val seenCookieOnB = AtomicReference<String?>("UNSET")
        val seenApiKeyOnB = AtomicReference<String?>("UNSET")
        val seenRefererOnB = AtomicReference<String?>("UNSET")
        val hitCountB = java.util.concurrent.atomic.AtomicInteger(0)

        serverA.createContext("/hop1") { ex ->
            ex.responseHeaders.add("Location", "http://127.0.0.1:$portB/final")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        serverA.createContext("/loop") { ex ->
            ex.responseHeaders.add("Location", "http://127.0.0.1:$portA/loop")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        serverA.createContext("/not-modified") { ex ->
            ex.sendResponseHeaders(304, -1)
            ex.close()
        }
        serverB.createContext("/final") { ex ->
            hitCountB.incrementAndGet()
            seenAuthOnB.set(ex.requestHeaders.getFirst("Authorization"))
            seenCookieOnB.set(ex.requestHeaders.getFirst("Cookie"))
            seenApiKeyOnB.set(ex.requestHeaders.getFirst("X-Api-Key"))
            seenRefererOnB.set(ex.requestHeaders.getFirst("Referer"))
            val body = "抵达终点".toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/plain; charset=utf-8")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
            ex.close()
        }

        serverA.start()
        serverB.start()
        try {
            SafeHttpClient(maxRedirects = 3, allowPrivateHosts = true).use { http ->
                val result = http.fetch(
                    url = "http://127.0.0.1:$portA/hop1",
                    headers = mapOf(
                        "Authorization" to "Bearer secret",
                        "Cookie" to "sid=123",
                        "X-Api-Key" to "api-secret",
                        "Referer" to "http://127.0.0.1:$portA/private-page",
                    ),
                )
                assertEquals(200, result.statusCode)
                assertEquals("http://127.0.0.1:$portB/final", result.finalUrl)
                assertEquals("抵达终点", result.bodyAsString())
                assertNull(seenAuthOnB.get())
                assertNull(seenCookieOnB.get())
                assertNull(seenApiKeyOnB.get())
                assertNull(seenRefererOnB.get())

                // Redirect hostGuard / perHopPermit run before connecting to the hop destination
                val hitsBefore = hitCountB.get()
                val guardedHosts = mutableListOf<String>()
                assertFailsWith<HostCircuitOpenException> {
                    http.fetch(
                        url = "http://127.0.0.1:$portA/hop1",
                        hostGuard = { h ->
                            guardedHosts.add(h)
                            throw HostCircuitOpenException(h, 99_999L)
                        },
                    )
                }
                assertEquals(listOf("127.0.0.1"), guardedHosts)
                assertEquals(hitsBefore, hitCountB.get())

                val permittedHosts = mutableListOf<String>()
                assertFailsWith<HostCircuitOpenException> {
                    runBlocking {
                        http.fetchAsync(
                            url = "http://127.0.0.1:$portA/hop1",
                            perHopPermit = { h ->
                                permittedHosts.add(h)
                                throw HostCircuitOpenException(h, 99_999L)
                            },
                        )
                    }
                }
                assertEquals(listOf("127.0.0.1"), permittedHosts)
                assertEquals(hitsBefore, hitCountB.get())

                val notModified = http.fetch("http://127.0.0.1:$portA/not-modified")
                assertEquals(304, notModified.statusCode)

                assertFailsWith<IOException> {
                    http.fetch("http://127.0.0.1:$portA/loop")
                }
            }
        } finally {
            serverA.stop(0)
            serverB.stop(0)
        }
    }

    @Test
    fun `enforces maxBodyBytes cap on both Content-Length and chunked streaming responses`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port

        server.createContext("/fixed-large") { ex ->
            val data = ByteArray(2048) { 'A'.code.toByte() }
            ex.sendResponseHeaders(200, data.size.toLong())
            ex.responseBody.use { it.write(data) }
            ex.close()
        }
        server.createContext("/chunked-large") { ex ->
            val data = ByteArray(2048) { 'B'.code.toByte() }
            ex.sendResponseHeaders(200, 0) // chunked transfer encoding, unknown Content-Length
            ex.responseBody.use { it.write(data) }
            ex.close()
        }

        server.start()
        try {
            SafeHttpClient(allowPrivateHosts = true, defaultMaxBodyBytes = 1024).use { http ->
                assertFailsWith<ResponseBodyTooLargeException> {
                    http.fetch("http://127.0.0.1:$port/fixed-large")
                }
                assertFailsWith<ResponseBodyTooLargeException> {
                    runBlocking { http.fetchAsync("http://127.0.0.1:$port/chunked-large") }
                }
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `decodes GB18030 via header, HTML meta sniff, raw bytes, and strips UTF-8 BOM`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port

        val headerText = "第一章 江湖夜雨十年灯 𠮷"
        val metaHtml = """<html><head><meta http-equiv="Content-Type" content="text/html; charset=gbk"></head><body><h1>第二章 青衫磊落</h1><p>风起于青萍之末。</p></body></html>"""
        val rawText = "这是一段没有任何编码声明头的简体中文长章节正文，包含大量常见汉字以确保编码探测器能够准确识别为 GB18030 字符集。".repeat(5)
        val bomBytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "带BOM的UTF8正文".toByteArray(Charsets.UTF_8)

        server.createContext("/gb-header") { ex ->
            val bytes = headerText.toByteArray(gb18030)
            ex.responseHeaders.add("Content-Type", "text/plain; charset=gbk")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
            ex.close()
        }
        server.createContext("/gb-meta") { ex ->
            val bytes = metaHtml.toByteArray(gb18030)
            ex.responseHeaders.add("Content-Type", "text/html")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
            ex.close()
        }
        server.createContext("/gb-raw") { ex ->
            val bytes = rawText.toByteArray(gb18030)
            ex.responseHeaders.add("Content-Type", "application/octet-stream")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
            ex.close()
        }
        server.createContext("/utf8-bom") { ex ->
            ex.responseHeaders.add("Content-Type", "text/plain")
            ex.sendResponseHeaders(200, bomBytes.size.toLong())
            ex.responseBody.use { it.write(bomBytes) }
            ex.close()
        }

        server.start()
        try {
            SafeHttpClient(allowPrivateHosts = true).use { http ->
                val rHeader = http.fetch("http://127.0.0.1:$port/gb-header")
                assertEquals("GB18030", rHeader.detectedCharset)
                assertEquals(headerText, rHeader.bodyAsString())

                val rMeta = runBlocking { http.fetchAsync("http://127.0.0.1:$port/gb-meta") }
                assertEquals("GB18030", rMeta.detectedCharset)
                assertTrue(rMeta.bodyAsString().contains("第二章 青衫磊落"))

                val rRaw = http.fetch("http://127.0.0.1:$port/gb-raw")
                assertEquals("GB18030", rRaw.detectedCharset)
                assertEquals(rawText, rRaw.bodyAsString())

                val rBom = http.fetch("http://127.0.0.1:$port/utf8-bom")
                assertEquals("UTF-8", rBom.detectedCharset)
                assertEquals("带BOM的UTF8正文", rBom.bodyAsString())
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `blocks literal loopback URL directly when allowPrivateHosts is false even with interceptor`() {
        val dummyInterceptor = Interceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("should-never-return".toResponseBody("text/plain".toMediaType()))
                .build()
        }
        SafeHttpClient(allowPrivateHosts = false, interceptors = listOf(dummyInterceptor)).use { http ->
            assertFailsWith<SsrfBlockedException> {
                http.fetch("http://127.0.0.1:9999/secret")
            }
            assertFailsWith<SsrfBlockedException> {
                runBlocking { http.fetchAsync("http://[fd00:ec2::254]/latest/meta-data/") }
            }
        }
    }

    @Test
    fun `unwraps SsrfBlockedException for Fake-IP DNS and honors allowBenchmarkFakeIp`() {
        val fakeIp = InetAddress.getByName("2001:2::208")
        val fakeIpDns = Dns { listOf(fakeIp) }

        SafeHttpClient(dns = fakeIpDns, allowPrivateHosts = false, allowBenchmarkFakeIp = false).use { strict ->
            val syncErr = assertFailsWith<SsrfBlockedException> {
                strict.fetch("http://legado.aoaostar.com/test")
            }
            assertTrue(syncErr.message.orEmpty().contains(fakeIp.hostAddress))
            assertFalse(syncErr.message.orEmpty().contains("canceled due to"))

            val asyncErr = assertFailsWith<SsrfBlockedException> {
                runBlocking { strict.fetchAsync("http://legado.aoaostar.com/test") }
            }
            assertTrue(asyncErr.message.orEmpty().contains(fakeIp.hostAddress))
            assertFalse(asyncErr.message.orEmpty().contains("canceled due to"))
        }

        val safeFakeDns = SafeDns(delegate = fakeIpDns, allowPrivateHosts = false, allowBenchmarkFakeIp = true)
        assertEquals(listOf(fakeIp), safeFakeDns.lookup("legado.aoaostar.com"))

        // SafeHttpClient passes DNS check with allowBenchmarkFakeIp = true (fails later only at socket/interceptor).
        val shortCircuitInterceptor = Interceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("ok".toResponseBody("text/plain".toMediaType()))
                .build()
        }
        SafeHttpClient(
            dns = fakeIpDns,
            allowPrivateHosts = false,
            allowBenchmarkFakeIp = true,
            interceptors = listOf(shortCircuitInterceptor),
        ).use { fakeIpClient ->
            val res = fakeIpClient.fetch("http://[2001:2::208]/ok")
            assertEquals(200, res.statusCode)
        }
    }

    @Test
    fun `validates outboundProxyUrl, routes public URLs through HTTP proxy, and still blocks loopback targets`() {
        val invalidUrls = listOf(
            "https://127.0.0.1:7890",
            "socks5://127.0.0.1:1080",
            "ftp://127.0.0.1:7890",
            "http://127.0.0.1",
            "http://127.0.0.1:0",
            "http://127.0.0.1:65536",
            "http://:7890",
            "http://127.0.0.1:7890/subpath",
            "http://127.0.0.1:7890?a=1",
            "http://@127.0.0.1:7890",
            "http://user:s3cr3t%ZZ@127.0.0.1:7890",
        )
        for (bad in invalidUrls) {
            val err = assertFailsWith<IllegalArgumentException>("Expected rejection for $bad") {
                SafeHttpClient(outboundProxyUrl = bad)
            }
            assertFalse(err.message.orEmpty().contains("s3cr3t"), "Error message must not leak proxy credentials")
        }

        val parsed = SafeHttpClient.parseOutboundProxy("http://alice:p%2Bass:word@127.0.0.1:7890/")
        assertEquals("127.0.0.1", parsed.host)
        assertEquals(7890, parsed.port)
        assertEquals(Credentials.basic("alice", "p+ass:word", Charsets.UTF_8), parsed.proxyAuthHeader)
        assertFalse(parsed.toString().contains("p+ass:word"))
        assertFalse(parsed.toString().contains(parsed.proxyAuthHeader!!))

        // Constructing with localhost proxy succeeds while literal loopback targets stay blocked.
        SafeHttpClient(outboundProxyUrl = "http://127.0.0.1:7890").use { http ->
            assertFailsWith<SsrfBlockedException> {
                http.fetch("http://127.0.0.1:8080/api/health")
            }
            assertFailsWith<SsrfBlockedException> {
                runBlocking { http.fetchAsync("http://169.254.169.254/latest/meta-data/") }
            }
        }

        // Real local HTTP proxy handles public target URL and 407 Basic Proxy-Auth challenge cleanly.
        val seenTarget = AtomicReference<String?>(null)
        val seenProxyAuth = AtomicReference<String?>(null)
        val proxyServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val proxyPort = proxyServer.address.port
        proxyServer.createContext("/") { ex ->
            val auth = ex.requestHeaders.getFirst("Proxy-Authorization")
            if (auth == null) {
                ex.responseHeaders.add("Proxy-Authenticate", """Basic realm="test"""")
                ex.sendResponseHeaders(407, -1)
                ex.close()
                return@createContext
            }
            seenProxyAuth.set(auth)
            seenTarget.set(ex.requestURI.toString())
            val bytes = "via-proxy".toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/plain; charset=utf-8")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
            ex.close()
        }
        proxyServer.start()
        try {
            val expectedAuth = Credentials.basic("alice", "p+ass:word", Charsets.UTF_8)
            SafeHttpClient(outboundProxyUrl = "http://alice:p%2Bass:word@127.0.0.1:$proxyPort").use { proxied ->
                val res = proxied.fetch("http://public.example/hello")
                assertEquals(200, res.statusCode)
                assertEquals("via-proxy", res.bodyAsString())
                assertEquals("http://public.example/hello", seenTarget.get())
                assertEquals(expectedAuth, seenProxyAuth.get())
                assertFailsWith<SsrfBlockedException> {
                    proxied.fetch("http://127.0.0.1:$proxyPort/api/health")
                }
            }
        } finally {
            proxyServer.stop(0)
        }
    }
}
