package com.onlinereader.api

import com.onlinereader.cache.CacheScope
import com.onlinereader.cache.ChapterCacheKey
import com.onlinereader.crawler.HostRateLimiter
import com.onlinereader.crawler.SsrfBlockedException
import com.onlinereader.db.BookSourcesTable
import com.onlinereader.db.BooksTable
import com.onlinereader.db.DatabaseConfig
import com.onlinereader.db.DbType
import com.onlinereader.source.http.HttpFetcher
import com.onlinereader.source.http.HttpRequestSpec
import com.onlinereader.source.http.HttpResponseData
import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BookCacheApiIntegrationTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val authSecret = "phase7-book-cache-integration-secret-32chars!"

    private val sampleChapterBody =
        "夜色沿着窗台缓缓落下，远处钟楼敲响了第九下，书页在微风中轻轻翻动。" +
            "主人公合上笔记本，确认桌上地图标注的坐标正是下一段旅程的起点。"

    private fun testConfig(tempDir: Path): AppConfig = AppConfig(
        database = DatabaseConfig(
            type = DbType.SQLITE,
            sqlitePath = tempDir.resolve("p11.db").toString(),
        ),
        dataDir = tempDir,
        authSecret = authSecret,
        requireInviteCode = true,
        searchMaxActivePerUser = 1,
        defaultUserQuotaBytes = 50L * 1024 * 1024,
        prefetchAhead = 0,
        autoSyncEnabled = false,
        autoProbeEnabled = false,
        allowPrivateHosts = false,
    )

    private fun bookSourceJson(name: String, baseUrl: String): String = """
        {
          "bookSourceName": "$name",
          "bookSourceUrl": "$baseUrl",
          "bookSourceGroup": "p11",
          "enabled": true,
          "searchUrl": "$baseUrl/search?q={{key}}",
          "ruleBookInfo": {
            "name": "h1@text",
            "author": ".author@text",
            "intro": ".intro@text",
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
                setBody(json.encodeToString(RegisterRequest("admin_p11", "AdminPass123!")))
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
                setBody(json.encodeToString(RegisterRequest("alice_p11", "AlicePass123!", invite.code)))
            }.also { assertEquals(HttpStatusCode.Created, it.status) }.bodyAsText(),
        )
        val bob = json.decodeFromString<AuthResponse>(
            client.post("/api/auth/register") {
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(RegisterRequest("bob_p11", "BobPass12345!", invite.code)))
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
                        groupName = "p11",
                        rawJson = bookSourceJson(name, baseUrl),
                        enabled = true,
                    ),
                ),
            )
        }
        assertEquals(HttpStatusCode.Created, resp.status, resp.bodyAsText())
        return json.decodeFromString(resp.bodyAsText())
    }

    private suspend fun ApplicationTestBuilder.addBook(
        token: String,
        sourceId: Long,
        bookUrl: String,
        name: String,
        author: String = "测试作者",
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

    private suspend fun ApplicationTestBuilder.awaitJobFinished(
        token: String,
        bookId: Long,
        maxPolls: Int = 100,
    ): BookCacheStatusResponse {
        var last: BookCacheStatusResponse? = null
        repeat(maxPolls) {
            val resp = client.get("/api/books/$bookId/cache/status") {
                header(HttpHeaders.Authorization, "Bearer $token")
            }
            assertEquals(HttpStatusCode.OK, resp.status, resp.bodyAsText())
            val parsed = json.decodeFromString<BookCacheStatusResponse>(resp.bodyAsText())
            last = parsed
            if (parsed.job?.running != true) return parsed
            delay(25L)
        }
        error("Timed out waiting for cache job on book $bookId to finish; last=$last")
    }

    @Test
    fun `archive accepts maxChapters 2000 and exports more than 1000 chapters without clamping`() {
        val tempDir = Files.createTempDirectory("or-p11-export-cap")
        try {
            val totalChapters = 1_005
            val tocHtml = buildString {
                append("<html><body>")
                for (i in 1..totalChapters) {
                    append("""<a class="toc-item" href="https://bulk.example/ch/$i">第${i}章 章节$i</a>""")
                }
                append("</body></html>")
            }
            val fetcher = object : HttpFetcher {
                override fun fetch(request: HttpRequestSpec): HttpResponseData {
                    val url = request.url
                    return when {
                        url == "https://bulk.example/book/1" -> htmlResponse(
                            url,
                            """<html><body><h1>千章测试</h1><span class="author">木易</span><a class="toc" href="https://bulk.example/book/1/toc">目录</a></body></html>""",
                        )
                        url == "https://bulk.example/book/1/toc" -> htmlResponse(url, tocHtml)
                        url.startsWith("https://bulk.example/ch/") -> {
                            val num = url.substringAfterLast('/')
                            htmlResponse(
                                url,
                                """<html><body><h2>第${num}章 章节$num</h2><div id="content">第${num}章正文内容。</div></body></html>""",
                            )
                        }
                        else -> error("Unexpected URL: $url")
                    }
                }
            }
            val config = testConfig(tempDir)
            val services = AppServices(config = config, httpFetcherOverride = fetcher)

            testApplication {
                application { onlineReaderModule(config, servicesOverride = services) }

                val (admin, alice, _) = bootstrapUsers()
                val source = createSource(admin.token, "PUBLIC", "BulkSource", "https://bulk.example")
                val shelf = addBook(alice.token, source.id, "https://bulk.example/book/1", "千章测试")

                val archiveResp = client.post("/api/books/${shelf.bookId}/archive") {
                    header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(ArchiveBookRequest(format = "TXT", maxChapters = 2_000)))
                }
                assertEquals(HttpStatusCode.Created, archiveResp.status, archiveResp.bodyAsText())
                val archived = json.decodeFromString<ArchiveBookResponse>(archiveResp.bodyAsText())
                assertEquals("TXT", archived.format)
                assertEquals(totalChapters, archived.archivedChapters)
                assertEquals(0, archived.failedChapters)
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `offline cache routes support AFTER, ALL_UNCACHED, status without crawl, cancel, and delete with validation`() {
        val tempDir = Files.createTempDirectory("or-p11-cache-lifecycle")
        try {
            val tocFetchCount = AtomicInteger(0)
            val chapterFetchCount = AtomicInteger(0)
            val gateEntered = CountDownLatch(1)
            val gateRelease = CountDownLatch(1)
            val gateExited = CountDownLatch(1)
            val blockChapter5 = AtomicBoolean(false)

            val fetcher = object : HttpFetcher {
                override fun fetch(request: HttpRequestSpec): HttpResponseData {
                    val url = request.url
                    return when {
                        url == "https://cache.example/book/1" -> htmlResponse(
                            url,
                            """<html><body><h1>缓存之书</h1><span class="author">作者A</span><a class="toc" href="https://cache.example/book/1/toc">目录</a></body></html>""",
                        )
                        url == "https://cache.example/book/1/toc" -> {
                            tocFetchCount.incrementAndGet()
                            htmlResponse(
                                url,
                                """
                                <html><body>
                                  <a class="toc-item" href="">第一卷</a>
                                  <a class="toc-item" href="https://cache.example/ch/1">第1章</a>
                                  <a class="toc-item" href="https://cache.example/ch/2">第2章</a>
                                  <a class="toc-item" href="https://cache.example/ch/3">第3章</a>
                                  <a class="toc-item" href="https://cache.example/ch/4">第4章</a>
                                  <a class="toc-item" href="https://cache.example/ch/5">第5章</a>
                                </body></html>
                                """.trimIndent(),
                            )
                        }
                        url.startsWith("https://cache.example/ch/") -> {
                            val num = url.substringAfterLast('/')
                            if (num == "5" && blockChapter5.get()) {
                                try {
                                    gateEntered.countDown()
                                    gateRelease.await(5, TimeUnit.SECONDS)
                                } finally {
                                    gateExited.countDown()
                                }
                            }
                            if (num == "4") {
                                throw SsrfBlockedException("Blocked private host 127.0.0.1")
                            }
                            chapterFetchCount.incrementAndGet()
                            htmlResponse(
                                url,
                                """<html><body><h2>第${num}章</h2><div id="content">$sampleChapterBody ($num)</div></body></html>""",
                            )
                        }
                        else -> error("Unexpected URL: $url")
                    }
                }
            }
            val config = testConfig(tempDir)
            val services = AppServices(config = config, httpFetcherOverride = fetcher)

            testApplication {
                application { onlineReaderModule(config, servicesOverride = services) }

                val (admin, alice, _) = bootstrapUsers()
                val source = createSource(admin.token, "PUBLIC", "CacheSrc", "https://cache.example")
                val shelf = addBook(alice.token, source.id, "https://cache.example/book/1", "缓存之书")
                val bookId = shelf.bookId

                // Seed latestChapterCount to verify status fallback when TOC is not cached yet.
                transaction(services.dbHandle.database) {
                    BooksTable.update({ BooksTable.id eq bookId }) {
                        it[latestChapterCount] = 5
                    }
                }

                // GET status before TOC cached -> returns zeros + latestChapterCount without any upstream crawl.
                val initialStatus = json.decodeFromString<BookCacheStatusResponse>(
                    client.get("/api/books/$bookId/cache/status") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertEquals(bookId, initialStatus.bookId)
                assertEquals(0, initialStatus.cachedCount)
                assertEquals(0, initialStatus.pinnedCount)
                assertEquals(5, initialStatus.totalCount)
                assertNull(initialStatus.job)
                assertEquals(0, tocFetchCount.get())

                // Cancel with no job returns 200 null.
                val cancelNone = client.post("/api/books/$bookId/cache/cancel") {
                    header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                }
                assertEquals(HttpStatusCode.OK, cancelNone.status)
                assertEquals("null", cancelNone.bodyAsText().trim())

                // Invalid mode returns 400.
                assertEquals(
                    HttpStatusCode.BadRequest,
                    client.post("/api/books/$bookId/cache") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"startIndex":0,"mode":"INVALID"}""")
                    }.status,
                )

                // API key is rejected with 403.
                val keyResp = json.decodeFromString<CreateApiKeyResponse>(
                    client.post("/api/keys") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                        contentType(ContentType.Application.Json)
                        setBody(json.encodeToString(CreateApiKeyRequest(name = "p11-key")))
                    }.also { assertEquals(HttpStatusCode.Created, it.status) }.bodyAsText(),
                )
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.get("/api/books/$bookId/cache/status") {
                        header(HttpHeaders.Authorization, "Bearer ${keyResp.plaintextKey}")
                    }.status,
                )

                // Local book returns 400.
                val localExport = json.decodeFromString<ArchiveBookResponse>(
                    client.post("/api/books/$bookId/archive") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                        contentType(ContentType.Application.Json)
                        setBody(json.encodeToString(ArchiveBookRequest(format = "TXT", maxChapters = 2)))
                    }.also { assertEquals(HttpStatusCode.Created, it.status) }.bodyAsText(),
                )
                assertEquals(2, chapterFetchCount.get())
                assertEquals(
                    HttpStatusCode.BadRequest,
                    client.post("/api/books/${localExport.localBook.id}/cache") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"startIndex":0,"mode":"AFTER","count":1}""")
                    }.status,
                )

                // Clear local export cached chapters before testing AFTER on a clean chapter state.
                val sourceHash = transaction(services.dbHandle.database) {
                    BookSourcesTable.selectAll()
                        .where { BookSourcesTable.id eq source.id }
                        .first()[BookSourcesTable.sourceHash]
                }
                val ch1Key = ChapterCacheKey.chapterKey(
                    CacheScope.PUBLIC,
                    "${source.id}:${sourceHash.take(12)}",
                    "https://cache.example/book/1",
                    "https://cache.example/ch/1",
                )
                val ch2Key = ChapterCacheKey.chapterKey(
                    CacheScope.PUBLIC,
                    "${source.id}:${sourceHash.take(12)}",
                    "https://cache.example/book/1",
                    "https://cache.example/ch/2",
                )
                val ch3Key = ChapterCacheKey.chapterKey(
                    CacheScope.PUBLIC,
                    "${source.id}:${sourceHash.take(12)}",
                    "https://cache.example/book/1",
                    "https://cache.example/ch/3",
                )
                val tocKey = ChapterCacheKey.tocKey(
                    CacheScope.PUBLIC,
                    "${source.id}:${sourceHash.take(12)}",
                    "https://cache.example/book/1",
                )
                // Chapter 1 & 2 are already cached unpinned from the archive above; Chapter 3 is uncached.
                val startAfter = client.post("/api/books/$bookId/cache") {
                    header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                    contentType(ContentType.Application.Json)
                    setBody("""{"startIndex":1,"mode":"after","count":3}""")
                }
                assertEquals(HttpStatusCode.Accepted, startAfter.status, startAfter.bodyAsText())
                val startedAfterJob = json.decodeFromString<BookCacheJobStatusDto>(startAfter.bodyAsText())
                assertEquals(3, startedAfterJob.total)

                val afterStatus = awaitJobFinished(alice.token, bookId)
                assertEquals(5, afterStatus.totalCount)
                assertEquals(3, afterStatus.cachedCount)
                assertEquals(3, afterStatus.pinnedCount)
                assertEquals(1, afterStatus.job?.cached) // ch3 fetched + pinned
                assertEquals(2, afterStatus.job?.skipped) // ch1+ch2 already in L2, newly pinned
                assertEquals(0, afterStatus.job?.failed)
                assertEquals(3, chapterFetchCount.get()) // ch1+ch2 were not re-fetched
                assertTrue(services.chapterCache.isPinned(tocKey, "u:${alice.user.id}"))
                assertTrue(services.chapterCache.isPinned(ch1Key, "u:${alice.user.id}"))
                assertTrue(services.chapterCache.isPinned(ch2Key, "u:${alice.user.id}"))
                assertTrue(services.chapterCache.isPinned(ch3Key, "u:${alice.user.id}"))

                // ALL_UNCACHED (case-insensitive) skips ch1..ch3, fails SSRF ch4 cleanly, and cancels blocked ch5.
                blockChapter5.set(true)
                val startAll = client.post("/api/books/$bookId/cache") {
                    header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                    contentType(ContentType.Application.Json)
                    setBody("""{"startIndex":0,"mode":"all_uncached"}""")
                }
                assertEquals(HttpStatusCode.Accepted, startAll.status, startAll.bodyAsText())
                assertTrue(gateEntered.await(5, TimeUnit.SECONDS), "Expected chapter 5 fetch to start")

                // Starting a second job while running returns 409 Conflict.
                assertEquals(
                    HttpStatusCode.Conflict,
                    client.post("/api/books/$bookId/cache") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"startIndex":0,"mode":"AFTER","count":1}""")
                    }.status,
                )

                val cancelledResp = client.post("/api/books/$bookId/cache/cancel") {
                    header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                }
                assertEquals(HttpStatusCode.OK, cancelledResp.status, cancelledResp.bodyAsText())
                val cancelledJob = json.decodeFromString<BookCacheJobStatusDto>(cancelledResp.bodyAsText())
                assertTrue(cancelledJob.cancelled)
                assertFalse(cancelledJob.running)
                gateRelease.countDown()
                assertTrue(gateExited.await(5, TimeUnit.SECONDS), "Expected cancelled chapter 5 fetch to exit")
                delay(50L)

                // Re-run ALL_UNCACHED without blocking chapter 5 -> ch1..ch3 skipped, ch4 SSRF failed, ch5 cached.
                blockChapter5.set(false)
                val startAllRetry = client.post("/api/books/$bookId/cache") {
                    header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                    contentType(ContentType.Application.Json)
                    setBody("""{"startIndex":0,"mode":"ALL_UNCACHED"}""")
                }
                assertEquals(HttpStatusCode.Accepted, startAllRetry.status, startAllRetry.bodyAsText())
                val finalStatus = awaitJobFinished(alice.token, bookId)
                assertEquals(5, finalStatus.totalCount)
                assertEquals(4, finalStatus.cachedCount)
                assertEquals(4, finalStatus.pinnedCount)
                assertEquals(3, finalStatus.job?.skipped)
                assertEquals(1, finalStatus.job?.cached)
                assertEquals(1, finalStatus.job?.failed)

                // DELETE unpins TOC + 4 pinned chapters = 5.
                val clearResp = json.decodeFromString<ClearBookCacheResponse>(
                    client.delete("/api/books/$bookId/cache") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertEquals(5, clearResp.unpinnedCount)
                assertFalse(services.chapterCache.isPinned(tocKey, "u:${alice.user.id}"))
                assertFalse(services.chapterCache.isPinned(ch1Key, "u:${alice.user.id}"))

                val afterClear = json.decodeFromString<BookCacheStatusResponse>(
                    client.get("/api/books/$bookId/cache/status") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertEquals(0, afterClear.pinnedCount)
                assertEquals(4, afterClear.cachedCount) // .zst stays as unpinned L2 cache
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `multi-user pin isolation and disabled-source offline reads work cleanly`() {
        val tempDir = Files.createTempDirectory("or-p11-isolation-offline")
        try {
            val fetcher = object : HttpFetcher {
                override fun fetch(request: HttpRequestSpec): HttpResponseData {
                    val url = request.url
                    return when {
                        url == "https://pub.example/book/1" -> htmlResponse(
                            url,
                            """<html><body><h1>共享之书</h1><span class="author">作者</span><a class="toc" href="https://pub.example/book/1/toc">目录</a></body></html>""",
                        )
                        url == "https://pub.example/book/1/toc" -> htmlResponse(
                            url,
                            """
                            <html><body>
                              <a class="toc-item" href="https://pub.example/ch/1">第1章 离线可读</a>
                              <a class="toc-item" href="https://pub.example/ch/2">第2章 未缓存</a>
                            </body></html>
                            """.trimIndent(),
                        )
                        url == "https://pub.example/ch/1" -> htmlResponse(
                            url,
                            """<html><body><h2>第1章 离线可读</h2><div id="content">$sampleChapterBody</div></body></html>""",
                        )
                        url == "https://pub.example/ch/2" -> htmlResponse(
                            url,
                            """<html><body><h2>第2章 未缓存</h2><div id="content">第二章内容。</div></body></html>""",
                        )
                        url == "https://priv.example/book/1" -> htmlResponse(
                            url,
                            """<html><body><h1>私有之书</h1><span class="author">作者</span><a class="toc" href="https://priv.example/book/1/toc">目录</a></body></html>""",
                        )
                        url == "https://priv.example/book/1/toc" -> htmlResponse(
                            url,
                            """<html><body><a class="toc-item" href="https://priv.example/ch/1">第1章</a></body></html>""",
                        )
                        url == "https://priv.example/ch/1" -> htmlResponse(
                            url,
                            """<html><body><h2>第1章</h2><div id="content">$sampleChapterBody</div></body></html>""",
                        )
                        else -> error("Unexpected URL: $url")
                    }
                }
            }
            val config = testConfig(tempDir)
            val services = AppServices(config = config, httpFetcherOverride = fetcher)

            testApplication {
                application { onlineReaderModule(config, servicesOverride = services) }

                val (admin, alice, bob) = bootstrapUsers()
                val pubSource = createSource(admin.token, "PUBLIC", "PubSrc", "https://pub.example")
                val bobPrivSource = createSource(bob.token, "PRIVATE", "BobPrivSrc", "https://priv.example")

                val alicePubShelf = addBook(alice.token, pubSource.id, "https://pub.example/book/1", "共享之书")
                val bobPubShelf = addBook(bob.token, pubSource.id, "https://pub.example/book/1", "共享之书")
                assertEquals(alicePubShelf.bookId, bobPubShelf.bookId)
                val sharedBookId = alicePubShelf.bookId

                val bobPrivShelf = addBook(bob.token, bobPrivSource.id, "https://priv.example/book/1", "私有之书")
                val bobPrivBookId = bobPrivShelf.bookId

                // Alice cannot read, start, cancel, or delete Bob's PRIVATE book cache.
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.get("/api/books/$bobPrivBookId/cache/status") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.post("/api/books/$bobPrivBookId/cache") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"startIndex":0,"mode":"AFTER","count":1}""")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.post("/api/books/$bobPrivBookId/cache/cancel") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.delete("/api/books/$bobPrivBookId/cache") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                    }.status,
                )

                // Both Alice and Bob cache & pin chapter 0 (第1章) on the shared PUBLIC book.
                assertEquals(
                    HttpStatusCode.Accepted,
                    client.post("/api/books/$sharedBookId/cache") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"startIndex":0,"mode":"AFTER","count":1}""")
                    }.status,
                )
                awaitJobFinished(alice.token, sharedBookId)

                assertEquals(
                    HttpStatusCode.Accepted,
                    client.post("/api/books/$sharedBookId/cache") {
                        header(HttpHeaders.Authorization, "Bearer ${bob.token}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"startIndex":0,"mode":"AFTER","count":1}""")
                    }.status,
                )
                val bobStatusBefore = awaitJobFinished(bob.token, sharedBookId)
                assertEquals(1, bobStatusBefore.pinnedCount)
                assertEquals(1, bobStatusBefore.job?.skipped) // reused L2 entry without refetching

                val pubSourceHash = transaction(services.dbHandle.database) {
                    BookSourcesTable.selectAll()
                        .where { BookSourcesTable.id eq pubSource.id }
                        .first()[BookSourcesTable.sourceHash]
                }
                val tocKey = ChapterCacheKey.tocKey(
                    CacheScope.PUBLIC,
                    "${pubSource.id}:${pubSourceHash.take(12)}",
                    "https://pub.example/book/1",
                )
                val ch1Key = ChapterCacheKey.chapterKey(
                    CacheScope.PUBLIC,
                    "${pubSource.id}:${pubSourceHash.take(12)}",
                    "https://pub.example/book/1",
                    "https://pub.example/ch/1",
                )

                // Alice clears her pins on the shared PUBLIC book -> Bob's pins and .zst remain intact!
                val aliceClear = json.decodeFromString<ClearBookCacheResponse>(
                    client.delete("/api/books/$sharedBookId/cache") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertEquals(2, aliceClear.unpinnedCount) // TOC + ch1
                assertFalse(services.chapterCache.isPinned(tocKey, "u:${alice.user.id}"))
                assertFalse(services.chapterCache.isPinned(ch1Key, "u:${alice.user.id}"))
                assertTrue(services.chapterCache.isPinned(tocKey, "u:${bob.user.id}"))
                assertTrue(services.chapterCache.isPinned(ch1Key, "u:${bob.user.id}"))
                assertTrue(services.chapterCache.hasChapter(ch1Key))

                // Disable the PUBLIC source.
                assertEquals(
                    HttpStatusCode.OK,
                    client.patch("/api/sources/${pubSource.id}") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"enabled":false}""")
                    }.status,
                )

                // Cached/pinned TOC and chapter 0 still return 200.
                val chaptersResp = client.get("/api/books/$sharedBookId/chapters") {
                    header(HttpHeaders.Authorization, "Bearer ${bob.token}")
                }
                assertEquals(HttpStatusCode.OK, chaptersResp.status, chaptersResp.bodyAsText())
                val chapters = json.decodeFromString<List<ChapterMetaDto>>(chaptersResp.bodyAsText())
                assertEquals(2, chapters.size)

                val ch1Resp = client.get("/api/books/$sharedBookId/chapters/0") {
                    header(HttpHeaders.Authorization, "Bearer ${bob.token}")
                }
                assertEquals(HttpStatusCode.OK, ch1Resp.status, ch1Resp.bodyAsText())
                val ch1 = json.decodeFromString<ChapterContentDto>(ch1Resp.bodyAsText())
                assertTrue(ch1.cached)
                assertTrue(ch1.content.contains("夜色沿着窗台缓缓落下"))

                // Uncached chapter 1 returns 400 Book source is disabled.
                val ch2Resp = client.get("/api/books/$sharedBookId/chapters/1") {
                    header(HttpHeaders.Authorization, "Bearer ${bob.token}")
                }
                assertEquals(HttpStatusCode.BadRequest, ch2Resp.status, ch2Resp.bodyAsText())
                assertTrue(ch2Resp.bodyAsText().contains("Book source is disabled"))

                // Status poll still works with disabled source.
                val bobStatusDisabled = json.decodeFromString<BookCacheStatusResponse>(
                    client.get("/api/books/$sharedBookId/cache/status") {
                        header(HttpHeaders.Authorization, "Bearer ${bob.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertEquals(1, bobStatusDisabled.cachedCount)
                assertEquals(1, bobStatusDisabled.pinnedCount)
                assertEquals(2, bobStatusDisabled.totalCount)

                // Starting a new cache job on a disabled source returns 400.
                val startDisabled = client.post("/api/books/$sharedBookId/cache") {
                    header(HttpHeaders.Authorization, "Bearer ${bob.token}")
                    contentType(ContentType.Application.Json)
                    setBody("""{"startIndex":0,"mode":"ALL_UNCACHED"}""")
                }
                assertEquals(HttpStatusCode.BadRequest, startDisabled.status, startDisabled.bodyAsText())
                assertTrue(startDisabled.bodyAsText().contains("Book source is disabled"))

                // DELETE still succeeds on a disabled source.
                val bobClear = json.decodeFromString<ClearBookCacheResponse>(
                    client.delete("/api/books/$sharedBookId/cache") {
                        header(HttpHeaders.Authorization, "Bearer ${bob.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertEquals(2, bobClear.unpinnedCount)
                assertFalse(services.chapterCache.isPinned(tocKey))
                assertFalse(services.chapterCache.isPinned(ch1Key))
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    private fun bookSourceJsonWithRate(name: String, baseUrl: String, concurrentRate: String?): String {
        val rateLine = if (concurrentRate != null) """"concurrentRate": "$concurrentRate",""" else ""
        return """
        {
          "bookSourceName": "$name",
          "bookSourceUrl": "$baseUrl",
          "bookSourceGroup": "p12",
          "enabled": true,
          $rateLine
          "searchUrl": "$baseUrl/search?q={{key}}",
          "ruleBookInfo": {
            "name": "h1@text",
            "author": ".author@text",
            "intro": ".intro@text",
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
    }

    @Test
    fun `cache start JSON exposes P12 fields and RETRY_FAILED validates and retries only requested readable chapters`() {
        val tempDir = Files.createTempDirectory("or-p12-retry-failed")
        try {
            val failCh2 = AtomicBoolean(true)
            val fetchedUrls = java.util.concurrent.CopyOnWriteArrayList<String>()

            val fetcher = object : HttpFetcher {
                override fun fetch(request: HttpRequestSpec): HttpResponseData {
                    val url = request.url
                    return when {
                        url == "https://retry.example/book/1" -> htmlResponse(
                            url,
                            """<html><body><h1>重试之书</h1><span class="author">作者B</span><a class="toc" href="https://retry.example/book/1/toc">目录</a></body></html>""",
                        )
                        url == "https://retry.example/book/1/toc" -> htmlResponse(
                            url,
                            """
                            <html><body>
                              <a class="toc-item" href="">卷一</a>
                              <a class="toc-item" href="https://retry.example/ch/1">第1章</a>
                              <a class="toc-item" href="https://retry.example/ch/2">第2章</a>
                              <a class="toc-item" href="https://retry.example/ch/3">第3章</a>
                            </body></html>
                            """.trimIndent(),
                        )
                        url.startsWith("https://retry.example/ch/") -> {
                            fetchedUrls.add(url)
                            val num = url.substringAfterLast('/')
                            if (num == "2" && failCh2.get()) {
                                throw SsrfBlockedException("Simulated transient block")
                            }
                            htmlResponse(
                                url,
                                """<html><body><h2>第${num}章</h2><div id="content">$sampleChapterBody ($num)</div></body></html>""",
                            )
                        }
                        else -> error("Unexpected URL: $url")
                    }
                }
            }
            val config = testConfig(tempDir)
            val services = AppServices(config = config, httpFetcherOverride = fetcher)

            testApplication {
                application { onlineReaderModule(config, servicesOverride = services) }

                val (admin, alice, _) = bootstrapUsers()
                val source = createSource(admin.token, "PUBLIC", "RetrySrc", "https://retry.example")
                val shelf = addBook(alice.token, source.id, "https://retry.example/book/1", "重试之书")
                val bookId = shelf.bookId

                // RETRY_FAILED rejects missing or empty chapterIndices with 400 before crawling.
                assertEquals(
                    HttpStatusCode.BadRequest,
                    client.post("/api/books/$bookId/cache") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"startIndex":0,"mode":"RETRY_FAILED"}""")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.BadRequest,
                    client.post("/api/books/$bookId/cache") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"startIndex":0,"mode":"RETRY_FAILED","chapterIndices":[]}""")
                    }.status,
                )

                // Start AFTER (index 1, count 2 -> ch1 ok, ch2 fails) and verify raw JSON includes P12 fields.
                val startResp = client.post("/api/books/$bookId/cache") {
                    header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                    contentType(ContentType.Application.Json)
                    setBody("""{"startIndex":1,"mode":"AFTER","count":2}""")
                }
                assertEquals(HttpStatusCode.Accepted, startResp.status, startResp.bodyAsText())
                val rawJsonObj = json.parseToJsonElement(startResp.bodyAsText()).jsonObject
                assertTrue(rawJsonObj.containsKey("currentConcurrency"))
                assertTrue(rawJsonObj.containsKey("rateLimited"))
                assertTrue(rawJsonObj.containsKey("cooldownRemainingMs"))
                assertTrue(rawJsonObj.containsKey("failedIndices"))

                val firstStatus = awaitJobFinished(alice.token, bookId)
                assertEquals(1, firstStatus.job?.cached)
                assertEquals(1, firstStatus.job?.failed)
                assertEquals(listOf(2), firstStatus.job?.failedIndices)

                // Disable source and confirm single-write pinned ch1 still reads 200 offline.
                assertEquals(
                    HttpStatusCode.OK,
                    client.patch("/api/sources/${source.id}") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"enabled":false}""")
                    }.status,
                )
                val offlineResp = client.get("/api/books/$bookId/chapters/1") {
                    header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                }
                assertEquals(HttpStatusCode.OK, offlineResp.status, offlineResp.bodyAsText())
                val offlineChapter = json.decodeFromString<ChapterContentDto>(offlineResp.bodyAsText())
                assertTrue(offlineChapter.cached)
                assertTrue(offlineChapter.content.contains("(1)"))

                // Re-enable source and retry with duplicates, volume index (0), and out-of-bounds (999).
                assertEquals(
                    HttpStatusCode.OK,
                    client.patch("/api/sources/${source.id}") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"enabled":true}""")
                    }.status,
                )
                fetchedUrls.clear()
                failCh2.set(false)
                val retryResp = client.post("/api/books/$bookId/cache") {
                    header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                    contentType(ContentType.Application.Json)
                    setBody("""{"startIndex":0,"mode":"retry_failed","chapterIndices":[0,2,999,2,-1]}""")
                }
                assertEquals(HttpStatusCode.Accepted, retryResp.status, retryResp.bodyAsText())
                val startedRetry = json.decodeFromString<BookCacheJobStatusDto>(retryResp.bodyAsText())
                assertEquals(1, startedRetry.total)

                val retryStatus = awaitJobFinished(alice.token, bookId)
                assertEquals(1, retryStatus.job?.cached)
                assertEquals(0, retryStatus.job?.skipped)
                assertEquals(0, retryStatus.job?.failed)
                assertTrue(retryStatus.job?.failedIndices.orEmpty().isEmpty())
                // Only chapter 2 was fetched; chapter 3 was never touched.
                assertEquals(listOf("https://retry.example/ch/2"), fetchedUrls.toList())
                assertEquals(2, retryStatus.pinnedCount)
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `real CrawlerHttpFetcher enforces 429 Retry-After cooldown, single HTTP hit, and SourceRateLimitContext override`() {
        val tempDir = Files.createTempDirectory("or-p12-crawler-429")
        val hitsByPath = java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>()
        val first429Path = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val first429Gate = CountDownLatch(1)
        val rateLimiter = HostRateLimiter(
            minIntervalMs = 10L,
            maxPerHostConcurrency = 4,
            initialAdaptiveConcurrency = 2,
        )
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        val baseUrl = "http://127.0.0.1:$port"

        fun sendResponse(
            exchange: com.sun.net.httpserver.HttpExchange,
            status: Int,
            body: String,
            extraHeaders: Map<String, String> = emptyMap(),
        ) {
            val bytes = body.toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            extraHeaders.forEach { (k, v) -> exchange.responseHeaders.add(k, v) }
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }

        server.createContext("/book/1") { ex ->
            sendResponse(
                ex,
                200,
                """<html><body><h1>限流测试</h1><span class="author">测试</span><a class="toc" href="$baseUrl/book/1/toc">目录</a></body></html>""",
            )
        }
        server.createContext("/book/1/toc") { ex ->
            sendResponse(
                ex,
                200,
                """
                <html><body>
                  <a class="toc-item" href="$baseUrl/ch/1">第1章</a>
                  <a class="toc-item" href="$baseUrl/ch/2">第2章</a>
                  <a class="toc-item" href="$baseUrl/ch/3">第3章</a>
                </body></html>
                """.trimIndent(),
            )
        }
        server.createContext("/ch/") { ex ->
            val path = ex.requestURI.path
            hitsByPath.computeIfAbsent(path) { AtomicInteger(0) }.incrementAndGet()
            if (first429Path.compareAndSet(null, path)) {
                sendResponse(ex, 429, "Too Many Requests", mapOf("Retry-After" to "5"))
                first429Gate.countDown()
            } else {
                val num = path.substringAfterLast('/')
                sendResponse(ex, 200, """<html><body><h2>第${num}章</h2><div id="content">$sampleChapterBody</div></body></html>""")
            }
        }
        server.createContext("/pace") { ex ->
            sendResponse(ex, 200, "ok")
        }
        server.start()

        try {
            val config = testConfig(tempDir).copy(allowPrivateHosts = true)
            val services = AppServices(config = config, rateLimiterOverride = rateLimiter)

            // Verify SourceRateLimitContext flows across withContext into CrawlerHttpFetcher.
            val elapsedPaceMs = runBlocking {
                withContext(SourceRateLimitContext(minIntervalMs = 150L, burstCapacity = 1)) {
                    val startNs = System.nanoTime()
                    assertEquals(200, services.httpFetcher.fetch(HttpRequestSpec(url = "$baseUrl/pace")).statusCode)
                    assertEquals(200, services.httpFetcher.fetch(HttpRequestSpec(url = "$baseUrl/pace")).statusCode)
                    (System.nanoTime() - startNs) / 1_000_000L
                }
            }
            assertTrue(
                elapsedPaceMs >= 120L,
                "Expected SourceRateLimitContext minIntervalMs=150 to pace back-to-back requests, got ${elapsedPaceMs}ms",
            )

            testApplication {
                application { onlineReaderModule(config, servicesOverride = services) }

                val (admin, alice, _) = bootstrapUsers()
                val sourceResp = client.post("/api/sources") {
                    header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            CreateSourceRequest(
                                scope = "PUBLIC",
                                name = "RateSrc",
                                sourceUrl = baseUrl,
                                groupName = "p12",
                                rawJson = bookSourceJsonWithRate("RateSrc", baseUrl, "2/200"),
                                enabled = true,
                            ),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.Created, sourceResp.status, sourceResp.bodyAsText())
                val source = json.decodeFromString<BookSourceDto>(sourceResp.bodyAsText())
                val shelf = addBook(alice.token, source.id, "$baseUrl/book/1", "限流测试")
                val bookId = shelf.bookId

                // Start caching 3 chapters: whichever chapter hits first returns 429 Retry-After: 5,
                // guaranteeing the remaining chapters wait inside HostRateLimiter cooldown.
                val startResp = client.post("/api/books/$bookId/cache") {
                    header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                    contentType(ContentType.Application.Json)
                    setBody("""{"startIndex":0,"mode":"AFTER","count":3}""")
                }
                assertEquals(HttpStatusCode.Accepted, startResp.status, startResp.bodyAsText())
                assertTrue(first429Gate.await(5, TimeUnit.SECONDS), "Expected first chapter fetch to receive 429")

                // Wait briefly for the 429 to be recorded in HostRateLimiter.
                var observedRateLimit = false
                repeat(40) {
                    if (services.rateLimiter.throttleSnapshot("127.0.0.1").rateLimitHits >= 1L) {
                        observedRateLimit = true
                        return@repeat
                    }
                    delay(25L)
                }
                assertTrue(observedRateLimit, "Expected HostRateLimiter to record 429 rate-limit hit")
                delay(150L) // Confirm no rapid retry fires for the rate-limited chapter.
                val limitedPath = first429Path.get()
                assertTrue(limitedPath != null)
                assertEquals(1, hitsByPath[limitedPath]?.get(), "Expected zero rapid retries on HTTP 429 for $limitedPath")
                assertEquals(1, services.rateLimiter.recommendedConcurrency("127.0.0.1"))

                val snap = services.rateLimiter.throttleSnapshot("127.0.0.1")
                assertTrue(snap.cooldownRemainingMs > 0L)
                assertEquals(1L, snap.rateLimitHits)

                val statusResp = client.get("/api/books/$bookId/cache/status") {
                    header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                }
                assertEquals(HttpStatusCode.OK, statusResp.status, statusResp.bodyAsText())
                val liveStatus = json.decodeFromString<BookCacheStatusResponse>(statusResp.bodyAsText())
                val liveJob = liveStatus.job
                assertTrue(
                    liveJob != null && liveJob.running,
                    "Expected cache job to remain running during cooldown; status=$liveStatus, snap=$snap, hits=$hitsByPath",
                )
                assertEquals(1, liveJob.currentConcurrency)
                assertTrue(liveJob.rateLimited, "Expected rateLimited=true while cooldown is active")
                assertTrue(liveJob.cooldownRemainingMs > 0L, "Expected cooldownRemainingMs > 0 while cooldown is active")

                // Cancel job cleanly while remaining chapters wait out the cooldown.
                assertEquals(
                    HttpStatusCode.OK,
                    client.post("/api/books/$bookId/cache/cancel") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                    }.status,
                )
            }
        } finally {
            server.stop(0)
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `ALL_UNCACHED wraps around from startIndex in ascending order`() {
        val cases = listOf(
            2 to listOf(2, 3, 4, 0, 1),
            0 to listOf(0, 1, 2, 3, 4),
            5 to listOf(0, 1, 2, 3, 4),
            99 to listOf(0, 1, 2, 3, 4),
        )

        for ((startIndex, expectedOrder) in cases) {
            val tempDir = Files.createTempDirectory("or-p13-wrap-$startIndex")
            try {
                val fetchedIndices = java.util.concurrent.CopyOnWriteArrayList<Int>()
                val fetcher = object : HttpFetcher {
                    override fun fetch(request: HttpRequestSpec): HttpResponseData {
                        val url = request.url
                        return when {
                            url == "https://wrap.example/book/1" -> htmlResponse(
                                url,
                                """<html><body><h1>环绕缓存</h1><span class="author">作者C</span><a class="toc" href="https://wrap.example/book/1/toc">目录</a></body></html>""",
                            )
                            url == "https://wrap.example/book/1/toc" -> htmlResponse(
                                url,
                                """
                                <html><body>
                                  <a class="toc-item" href="https://wrap.example/ch/0">第0章</a>
                                  <a class="toc-item" href="https://wrap.example/ch/1">第1章</a>
                                  <a class="toc-item" href="https://wrap.example/ch/2">第2章</a>
                                  <a class="toc-item" href="https://wrap.example/ch/3">第3章</a>
                                  <a class="toc-item" href="https://wrap.example/ch/4">第4章</a>
                                </body></html>
                                """.trimIndent(),
                            )
                            url.startsWith("https://wrap.example/ch/") -> {
                                val idx = url.substringAfterLast('/').toInt()
                                fetchedIndices.add(idx)
                                htmlResponse(
                                    url,
                                    """<html><body><h2>第${idx}章</h2><div id="content">$sampleChapterBody ($idx)</div></body></html>""",
                                )
                            }
                            else -> error("Unexpected URL: $url")
                        }
                    }
                }
                val config = testConfig(tempDir)
                val sequentialRateLimiter = HostRateLimiter(
                    minIntervalMs = 0L,
                    maxPerHostConcurrency = 1,
                    initialAdaptiveConcurrency = 1,
                )
                val services = AppServices(
                    config = config,
                    httpFetcherOverride = fetcher,
                    rateLimiterOverride = sequentialRateLimiter,
                )

                testApplication {
                    application { onlineReaderModule(config, servicesOverride = services) }

                    val (admin, alice, _) = bootstrapUsers()
                    val source = createSource(admin.token, "PUBLIC", "WrapSrc", "https://wrap.example")
                    val shelf = addBook(alice.token, source.id, "https://wrap.example/book/1", "环绕缓存")
                    val bookId = shelf.bookId

                    val startResp = client.post("/api/books/$bookId/cache") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"startIndex":$startIndex,"mode":"ALL_UNCACHED"}""")
                    }
                    assertEquals(HttpStatusCode.Accepted, startResp.status, startResp.bodyAsText())
                    val startedJob = json.decodeFromString<BookCacheJobStatusDto>(startResp.bodyAsText())
                    assertEquals(5, startedJob.total)

                    val status = awaitJobFinished(alice.token, bookId)
                    assertEquals(5, status.totalCount, "status=$status fetched=$fetchedIndices")
                    assertEquals(5, status.cachedCount, "status=$status fetched=$fetchedIndices")
                    assertEquals(5, status.pinnedCount, "status=$status fetched=$fetchedIndices")
                    assertEquals(5, status.job?.cached, "status=$status fetched=$fetchedIndices")
                    assertEquals(0, status.job?.skipped, "status=$status fetched=$fetchedIndices")
                    assertEquals(0, status.job?.failed, "status=$status fetched=$fetchedIndices")
                    assertEquals(
                        expectedOrder,
                        fetchedIndices.toList(),
                        "Unexpected ALL_UNCACHED fetch order for startIndex=$startIndex",
                    )
                }
            } finally {
                tempDir.toFile().deleteRecursively()
            }
        }
    }

    @Test
    fun `default AppConfig sets serial cache concurrency 1 and clamps env overrides`() {
        val directDefault = AppConfig(authSecret = authSecret)
        assertEquals(1, directDefault.cacheJobMaxConcurrency)
        assertEquals(500L, directDefault.cacheJobMinIntervalMs)
        assertEquals(24, directDefault.searchMaxConcurrency)

        val envDefault = AppConfig.fromEnv(mapOf("AUTH_SECRET" to authSecret))
        assertEquals(1, envDefault.cacheJobMaxConcurrency)
        assertEquals(500L, envDefault.cacheJobMinIntervalMs)
        assertEquals(24, envDefault.searchMaxConcurrency)

        val concurrencyCases = listOf(
            "0" to 1,
            "-5" to 1,
            "1" to 1,
            "2" to 2,
            " 3 " to 3,
            "4" to 4,
            "99" to 4,
            "invalid" to 1,
            "" to 1,
        )
        for ((raw, expected) in concurrencyCases) {
            val cfg = AppConfig.fromEnv(
                mapOf(
                    "AUTH_SECRET" to authSecret,
                    "CACHE_JOB_MAX_CONCURRENCY" to raw,
                ),
            )
            assertEquals(expected, cfg.cacheJobMaxConcurrency, "CACHE_JOB_MAX_CONCURRENCY='$raw'")
        }

        val intervalCases = listOf(
            "-1" to 0L,
            "0" to 0L,
            "750" to 750L,
            " 1200 " to 1_200L,
            "99999" to 10_000L,
            "invalid" to 500L,
            "" to 500L,
        )
        for ((raw, expected) in intervalCases) {
            val cfg = AppConfig.fromEnv(
                mapOf(
                    "AUTH_SECRET" to authSecret,
                    "CACHE_JOB_MIN_INTERVAL_MS" to raw,
                ),
            )
            assertEquals(expected, cfg.cacheJobMinIntervalMs, "CACHE_JOB_MIN_INTERVAL_MS='$raw'")
        }
    }

    @Test
    fun `POST cache defaults to currentConcurrency 1 and never executes chapters concurrently`() {
        val tempDir = Files.createTempDirectory("or-p14-serial-default")
        try {
            val inFlight = AtomicInteger(0)
            val maxInFlight = AtomicInteger(0)
            val ch0Entered = CountDownLatch(1)
            val ch0Release = CountDownLatch(1)

            val fetcher = object : HttpFetcher {
                override fun fetch(request: HttpRequestSpec): HttpResponseData {
                    val url = request.url
                    return when {
                        url == "https://serial.example/book/1" -> htmlResponse(
                            url,
                            """<html><body><h1>串行测试</h1><span class="author">作者D</span><a class="toc" href="https://serial.example/book/1/toc">目录</a></body></html>""",
                        )
                        url == "https://serial.example/book/1/toc" -> htmlResponse(
                            url,
                            """
                            <html><body>
                              <a class="toc-item" href="https://serial.example/ch/0">第0章</a>
                              <a class="toc-item" href="https://serial.example/ch/1">第1章</a>
                              <a class="toc-item" href="https://serial.example/ch/2">第2章</a>
                              <a class="toc-item" href="https://serial.example/ch/3">第3章</a>
                            </body></html>
                            """.trimIndent(),
                        )
                        url.startsWith("https://serial.example/ch/") -> {
                            val active = inFlight.incrementAndGet()
                            maxInFlight.accumulateAndGet(active, ::maxOf)
                            try {
                                val idx = url.substringAfterLast('/').toInt()
                                if (idx == 0) {
                                    ch0Entered.countDown()
                                    ch0Release.await(5, TimeUnit.SECONDS)
                                } else {
                                    Thread.sleep(25L)
                                }
                                htmlResponse(
                                    url,
                                    """<html><body><h2>第${idx}章</h2><div id="content">$sampleChapterBody ($idx)</div></body></html>""",
                                )
                            } finally {
                                inFlight.decrementAndGet()
                            }
                        }
                        else -> error("Unexpected URL: $url")
                    }
                }
            }

            val config = testConfig(tempDir)
            val permissiveLimiter = HostRateLimiter(
                minIntervalMs = 0L,
                maxPerHostConcurrency = 4,
                initialAdaptiveConcurrency = 4,
                burstCapacity = 4,
            )
            val services = AppServices(
                config = config,
                httpFetcherOverride = fetcher,
                rateLimiterOverride = permissiveLimiter,
            )

            testApplication {
                application { onlineReaderModule(config, servicesOverride = services) }

                val (admin, alice, _) = bootstrapUsers()
                val source = createSource(admin.token, "PUBLIC", "SerialSrc", "https://serial.example")
                val shelf = addBook(alice.token, source.id, "https://serial.example/book/1", "串行测试")
                val bookId = shelf.bookId

                assertEquals(4, services.rateLimiter.recommendedConcurrency("serial.example"))

                val startResp = client.post("/api/books/$bookId/cache") {
                    header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                    contentType(ContentType.Application.Json)
                    setBody("""{"startIndex":0,"mode":"ALL_UNCACHED"}""")
                }
                assertEquals(HttpStatusCode.Accepted, startResp.status, startResp.bodyAsText())
                val startedJob = json.decodeFromString<BookCacheJobStatusDto>(startResp.bodyAsText())
                assertEquals(1, startedJob.currentConcurrency)

                assertTrue(ch0Entered.await(5, TimeUnit.SECONDS), "Expected chapter 0 fetch to begin")
                val liveStatus = json.decodeFromString<BookCacheStatusResponse>(
                    client.get("/api/books/$bookId/cache/status") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertTrue(liveStatus.job?.running == true)
                assertEquals(1, liveStatus.job.currentConcurrency)
                assertEquals(1, maxInFlight.get())

                ch0Release.countDown()
                val finalStatus = awaitJobFinished(alice.token, bookId)
                assertEquals(4, finalStatus.cachedCount)
                assertEquals(4, finalStatus.pinnedCount)
                assertEquals(1, maxInFlight.get(), "Offline cache must never run > 1 chapter concurrently by default")
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `POST cache preserves cacheJobMinIntervalMs and burst 1 over looser source concurrentRate`() {
        val tempDir = Files.createTempDirectory("or-p14-pacing")
        val hitTimesNs = java.util.concurrent.CopyOnWriteArrayList<Long>()
        val inFlight = AtomicInteger(0)
        val maxInFlight = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        val baseUrl = "http://127.0.0.1:$port"

        fun sendHtml(exchange: com.sun.net.httpserver.HttpExchange, body: String) {
            val bytes = body.toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }

        server.createContext("/book/1") { ex ->
            sendHtml(
                ex,
                """<html><body><h1>节流测试</h1><span class="author">作者E</span><a class="toc" href="$baseUrl/book/1/toc">目录</a></body></html>""",
            )
        }
        server.createContext("/book/1/toc") { ex ->
            sendHtml(
                ex,
                """
                <html><body>
                  <a class="toc-item" href="$baseUrl/ch/1">第1章</a>
                  <a class="toc-item" href="$baseUrl/ch/2">第2章</a>
                </body></html>
                """.trimIndent(),
            )
        }
        server.createContext("/ch/") { ex ->
            val active = inFlight.incrementAndGet()
            maxInFlight.accumulateAndGet(active, ::maxOf)
            try {
                hitTimesNs.add(System.nanoTime())
                val num = ex.requestURI.path.substringAfterLast('/')
                sendHtml(
                    ex,
                    """<html><body><h2>第${num}章</h2><div id="content">$sampleChapterBody ($num)</div></body></html>""",
                )
            } finally {
                inFlight.decrementAndGet()
            }
        }
        server.start()

        try {
            val config = testConfig(tempDir).copy(allowPrivateHosts = true)
            val rateLimiter = HostRateLimiter(
                minIntervalMs = 10L,
                maxPerHostConcurrency = 4,
                initialAdaptiveConcurrency = 4,
                burstCapacity = 2,
            )
            val services = AppServices(config = config, rateLimiterOverride = rateLimiter)

            testApplication {
                application { onlineReaderModule(config, servicesOverride = services) }

                val (admin, alice, _) = bootstrapUsers()
                val sourceResp = client.post("/api/sources") {
                    header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            CreateSourceRequest(
                                scope = "PUBLIC",
                                name = "LooserRateSrc",
                                sourceUrl = baseUrl,
                                groupName = "p14",
                                rawJson = bookSourceJsonWithRate("LooserRateSrc", baseUrl, "2/200"),
                                enabled = true,
                            ),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.Created, sourceResp.status, sourceResp.bodyAsText())
                val source = json.decodeFromString<BookSourceDto>(sourceResp.bodyAsText())
                val shelf = addBook(alice.token, source.id, "$baseUrl/book/1", "节流测试")
                val bookId = shelf.bookId

                val startResp = client.post("/api/books/$bookId/cache") {
                    header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                    contentType(ContentType.Application.Json)
                    setBody("""{"startIndex":0,"mode":"AFTER","count":2}""")
                }
                assertEquals(HttpStatusCode.Accepted, startResp.status, startResp.bodyAsText())
                val startedJob = json.decodeFromString<BookCacheJobStatusDto>(startResp.bodyAsText())
                assertEquals(1, startedJob.currentConcurrency)

                val finalStatus = awaitJobFinished(alice.token, bookId)
                assertEquals(2, finalStatus.cachedCount)
                assertEquals(2, finalStatus.pinnedCount)
                assertEquals(1, maxInFlight.get())
                assertEquals(2, hitTimesNs.size)
                val gapMs = (hitTimesNs[1] - hitTimesNs[0]) / 1_000_000L
                assertTrue(
                    gapMs >= 400L,
                    "Expected default cacheJobMinIntervalMs=500 and burst=1 to pace chapter fetches despite 2/200 source rate, got ${gapMs}ms",
                )
            }
        } finally {
            server.stop(0)
            tempDir.toFile().deleteRecursively()
        }
    }
}
