package com.onlinereader.api

import com.onlinereader.db.BookSourcesTable
import com.onlinereader.db.BooksTable
import com.onlinereader.db.BookshelfItemsTable
import com.onlinereader.db.DatabaseConfig
import com.onlinereader.db.DbType
import com.onlinereader.db.ReadingDailyStatsTable
import com.onlinereader.db.SecretCipher
import com.onlinereader.db.UserBookmarksTable
import com.onlinereader.db.UserHighlightsTable
import com.onlinereader.db.UserSourceStateTable
import io.ktor.client.request.delete
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Phase3ApiIntegrationTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val authSecret = "phase3-api-test-auth-secret-at-least-32-chars!"
    private val encKey = SecretCipher.generateKeyBase64()

    private fun testConfig(
        tempDir: Path,
        sourceStateEncKey: String? = null,
    ): AppConfig = AppConfig(
        database = DatabaseConfig(
            type = DbType.SQLITE,
            sqlitePath = tempDir.resolve("phase3.db").toString(),
        ),
        dataDir = tempDir,
        authSecret = authSecret,
        requireInviteCode = true,
        sourceStateEncKey = sourceStateEncKey,
        allowPrivateHosts = false,
    )

    private suspend fun ApplicationTestBuilder.bootstrapAdminAndUser(): Pair<AuthResponse, AuthResponse> {
        val adminResp = client.post("/api/auth/register") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(RegisterRequest("admin_p3", "AdminPass123!")))
        }
        assertEquals(HttpStatusCode.Created, adminResp.status)
        val admin = json.decodeFromString<AuthResponse>(adminResp.bodyAsText())

        val inviteResp = client.post("/api/admin/invites") {
            header(HttpHeaders.Authorization, "Bearer ${admin.token}")
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(CreateInviteRequest(maxUses = 5, ttlHours = 24)))
        }
        assertEquals(HttpStatusCode.Created, inviteResp.status)
        val invite = json.decodeFromString<InviteCodeDto>(inviteResp.bodyAsText())

        val userResp = client.post("/api/auth/register") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(RegisterRequest("reader_p3", "ReaderPass123!", invite.code)))
        }
        assertEquals(HttpStatusCode.Created, userResp.status)
        val user = json.decodeFromString<AuthResponse>(userResp.bodyAsText())
        return admin to user
    }

    private suspend fun ApplicationTestBuilder.uploadSampleTxt(
        token: String,
        filename: String = "sample.txt",
        title: String? = "星海远航",
    ): LocalBookDto {
        val txtBytes = """
            第一章 启程
            远方的星光洒在甲板上，风从港湾吹来。
            第二章 风暴
            海浪拍打着船舷，众人紧守舵轮。
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)

        val resp = client.post("/api/local-books/upload") {
            header(HttpHeaders.Authorization, "Bearer $token")
            setBody(
                MultiPartFormDataContent(
                    formData {
                        if (title != null) append("title", title)
                        append(
                            "file",
                            txtBytes,
                            Headers.build {
                                append(HttpHeaders.ContentDisposition, "filename=\"$filename\"")
                                append(HttpHeaders.ContentType, "text/plain")
                            },
                        )
                    },
                ),
            )
        }
        assertEquals(HttpStatusCode.Created, resp.status, "upload failed: ${resp.bodyAsText()}")
        return json.decodeFromString(resp.bodyAsText())
    }

    private fun minimalSourceJson(name: String, url: String): String =
        buildJsonObject {
            put("bookSourceName", name)
            put("bookSourceUrl", url)
            put("bookSourceType", 0)
            put("enabled", true)
        }.toString()

    @Test
    fun `highlights CRUD enforces isolation validation book access and session-only mutations`() {
        val tempDir = Files.createTempDirectory("or-p3-highlights")
        try {
            val config = testConfig(tempDir)
            testApplication {
                application { onlineReaderModule(config) }
                val (admin, userB) = bootstrapAdminAndUser()
                val book = uploadSampleTxt(admin.token)

                // Create API key with read + books:read scopes
                val keyResp = client.post("/api/keys") {
                    header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(CreateApiKeyRequest(name = "ro-key", scopes = listOf("read", "books:read"))))
                }
                assertEquals(HttpStatusCode.Created, keyResp.status)
                val readKey = json.decodeFromString<CreateApiKeyResponse>(keyResp.bodyAsText()).plaintextKey

                // Create highlight
                val createResp = client.post("/api/books/${book.id}/highlights") {
                    header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            CreateHighlightRequest(
                                chapterIdx = 0,
                                startLocator = "p-0",
                                endLocator = "p-1",
                                excerpt = "远方的星光洒在甲板上",
                                note = "很喜欢的开篇",
                                color = "green",
                            ),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.Created, createResp.status)
                val created = json.decodeFromString<HighlightDto>(createResp.bodyAsText())
                assertEquals(book.id, created.bookId)
                assertEquals("green", created.color)
                assertEquals("很喜欢的开篇", created.note)

                // Read via API key succeeds
                val listKeyResp = client.get("/api/books/${book.id}/highlights") {
                    header(HttpHeaders.Authorization, "Bearer $readKey")
                }
                assertEquals(HttpStatusCode.OK, listKeyResp.status)
                val listed = json.decodeFromString<List<HighlightDto>>(listKeyResp.bodyAsText())
                assertEquals(1, listed.size)
                assertEquals(created.id, listed.first().id)

                // API key blocked on mutations (POST/PATCH/DELETE)
                val keyPost = client.post("/api/books/${book.id}/highlights") {
                    header(HttpHeaders.Authorization, "Bearer $readKey")
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            CreateHighlightRequest(chapterIdx = 0, startLocator = "p-2", excerpt = "test"),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.Forbidden, keyPost.status)

                val keyPatch = client.patch("/api/highlights/${created.id}") {
                    header(HttpHeaders.Authorization, "Bearer $readKey")
                    contentType(ContentType.Application.Json)
                    setBody("""{"color":"blue"}""")
                }
                assertEquals(HttpStatusCode.Forbidden, keyPatch.status)

                val keyDelete = client.delete("/api/highlights/${created.id}") {
                    header(HttpHeaders.Authorization, "Bearer $readKey")
                }
                assertEquals(HttpStatusCode.Forbidden, keyDelete.status)

                // Validation failures: bad color, oversized note, oversized excerpt, blank locator
                val badColor = client.post("/api/books/${book.id}/highlights") {
                    header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            CreateHighlightRequest(
                                chapterIdx = 0,
                                startLocator = "p-0",
                                excerpt = "excerpt",
                                color = "neon-orange",
                            ),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.BadRequest, badColor.status)

                val hugeNote = client.post("/api/books/${book.id}/highlights") {
                    header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            CreateHighlightRequest(
                                chapterIdx = 0,
                                startLocator = "p-0",
                                excerpt = "excerpt",
                                note = "x".repeat(4001),
                            ),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.BadRequest, hugeNote.status)

                val hugeExcerpt = client.post("/api/books/${book.id}/highlights") {
                    header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            CreateHighlightRequest(
                                chapterIdx = 0,
                                startLocator = "p-0",
                                excerpt = "x".repeat(4001),
                            ),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.BadRequest, hugeExcerpt.status)

                // Cross-user isolation: userB cannot list, create, patch, or delete admin's highlight/book
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.get("/api/books/${book.id}/highlights") {
                        header(HttpHeaders.Authorization, "Bearer ${userB.token}")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.post("/api/books/${book.id}/highlights") {
                        header(HttpHeaders.Authorization, "Bearer ${userB.token}")
                        contentType(ContentType.Application.Json)
                        setBody(
                            json.encodeToString(
                                CreateHighlightRequest(chapterIdx = 0, startLocator = "p-0", excerpt = "hijack"),
                            ),
                        )
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.patch("/api/highlights/${created.id}") {
                        header(HttpHeaders.Authorization, "Bearer ${userB.token}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"color":"pink"}""")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.delete("/api/highlights/${created.id}") {
                        header(HttpHeaders.Authorization, "Bearer ${userB.token}")
                    }.status,
                )

                // PATCH color only preserves existing note
                val patchColorResp = client.patch("/api/highlights/${created.id}") {
                    header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    contentType(ContentType.Application.Json)
                    setBody("""{"color":"blue"}""")
                }
                assertEquals(HttpStatusCode.OK, patchColorResp.status)
                val patchedColor = json.decodeFromString<HighlightDto>(patchColorResp.bodyAsText())
                assertEquals("blue", patchedColor.color)
                assertEquals("很喜欢的开篇", patchedColor.note)

                // PATCH with bad color fails with 400
                val patchBadColor = client.patch("/api/highlights/${created.id}") {
                    header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    contentType(ContentType.Application.Json)
                    setBody("""{"color":"black"}""")
                }
                assertEquals(HttpStatusCode.BadRequest, patchBadColor.status)

                // PATCH note = null clears note while preserving color
                val patchClearNote = client.patch("/api/highlights/${created.id}") {
                    header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    contentType(ContentType.Application.Json)
                    setBody("""{"note":null}""")
                }
                assertEquals(HttpStatusCode.OK, patchClearNote.status)
                val cleared = json.decodeFromString<HighlightDto>(patchClearNote.bodyAsText())
                assertEquals("blue", cleared.color)
                assertNull(cleared.note)

                // Delete own highlight -> 204, second delete -> 404
                assertEquals(
                    HttpStatusCode.NoContent,
                    client.delete("/api/highlights/${created.id}") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.NotFound,
                    client.delete("/api/highlights/${created.id}") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    }.status,
                )
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `reading stats heartbeat accumulates clamps enforces isolation and validates book access`() {
        val tempDir = Files.createTempDirectory("or-p3-stats")
        try {
            val config = testConfig(tempDir)
            testApplication {
                application { onlineReaderModule(config) }
                val (admin, userB) = bootstrapAdminAndUser()
                val book = uploadSampleTxt(admin.token, title = "银河铁道")

                // Negative deltas rejected
                val negResp = client.post("/api/stats/heartbeat") {
                    header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            ReadingStatsHeartbeatRequest(bookId = book.id, deltaSeconds = -5),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.BadRequest, negResp.status)

                // All-zero heartbeat is a clean 204 no-op
                val zeroResp = client.post("/api/stats/heartbeat") {
                    header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            ReadingStatsHeartbeatRequest(bookId = book.id, deltaSeconds = 0),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.NoContent, zeroResp.status)

                val afterZero = json.decodeFromString<ReadingStatsSummaryDto>(
                    client.get("/api/stats/reading?days=7") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    }.bodyAsText(),
                )
                assertEquals(0L, afterZero.totalSeconds)
                assertEquals(7, afterZero.daily.size)

                // Cross-user book heartbeat blocked
                val foreignBeat = client.post("/api/stats/heartbeat") {
                    header(HttpHeaders.Authorization, "Bearer ${userB.token}")
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            ReadingStatsHeartbeatRequest(bookId = book.id, deltaSeconds = 30),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.Forbidden, foreignBeat.status)

                // API key blocked on heartbeat mutation
                val keyResp = client.post("/api/keys") {
                    header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(CreateApiKeyRequest(name = "stats-ro", scopes = listOf("read"))))
                }
                val readKey = json.decodeFromString<CreateApiKeyResponse>(keyResp.bodyAsText()).plaintextKey
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.post("/api/stats/heartbeat") {
                        header(HttpHeaders.Authorization, "Bearer $readKey")
                        contentType(ContentType.Application.Json)
                        setBody(
                            json.encodeToString(
                                ReadingStatsHeartbeatRequest(bookId = book.id, deltaSeconds = 30),
                            ),
                        )
                    }.status,
                )

                // Normal heartbeat + spoofed oversized heartbeat (clamped to 600s, 20ch, 500_000 chars)
                assertEquals(
                    HttpStatusCode.NoContent,
                    client.post("/api/stats/heartbeat") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                        contentType(ContentType.Application.Json)
                        setBody(
                            json.encodeToString(
                                ReadingStatsHeartbeatRequest(
                                    bookId = book.id,
                                    deltaSeconds = 45,
                                    deltaChapters = 1,
                                    deltaChars = 1_200L,
                                ),
                            ),
                        )
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.NoContent,
                    client.post("/api/stats/heartbeat") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                        contentType(ContentType.Application.Json)
                        setBody(
                            json.encodeToString(
                                ReadingStatsHeartbeatRequest(
                                    bookId = book.id,
                                    deltaSeconds = 99_999,
                                    deltaChapters = 999,
                                    deltaChars = 99_999_999L,
                                ),
                            ),
                        )
                    }.status,
                )

                // Verify accumulation and days clamping (999 -> 90)
                val summary30 = json.decodeFromString<ReadingStatsSummaryDto>(
                    client.get("/api/stats/reading?days=30") {
                        header(HttpHeaders.Authorization, "Bearer $readKey")
                    }.bodyAsText(),
                )
                assertEquals(645L, summary30.totalSeconds)
                assertEquals(21L, summary30.totalChapters)
                assertEquals(501_200L, summary30.totalChars)
                assertEquals(1, summary30.streakDays)
                assertEquals(1, summary30.activeBooks)
                assertEquals(30, summary30.daily.size)
                assertEquals(1, summary30.topBooks.size)
                assertEquals(book.id, summary30.topBooks.first().bookId)
                assertEquals("银河铁道", summary30.topBooks.first().title)

                val summary90 = json.decodeFromString<ReadingStatsSummaryDto>(
                    client.get("/api/stats/reading?days=999") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    }.bodyAsText(),
                )
                assertEquals(90, summary90.daily.size)

                // User B sees zero stats (strict isolation)
                val userBStats = json.decodeFromString<ReadingStatsSummaryDto>(
                    client.get("/api/stats/reading?days=7") {
                        header(HttpHeaders.Authorization, "Bearer ${userB.token}")
                    }.bodyAsText(),
                )
                assertEquals(0L, userBStats.totalSeconds)
                assertEquals(0, userBStats.activeBooks)
                assertTrue(userBStats.topBooks.isEmpty())
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `deleting local book succeeds when book has highlights and reading stats`() {
        val tempDir = Files.createTempDirectory("or-p3-delete-local")
        try {
            val config = testConfig(tempDir)
            val services = AppServices(config)
            testApplication {
                application { onlineReaderModule(config, servicesOverride = services) }
                val (admin, _) = bootstrapAdminAndUser()
                val book = uploadSampleTxt(admin.token, title = "待删本地书")

                // Add bookmark, highlight, and reading stat
                val bmResp = client.post("/api/books/${book.id}/bookmarks") {
                    header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(CreateBookmarkRequest(chapterIdx = 0, locator = "p-0", excerpt = "bm")))
                }
                assertEquals(HttpStatusCode.Created, bmResp.status)

                val hlResp = client.post("/api/books/${book.id}/highlights") {
                    header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            CreateHighlightRequest(chapterIdx = 0, startLocator = "p-0", excerpt = "hl", note = "n"),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.Created, hlResp.status)

                val hbResp = client.post("/api/stats/heartbeat") {
                    header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            ReadingStatsHeartbeatRequest(bookId = book.id, deltaSeconds = 60, deltaChapters = 1, deltaChars = 500L),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.NoContent, hbResp.status)

                // Must succeed with SQLite foreign_keys=ON
                val delResp = client.delete("/api/local-books/${book.id}") {
                    header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                }
                assertEquals(HttpStatusCode.NoContent, delResp.status)

                // Verify all dependent rows removed
                transaction(services.dbHandle.database) {
                    assertEquals(0L, BooksTable.selectAll().where { BooksTable.id eq book.id }.count())
                    assertEquals(0L, UserBookmarksTable.selectAll().where { UserBookmarksTable.bookId eq book.id }.count())
                    assertEquals(0L, UserHighlightsTable.selectAll().where { UserHighlightsTable.bookId eq book.id }.count())
                    assertEquals(0L, ReadingDailyStatsTable.selectAll().where { ReadingDailyStatsTable.bookId eq book.id }.count())
                }
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `switch-source migrates only caller bookmarks and highlights without touching other user`() {
        val tempDir = Files.createTempDirectory("or-p3-switch")
        try {
            val config = testConfig(tempDir)
            testApplication {
                application { onlineReaderModule(config) }
                val (admin, userB) = bootstrapAdminAndUser()

                val srcAResp = client.post("/api/sources") {
                    header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            CreateSourceRequest(
                                scope = "PUBLIC",
                                sourceUrl = "https://src-a.example.com",
                                name = "源A",
                                rawJson = minimalSourceJson("源A", "https://src-a.example.com"),
                            ),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.Created, srcAResp.status)
                val srcA = json.decodeFromString<BookSourceDto>(srcAResp.bodyAsText())

                val srcBResp = client.post("/api/sources") {
                    header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            CreateSourceRequest(
                                scope = "PUBLIC",
                                sourceUrl = "https://src-b.example.com",
                                name = "源B",
                                rawJson = minimalSourceJson("源B", "https://src-b.example.com"),
                            ),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.Created, srcBResp.status)
                val srcB = json.decodeFromString<BookSourceDto>(srcBResp.bodyAsText())

                // Both admin and userB add the same shared PUBLIC online book
                val adminShelfResp = client.post("/api/bookshelf") {
                    header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            AddBookshelfRequest(
                                sourceId = srcA.id,
                                bookUrl = "https://src-a.example.com/book/1",
                                name = "大奉打更人",
                                author = "卖报小郎君",
                            ),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.Created, adminShelfResp.status)
                val oldBookId = json.decodeFromString<BookshelfItemDto>(adminShelfResp.bodyAsText()).bookId

                val userBShelfResp = client.post("/api/bookshelf") {
                    header(HttpHeaders.Authorization, "Bearer ${userB.token}")
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(AddBookshelfRequest(bookId = oldBookId)))
                }
                assertEquals(HttpStatusCode.Created, userBShelfResp.status)

                // Both users add a bookmark and a highlight on oldBookId
                for ((tok, tag) in listOf(admin.token to "admin", userB.token to "userB")) {
                    assertEquals(
                        HttpStatusCode.Created,
                        client.post("/api/books/$oldBookId/bookmarks") {
                            header(HttpHeaders.Authorization, "Bearer $tok")
                            contentType(ContentType.Application.Json)
                            setBody(json.encodeToString(CreateBookmarkRequest(chapterIdx = 3, locator = "loc-$tag", excerpt = "bm-$tag")))
                        }.status,
                    )
                    assertEquals(
                        HttpStatusCode.Created,
                        client.post("/api/books/$oldBookId/highlights") {
                            header(HttpHeaders.Authorization, "Bearer $tok")
                            contentType(ContentType.Application.Json)
                            setBody(
                                json.encodeToString(
                                    CreateHighlightRequest(
                                        chapterIdx = 3,
                                        startLocator = "start-$tag",
                                        excerpt = "hl-$tag",
                                        note = "note-$tag",
                                        color = "amber",
                                    ),
                                ),
                            )
                        }.status,
                    )
                }

                // Admin switches source (migrateAnnotations defaults to true)
                val switchResp = client.post("/api/books/$oldBookId/switch-source") {
                    header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            SwitchSourceRequest(
                                sourceId = srcB.id,
                                bookUrl = "https://src-b.example.com/book/99",
                            ),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.OK, switchResp.status)
                val newBookId = json.decodeFromString<BookshelfItemDto>(switchResp.bodyAsText()).bookId
                assertTrue(newBookId != oldBookId)

                // Admin's bookmark and highlight moved to newBookId
                val adminNewBms = json.decodeFromString<List<BookmarkDto>>(
                    client.get("/api/books/$newBookId/bookmarks") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    }.bodyAsText(),
                )
                assertEquals(listOf("loc-admin"), adminNewBms.map { it.locator })

                val adminNewHls = json.decodeFromString<List<HighlightDto>>(
                    client.get("/api/books/$newBookId/highlights") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    }.bodyAsText(),
                )
                assertEquals(listOf("start-admin"), adminNewHls.map { it.startLocator })

                val adminOldHls = json.decodeFromString<List<HighlightDto>>(
                    client.get("/api/books/$oldBookId/highlights") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    }.bodyAsText(),
                )
                assertTrue(adminOldHls.isEmpty())

                // User B's bookmark and highlight remain untouched on oldBookId
                val userBOldBms = json.decodeFromString<List<BookmarkDto>>(
                    client.get("/api/books/$oldBookId/bookmarks") {
                        header(HttpHeaders.Authorization, "Bearer ${userB.token}")
                    }.bodyAsText(),
                )
                assertEquals(listOf("loc-userB"), userBOldBms.map { it.locator })

                val userBOldHls = json.decodeFromString<List<HighlightDto>>(
                    client.get("/api/books/$oldBookId/highlights") {
                        header(HttpHeaders.Authorization, "Bearer ${userB.token}")
                    }.bodyAsText(),
                )
                assertEquals(listOf("start-userB"), userBOldHls.map { it.startLocator })

                // Also test duplicate unique source insert still cleanly returns 409 (maxAttempts = 1)
                val dupResp = client.post("/api/sources") {
                    header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            CreateSourceRequest(
                                scope = "PUBLIC",
                                sourceUrl = "https://src-a.example.com",
                                name = "重复源A",
                                rawJson = minimalSourceJson("重复源A", "https://src-a.example.com"),
                            ),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.Conflict, dupResp.status)
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `admin orphan book GC removes only old unreferenced ONLINE books and blocks non-admins`() {
        val tempDir = Files.createTempDirectory("or-p3-gc")
        try {
            val config = testConfig(tempDir)
            val services = AppServices(config)
            testApplication {
                application { onlineReaderModule(config, servicesOverride = services) }
                val (admin, userB) = bootstrapAdminAndUser()
                val localBook = uploadSampleTxt(admin.token, title = "本地保留书")

                val now = System.currentTimeMillis()
                val oldTs = now - 45L * 86_400_000L
                val recentTs = now - 2L * 86_400_000L

                val (orphanOldId, orphanRecentId, referencedOldId) = transaction(services.dbHandle.database) {
                    val orphanOld = BooksTable.insert {
                        it[type] = "ONLINE"
                        it[sourceId] = null
                        it[name] = "旧孤儿书"
                        it[author] = "无"
                        it[updatedAt] = oldTs
                    }[BooksTable.id]
                    val orphanRecent = BooksTable.insert {
                        it[type] = "ONLINE"
                        it[sourceId] = null
                        it[name] = "新孤儿书"
                        it[author] = "无"
                        it[updatedAt] = recentTs
                    }[BooksTable.id]
                    val refOld = BooksTable.insert {
                        it[type] = "ONLINE"
                        it[sourceId] = null
                        it[name] = "书架引用旧书"
                        it[author] = "无"
                        it[updatedAt] = oldTs
                    }[BooksTable.id]
                    BookshelfItemsTable.insert {
                        it[userId] = admin.user.id
                        it[bookId] = refOld
                        it[lastReadAt] = oldTs
                    }
                    Triple(orphanOld, orphanRecent, refOld)
                }

                // Non-admin rejected with 403
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.post("/api/admin/maintenance/gc-orphan-books") {
                        header(HttpHeaders.Authorization, "Bearer ${userB.token}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"olderThanDays":30}""")
                    }.status,
                )

                val gcResp = client.post("/api/admin/maintenance/gc-orphan-books") {
                    header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    contentType(ContentType.Application.Json)
                    setBody("""{"olderThanDays":30}""")
                }
                assertEquals(HttpStatusCode.OK, gcResp.status)
                val result = json.decodeFromString<GcOrphanBooksResponse>(gcResp.bodyAsText())
                assertEquals(1, result.deletedCount)
                assertEquals(0L, result.remainingOrphans)

                transaction(services.dbHandle.database) {
                    assertEquals(0L, BooksTable.selectAll().where { BooksTable.id eq orphanOldId }.count())
                    assertEquals(1L, BooksTable.selectAll().where { BooksTable.id eq orphanRecentId }.count())
                    assertEquals(1L, BooksTable.selectAll().where { BooksTable.id eq referencedOldId }.count())
                    assertEquals(1L, BooksTable.selectAll().where { BooksTable.id eq localBook.id }.count())
                }
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `admin legacy variables_json migration returns 503 without key and encrypts idempotently with key`() {
        val tempDirNoKey = Files.createTempDirectory("or-p3-mig-nokey")
        val tempDirWithKey = Files.createTempDirectory("or-p3-mig-key")
        try {
            // 1. Without SOURCE_STATE_ENC_KEY -> 503
            testApplication {
                application { onlineReaderModule(testConfig(tempDirNoKey, sourceStateEncKey = null)) }
                val (admin, userB) = bootstrapAdminAndUser()
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.post("/api/admin/maintenance/migrate-legacy-state") {
                        header(HttpHeaders.Authorization, "Bearer ${userB.token}")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.ServiceUnavailable,
                    client.post("/api/admin/maintenance/migrate-legacy-state") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    }.status,
                )
            }

            // 2. With SOURCE_STATE_ENC_KEY -> encrypts legacy row, clears plaintext, idempotent on re-run
            val services = AppServices(testConfig(tempDirWithKey, sourceStateEncKey = encKey))
            testApplication {
                application { onlineReaderModule(testConfig(tempDirWithKey, sourceStateEncKey = encKey), servicesOverride = services) }
                val (admin, _) = bootstrapAdminAndUser()

                val sourceId = transaction(services.dbHandle.database) {
                    val sid = BookSourcesTable.insert {
                        it[scope] = "PUBLIC"
                        it[ownerId] = null
                        it[sourceUrl] = "https://legacy-src.example.com"
                        it[name] = "Legacy Source"
                        it[rawJson] = minimalSourceJson("Legacy Source", "https://legacy-src.example.com")
                        it[sourceHash] = "0".repeat(64)
                        it[enabled] = true
                        it[updatedAt] = System.currentTimeMillis()
                    }[BookSourcesTable.id]

                    UserSourceStateTable.insert {
                        it[userId] = admin.user.id
                        it[UserSourceStateTable.sourceId] = sid
                        it[cookiesEnc] = null
                        it[variablesJson] = """{"token":"secret-legacy-value"}"""
                        it[variablesEnc] = null
                        it[loginHeaderEnc] = null
                        it[updatedAt] = System.currentTimeMillis()
                    }
                    sid
                }

                val firstResp = client.post("/api/admin/maintenance/migrate-legacy-state") {
                    header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                }
                assertEquals(HttpStatusCode.OK, firstResp.status)
                val first = json.decodeFromString<MigrateLegacyStateResponse>(firstResp.bodyAsText())
                assertEquals(1, first.migratedCount)
                assertEquals(0, first.remainingCount)

                transaction(services.dbHandle.database) {
                    val row = UserSourceStateTable.selectAll()
                        .where {
                            (UserSourceStateTable.userId eq admin.user.id) and
                                (UserSourceStateTable.sourceId eq sourceId)
                        }
                        .single()
                    assertNull(row[UserSourceStateTable.variablesJson])
                    assertNotNull(row[UserSourceStateTable.variablesEnc])
                }

                val decrypted = services.userSourceStateRepo.get(admin.user.id, sourceId)
                assertEquals("""{"token":"secret-legacy-value"}""", decrypted?.variablesJson)

                val secondResp = client.post("/api/admin/maintenance/migrate-legacy-state") {
                    header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                }
                assertEquals(HttpStatusCode.OK, secondResp.status)
                val second = json.decodeFromString<MigrateLegacyStateResponse>(secondResp.bodyAsText())
                assertEquals(0, second.migratedCount)
                assertEquals(0, second.remainingCount)
            }
        } finally {
            tempDirNoKey.toFile().deleteRecursively()
            tempDirWithKey.toFile().deleteRecursively()
        }
    }
}
