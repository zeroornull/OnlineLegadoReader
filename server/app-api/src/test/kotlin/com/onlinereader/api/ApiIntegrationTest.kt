package com.onlinereader.api

import com.onlinereader.cache.CacheScope
import com.onlinereader.cache.ChapterCacheKey
import com.onlinereader.crawler.HostRateLimiter
import com.onlinereader.crawler.SafeHttpClient
import com.onlinereader.crawler.SsrfBlockedException
import com.onlinereader.db.DatabaseConfig
import com.onlinereader.db.DbType
import com.onlinereader.source.http.HttpRequestSpec
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.delete
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.exists
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ApiIntegrationTest {
    private val json = Json { ignoreUnknownKeys = true }

    // Valid 1x1 transparent PNG bytes for EPUB cover extraction test
    private val tinyPngBytes: ByteArray = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==",
    )

    private fun testConfig(tempDir: Path, quotaBytes: Long = 200L * 1024 * 1024): AppConfig = AppConfig(
        database = DatabaseConfig(
            type = DbType.SQLITE,
            sqlitePath = tempDir.resolve("integration.db").toString(),
        ),
        dataDir = tempDir,
        authSecret = "integration-test-secret-key-at-least-32-chars!",
        requireInviteCode = true,
        defaultUserQuotaBytes = quotaBytes,
    )

    @Test
    fun `production config defaults enforce allowPrivateHosts false and block loopback fetch`() {
        val tempDir = Files.createTempDirectory("or-prod-default-test")
        try {
            val envCfg = AppConfig.fromEnv(
                mapOf(
                    "DATA_DIR" to tempDir.toString(),
                    "ALLOW_DEV_EPHEMERAL_SECRET" to "true",
                    "ALLOW_PRIVATE_HOSTS" to "true", // must be ignored in production fromEnv()
                ),
            )
            assertFalse(envCfg.allowPrivateHosts)
            val defaultCfg = testConfig(tempDir)
            assertFalse(defaultCfg.allowPrivateHosts)

            AppServices(defaultCfg).use { services ->
                assertFalse(services.httpClient.allowPrivateHosts)
                assertFailsWith<SsrfBlockedException> {
                    services.httpFetcher.fetch(HttpRequestSpec(url = "http://127.0.0.1:8080/api/health"))
                }
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `auth invites revoke, RBAC denials, batch source import, patch and delete`() {
        val tempDir = Files.createTempDirectory("or-rbac-source-test")
        try {
            val config = testConfig(tempDir)
            testApplication {
                application { onlineReaderModule(config) }

                // Register first user (ADMIN)
                val adminAuth = json.decodeFromString<AuthResponse>(
                    client.post("/api/auth/register") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"username":"admin","password":"Password123!"}""")
                    }.also { assertEquals(HttpStatusCode.Created, it.status) }.bodyAsText(),
                )
                assertEquals("ADMIN", adminAuth.user.role)

                // Create and revoke an invite code
                val revokedInvite = json.decodeFromString<InviteCodeDto>(
                    client.post("/api/admin/invites") {
                        header(HttpHeaders.Authorization, "Bearer ${adminAuth.token}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"maxUses":1,"ttlHours":24}""")
                    }.also { assertEquals(HttpStatusCode.Created, it.status) }.bodyAsText(),
                )
                assertEquals(
                    HttpStatusCode.NoContent,
                    client.delete("/api/admin/invites/${revokedInvite.code}") {
                        header(HttpHeaders.Authorization, "Bearer ${adminAuth.token}")
                    }.status,
                )
                // Revoked invite cannot be used
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.post("/api/auth/register") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"username":"blocked","password":"Password123!","inviteCode":"${revokedInvite.code}"}""")
                    }.status,
                )

                // Create active invite and register two regular users
                val invite = json.decodeFromString<InviteCodeDto>(
                    client.post("/api/admin/invites") {
                        header(HttpHeaders.Authorization, "Bearer ${adminAuth.token}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"maxUses":2,"ttlHours":24}""")
                    }.bodyAsText(),
                )
                val userA = json.decodeFromString<AuthResponse>(
                    client.post("/api/auth/register") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"username":"userA","password":"Password123!","inviteCode":"${invite.code}"}""")
                    }.also { assertEquals(HttpStatusCode.Created, it.status) }.bodyAsText(),
                )
                val userB = json.decodeFromString<AuthResponse>(
                    client.post("/api/auth/register") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"username":"userB","password":"Password123!","inviteCode":"${invite.code}"}""")
                    }.also { assertEquals(HttpStatusCode.Created, it.status) }.bodyAsText(),
                )

                // Regular USER denied admin routes
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.get("/api/admin/invites") { header(HttpHeaders.Authorization, "Bearer ${userA.token}") }.status,
                )
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.post("/api/admin/invites") {
                        header(HttpHeaders.Authorization, "Bearer ${userA.token}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"maxUses":1,"ttlHours":1}""")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.delete("/api/admin/invites/${invite.code}") {
                        header(HttpHeaders.Authorization, "Bearer ${userA.token}")
                    }.status,
                )

                // Admin creates PUBLIC source with sensitive header inside rawJson
                val pubRawJson = """{"bookSourceName":"Public Pool","bookSourceUrl":"https://pub.example","header":"{\"X-Secret\":\"top-secret\"}"}"""
                val pubSource = json.decodeFromString<BookSourceDto>(
                    client.post("/api/sources") {
                        header(HttpHeaders.Authorization, "Bearer ${adminAuth.token}")
                        contentType(ContentType.Application.Json)
                        setBody(
                            json.encodeToString(
                                CreateSourceRequest(
                                    scope = "PUBLIC",
                                    sourceUrl = "https://pub.example",
                                    name = "Public Pool",
                                    groupName = "Shared",
                                    rawJson = pubRawJson,
                                ),
                            ),
                        )
                    }.also { assertEquals(HttpStatusCode.Created, it.status) }.bodyAsText(),
                )

                // Regular USER can see PUBLIC metadata in list (without rawJson), but CANNOT read rawJson or mutate/import PUBLIC
                val userASourcesText = client.get("/api/sources") {
                    header(HttpHeaders.Authorization, "Bearer ${userA.token}")
                }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText()
                assertTrue(userASourcesText.contains("Public Pool"))
                assertFalse(userASourcesText.contains("top-secret"))

                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.get("/api/sources/${pubSource.id}") { header(HttpHeaders.Authorization, "Bearer ${userA.token}") }.status,
                )
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.patch("/api/sources/${pubSource.id}") {
                        header(HttpHeaders.Authorization, "Bearer ${userA.token}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"enabled":false}""")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.delete("/api/sources/${pubSource.id}") { header(HttpHeaders.Authorization, "Bearer ${userA.token}") }.status,
                )
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.post("/api/sources/import") {
                        header(HttpHeaders.Authorization, "Bearer ${userA.token}")
                        contentType(ContentType.Application.Json)
                        setBody(json.encodeToString(ImportSourcesRequest(scope = "PUBLIC", rawJson = "[$pubRawJson]")))
                    }.status,
                )

                // ADMIN can read rawJson of PUBLIC source
                val pubDetail = json.decodeFromString<BookSourceDetailDto>(
                    client.get("/api/sources/${pubSource.id}") {
                        header(HttpHeaders.Authorization, "Bearer ${adminAuth.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertTrue(pubDetail.rawJson.contains("top-secret"))

                // Batch import PRIVATE sources for userA: 1 valid, 1 duplicate, 1 invalid URL, 1 malformed
                val batchJson = """
                    [
                      {"bookSourceName":"Valid One","bookSourceUrl":"https://one.example","bookSourceGroup":"G1"},
                      {"bookSourceName":"Dup One","bookSourceUrl":"https://one.example","bookSourceGroup":"G1"},
                      {"bookSourceName":"Bad Scheme","bookSourceUrl":"javascript:alert(1)"},
                      {"bookSourceName":""}
                    ]
                """.trimIndent()
                val importResult = json.decodeFromString<ImportSourcesResult>(
                    client.post("/api/sources/import") {
                        header(HttpHeaders.Authorization, "Bearer ${userA.token}")
                        contentType(ContentType.Application.Json)
                        setBody(json.encodeToString(ImportSourcesRequest(scope = "PRIVATE", rawJson = batchJson)))
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertEquals(1, importResult.imported)
                assertEquals(1, importResult.skipped)
                assertEquals(2, importResult.failed)
                val privId = importResult.sources.single().id

                // userA can GET detail and PATCH (including clearing groupName to null)
                val privDetail = json.decodeFromString<BookSourceDetailDto>(
                    client.get("/api/sources/$privId") {
                        header(HttpHeaders.Authorization, "Bearer ${userA.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertEquals("Valid One", privDetail.name)

                val patched = json.decodeFromString<BookSourceDto>(
                    client.patch("/api/sources/$privId") {
                        header(HttpHeaders.Authorization, "Bearer ${userA.token}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"name":"Renamed One","groupName":null,"enabled":false}""")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertEquals("Renamed One", patched.name)
                assertNull(patched.groupName)
                assertFalse(patched.enabled)

                // userB denied reading, patching, deleting userA's PRIVATE source
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.get("/api/sources/$privId") { header(HttpHeaders.Authorization, "Bearer ${userB.token}") }.status,
                )
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.patch("/api/sources/$privId") {
                        header(HttpHeaders.Authorization, "Bearer ${userB.token}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"enabled":true}""")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.delete("/api/sources/$privId") { header(HttpHeaders.Authorization, "Bearer ${userB.token}") }.status,
                )

                // Link a book to userA's private source and ensure DELETE /api/sources/{id} handles FK cleanly
                client.post("/api/bookshelf") {
                    header(HttpHeaders.Authorization, "Bearer ${userA.token}")
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            AddBookshelfRequest(
                                sourceId = privId,
                                bookUrl = "https://one.example/book/1",
                                name = "Linked Book",
                                author = "Tester",
                            ),
                        ),
                    )
                }.also { assertEquals(HttpStatusCode.Created, it.status) }

                assertEquals(
                    HttpStatusCode.NoContent,
                    client.delete("/api/sources/$privId") {
                        header(HttpHeaders.Authorization, "Bearer ${userA.token}")
                    }.status,
                )
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `live SSE search, online chapter caching, prefetch, and PUBLIC vs PRIVATE isolation`() {
        val tempDir = Files.createTempDirectory("or-online-e2e-test")
        val hitCounts = ConcurrentHashMap<String, AtomicInteger>()
        val seenPostBody = StringBuilder()
        val seenPostHeader = StringBuilder()

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        val baseUrl = "http://127.0.0.1:$port"

        fun respondJson(exchange: HttpExchange, body: String, setCookie: String? = null) {
            val bytes = body.toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json; charset=UTF-8")
            if (setCookie != null) {
                exchange.responseHeaders.add("Set-Cookie", setCookie)
            }
            if (exchange.requestMethod.equals("HEAD", ignoreCase = true)) {
                exchange.sendResponseHeaders(200, -1L)
                exchange.close()
                return
            }
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }

        fun respondHtml(exchange: HttpExchange, body: String) {
            val bytes = body.toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "text/html; charset=UTF-8")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }

        server.createContext("/search") { exchange ->
            hitCounts.computeIfAbsent("search") { AtomicInteger() }.incrementAndGet()
            val q = exchange.requestURI.rawQuery.orEmpty()
                .substringAfter("key=", "")
                .substringBefore('&')
                .let { URLDecoder.decode(it, StandardCharsets.UTF_8) }
            val jsonResp = """
                {
                  "books": [
                    {
                      "name": "Fixture Novel ($q)",
                      "author": "Synthetic Author",
                      "bookUrl": "$baseUrl/book/1",
                      "coverUrl": "$baseUrl/cover.png",
                      "intro": "Fixture description",
                      "latestChapter": "Chapter 3"
                    }
                  ]
                }
            """.trimIndent()
            respondJson(exchange, jsonResp)
        }
        server.createContext("/book/1") { exchange ->
            hitCounts.computeIfAbsent("bookInfo") { AtomicInteger() }.incrementAndGet()
            respondHtml(
                exchange,
                """
                <html><body>
                  <h1 class="title">Fixture Novel</h1>
                  <span class="author">Synthetic Author</span>
                  <div class="intro">Book intro text</div>
                  <ul class="toc">
                    <li><a href="$baseUrl/chapter/0">Chapter 0</a></li>
                    <li><a href="$baseUrl/chapter/1">Chapter 1</a></li>
                    <li><a href="$baseUrl/chapter/2">Chapter 2</a></li>
                  </ul>
                </body></html>
                """.trimIndent(),
            )
        }
        for (i in 0..2) {
            server.createContext("/chapter/$i") { exchange ->
                hitCounts.computeIfAbsent("chapter/$i") { AtomicInteger() }.incrementAndGet()
                respondHtml(
                    exchange,
                    """
                    <html>
                      <head><title>Chapter $i</title></head>
                      <body>
                        <h2 class="chap-title">Chapter $i Title</h2>
                        <div class="content"><p>Paragraph A of chapter $i.</p><p>Paragraph B of chapter $i.</p></div>
                      </body>
                    </html>
                    """.trimIndent(),
                )
            }
        }
        server.createContext("/post-echo") { exchange ->
            seenPostHeader.setLength(0)
            seenPostHeader.append(exchange.requestHeaders.getFirst("X-Custom-Test").orEmpty())
            seenPostBody.setLength(0)
            seenPostBody.append(exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8))
            respondJson(exchange, """{"ok":true}""", setCookie = "sid=abc123; Path=/")
        }
        server.start()

        try {
            val config = testConfig(tempDir).copy(
                allowPrivateHosts = true,
                prefetchAhead = 2,
                prefetchMaxConcurrency = 2,
            )
            // Test-only SafeHttpClient allowing loopback fixture server; production defaults remain allowPrivateHosts=false.
            val services = AppServices(
                config = config,
                httpClientOverride = SafeHttpClient(allowPrivateHosts = true),
                rateLimiterOverride = HostRateLimiter(minIntervalMs = 0L),
            )

            // Verify CrawlerHttpFetcher POST body, custom headers, mediaType, and Set-Cookie propagation
            val postResp = services.httpFetcher.fetch(
                HttpRequestSpec(
                    url = "$baseUrl/post-echo",
                    method = "POST",
                    headers = mapOf("X-Custom-Test" to "header-value"),
                    body = """{"hello":"world"}""",
                    mediaType = "application/json",
                ),
            )
            assertEquals(200, postResp.statusCode)
            assertEquals("header-value", seenPostHeader.toString())
            assertEquals("""{"hello":"world"}""", seenPostBody.toString())
            assertTrue(postResp.setCookieHeaders().any { it.contains("sid=abc123") })
            assertEquals("""{"ok":true}""", postResp.decodedBody())

            val headResp = services.httpFetcher.fetch(
                HttpRequestSpec(url = "$baseUrl/search?key=ping", method = "HEAD"),
            )
            assertEquals(200, headResp.statusCode)

            val legadoSourceJson = """
                {
                  "bookSourceName": "Loopback Fixture",
                  "bookSourceUrl": "$baseUrl",
                  "searchUrl": "$baseUrl/search?key={{key}}",
                  "ruleSearch": {
                    "bookList": "$.books[*]",
                    "name": "$.name",
                    "author": "$.author",
                    "bookUrl": "$.bookUrl",
                    "coverUrl": "$.coverUrl",
                    "intro": "$.intro",
                    "lastChapter": "$.latestChapter"
                  },
                  "ruleBookInfo": {
                    "name": ".title@text",
                    "author": ".author@text",
                    "intro": ".intro@text"
                  },
                  "ruleToc": {
                    "chapterList": ".toc li a",
                    "chapterName": "text",
                    "chapterUrl": "href"
                  },
                  "ruleContent": {
                    "title": ".chap-title@text",
                    "content": ".content@html"
                  }
                }
            """.trimIndent()

            testApplication {
                application { onlineReaderModule(config, servicesOverride = services) }

                val adminAuth = json.decodeFromString<AuthResponse>(
                    client.post("/api/auth/register") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"username":"admin","password":"Password123!"}""")
                    }.bodyAsText(),
                )
                val invite = json.decodeFromString<InviteCodeDto>(
                    client.post("/api/admin/invites") {
                        header(HttpHeaders.Authorization, "Bearer ${adminAuth.token}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"maxUses":2,"ttlHours":24}""")
                    }.bodyAsText(),
                )
                val user1 = json.decodeFromString<AuthResponse>(
                    client.post("/api/auth/register") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"username":"reader1","password":"Password123!","inviteCode":"${invite.code}"}""")
                    }.bodyAsText(),
                )
                val user2 = json.decodeFromString<AuthResponse>(
                    client.post("/api/auth/register") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"username":"reader2","password":"Password123!","inviteCode":"${invite.code}"}""")
                    }.bodyAsText(),
                )

                val pubSource = json.decodeFromString<BookSourceDto>(
                    client.post("/api/sources") {
                        header(HttpHeaders.Authorization, "Bearer ${adminAuth.token}")
                        contentType(ContentType.Application.Json)
                        setBody(
                            json.encodeToString(
                                CreateSourceRequest(
                                    scope = "PUBLIC",
                                    sourceUrl = baseUrl,
                                    name = "Loopback Fixture",
                                    rawJson = legadoSourceJson,
                                ),
                            ),
                        )
                    }.also { assertEquals(HttpStatusCode.Created, it.status) }.bodyAsText(),
                )

                // Live SSE streaming search with Bearer header
                val sseText = client.get("/api/search/stream?q=Star") {
                    header(HttpHeaders.Authorization, "Bearer ${user1.token}")
                }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText()
                assertTrue(sseText.contains("event: status"), "Expected status SSE event in:\n$sseText")
                assertTrue(sseText.contains("event: result"), "Expected result SSE event in:\n$sseText")
                assertTrue(sseText.contains("Fixture Novel (Star)"), "Expected streamed result in:\n$sseText")
                assertTrue(sseText.contains("event: done"), "Expected done SSE event in:\n$sseText")
                assertTrue(sseText.contains("\"healthScore\""), "Expected healthScore in result payload:\n$sseText")

                // Add online search result to user1's bookshelf
                val shelfItem = json.decodeFromString<BookshelfItemDto>(
                    client.post("/api/bookshelf") {
                        header(HttpHeaders.Authorization, "Bearer ${user1.token}")
                        contentType(ContentType.Application.Json)
                        setBody(
                            json.encodeToString(
                                AddBookshelfRequest(
                                    sourceId = pubSource.id,
                                    bookUrl = "$baseUrl/book/1",
                                    name = "Fixture Novel (Star)",
                                    author = "Synthetic Author",
                                    coverUrl = "$baseUrl/cover.png",
                                    latestChapter = "Chapter 3",
                                ),
                            ),
                        )
                    }.also { assertEquals(HttpStatusCode.Created, it.status) }.bodyAsText(),
                )

                // user2 also adds the same PUBLIC book
                val shelfItemUser2 = json.decodeFromString<BookshelfItemDto>(
                    client.post("/api/bookshelf") {
                        header(HttpHeaders.Authorization, "Bearer ${user2.token}")
                        contentType(ContentType.Application.Json)
                        setBody(
                            json.encodeToString(
                                AddBookshelfRequest(
                                    bookId = shelfItem.bookId,
                                    name = "Fixture Novel (Star)",
                                ),
                            ),
                        )
                    }.also { assertEquals(HttpStatusCode.Created, it.status) }.bodyAsText(),
                )
                assertEquals(shelfItem.bookId, shelfItemUser2.bookId)

                // Fetch TOC
                val chapters = json.decodeFromString<List<ChapterMetaDto>>(
                    client.get("/api/books/${shelfItem.bookId}/chapters") {
                        header(HttpHeaders.Authorization, "Bearer ${user1.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertEquals(3, chapters.size)
                // Non-admin user does not receive raw internal chapter URL for PUBLIC sources
                assertNull(chapters[0].url)

                // Book detail shows cached chapterCount
                val detail = json.decodeFromString<BookDetailDto>(
                    client.get("/api/books/${shelfItem.bookId}") {
                        header(HttpHeaders.Authorization, "Bearer ${user1.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertEquals(3, detail.chapterCount)

                // 1st fetch chapter 0 -> cache miss, plain text paragraphs (no raw HTML)
                val ch0First = json.decodeFromString<ChapterContentDto>(
                    client.get("/api/books/${shelfItem.bookId}/chapters/0") {
                        header(HttpHeaders.Authorization, "Bearer ${user1.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertFalse(ch0First.cached)
                assertTrue(ch0First.paragraphs.any { it.contains("Paragraph A of chapter 0.") })
                assertFalse(ch0First.content.contains("<p>"))
                assertFalse(ch0First.content.contains("<html>"))
                assertEquals(1, hitCounts["chapter/0"]?.get())

                // 2nd fetch chapter 0 (by user2 on same PUBLIC source) -> shared PUBLIC cache hit!
                val ch0Second = json.decodeFromString<ChapterContentDto>(
                    client.get("/api/books/${shelfItem.bookId}/chapters/0") {
                        header(HttpHeaders.Authorization, "Bearer ${user2.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertTrue(ch0Second.cached)
                assertEquals(1, hitCounts["chapter/0"]?.get())

                // Wait up to 2s for async prefetch of chapter 1 (N+1) and chapter 2 (N+2)
                var prefetched = false
                val deadline = System.currentTimeMillis() + 2_000L
                while (System.currentTimeMillis() < deadline) {
                    if ((hitCounts["chapter/1"]?.get() ?: 0) >= 1 && (hitCounts["chapter/2"]?.get() ?: 0) >= 1) {
                        prefetched = true
                        break
                    }
                    Thread.sleep(25L)
                }
                assertTrue(prefetched, "Expected chapter 1 and chapter 2 prefetch to complete")
                // Give prefetcher worker a brief moment to finish cache.put
                Thread.sleep(50L)

                val ch1Fetched = json.decodeFromString<ChapterContentDto>(
                    client.get("/api/books/${shelfItem.bookId}/chapters/1") {
                        header(HttpHeaders.Authorization, "Bearer ${user1.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertTrue(ch1Fetched.cached)
                assertEquals(1, hitCounts["chapter/1"]?.get())

                // Verify PRIVATE source cache isolation from PUBLIC cache
                val privSource = json.decodeFromString<BookSourceDto>(
                    client.post("/api/sources") {
                        header(HttpHeaders.Authorization, "Bearer ${user1.token}")
                        contentType(ContentType.Application.Json)
                        setBody(
                            json.encodeToString(
                                CreateSourceRequest(
                                    scope = "PRIVATE",
                                    sourceUrl = baseUrl,
                                    name = "User1 Private Source",
                                    rawJson = legadoSourceJson,
                                ),
                            ),
                        )
                    }.also { assertEquals(HttpStatusCode.Created, it.status) }.bodyAsText(),
                )
                val privShelf = json.decodeFromString<BookshelfItemDto>(
                    client.post("/api/bookshelf") {
                        header(HttpHeaders.Authorization, "Bearer ${user1.token}")
                        contentType(ContentType.Application.Json)
                        setBody(
                            json.encodeToString(
                                AddBookshelfRequest(
                                    sourceId = privSource.id,
                                    bookUrl = "$baseUrl/book/1",
                                    name = "Private Copy",
                                ),
                            ),
                        )
                    }.also { assertEquals(HttpStatusCode.Created, it.status) }.bodyAsText(),
                )
                // user2 cannot access user1's private online book
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.get("/api/books/${privShelf.bookId}/chapters") {
                        header(HttpHeaders.Authorization, "Bearer ${user2.token}")
                    }.status,
                )
                // user1 fetching chapter 0 from PRIVATE source MUST miss the PUBLIC cache
                val ch0HitsBeforePriv = hitCounts["chapter/0"]?.get() ?: 0
                val privCh0 = json.decodeFromString<ChapterContentDto>(
                    client.get("/api/books/${privShelf.bookId}/chapters/0") {
                        header(HttpHeaders.Authorization, "Bearer ${user1.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertFalse(privCh0.cached)
                assertEquals(ch0HitsBeforePriv + 1, hitCounts["chapter/0"]?.get())

                // Verify CacheScope keys generated in TwoTierChapterCache remain strictly isolated
                val privDetail = json.decodeFromString<BookSourceDetailDto>(
                    client.get("/api/sources/${privSource.id}") {
                        header(HttpHeaders.Authorization, "Bearer ${user1.token}")
                    }.bodyAsText(),
                )
                val privHash = com.onlinereader.source.model.BookSourceParser.parseSingle(privDetail.rawJson).computeHash()
                val expectedPrivKey = ChapterCacheKey.chapterKey(
                    scope = CacheScope.PRIVATE,
                    sourceId = "${privSource.id}:${privHash.take(12)}",
                    bookKey = "$baseUrl/book/1",
                    chapterUrl = "$baseUrl/chapter/0",
                    userId = user1.user.id.toString(),
                )
                assertNotNull(services.chapterCache.get(expectedPrivKey))
                assertEquals(CacheScope.PRIVATE, ChapterCacheKey.scopeOf(expectedPrivKey))

                // Removing user1 from PUBLIC bookshelf does not remove user2's entry
                assertEquals(
                    HttpStatusCode.NoContent,
                    client.delete("/api/bookshelf/${shelfItem.bookId}") {
                        header(HttpHeaders.Authorization, "Bearer ${user1.token}")
                    }.status,
                )
                val user2Shelf = json.decodeFromString<List<BookshelfItemDto>>(
                    client.get("/api/bookshelf") {
                        header(HttpHeaders.Authorization, "Bearer ${user2.token}")
                    }.bodyAsText(),
                )
                assertTrue(user2Shelf.any { it.bookId == shelfItem.bookId })
            }
        } finally {
            server.stop(0)
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `local TXT, EPUB cover and Range, quota enforcement, bookmarks CRUD and cleanup`() {
        val tempDir = Files.createTempDirectory("or-localbook-e2e-test")
        try {
            val epubBytes = buildMinimalEpubWithCover("Test EPUB Title", "EPUB Author", tinyPngBytes)
            val txtBytes = """
                书名：测试小说
                作者：示例作者

                第一章 初遇
                这是第一章的正文第一段。
                这是第一章的正文第二段。

                第二章 再见
                这是第二章的正文内容。
            """.trimIndent().toByteArray(StandardCharsets.UTF_8)

            // Tight quota that fits both small files for owner, or we test separate tiny quota config below
            val config = testConfig(tempDir)
            testApplication {
                application { onlineReaderModule(config) }

                val admin = json.decodeFromString<AuthResponse>(
                    client.post("/api/auth/register") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"username":"owner","password":"Password123!"}""")
                    }.bodyAsText(),
                )
                val invite = json.decodeFromString<InviteCodeDto>(
                    client.post("/api/admin/invites") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"maxUses":1,"ttlHours":24}""")
                    }.bodyAsText(),
                )
                val other = json.decodeFromString<AuthResponse>(
                    client.post("/api/auth/register") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"username":"other","password":"Password123!","inviteCode":"${invite.code}"}""")
                    }.bodyAsText(),
                )

                // Upload TXT
                val txtDto = json.decodeFromString<LocalBookDto>(
                    client.post("/api/local-books/upload") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                        setBody(
                            MultiPartFormDataContent(
                                formData {
                                    append(
                                        "file",
                                        txtBytes,
                                        Headers.build {
                                            append(HttpHeaders.ContentType, "text/plain; charset=utf-8")
                                            append(HttpHeaders.ContentDisposition, """filename="demo.txt"""")
                                        },
                                    )
                                },
                            ),
                        )
                    }.also { assertEquals(HttpStatusCode.Created, it.status) }.bodyAsText(),
                )
                assertEquals("LOCAL_TXT", txtDto.type)
                assertEquals("测试小说", txtDto.name)
                assertEquals("示例作者", txtDto.author)

                // List chapters & O(1) read via TxtBookIndexService (preamble + 2 chapters = 3 entries)
                val txtChapters = json.decodeFromString<List<TxtChapterMetaDto>>(
                    client.get("/api/local-books/${txtDto.id}/chapters") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertEquals(3, txtChapters.size)
                assertTrue(txtChapters[1].title.contains("第一章"))
                assertTrue(txtChapters[2].title.contains("第二章"))
                assertTrue(txtChapters[2].byteStart > txtChapters[1].byteStart)

                val ch2 = json.decodeFromString<TxtChapterContentResponse>(
                    client.get("/api/local-books/${txtDto.id}/chapters/2") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertTrue(ch2.content.contains("这是第二章的正文内容。"))
                assertTrue(ch2.paragraphs.isNotEmpty())
                assertEquals(
                    HttpStatusCode.NotFound,
                    client.get("/api/local-books/${txtDto.id}/chapters/99") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    }.status,
                )

                // Verify unified /api/books/{id}/chapters* also works for LOCAL_TXT
                val unifiedChapters = json.decodeFromString<List<ChapterMetaDto>>(
                    client.get("/api/books/${txtDto.id}/chapters") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertEquals(3, unifiedChapters.size)
                val unifiedCh2 = json.decodeFromString<ChapterContentDto>(
                    client.get("/api/books/${txtDto.id}/chapters/2") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertTrue(unifiedCh2.content.contains("这是第二章的正文内容。"))

                // Bookmarks CRUD + cross-user isolation
                val bm = json.decodeFromString<BookmarkDto>(
                    client.post("/api/books/${txtDto.id}/bookmarks") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                        contentType(ContentType.Application.Json)
                        setBody(
                            json.encodeToString(
                                CreateBookmarkRequest(
                                    chapterIdx = 1,
                                    locator = "ch:1:p:0",
                                    excerpt = "第二章",
                                    note = "My note",
                                ),
                            ),
                        )
                    }.also { assertEquals(HttpStatusCode.Created, it.status) }.bodyAsText(),
                )
                assertEquals(1, bm.chapterIdx)
                val bms = json.decodeFromString<List<BookmarkDto>>(
                    client.get("/api/books/${txtDto.id}/bookmarks") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertEquals(1, bms.size)
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.get("/api/books/${txtDto.id}/bookmarks") {
                        header(HttpHeaders.Authorization, "Bearer ${other.token}")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.delete("/api/bookmarks/${bm.id}") {
                        header(HttpHeaders.Authorization, "Bearer ${other.token}")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.NoContent,
                    client.delete("/api/bookmarks/${bm.id}") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    }.status,
                )

                // Upload EPUB with cover image
                val epubDto = json.decodeFromString<LocalBookDto>(
                    client.post("/api/local-books/upload") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                        setBody(
                            MultiPartFormDataContent(
                                formData {
                                    append(
                                        "file",
                                        epubBytes,
                                        Headers.build {
                                            append(HttpHeaders.ContentType, "application/epub+zip")
                                            append(HttpHeaders.ContentDisposition, """filename="sample.epub"""")
                                        },
                                    )
                                },
                            ),
                        )
                    }.also { assertEquals(HttpStatusCode.Created, it.status) }.bodyAsText(),
                )
                assertEquals("LOCAL_EPUB", epubDto.type)
                assertEquals("Test EPUB Title", epubDto.name)
                assertEquals("EPUB Author", epubDto.author)
                assertNull(epubDto.coverUrl) // frontend fetches /cover with Bearer auth

                // Cover endpoint returns 200 image/png + nosniff
                val coverResp = client.get("/api/local-books/${epubDto.id}/cover") {
                    header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                }
                assertEquals(HttpStatusCode.OK, coverResp.status)
                assertEquals("image/png", coverResp.headers[HttpHeaders.ContentType])
                assertEquals("nosniff", coverResp.headers["X-Content-Type-Options"])
                assertContentEquals(tinyPngBytes, coverResp.bodyAsBytes())

                // Other user denied cover, file, chapters, delete
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.get("/api/local-books/${epubDto.id}/cover") {
                        header(HttpHeaders.Authorization, "Bearer ${other.token}")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.get("/api/local-books/${epubDto.id}/file") {
                        header(HttpHeaders.Authorization, "Bearer ${other.token}")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.get("/api/local-books/${txtDto.id}/chapters") {
                        header(HttpHeaders.Authorization, "Bearer ${other.token}")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.delete("/api/local-books/${epubDto.id}") {
                        header(HttpHeaders.Authorization, "Bearer ${other.token}")
                    }.status,
                )

                // Range: bytes=0-31 -> 206 Partial Content
                val rangeResp = client.get("/api/local-books/${epubDto.id}/file") {
                    header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    header(HttpHeaders.Range, "bytes=0-31")
                }
                assertEquals(HttpStatusCode.PartialContent, rangeResp.status)
                assertEquals("bytes", rangeResp.headers[HttpHeaders.AcceptRanges])
                assertEquals("bytes 0-31/${epubBytes.size}", rangeResp.headers[HttpHeaders.ContentRange])
                assertEquals("nosniff", rangeResp.headers["X-Content-Type-Options"])
                assertContentEquals(epubBytes.copyOfRange(0, 32), rangeResp.bodyAsBytes())

                // Invalid range -> 416
                val badRangeResp = client.get("/api/local-books/${epubDto.id}/file") {
                    header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    header(HttpHeaders.Range, "bytes=9999999-99999999")
                }
                assertEquals(HttpStatusCode.RequestedRangeNotSatisfiable, badRangeResp.status)

                // Delete TXT and EPUB and confirm files + sidecars are cleaned up from disk
                val uploadsDir = tempDir.resolve("uploads")
                val filesBeforeDelete = Files.list(uploadsDir).use { s -> s.filter { Files.isRegularFile(it) }.toList() }
                assertTrue(filesBeforeDelete.any { it.fileName.toString().endsWith(".txt") })
                assertTrue(filesBeforeDelete.any { it.fileName.toString().endsWith(".idx.json") })
                assertTrue(filesBeforeDelete.any { it.fileName.toString().endsWith(".epub") })
                assertTrue(filesBeforeDelete.any { it.fileName.toString().endsWith(".cover.png") })

                assertEquals(
                    HttpStatusCode.NoContent,
                    client.delete("/api/local-books/${txtDto.id}") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.NoContent,
                    client.delete("/api/local-books/${epubDto.id}") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    }.status,
                )
                val filesAfterDelete = if (uploadsDir.exists()) {
                    Files.list(uploadsDir).use { s -> s.filter { Files.isRegularFile(it) }.toList() }
                } else {
                    emptyList()
                }
                assertTrue(filesAfterDelete.isEmpty(), "Expected all book files & sidecars deleted, left: $filesAfterDelete")
            }

            // Separate tight quota check -> 413 Payload Too Large
            val quotaDir = Files.createTempDirectory("or-quota-test")
            try {
                val quotaCfg = testConfig(quotaDir, quotaBytes = 64L)
                testApplication {
                    application { onlineReaderModule(quotaCfg) }
                    val user = json.decodeFromString<AuthResponse>(
                        client.post("/api/auth/register") {
                            contentType(ContentType.Application.Json)
                            setBody("""{"username":"quotauser","password":"Password123!"}""")
                        }.bodyAsText(),
                    )
                    val uploadResp = client.post("/api/local-books/upload") {
                        header(HttpHeaders.Authorization, "Bearer ${user.token}")
                        setBody(
                            MultiPartFormDataContent(
                                formData {
                                    append(
                                        "file",
                                        "A".repeat(200).toByteArray(StandardCharsets.UTF_8),
                                        Headers.build {
                                            append(HttpHeaders.ContentType, "text/plain")
                                            append(HttpHeaders.ContentDisposition, """filename="too-big.txt"""")
                                        },
                                    )
                                },
                            ),
                        )
                    }
                    assertEquals(HttpStatusCode.PayloadTooLarge, uploadResp.status)
                }
            } finally {
                quotaDir.toFile().deleteRecursively()
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    private fun buildMinimalEpubWithCover(title: String, author: String, coverPng: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            val mimeBytes = "application/epub+zip".toByteArray(StandardCharsets.US_ASCII)
            val mimeEntry = ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mimeBytes.size.toLong()
                compressedSize = mimeBytes.size.toLong()
                crc = CRC32().apply { update(mimeBytes) }.value
            }
            zip.putNextEntry(mimeEntry)
            zip.write(mimeBytes)
            zip.closeEntry()

            fun writeText(path: String, text: String) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(text.toByteArray(StandardCharsets.UTF_8))
                zip.closeEntry()
            }

            writeText(
                "META-INF/container.xml",
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles>
                    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                  </rootfiles>
                </container>
                """.trimIndent(),
            )
            writeText(
                "OEBPS/content.opf",
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:identifier id="uid">urn:uuid:00000000-0000-0000-0000-000000000001</dc:identifier>
                    <dc:title>$title</dc:title>
                    <dc:creator>$author</dc:creator>
                    <dc:language>en</dc:language>
                    <meta name="cover" content="cover-img"/>
                  </metadata>
                  <manifest>
                    <item id="cover-img" href="cover.png" media-type="image/png" properties="cover-image"/>
                    <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine>
                    <itemref idref="ch1"/>
                  </spine>
                </package>
                """.trimIndent(),
            )
            writeText(
                "OEBPS/ch1.xhtml",
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <html xmlns="http://www.w3.org/1999/xhtml"><head><title>Ch1</title></head><body><p>Hello EPUB</p></body></html>
                """.trimIndent(),
            )
            zip.putNextEntry(ZipEntry("OEBPS/cover.png"))
            zip.write(coverPng)
            zip.closeEntry()
        }
        return out.toByteArray()
    }
}
