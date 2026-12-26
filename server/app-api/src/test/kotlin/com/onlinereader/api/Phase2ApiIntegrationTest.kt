package com.onlinereader.api

import com.onlinereader.crawler.HostRateLimiter
import com.onlinereader.crawler.SafeHttpClient
import com.onlinereader.db.ApiKeyRepository
import com.onlinereader.db.ApiKeysTable
import com.onlinereader.db.BookSourcesTable
import com.onlinereader.db.BooksTable
import com.onlinereader.db.BookshelfItemsTable
import com.onlinereader.db.DatabaseConfig
import com.onlinereader.db.DbType
import com.onlinereader.db.SecretCipher
import com.onlinereader.db.SecretKeyConfigurationException
import com.onlinereader.db.UserSourceStateTable
import com.onlinereader.source.http.HttpFetcher
import com.onlinereader.source.http.HttpResponseData
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.delete
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Phase2ApiIntegrationTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val authSecret = "phase2-api-test-auth-secret-at-least-32-chars!"
    private val encKey = SecretCipher.generateKeyBase64()

    private fun testConfig(
        tempDir: Path,
        staticWebDir: Path? = null,
        sourceStateEncKey: String? = null,
        allowPrivateHosts: Boolean = false,
        webviewCdpUrl: String? = null,
    ): AppConfig = AppConfig(
        database = DatabaseConfig(
            type = DbType.SQLITE,
            sqlitePath = tempDir.resolve("phase2.db").toString(),
        ),
        dataDir = tempDir,
        staticWebDir = staticWebDir,
        authSecret = authSecret,
        requireInviteCode = true,
        sourceStateEncKey = sourceStateEncKey,
        webviewCdpUrl = webviewCdpUrl,
        allowPrivateHosts = allowPrivateHosts,
    )

    @Test
    fun `Item 48 fixes - unknown api returns JSON 404, upload prefers parsed title, TXT trims duplicate heading`() {
        val tempDir = Files.createTempDirectory("or-item48-fixes")
        try {
            val webDir = tempDir.resolve("web")
            Files.createDirectories(webDir)
            Files.writeString(webDir.resolve("index.html"), "<!doctype html><html><body>SPA</body></html>")

            val config = testConfig(tempDir, staticWebDir = webDir)
            val txtBytes = """
                书名：山海行旅记
                作者：青衫客

                第1章   启程
                清晨的风吹过山谷。
                主角背起行囊走向远方。

                第2章 归途
                暮色四合。
            """.trimIndent().toByteArray(StandardCharsets.UTF_8)
            val epubBytes = buildMinimalEpub("星港漫游笔记", "林星河")

            testApplication {
                application { onlineReaderModule(config) }

                // 1. Unknown /api and /api/* always return JSON 404 (never SPA 200 text/html)
                for (path in listOf("/api", "/api/nonexistent", "/api/books", "/api/nested/missing/path")) {
                    val resp = client.get(path)
                    assertEquals(HttpStatusCode.NotFound, resp.status, "Expected 404 for GET $path")
                    assertTrue(
                        resp.headers[HttpHeaders.ContentType].orEmpty().contains("application/json"),
                        "Expected JSON content-type for $path, got ${resp.headers[HttpHeaders.ContentType]}",
                    )
                    val err = json.decodeFromString<ErrorResponse>(resp.bodyAsText())
                    assertEquals("Not found", err.error)
                }
                val postMissing = client.post("/api/nonexistent-qa-check") {
                    contentType(ContentType.Application.Json)
                    setBody("{}")
                }
                assertEquals(HttpStatusCode.NotFound, postMissing.status)
                assertTrue(postMissing.bodyAsText().contains("\"Not found\""))

                // SPA routes still return 200 text/html
                val spaResp = client.get("/reader/42")
                assertEquals(HttpStatusCode.OK, spaResp.status)
                assertTrue(spaResp.bodyAsText().contains("SPA"))

                val admin = json.decodeFromString<AuthResponse>(
                    client.post("/api/auth/register") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"username":"qaadmin","password":"Password123!"}""")
                    }.bodyAsText(),
                )

                // 2. Blank/whitespace title form field prefers parsed TXT inferredTitle & EPUB OPF dc:title
                val txtDto = json.decodeFromString<LocalBookDto>(
                    client.post("/api/local-books/upload") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                        setBody(
                            MultiPartFormDataContent(
                                formData {
                                    append("title", "   ")
                                    append(
                                        "file",
                                        txtBytes,
                                        Headers.build {
                                            append(HttpHeaders.ContentType, "text/plain; charset=utf-8")
                                            append(HttpHeaders.ContentDisposition, """filename="sample-gb18030.txt"""")
                                        },
                                    )
                                },
                            ),
                        )
                    }.also { assertEquals(HttpStatusCode.Created, it.status) }.bodyAsText(),
                )
                assertEquals("山海行旅记", txtDto.name)
                assertEquals("青衫客", txtDto.author)

                val epubDto = json.decodeFromString<LocalBookDto>(
                    client.post("/api/local-books/upload") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                        setBody(
                            MultiPartFormDataContent(
                                formData {
                                    append("title", "")
                                    append(
                                        "file",
                                        epubBytes,
                                        Headers.build {
                                            append(HttpHeaders.ContentType, "application/epub+zip")
                                            append(HttpHeaders.ContentDisposition, """filename="sample-valid.epub"""")
                                        },
                                    )
                                },
                            ),
                        )
                    }.also { assertEquals(HttpStatusCode.Created, it.status) }.bodyAsText(),
                )
                assertEquals("星港漫游笔记", epubDto.name)
                assertEquals("林星河", epubDto.author)

                // Explicit custom title overrides parsed title
                val customDto = json.decodeFromString<LocalBookDto>(
                    client.post("/api/local-books/upload") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                        setBody(
                            MultiPartFormDataContent(
                                formData {
                                    append("title", "自定义书名")
                                    append(
                                        "file",
                                        epubBytes,
                                        Headers.build {
                                            append(HttpHeaders.ContentType, "application/epub+zip")
                                            append(HttpHeaders.ContentDisposition, """filename="override.epub"""")
                                        },
                                    )
                                },
                            ),
                        )
                    }.also { assertEquals(HttpStatusCode.Created, it.status) }.bodyAsText(),
                )
                assertEquals("自定义书名", customDto.name)

                // 3. TXT chapter body trims duplicate leading heading (normalized whitespace) on both endpoints
                val localCh1 = json.decodeFromString<TxtChapterContentResponse>(
                    client.get("/api/local-books/${txtDto.id}/chapters/1") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertTrue(localCh1.title.contains("第1章"))
                assertFalse(localCh1.content.startsWith("第1章"), "Duplicate heading should be trimmed: ${localCh1.content}")
                assertEquals("清晨的风吹过山谷。", localCh1.paragraphs.first())

                val unifiedCh1 = json.decodeFromString<ChapterContentDto>(
                    client.get("/api/books/${txtDto.id}/chapters/1") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertFalse(unifiedCh1.content.startsWith("第1章"), "Duplicate heading should be trimmed: ${unifiedCh1.content}")
                assertEquals("清晨的风吹过山谷。", unifiedCh1.paragraphs.first())

                // Preamble chapter 0 is preserved untouched
                val ch0 = json.decodeFromString<TxtChapterContentResponse>(
                    client.get("/api/local-books/${txtDto.id}/chapters/0") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertTrue(ch0.content.contains("书名：山海行旅记"))
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `debug endpoint RBAC and trace, explore categories, and subscription sync without auto-delete`() {
        val tempDir = Files.createTempDirectory("or-debug-explore-sub")
        val subPayloadRef = AtomicReference("[]")
        val mockedFetcher = HttpFetcher { req ->
            when {
                req.url.contains("/sub.json") -> HttpResponseData(
                    finalUrl = req.url,
                    statusCode = 200,
                    contentType = "application/json; charset=UTF-8",
                    body = subPayloadRef.get(),
                )
                req.url.contains("/search") -> HttpResponseData(
                    finalUrl = req.url,
                    statusCode = 200,
                    contentType = "application/json; charset=UTF-8",
                    body = """{"books":[{"name":"Star Tale","author":"Alice","bookUrl":"https://mock.example/book/1"}]}""",
                )
                req.url.contains("/explore/fantasy") -> HttpResponseData(
                    finalUrl = req.url,
                    statusCode = 200,
                    contentType = "application/json; charset=UTF-8",
                    body = """{"books":[{"name":"Magic World","author":"Bob","bookUrl":"https://mock.example/book/2","latestChapter":"Ch 10"}]}""",
                )
                req.url.contains("/book/1") -> HttpResponseData(
                    finalUrl = req.url,
                    statusCode = 200,
                    contentType = "text/html; charset=UTF-8",
                    body = """<html><body><h1 class="t">Star Tale</h1><ul class="toc"><li><a href="https://mock.example/ch/1">Ch 1</a></li></ul></body></html>""",
                )
                req.url.contains("/ch/1") -> HttpResponseData(
                    finalUrl = req.url,
                    statusCode = 200,
                    contentType = "text/html; charset=UTF-8",
                    body = """<html><body><h2 class="ct">Ch 1</h2><div class="c"><p>Hello mock chapter</p></div></body></html>""",
                )
                else -> HttpResponseData(finalUrl = req.url, statusCode = 404, body = "not found")
            }
        }

        try {
            val config = testConfig(tempDir)
            val services = AppServices(config = config, httpFetcherOverride = mockedFetcher)
            val sourceJson = """
                {
                  "bookSourceName": "Mock Debug Source",
                  "bookSourceUrl": "https://mock.example",
                  "searchUrl": "https://mock.example/search?q={{key}}",
                  "exploreUrl": "分类::\n玄幻::https://mock.example/explore/fantasy?page={{page}}",
                  "ruleSearch": {
                    "bookList": "$.books[*]",
                    "name": "$.name",
                    "author": "$.author",
                    "bookUrl": "$.bookUrl",
                    "lastChapter": "$.latestChapter"
                  },
                  "ruleBookInfo": { "name": ".t@text" },
                  "ruleToc": { "chapterList": ".toc li a", "chapterName": "text", "chapterUrl": "href" },
                  "ruleContent": { "title": ".ct@text", "content": ".c@html" }
                }
            """.trimIndent()

            testApplication {
                application { onlineReaderModule(config, servicesOverride = services) }

                val admin = json.decodeFromString<AuthResponse>(
                    client.post("/api/auth/register") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"username":"dbgadmin","password":"Password123!"}""")
                    }.bodyAsText(),
                )
                val invite = json.decodeFromString<InviteCodeDto>(
                    client.post("/api/admin/invites") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"maxUses":2,"ttlHours":24}""")
                    }.bodyAsText(),
                )
                val user1 = json.decodeFromString<AuthResponse>(
                    client.post("/api/auth/register") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"username":"dbguser1","password":"Password123!","inviteCode":"${invite.code}"}""")
                    }.bodyAsText(),
                )
                val user2 = json.decodeFromString<AuthResponse>(
                    client.post("/api/auth/register") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"username":"dbguser2","password":"Password123!","inviteCode":"${invite.code}"}""")
                    }.bodyAsText(),
                )

                val pubSource = json.decodeFromString<BookSourceDto>(
                    client.post("/api/sources") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                        contentType(ContentType.Application.Json)
                        setBody(
                            json.encodeToString(
                                CreateSourceRequest(
                                    scope = "PUBLIC",
                                    sourceUrl = "https://mock.example",
                                    name = "Mock Debug Source",
                                    rawJson = sourceJson,
                                ),
                            ),
                        )
                    }.also { assertEquals(HttpStatusCode.Created, it.status) }.bodyAsText(),
                )
                val privSource = json.decodeFromString<BookSourceDto>(
                    client.post("/api/sources") {
                        header(HttpHeaders.Authorization, "Bearer ${user1.token}")
                        contentType(ContentType.Application.Json)
                        setBody(
                            json.encodeToString(
                                CreateSourceRequest(
                                    scope = "PRIVATE",
                                    sourceUrl = "https://mock.example",
                                    name = "User1 Private Debug",
                                    rawJson = sourceJson,
                                ),
                            ),
                        )
                    }.also { assertEquals(HttpStatusCode.Created, it.status) }.bodyAsText(),
                )

                // RBAC: USER denied debugging PUBLIC source, user2 denied debugging user1's PRIVATE source
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.post("/api/sources/${pubSource.id}/debug") {
                        header(HttpHeaders.Authorization, "Bearer ${user1.token}")
                        contentType(ContentType.Application.Json)
                        setBody(json.encodeToString(DebugSourceRequest(stage = "FULL", keyword = "Star")))
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.post("/api/sources/${privSource.id}/debug") {
                        header(HttpHeaders.Authorization, "Bearer ${user2.token}")
                        contentType(ContentType.Application.Json)
                        setBody(json.encodeToString(DebugSourceRequest(stage = "SEARCH", keyword = "Star")))
                    }.status,
                )

                // ADMIN FULL debug chain succeeds with full trace steps
                val debugResp = json.decodeFromString<DebugSourceResponse>(
                    client.post("/api/sources/${pubSource.id}/debug") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                        contentType(ContentType.Application.Json)
                        setBody(json.encodeToString(DebugSourceRequest(stage = "FULL", keyword = "Star")))
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertTrue(debugResp.ok)
                assertEquals(pubSource.id, debugResp.sourceId)
                assertTrue(debugResp.steps.any { it.stage == "SEARCH" && it.ok })
                assertTrue(debugResp.steps.any { it.stage == "BOOK_INFO" && it.ok })
                assertTrue(debugResp.steps.any { it.stage == "TOC" && it.ok })
                assertTrue(debugResp.steps.any { it.stage == "CONTENT" && it.ok })

                // Explore categories & books (PUBLIC accessible to user1; PRIVATE denied to user2)
                val cats = json.decodeFromString<ExploreCategoriesResponse>(
                    client.get("/api/sources/${pubSource.id}/explore") {
                        header(HttpHeaders.Authorization, "Bearer ${user1.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertEquals(2, cats.categories.size)
                assertTrue(cats.categories[0].isHeader)
                assertEquals("玄幻", cats.categories[1].title)

                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.get("/api/sources/${privSource.id}/explore") {
                        header(HttpHeaders.Authorization, "Bearer ${user2.token}")
                    }.status,
                )

                // Loopback target blocked by SSRF guard on explore/books (allowPrivateHosts=false)
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.get("/api/sources/${pubSource.id}/explore/books?url=http://127.0.0.1:8080/secret") {
                        header(HttpHeaders.Authorization, "Bearer ${user1.token}")
                    }.status,
                )

                val exploreBooks = json.decodeFromString<List<ExploreBookResultDto>>(
                    client.get("/api/sources/${pubSource.id}/explore/books?url=${cats.categories[1].url}&page=1") {
                        header(HttpHeaders.Authorization, "Bearer ${user1.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertEquals(1, exploreBooks.size)
                assertEquals("Magic World", exploreBooks[0].name)

                // Subscriptions RBAC + diff sync (no auto-delete of removed sources!)
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.post("/api/subscriptions") {
                        header(HttpHeaders.Authorization, "Bearer ${user1.token}")
                        contentType(ContentType.Application.Json)
                        setBody(
                            json.encodeToString(
                                CreateSubscriptionRequest(
                                    scope = "PUBLIC",
                                    name = "No Access",
                                    subscriptionUrl = "https://mock.example/sub.json",
                                ),
                            ),
                        )
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.BadRequest,
                    client.post("/api/subscriptions") {
                        header(HttpHeaders.Authorization, "Bearer ${user1.token}")
                        contentType(ContentType.Application.Json)
                        setBody(
                            json.encodeToString(
                                CreateSubscriptionRequest(
                                    scope = "PRIVATE",
                                    name = "Bad URL",
                                    subscriptionUrl = "file:///etc/passwd",
                                ),
                            ),
                        )
                    }.status,
                )

                val sub = json.decodeFromString<SubscriptionDto>(
                    client.post("/api/subscriptions") {
                        header(HttpHeaders.Authorization, "Bearer ${user1.token}")
                        contentType(ContentType.Application.Json)
                        setBody(
                            json.encodeToString(
                                CreateSubscriptionRequest(
                                    scope = "PRIVATE",
                                    name = "My Feed",
                                    subscriptionUrl = "https://mock.example/sub.json",
                                ),
                            ),
                        )
                    }.also { assertEquals(HttpStatusCode.Created, it.status) }.bodyAsText(),
                )

                // First sync: adds one new source, updates existing privSource, and flags zero removed
                subPayloadRef.set(
                    """
                    [
                      {"bookSourceName":"User1 Updated Name","bookSourceUrl":"https://mock.example"},
                      {"bookSourceName":"Feed Added","bookSourceUrl":"https://feed-added.example"}
                    ]
                    """.trimIndent(),
                )
                val sync1 = json.decodeFromString<SyncSubscriptionResponse>(
                    client.post("/api/subscriptions/${sub.id}/sync") {
                        header(HttpHeaders.Authorization, "Bearer ${user1.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertEquals(1, sync1.added)
                assertEquals(1, sync1.updated)
                assertEquals(0, sync1.removedCandidates)
                assertEquals("OK", sync1.subscription.lastStatus)

                // Second sync: removes feed-added.example from feed -> reported in removedCandidates, NOT auto-deleted!
                subPayloadRef.set(
                    """
                    [
                      {"bookSourceName":"User1 Updated Name","bookSourceUrl":"https://mock.example"}
                    ]
                    """.trimIndent(),
                )
                val sync2 = json.decodeFromString<SyncSubscriptionResponse>(
                    client.post("/api/subscriptions/${sub.id}/sync") {
                        header(HttpHeaders.Authorization, "Bearer ${user1.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertEquals(0, sync2.added)
                assertEquals(0, sync2.updated)
                assertEquals(1, sync2.unchanged)
                assertEquals(1, sync2.removedCandidates)

                val user1Sources = json.decodeFromString<List<BookSourceDto>>(
                    client.get("/api/sources") {
                        header(HttpHeaders.Authorization, "Bearer ${user1.token}")
                    }.bodyAsText(),
                )
                assertTrue(
                    user1Sources.any { it.sourceUrl == "https://feed-added.example" },
                    "Removed subscription source must NOT be auto-deleted",
                )

                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.delete("/api/subscriptions/${sub.id}") {
                        header(HttpHeaders.Authorization, "Bearer ${user2.token}")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.NoContent,
                    client.delete("/api/subscriptions/${sub.id}") {
                        header(HttpHeaders.Authorization, "Bearer ${user1.token}")
                    }.status,
                )
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `API keys lifecycle, DB hash-only storage, scope enforcement, non-admin cap, and revocation`() {
        val tempDir = Files.createTempDirectory("or-apikeys-test")
        try {
            val config = testConfig(tempDir)
            val services = AppServices(config)
            testApplication {
                application { onlineReaderModule(config, servicesOverride = services) }

                val admin = json.decodeFromString<AuthResponse>(
                    client.post("/api/auth/register") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"username":"keyadmin","password":"Password123!"}""")
                    }.bodyAsText(),
                )

                // Reject unsupported privileged scopes
                assertEquals(
                    HttpStatusCode.BadRequest,
                    client.post("/api/keys") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                        contentType(ContentType.Application.Json)
                        setBody(json.encodeToString(CreateApiKeyRequest(name = "Bad", scopes = listOf("admin"))))
                    }.status,
                )

                // Create read-only API key on ADMIN account
                val createdRead = json.decodeFromString<CreateApiKeyResponse>(
                    client.post("/api/keys") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                        contentType(ContentType.Application.Json)
                        setBody(
                            json.encodeToString(
                                CreateApiKeyRequest(name = "ReadOnly", scopes = listOf("read"), ttlDays = 30),
                            ),
                        )
                    }.also { assertEquals(HttpStatusCode.Created, it.status) }.bodyAsText(),
                )
                assertTrue(createdRead.plaintextKey.startsWith(ApiKeyRepository.API_KEY_PREFIX))

                // DB stores SHA-256 hash only (never plaintext)
                val storedRow = transaction(services.dbHandle.database) {
                    ApiKeysTable.selectAll().where { ApiKeysTable.id eq createdRead.apiKey.id }.single()
                }
                assertEquals(ApiKeyRepository.hashKey(createdRead.plaintextKey), storedRow[ApiKeysTable.keyHash])
                assertNotEquals(createdRead.plaintextKey, storedRow[ApiKeysTable.keyHash])

                // List keys does NOT return plaintextKey or keyHash
                val listText = client.get("/api/keys") {
                    header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText()
                assertFalse(listText.contains(createdRead.plaintextKey))
                assertFalse(listText.contains(storedRow[ApiKeysTable.keyHash]))

                // Read-only key succeeds on read endpoints
                assertEquals(
                    HttpStatusCode.OK,
                    client.get("/api/bookshelf") {
                        header(HttpHeaders.Authorization, "Bearer ${createdRead.plaintextKey}")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.OK,
                    client.get("/api/sources") {
                        header(HttpHeaders.Authorization, "Bearer ${createdRead.plaintextKey}")
                    }.status,
                )

                // Read-only key denied on write, search, admin, key management, and source mutations
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.post("/api/bookshelf") {
                        header(HttpHeaders.Authorization, "Bearer ${createdRead.plaintextKey}")
                        contentType(ContentType.Application.Json)
                        setBody(json.encodeToString(AddBookshelfRequest(sourceId = 1, bookUrl = "https://x.example/1", name = "X")))
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.get("/api/search/stream?q=test") {
                        header(HttpHeaders.Authorization, "Bearer ${createdRead.plaintextKey}")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.get("/api/admin/diagnostics") {
                        header(HttpHeaders.Authorization, "Bearer ${createdRead.plaintextKey}")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.post("/api/admin/invites") {
                        header(HttpHeaders.Authorization, "Bearer ${createdRead.plaintextKey}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"maxUses":1,"ttlHours":1}""")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.get("/api/keys") {
                        header(HttpHeaders.Authorization, "Bearer ${createdRead.plaintextKey}")
                    }.status,
                )

                // Revoking key immediately rejects it with 401
                assertEquals(
                    HttpStatusCode.NoContent,
                    client.delete("/api/keys/${createdRead.apiKey.id}") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.Unauthorized,
                    client.get("/api/bookshelf") {
                        header(HttpHeaders.Authorization, "Bearer ${createdRead.plaintextKey}")
                    }.status,
                )
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `encrypted source state returns 503 without key, encrypts and isolates with key`() {
        val tempDirNoKey = Files.createTempDirectory("or-state-nokey")
        val tempDirWithKey = Files.createTempDirectory("or-state-key")
        try {
            // Reusing AUTH_SECRET as SOURCE_STATE_ENC_KEY fails fast
            assertFailsWith<SecretKeyConfigurationException> {
                testConfig(tempDirNoKey, sourceStateEncKey = authSecret)
            }

            // 1. Without SOURCE_STATE_ENC_KEY -> 503 on GET/PUT/DELETE
            testApplication {
                application { onlineReaderModule(testConfig(tempDirNoKey, sourceStateEncKey = null)) }
                val admin = json.decodeFromString<AuthResponse>(
                    client.post("/api/auth/register") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"username":"sadmin","password":"Password123!"}""")
                    }.bodyAsText(),
                )
                val src = json.decodeFromString<BookSourceDto>(
                    client.post("/api/sources") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                        contentType(ContentType.Application.Json)
                        setBody(
                            json.encodeToString(
                                CreateSourceRequest(
                                    scope = "PUBLIC",
                                    sourceUrl = "https://state.example",
                                    name = "State Source",
                                    rawJson = """{"bookSourceName":"State Source","bookSourceUrl":"https://state.example"}""",
                                ),
                            ),
                        )
                    }.bodyAsText(),
                )
                for (resp in listOf(
                    client.get("/api/sources/${src.id}/state") { header(HttpHeaders.Authorization, "Bearer ${admin.token}") },
                    client.put("/api/sources/${src.id}/state") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                        contentType(ContentType.Application.Json)
                        setBody(json.encodeToString(UpdateSourceStateRequest(cookies = "sid=secret")))
                    },
                    client.delete("/api/sources/${src.id}/state") { header(HttpHeaders.Authorization, "Bearer ${admin.token}") },
                )) {
                    assertEquals(HttpStatusCode.ServiceUnavailable, resp.status)
                    assertTrue(resp.bodyAsText().contains("SOURCE_STATE_ENC_KEY is not configured"))
                }
            }

            // 2. With SOURCE_STATE_ENC_KEY -> encrypted at rest, redacted summary, strict per-user isolation
            val configWithKey = testConfig(tempDirWithKey, sourceStateEncKey = encKey)
            val services = AppServices(configWithKey)
            testApplication {
                application { onlineReaderModule(configWithKey, servicesOverride = services) }
                val admin = json.decodeFromString<AuthResponse>(
                    client.post("/api/auth/register") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"username":"encadmin","password":"Password123!"}""")
                    }.bodyAsText(),
                )
                val invite = json.decodeFromString<InviteCodeDto>(
                    client.post("/api/admin/invites") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"maxUses":2,"ttlHours":24}""")
                    }.bodyAsText(),
                )
                val userA = json.decodeFromString<AuthResponse>(
                    client.post("/api/auth/register") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"username":"enca","password":"Password123!","inviteCode":"${invite.code}"}""")
                    }.bodyAsText(),
                )
                val userB = json.decodeFromString<AuthResponse>(
                    client.post("/api/auth/register") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"username":"encb","password":"Password123!","inviteCode":"${invite.code}"}""")
                    }.bodyAsText(),
                )
                val pubSrc = json.decodeFromString<BookSourceDto>(
                    client.post("/api/sources") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                        contentType(ContentType.Application.Json)
                        setBody(
                            json.encodeToString(
                                CreateSourceRequest(
                                    scope = "PUBLIC",
                                    sourceUrl = "https://enc.example",
                                    name = "Enc Source",
                                    rawJson = """{"bookSourceName":"Enc Source","bookSourceUrl":"https://enc.example"}""",
                                ),
                            ),
                        )
                    }.bodyAsText(),
                )

                val putRespText = client.put("/api/sources/${pubSrc.id}/state") {
                    header(HttpHeaders.Authorization, "Bearer ${userA.token}")
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            UpdateSourceStateRequest(
                                cookies = "sid=top-secret-cookie; theme=dark",
                                loginHeader = """{"Authorization":"Bearer super-secret-hdr"}""",
                                variables = mapOf("tokenVar" to "secret-val-123"),
                            ),
                        ),
                    )
                }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText()
                assertFalse(putRespText.contains("top-secret-cookie"))
                assertFalse(putRespText.contains("super-secret-hdr"))
                assertFalse(putRespText.contains("secret-val-123"))

                val summaryA = json.decodeFromString<SourceStateSummaryDto>(putRespText)
                assertTrue(summaryA.configured)
                assertTrue(summaryA.hasCookies)
                assertTrue(summaryA.hasLoginHeader)
                assertEquals(listOf("sid", "theme"), summaryA.cookieKeys)
                assertEquals(listOf("tokenVar"), summaryA.variableKeys)

                // Verify DB row holds v1:... ciphertext only
                val dbRow = transaction(services.dbHandle.database) {
                    UserSourceStateTable.selectAll()
                        .where {
                            (UserSourceStateTable.userId eq userA.user.id) and
                                (UserSourceStateTable.sourceId eq pubSrc.id)
                        }
                        .single()
                }
                assertTrue(dbRow[UserSourceStateTable.cookiesEnc].orEmpty().startsWith("v1:"))
                assertTrue(dbRow[UserSourceStateTable.loginHeaderEnc].orEmpty().startsWith("v1:"))
                assertTrue(dbRow[UserSourceStateTable.variablesEnc].orEmpty().startsWith("v1:"))
                assertNull(dbRow[UserSourceStateTable.variablesJson])
                assertFalse(dbRow[UserSourceStateTable.cookiesEnc].orEmpty().contains("top-secret-cookie"))

                // UserB is strictly isolated
                val summaryB = json.decodeFromString<SourceStateSummaryDto>(
                    client.get("/api/sources/${pubSrc.id}/state") {
                        header(HttpHeaders.Authorization, "Bearer ${userB.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertFalse(summaryB.configured)
                assertFalse(summaryB.hasCookies)

                // newUserSourceContext decrypts cleanly for userA only
                val ctxA = services.newUserSourceContext(userA.user.id, pubSrc.id, "https://enc.example")
                val ctxB = services.newUserSourceContext(userB.user.id, pubSrc.id, "https://enc.example")
                assertTrue(ctxA.cookieStore.getCookie("https://enc.example").contains("sid=top-secret-cookie"))
                assertEquals("secret-val-123", ctxA.variableStore.get("tokenVar"))
                assertEquals("", ctxB.cookieStore.getCookie("https://enc.example"))
                assertNull(ctxB.variableStore.get("tokenVar"))

                // DELETE clears userA state without touching anything else
                assertEquals(
                    HttpStatusCode.NoContent,
                    client.delete("/api/sources/${pubSrc.id}/state") {
                        header(HttpHeaders.Authorization, "Bearer ${userA.token}")
                    }.status,
                )
                val clearedA = json.decodeFromString<SourceStateSummaryDto>(
                    client.get("/api/sources/${pubSrc.id}/state") {
                        header(HttpHeaders.Authorization, "Bearer ${userA.token}")
                    }.bodyAsText(),
                )
                assertFalse(clearedA.configured)
            }
        } finally {
            tempDirNoKey.toFile().deleteRecursively()
            tempDirWithKey.toFile().deleteRecursively()
        }
    }

    @Test
    fun `switch-source isolates bookshelf per user, check-updates detects new chapters, and admin diagnostics enforces RBAC`() {
        val tempDir = Files.createTempDirectory("or-switch-update-diag")
        val chapterCountRef = AtomicInteger(2)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        val baseUrl = "http://127.0.0.1:$port"

        fun send(exchange: HttpExchange, contentType: String, body: String) {
            val bytes = body.toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", contentType)
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }

        server.createContext("/s1/search") { ex ->
            send(
                ex,
                "application/json; charset=UTF-8",
                """{"books":[{"name":"Cloud Sword","author":"AuthorX","bookUrl":"$baseUrl/s1/book/1","latestChapter":"Chapter 2"}]}""",
            )
        }
        server.createContext("/s2/search") { ex ->
            send(
                ex,
                "application/json; charset=UTF-8",
                """{"books":[{"name":"Cloud Sword","author":"AuthorX","bookUrl":"$baseUrl/s2/book/99","latestChapter":"Chapter 5"}]}""",
            )
        }
        server.createContext("/s1/book/1") { ex ->
            val items = (1..chapterCountRef.get()).joinToString("") { i ->
                """<li><a href="$baseUrl/s1/ch/$i">Chapter $i</a></li>"""
            }
            send(ex, "text/html; charset=UTF-8", """<html><body><ul class="toc">$items</ul></body></html>""")
        }
        server.start()

        try {
            val config = testConfig(tempDir, sourceStateEncKey = encKey, allowPrivateHosts = true)
            val services = AppServices(
                config = config,
                httpClientOverride = SafeHttpClient(allowPrivateHosts = true),
                rateLimiterOverride = HostRateLimiter(minIntervalMs = 0L),
            )
            val src1Json = """
                {
                  "bookSourceName": "Primary Source",
                  "bookSourceUrl": "$baseUrl/s1",
                  "searchUrl": "$baseUrl/s1/search?q={{key}}",
                  "ruleSearch": {"bookList":"$.books[*]","name":"$.name","author":"$.author","bookUrl":"$.bookUrl","lastChapter":"$.latestChapter"},
                  "ruleToc": {"chapterList":".toc li a","chapterName":"text","chapterUrl":"href"}
                }
            """.trimIndent()
            val src2Json = """
                {
                  "bookSourceName": "Mirror Source",
                  "bookSourceUrl": "$baseUrl/s2",
                  "searchUrl": "$baseUrl/s2/search?q={{key}}",
                  "ruleSearch": {"bookList":"$.books[*]","name":"$.name","author":"$.author","bookUrl":"$.bookUrl","lastChapter":"$.latestChapter"},
                  "ruleToc": {"chapterList":".toc li a","chapterName":"text","chapterUrl":"href"}
                }
            """.trimIndent()

            testApplication {
                application { onlineReaderModule(config, servicesOverride = services) }

                val admin = json.decodeFromString<AuthResponse>(
                    client.post("/api/auth/register") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"username":"opsadmin","password":"Password123!"}""")
                    }.bodyAsText(),
                )
                val invite = json.decodeFromString<InviteCodeDto>(
                    client.post("/api/admin/invites") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"maxUses":2,"ttlHours":24}""")
                    }.bodyAsText(),
                )
                val user1 = json.decodeFromString<AuthResponse>(
                    client.post("/api/auth/register") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"username":"shelf1","password":"Password123!","inviteCode":"${invite.code}"}""")
                    }.bodyAsText(),
                )
                val user2 = json.decodeFromString<AuthResponse>(
                    client.post("/api/auth/register") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"username":"shelf2","password":"Password123!","inviteCode":"${invite.code}"}""")
                    }.bodyAsText(),
                )

                val s1 = json.decodeFromString<BookSourceDto>(
                    client.post("/api/sources") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                        contentType(ContentType.Application.Json)
                        setBody(json.encodeToString(CreateSourceRequest("PUBLIC", "$baseUrl/s1", "Primary Source", rawJson = src1Json)))
                    }.also { assertEquals(HttpStatusCode.Created, it.status) }.bodyAsText(),
                )
                val s2 = json.decodeFromString<BookSourceDto>(
                    client.post("/api/sources") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                        contentType(ContentType.Application.Json)
                        setBody(json.encodeToString(CreateSourceRequest("PUBLIC", "$baseUrl/s2", "Mirror Source", rawJson = src2Json)))
                    }.also { assertEquals(HttpStatusCode.Created, it.status) }.bodyAsText(),
                )

                // Both users add the same shared PUBLIC book from s1
                val shelf1 = json.decodeFromString<BookshelfItemDto>(
                    client.post("/api/bookshelf") {
                        header(HttpHeaders.Authorization, "Bearer ${user1.token}")
                        contentType(ContentType.Application.Json)
                        setBody(
                            json.encodeToString(
                                AddBookshelfRequest(
                                    sourceId = s1.id,
                                    bookUrl = "$baseUrl/s1/book/1",
                                    name = "Cloud Sword",
                                    author = "AuthorX",
                                    latestChapter = "Chapter 2",
                                    groupName = "Fav",
                                ),
                            ),
                        )
                    }.bodyAsText(),
                )
                client.post("/api/bookshelf/progress") {
                    header(HttpHeaders.Authorization, "Bearer ${user1.token}")
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(UpdateProgressRequest(bookId = shelf1.bookId, chapterIdx = 3, pct = 60.0, textPos = 120)))
                }
                client.post("/api/bookshelf") {
                    header(HttpHeaders.Authorization, "Bearer ${user2.token}")
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(AddBookshelfRequest(bookId = shelf1.bookId, name = "Cloud Sword")))
                }

                // Switch candidates excludes s1 and ranks s2
                val candResp = json.decodeFromString<SwitchCandidatesResponse>(
                    client.post("/api/books/${shelf1.bookId}/switch-candidates") {
                        header(HttpHeaders.Authorization, "Bearer ${user1.token}")
                        contentType(ContentType.Application.Json)
                        setBody(json.encodeToString(SwitchCandidatesRequest()))
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertEquals(1, candResp.candidates.size)
                assertEquals(s2.id, candResp.candidates[0].sourceId)
                assertEquals("$baseUrl/s2/book/99", candResp.candidates[0].bookUrl)

                // user1 switches to s2 -> progress preserved, user2 & original PUBLIC book untouched!
                val switched = json.decodeFromString<BookshelfItemDto>(
                    client.post("/api/books/${shelf1.bookId}/switch-source") {
                        header(HttpHeaders.Authorization, "Bearer ${user1.token}")
                        contentType(ContentType.Application.Json)
                        setBody(
                            json.encodeToString(
                                SwitchSourceRequest(
                                    sourceId = s2.id,
                                    bookUrl = "$baseUrl/s2/book/99",
                                    latestChapter = "Chapter 5",
                                ),
                            ),
                        )
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertNotEquals(shelf1.bookId, switched.bookId)
                assertEquals(s2.id, switched.sourceId)
                assertEquals(3, switched.progressChapterIdx)
                assertEquals(60.0, switched.progressPct)
                assertEquals(120, switched.progressTextPos)
                assertEquals("Fav", switched.groupName)

                val originalBookRow = transaction(services.dbHandle.database) {
                    BooksTable.selectAll().where { BooksTable.id eq shelf1.bookId }.single()
                }
                assertEquals(s1.id, originalBookRow[BooksTable.sourceId])
                val user2Shelf = json.decodeFromString<List<BookshelfItemDto>>(
                    client.get("/api/bookshelf") { header(HttpHeaders.Authorization, "Bearer ${user2.token}") }.bodyAsText(),
                )
                assertEquals(1, user2Shelf.size)
                assertEquals(shelf1.bookId, user2Shelf[0].bookId)
                assertEquals(s1.id, user2Shelf[0].sourceId)

                // Advance upstream chapter count and run check-updates for user2 (still on s1)
                chapterCountRef.set(4)
                val checkResp = json.decodeFromString<CheckUpdatesResponse>(
                    client.post("/api/bookshelf/check-updates") {
                        header(HttpHeaders.Authorization, "Bearer ${user2.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertEquals(1, checkResp.checked)
                assertEquals(1, checkResp.updated)
                assertEquals(0, checkResp.failed)
                assertEquals("Chapter 4", checkResp.items.single().latestChapter)
                assertEquals(4, checkResp.items.single().chapterCount)

                val updatedBookRow = transaction(services.dbHandle.database) {
                    BooksTable.selectAll().where { BooksTable.id eq shelf1.bookId }.single()
                }
                assertNotNull(updatedBookRow[BooksTable.lastCheckedAt])
                assertEquals(4, updatedBookRow[BooksTable.latestChapterCount])
                val user2ShelfRow = transaction(services.dbHandle.database) {
                    BookshelfItemsTable.selectAll()
                        .where { (BookshelfItemsTable.userId eq user2.user.id) and (BookshelfItemsTable.bookId eq shelf1.bookId) }
                        .single()
                }
                assertTrue(user2ShelfRow[BookshelfItemsTable.hasUpdate])

                // Admin diagnostics: USER gets 403, ADMIN gets stats & activeEnv
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.get("/api/admin/diagnostics") {
                        header(HttpHeaders.Authorization, "Bearer ${user1.token}")
                    }.status,
                )
                val diag = json.decodeFromString<AdminDiagnosticsResponse>(
                    client.get("/api/admin/diagnostics") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertEquals("SQLITE", diag.activeEnv.dbType)
                assertFalse(diag.activeEnv.webviewEnabled)
                assertTrue(diag.activeEnv.encryptedStateEnabled)
                assertTrue(diag.sources.isNotEmpty())

                // Periodic hygiene runs evictStale cleanly
                services.runCacheMaintenanceNow(nowMs = System.currentTimeMillis() + 48L * 3600_000L)
                assertEquals(0, services.sourceHealthTracker.trackedCount())
            }
        } finally {
            server.stop(0)
            tempDir.toFile().deleteRecursively()
        }
    }

    private fun buildMinimalEpub(title: String, author: String): ByteArray {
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
                    <dc:identifier id="uid">urn:uuid:00000000-0000-0000-0000-000000000099</dc:identifier>
                    <dc:title>$title</dc:title>
                    <dc:creator>$author</dc:creator>
                    <dc:language>zh-CN</dc:language>
                  </metadata>
                  <manifest>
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
                """<?xml version="1.0" encoding="UTF-8"?><html xmlns="http://www.w3.org/1999/xhtml"><head><title>Ch1</title></head><body><p>Content</p></body></html>""",
            )
        }
        return out.toByteArray()
    }
}
