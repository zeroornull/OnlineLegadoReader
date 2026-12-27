package com.onlinereader.api

import com.onlinereader.cache.CacheScope
import com.onlinereader.cache.ChapterCacheKey
import com.onlinereader.crawler.SsrfBlockedException
import com.onlinereader.db.BookSourcesTable
import com.onlinereader.db.DatabaseConfig
import com.onlinereader.db.DbType
import com.onlinereader.db.UsersTable
import com.onlinereader.source.http.HttpFetcher
import com.onlinereader.source.http.HttpRequestSpec
import com.onlinereader.source.http.HttpResponseData
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ArchiveAndFallbackIntegrationTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val authSecret = "phase5-archive-fallback-test-secret-32chars!"

    private val normalChapterText =
        "林深独自站在石阶尽头，远处的灯火穿透薄雾映在湿润的青砖上，夜风吹动窗棂发出低沉而绵长的回响。" +
            "他翻开手中的旧笔记，仔细核对着最后几行墨迹未干的线索，终于明白了整座书楼真正的秘密。"

    private val fallbackChapterText =
        "这里是备用书源提供的完整正文内容，山谷间晨光初现，薄雾沿着溪流缓缓散开，岸边的松林发出轻微的沙沙声。" +
            "主角收起地图踏上石桥，沿着前人留下的标记继续前行，很快便在崖壁下发现了那扇尘封已久的铜门。"

    private val vipPlaceholder = "本章为VIP章节，请订阅后阅读完整内容。"

    private fun testConfig(
        tempDir: Path,
        searchMaxActivePerUser: Int = 1,
        defaultQuotaBytes: Long = 50L * 1024 * 1024,
    ): AppConfig = AppConfig(
        database = DatabaseConfig(
            type = DbType.SQLITE,
            sqlitePath = tempDir.resolve("p5.db").toString(),
        ),
        dataDir = tempDir,
        authSecret = authSecret,
        requireInviteCode = true,
        searchMaxActivePerUser = searchMaxActivePerUser,
        defaultUserQuotaBytes = defaultQuotaBytes,
        prefetchAhead = 0,
        autoSyncEnabled = false,
        autoProbeEnabled = false,
        allowPrivateHosts = false,
    )

    private fun bookSourceJson(name: String, baseUrl: String): String = """
        {
          "bookSourceName": "$name",
          "bookSourceUrl": "$baseUrl",
          "bookSourceGroup": "p5",
          "enabled": true,
          "searchUrl": "$baseUrl/search?q={{key}}",
          "ruleSearch": {
            "bookList": ".book",
            "name": ".title@text",
            "author": ".author@text",
            "bookUrl": "a@href"
          },
          "ruleBookInfo": {
            "name": "h1@text",
            "author": ".author@text",
            "intro": ".intro@text",
            "coverUrl": ".cover@src",
            "tocUrl": ".toc@href"
          },
          "ruleToc": {
            "chapterList": ".toc-item",
            "chapterName": "@text",
            "chapterUrl": "@href"
          },
          "ruleContent": {
            "content": "#content@text",
            "title": "h2@text"
          }
        }
    """.trimIndent()

    private fun htmlResponse(url: String, body: String): HttpResponseData = HttpResponseData(
        finalUrl = url,
        statusCode = 200,
        headers = mapOf("content-type" to listOf("text/html; charset=utf-8")),
        body = body,
        contentType = "text/html; charset=utf-8",
    )

    private suspend fun ApplicationTestBuilder.bootstrapUsers(): Triple<AuthResponse, AuthResponse, AuthResponse> {
        val admin = json.decodeFromString<AuthResponse>(
            client.post("/api/auth/register") {
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(RegisterRequest("admin_p5", "AdminPass123!")))
            }.also { assertEquals(HttpStatusCode.Created, it.status) }.bodyAsText(),
        )
        val invite = json.decodeFromString<InviteCodeDto>(
            client.post("/api/admin/invites") {
                header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(CreateInviteRequest(maxUses = 5, ttlHours = 24)))
            }.also { assertEquals(HttpStatusCode.Created, it.status) }.bodyAsText(),
        )
        val alice = json.decodeFromString<AuthResponse>(
            client.post("/api/auth/register") {
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(RegisterRequest("alice_p5", "AlicePass123!", invite.code)))
            }.also { assertEquals(HttpStatusCode.Created, it.status) }.bodyAsText(),
        )
        val bob = json.decodeFromString<AuthResponse>(
            client.post("/api/auth/register") {
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(RegisterRequest("bob_p5", "BobPass12345!", invite.code)))
            }.also { assertEquals(HttpStatusCode.Created, it.status) }.bodyAsText(),
        )
        return Triple(admin, alice, bob)
    }

    private suspend fun ApplicationTestBuilder.createSource(
        token: String,
        scope: String,
        name: String,
        baseUrl: String,
    ): BookSourceDto {
        val resp = client.post("/api/sources") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(
                json.encodeToString(
                    CreateSourceRequest(
                        scope = scope,
                        name = name,
                        sourceUrl = baseUrl,
                        groupName = "p5",
                        rawJson = bookSourceJson(name, baseUrl),
                        enabled = true,
                    ),
                ),
            )
        }
        assertEquals(HttpStatusCode.Created, resp.status, resp.bodyAsText())
        return json.decodeFromString(resp.bodyAsText())
    }

    private suspend fun ApplicationTestBuilder.addOnlineBookToShelf(
        token: String,
        sourceId: Long,
        bookUrl: String,
        name: String = "星海远航",
        author: String = "木易",
    ): BookshelfItemDto {
        val resp = client.post("/api/bookshelf") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(
                json.encodeToString(
                    AddBookshelfRequest(
                        sourceId = sourceId,
                        bookUrl = bookUrl,
                        name = name,
                        author = author,
                    ),
                ),
            )
        }
        assertEquals(HttpStatusCode.Created, resp.status, resp.bodyAsText())
        return json.decodeFromString(resp.bodyAsText())
    }

    private fun buildDefaultFetcher(): HttpFetcher = object : HttpFetcher {
        override fun fetch(request: HttpRequestSpec): HttpResponseData {
            val url = request.url
            return when {
                // Primary PUBLIC book info & TOC (1 volume header + 3 chapters: ch1 normal, ch2 VIP, ch3 fails, ch4 SSRF)
                url == "https://primary.example/book/1" -> htmlResponse(
                    url,
                    """
                    <html><body>
                      <h1>星海远航</h1>
                      <span class="author">木易</span>
                      <div class="intro">一部测试归档与补源的小说。</div>
                      <img class="cover" src="https://unreachable-cover.example/cover.png" />
                      <a class="toc" href="https://primary.example/book/1/toc">目录</a>
                    </body></html>
                    """.trimIndent(),
                )
                url == "https://primary.example/book/1/toc" -> htmlResponse(
                    url,
                    """
                    <html><body>
                      <a class="toc-item" href="">第一卷 启程</a>
                      <a class="toc-item" href="https://primary.example/ch/1">第1章 启航</a>
                      <a class="toc-item" href="https://primary.example/ch/2">第2章 迷雾</a>
                      <a class="toc-item" href="https://primary.example/ch/3">第3章 铜门</a>
                      <a class="toc-item" href="https://primary.example/ch/4">第4章 禁区</a>
                    </body></html>
                    """.trimIndent(),
                )
                url == "https://primary.example/ch/1" -> htmlResponse(
                    url,
                    """<html><body><h2>第1章 启航</h2><div id="content">$normalChapterText</div></body></html>""",
                )
                url == "https://primary.example/ch/2" -> htmlResponse(
                    url,
                    """<html><body><h2>第2章 迷雾</h2><div id="content">$vipPlaceholder</div></body></html>""",
                )
                url == "https://primary.example/ch/3" -> throw IOException("upstream connection reset")
                url == "https://primary.example/ch/4" -> throw SsrfBlockedException("Blocked private host 127.0.0.1")

                // Candidate PRIVATE source owned by Alice
                url.startsWith("https://backup.example/search") -> htmlResponse(
                    url,
                    """
                    <html><body>
                      <div class="book">
                        <a class="title" href="https://backup.example/book/9">星海远航</a>
                        <span class="author">木易</span>
                      </div>
                    </body></html>
                    """.trimIndent(),
                )
                url == "https://backup.example/book/9" -> htmlResponse(
                    url,
                    """
                    <html><body>
                      <h1>星海远航</h1>
                      <span class="author">木易</span>
                      <a class="toc" href="https://backup.example/book/9/toc">目录</a>
                    </body></html>
                    """.trimIndent(),
                )
                url == "https://backup.example/book/9/toc" -> htmlResponse(
                    url,
                    """
                    <html><body>
                      <a class="toc-item" href="https://backup.example/ch/1">第1章 启航</a>
                      <a class="toc-item" href="https://backup.example/ch/2">第2章 迷雾</a>
                      <a class="toc-item" href="https://backup.example/ch/3">第3章 铜门</a>
                    </body></html>
                    """.trimIndent(),
                )
                url == "https://backup.example/ch/2" -> htmlResponse(
                    url,
                    """<html><body><h2>第2章 迷雾</h2><div id="content">$fallbackChapterText</div></body></html>""",
                )
                url == "https://backup.example/ch/3" -> htmlResponse(
                    url,
                    """<html><body><h2>第3章 铜门</h2><div id="content">$fallbackChapterText</div></body></html>""",
                )
                else -> error("Unexpected URL in test fetcher: $url")
            }
        }
    }

    @Test
    fun `silent fallback fills suspicious and failed chapters without poisoning public cache and respects fallback=false and SSRF`() {
        val tempDir = Files.createTempDirectory("or-p5-fallback")
        try {
            val config = testConfig(tempDir, searchMaxActivePerUser = 1)
            val services = AppServices(config = config, httpFetcherOverride = buildDefaultFetcher())

            testApplication {
                application { onlineReaderModule(config, servicesOverride = services) }

                val (admin, alice, bob) = bootstrapUsers()
                val primary = createSource(admin.token, "PUBLIC", "PubPrimary", "https://primary.example")
                createSource(alice.token, "PRIVATE", "AlicePrivateBackup", "https://backup.example")

                val shelf = addOnlineBookToShelf(alice.token, primary.id, "https://primary.example/book/1")

                // Index 0 is volume header -> 400.
                assertEquals(
                    HttpStatusCode.BadRequest,
                    client.get("/api/books/${shelf.bookId}/chapters/0") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                    }.status,
                )

                // Index 1 is normal primary content -> no fallback.
                val ch1 = json.decodeFromString<ChapterContentDto>(
                    client.get("/api/books/${shelf.bookId}/chapters/1") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertFalse(ch1.fallbackUsed)
                assertNull(ch1.fallbackSourceName)
                assertEquals("PubPrimary", ch1.sourceName)
                assertTrue(ch1.content.contains("林深独自站在石阶尽头"))

                // Index 2 is VIP placeholder on primary -> silently filled from Alice's PRIVATE source.
                val ch2 = json.decodeFromString<ChapterContentDto>(
                    client.get("/api/books/${shelf.bookId}/chapters/2") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertTrue(ch2.fallbackUsed)
                assertEquals("AlicePrivateBackup", ch2.fallbackSourceName)
                assertEquals("PubPrimary", ch2.originalSourceName)
                assertEquals("PLACEHOLDER_TEXT", ch2.fallbackReason)
                assertFalse(ch2.cached)
                assertTrue(ch2.content.contains("这里是备用书源提供的完整正文内容"))

                // Verify PUBLIC chapter cache was NOT poisoned by Alice's PRIVATE fallback.
                val sourceHash = transaction(services.dbHandle.database) {
                    BookSourcesTable.selectAll()
                        .where { BookSourcesTable.id eq primary.id }
                        .first()[BookSourcesTable.sourceHash]
                }
                val primaryCh2Key = ChapterCacheKey.chapterKey(
                    scope = CacheScope.PUBLIC,
                    sourceId = "${primary.id}:${sourceHash.take(12)}",
                    bookKey = "https://primary.example/book/1",
                    chapterUrl = "https://primary.example/ch/2",
                    userId = null,
                )
                val cachedCh2 = services.chapterCache.get(primaryCh2Key)
                assertTrue(
                    cachedCh2 == null || !cachedCh2.content.contains("这里是备用书源提供的完整正文内容"),
                    "Primary PUBLIC cache must never contain another user's PRIVATE fallback content",
                )

                // Bob cannot see Alice's PRIVATE fallback source; gets primary placeholder directly.
                val bobCh2 = json.decodeFromString<ChapterContentDto>(
                    client.get("/api/books/${shelf.bookId}/chapters/2") {
                        header(HttpHeaders.Authorization, "Bearer ${bob.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertFalse(bobCh2.fallbackUsed)
                assertNull(bobCh2.fallbackSourceName)
                assertEquals(vipPlaceholder, bobCh2.content)

                // ?fallback=false disables silent fallback and returns primary content directly.
                val noFallbackCh2 = json.decodeFromString<ChapterContentDto>(
                    client.get("/api/books/${shelf.bookId}/chapters/2?fallback=false") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertFalse(noFallbackCh2.fallbackUsed)
                assertNull(noFallbackCh2.fallbackSourceName)
                assertEquals("PubPrimary", noFallbackCh2.sourceName)
                assertEquals(vipPlaceholder, noFallbackCh2.content)

                // Index 3 throws IOException on primary -> silently filled when fallback=true, 502 when fallback=false.
                val ch3 = json.decodeFromString<ChapterContentDto>(
                    client.get("/api/books/${shelf.bookId}/chapters/3") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertTrue(ch3.fallbackUsed)
                assertEquals("AlicePrivateBackup", ch3.fallbackSourceName)
                assertEquals("primary_failed", ch3.fallbackReason)
                assertTrue(ch3.content.contains("这里是备用书源提供的完整正文内容"))

                assertEquals(
                    HttpStatusCode.BadGateway,
                    client.get("/api/books/${shelf.bookId}/chapters/3?fallback=false") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                    }.status,
                )

                // Index 4 throws SsrfBlockedException on primary -> NEVER bypassed via fallback; returns 403.
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.get("/api/books/${shelf.bookId}/chapters/4") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                    }.status,
                )
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `archive EPUB and TXT create valid isolated local books and enforce auth quota format and concurrency gates`() {
        val tempDir = Files.createTempDirectory("or-p5-archive")
        try {
            val config = testConfig(tempDir, searchMaxActivePerUser = 1)
            val services = AppServices(config = config, httpFetcherOverride = buildDefaultFetcher())

            testApplication {
                application { onlineReaderModule(config, servicesOverride = services) }

                val (admin, alice, bob) = bootstrapUsers()
                val primary = createSource(admin.token, "PUBLIC", "PubPrimary", "https://primary.example")
                createSource(alice.token, "PRIVATE", "AlicePrivateBackup", "https://backup.example")

                val shelf = addOnlineBookToShelf(alice.token, primary.id, "https://primary.example/book/1")

                // Create an API key for Alice -> archive must reject API keys with 403.
                val keyResp = json.decodeFromString<CreateApiKeyResponse>(
                    client.post("/api/keys") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                        contentType(ContentType.Application.Json)
                        setBody(json.encodeToString(CreateApiKeyRequest(name = "p5-key")))
                    }.also { assertEquals(HttpStatusCode.Created, it.status) }.bodyAsText(),
                )
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.post("/api/books/${shelf.bookId}/archive") {
                        header(HttpHeaders.Authorization, "Bearer ${keyResp.plaintextKey}")
                        contentType(ContentType.Application.Json)
                        setBody(json.encodeToString(ArchiveBookRequest(format = "EPUB", maxChapters = 3)))
                    }.status,
                )

                // Invalid format -> 400.
                assertEquals(
                    HttpStatusCode.BadRequest,
                    client.post("/api/books/${shelf.bookId}/archive") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                        contentType(ContentType.Application.Json)
                        setBody(json.encodeToString(ArchiveBookRequest(format = "PDF", maxChapters = 3)))
                    }.status,
                )

                // Saturated search slot -> 429 with Retry-After.
                assertTrue(services.tryAcquireSearchSlot(alice.user.id))
                try {
                    val busyResp = client.post("/api/books/${shelf.bookId}/archive") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                        contentType(ContentType.Application.Json)
                        setBody(json.encodeToString(ArchiveBookRequest(format = "EPUB", maxChapters = 3)))
                    }
                    assertEquals(HttpStatusCode.TooManyRequests, busyResp.status)
                    assertEquals("2", busyResp.headers[HttpHeaders.RetryAfter])
                } finally {
                    services.releaseSearchSlot(alice.user.id)
                }

                // Archive first 3 readable chapters as EPUB (skips 1 volume header, ch1 primary, ch2+ch3 fallback; dead cover ignored).
                val epubArchiveResp = client.post("/api/books/${shelf.bookId}/archive") {
                    header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(ArchiveBookRequest(format = "EPUB", maxChapters = 3)))
                }
                assertEquals(HttpStatusCode.Created, epubArchiveResp.status, epubArchiveResp.bodyAsText())
                val epubArchived = json.decodeFromString<ArchiveBookResponse>(epubArchiveResp.bodyAsText())
                assertEquals("EPUB", epubArchived.format)
                assertEquals("LOCAL_EPUB", epubArchived.localBook.type)
                assertEquals(3, epubArchived.archivedChapters)
                assertEquals(1, epubArchived.skippedChapters)
                assertEquals(0, epubArchived.failedChapters)
                assertEquals(2, epubArchived.fallbackChapters)
                assertTrue(epubArchived.localBook.fileSize > 0L)

                val epubId = epubArchived.localBook.id
                // Download full EPUB -> 200 + valid ZIP magic bytes PK\x03\x04.
                val fileResp = client.get("/api/local-books/$epubId/file") {
                    header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                }
                assertEquals(HttpStatusCode.OK, fileResp.status)
                assertTrue(fileResp.contentType()?.match(ContentType("application", "epub+zip")) == true)
                val epubBytes = fileResp.bodyAsBytes()
                assertTrue(epubBytes.size > 40)
                assertEquals('P'.code.toByte(), epubBytes[0])
                assertEquals('K'.code.toByte(), epubBytes[1])
                assertEquals(3.toByte(), epubBytes[2])
                assertEquals(4.toByte(), epubBytes[3])

                // Range request -> 206 Partial Content.
                val rangeResp = client.get("/api/local-books/$epubId/file") {
                    header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                    header(HttpHeaders.Range, "bytes=0-31")
                }
                assertEquals(HttpStatusCode.PartialContent, rangeResp.status)
                assertEquals("bytes 0-31/${epubBytes.size}", rangeResp.headers[HttpHeaders.ContentRange])
                assertEquals(32, rangeResp.bodyAsBytes().size)

                // Archiving a LOCAL_EPUB book -> 400.
                assertEquals(
                    HttpStatusCode.BadRequest,
                    client.post("/api/books/$epubId/archive") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                        contentType(ContentType.Application.Json)
                        setBody(json.encodeToString(ArchiveBookRequest(format = "TXT", maxChapters = 3)))
                    }.status,
                )

                // Isolation: Bob cannot access or delete Alice's archived EPUB.
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.get("/api/local-books/$epubId/file") {
                        header(HttpHeaders.Authorization, "Bearer ${bob.token}")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.delete("/api/local-books/$epubId") {
                        header(HttpHeaders.Authorization, "Bearer ${bob.token}")
                    }.status,
                )

                // Archive first 3 readable chapters as TXT -> builds persistent .idx.json index cleanly.
                val txtArchiveResp = client.post("/api/books/${shelf.bookId}/archive") {
                    header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(ArchiveBookRequest(format = "TXT", maxChapters = 3)))
                }
                assertEquals(HttpStatusCode.Created, txtArchiveResp.status, txtArchiveResp.bodyAsText())
                val txtArchived = json.decodeFromString<ArchiveBookResponse>(txtArchiveResp.bodyAsText())
                assertEquals("TXT", txtArchived.format)
                assertEquals("LOCAL_TXT", txtArchived.localBook.type)
                assertEquals(3, txtArchived.archivedChapters)
                assertEquals(1, txtArchived.skippedChapters)
                assertEquals(0, txtArchived.failedChapters)
                assertEquals(2, txtArchived.fallbackChapters)

                val txtId = txtArchived.localBook.id
                val txtChapters = json.decodeFromString<List<TxtChapterMetaDto>>(
                    client.get("/api/local-books/$txtId/chapters") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                // Header preamble ("前言") + 3 archived chapters.
                assertEquals(4, txtChapters.size)
                assertEquals("前言", txtChapters[0].title)
                assertEquals("第1章 启航", txtChapters[1].title)
                assertEquals("第2章 迷雾", txtChapters[2].title)
                assertEquals("第3章 铜门", txtChapters[3].title)

                val txtCh1 = json.decodeFromString<TxtChapterContentResponse>(
                    client.get("/api/local-books/$txtId/chapters/1") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertTrue(txtCh1.content.contains("林深独自站在石阶尽头"))

                val txtCh2 = json.decodeFromString<TxtChapterContentResponse>(
                    client.get("/api/local-books/$txtId/chapters/2") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertTrue(txtCh2.content.contains("这里是备用书源提供的完整正文内容"))

                // Enforce quota 413 when caller's quota is exhausted.
                transaction(services.dbHandle.database) {
                    UsersTable.update({ UsersTable.id eq alice.user.id }) {
                        it[quotaBytes] = 10L
                    }
                }
                val quotaResp = client.post("/api/books/${shelf.bookId}/archive") {
                    header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(ArchiveBookRequest(format = "EPUB", maxChapters = 3)))
                }
                assertEquals(HttpStatusCode.PayloadTooLarge, quotaResp.status)
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }
}
