package com.onlinereader.api

import com.onlinereader.cache.CacheScope
import com.onlinereader.cache.ChapterCacheKey
import com.onlinereader.crawler.SsrfBlockedException
import com.onlinereader.db.BookSourcesTable
import com.onlinereader.db.BooksTable
import com.onlinereader.db.DatabaseConfig
import com.onlinereader.db.DbType
import com.onlinereader.source.http.HttpFetcher
import com.onlinereader.source.http.HttpRequestSpec
import com.onlinereader.source.http.HttpResponseData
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
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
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
}
