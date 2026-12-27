package com.onlinereader.api

import com.onlinereader.crawler.SsrfBlockedException
import com.onlinereader.db.DatabaseConfig
import com.onlinereader.db.DbType
import com.onlinereader.db.SourceSubscriptionsTable
import com.onlinereader.source.http.HttpFetcher
import com.onlinereader.source.http.HttpRequestSpec
import com.onlinereader.source.http.HttpResponseData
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SourceProbeApiIntegrationTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val authSecret = "phase4-probe-test-auth-secret-at-least-32-chars!"

    private fun testConfig(
        tempDir: Path,
        autoSyncEnabled: Boolean = false,
        autoProbeEnabled: Boolean = false,
        autoProbeIntervalHours: Int = 12,
        autoProbeFailureThreshold: Int = 3,
        searchMaxActivePerUser: Int = 2,
    ): AppConfig = AppConfig(
        database = DatabaseConfig(
            type = DbType.SQLITE,
            sqlitePath = tempDir.resolve("probe.db").toString(),
        ),
        dataDir = tempDir,
        authSecret = authSecret,
        requireInviteCode = true,
        searchMaxActivePerUser = searchMaxActivePerUser,
        autoSyncEnabled = autoSyncEnabled,
        autoProbeEnabled = autoProbeEnabled,
        autoProbeIntervalHours = autoProbeIntervalHours,
        autoProbeFailureThreshold = autoProbeFailureThreshold,
        allowPrivateHosts = false,
    )

    private fun sampleSourceJson(name: String, baseUrl: String): String = """
        {
          "bookSourceName": "$name",
          "bookSourceUrl": "$baseUrl",
          "bookSourceGroup": "probe",
          "enabled": true,
          "searchUrl": "$baseUrl/search?q={{key}}",
          "ruleSearch": {
            "bookList": ".book",
            "name": ".title@text",
            "author": ".author@text",
            "bookUrl": "a@href"
          }
        }
    """.trimIndent()

    private suspend fun ApplicationTestBuilder.bootstrapUsers(): Triple<AuthResponse, AuthResponse, AuthResponse> {
        val adminResp = client.post("/api/auth/register") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(RegisterRequest("admin_p4", "AdminPass123!")))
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

        val user1Resp = client.post("/api/auth/register") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(RegisterRequest("alice_p4", "AlicePass123!", invite.code)))
        }
        assertEquals(HttpStatusCode.Created, user1Resp.status)
        val user1 = json.decodeFromString<AuthResponse>(user1Resp.bodyAsText())

        val user2Resp = client.post("/api/auth/register") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(RegisterRequest("bob_p4", "BobPass12345!", invite.code)))
        }
        assertEquals(HttpStatusCode.Created, user2Resp.status)
        val user2 = json.decodeFromString<AuthResponse>(user2Resp.bodyAsText())

        return Triple(admin, user1, user2)
    }

    private suspend fun ApplicationTestBuilder.createSource(
        token: String,
        scope: String,
        name: String,
        sourceUrl: String,
    ): BookSourceDto {
        val resp = client.post("/api/sources") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(
                json.encodeToString(
                    CreateSourceRequest(
                        scope = scope,
                        name = name,
                        sourceUrl = sourceUrl,
                        groupName = "probe",
                        rawJson = sampleSourceJson(name, sourceUrl),
                        enabled = true,
                    ),
                ),
            )
        }
        assertEquals(HttpStatusCode.Created, resp.status, "createSource failed: ${resp.bodyAsText()}")
        return json.decodeFromString<BookSourceDto>(resp.bodyAsText())
    }

    private fun htmlResponse(url: String, body: String): HttpResponseData = HttpResponseData(
        finalUrl = url,
        statusCode = 200,
        headers = mapOf("content-type" to listOf("text/html; charset=utf-8")),
        body = body,
        contentType = "text/html; charset=utf-8",
    )

    @Test
    fun `AppConfig fromEnv applies safe defaults and clamps automation env vars`() {
        val secret = "a-very-strong-random-test-secret-0123456789!"
        val defaults = AppConfig.fromEnv(mapOf("AUTH_SECRET" to secret))
        assertTrue(defaults.autoSyncEnabled)
        assertEquals(5L, defaults.autoSyncCheckMinutes)
        assertFalse(defaults.autoProbeEnabled)
        assertEquals(12, defaults.autoProbeIntervalHours)
        assertEquals(3, defaults.autoProbeFailureThreshold)
        assertEquals("星", defaults.autoProbeKeyword)
        assertFalse(defaults.ssrfAllowFakeIp)
        assertNull(defaults.outboundProxyUrl)
        assertFalse(defaults.allowPrivateHosts)

        val clamped = AppConfig.fromEnv(
            mapOf(
                "AUTH_SECRET" to secret,
                "AUTO_SUBSCRIPTION_SYNC_ENABLED" to "false",
                "AUTO_SUBSCRIPTION_SYNC_CHECK_MINUTES" to "99999",
                "AUTO_PROBE_ENABLED" to "true",
                "AUTO_PROBE_INTERVAL_HOURS" to "0",
                "AUTO_PROBE_FAILURE_THRESHOLD" to "99",
                "AUTO_PROBE_KEYWORD" to "   " + "星".repeat(50) + "   ",
            ),
        )
        assertFalse(clamped.autoSyncEnabled)
        assertEquals(1440L, clamped.autoSyncCheckMinutes)
        assertTrue(clamped.autoProbeEnabled)
        assertEquals(1, clamped.autoProbeIntervalHours)
        assertEquals(10, clamped.autoProbeFailureThreshold)
        assertEquals(32, clamped.autoProbeKeyword.length)
        assertFalse(clamped.allowPrivateHosts)

        val blankKeywordFallback = AppConfig.fromEnv(
            mapOf(
                "AUTH_SECRET" to secret,
                "AUTO_PROBE_KEYWORD" to "   ",
            ),
        )
        assertEquals("星", blankKeywordFallback.autoProbeKeyword)
    }

    @Test
    fun `probe RBAC classification auto-disable manual re-enable summary masking and isolation`() {
        val tempDir = Files.createTempDirectory("or-probe-rbac")
        try {
            val config = testConfig(tempDir, autoProbeFailureThreshold = 3)
            val fetcher = object : HttpFetcher {
                override fun fetch(request: HttpRequestSpec): HttpResponseData {
                    val url = request.url
                    return when {
                        url.startsWith("https://ok-source.example") -> htmlResponse(
                            url,
                            """<html><body><div class="book"><a class="title" href="/b/1">星海</a><span class="author">作者A</span></div></body></html>""",
                        )
                        url.startsWith("https://empty-source.example") -> htmlResponse(
                            url,
                            """<html><body><div class="none">no matches</div></body></html>""",
                        )
                        url.startsWith("https://ssrf-source.example") -> throw IOException(
                            "canceled due to com.onlinereader.crawler.SsrfBlockedException: Blocked private host 127.0.0.1",
                            SsrfBlockedException("Blocked private host 127.0.0.1"),
                        )
                        url.startsWith("https://err-source.example") -> throw IOException("upstream reset by peer")
                        else -> error("Unexpected URL: $url")
                    }
                }
            }
            val services = AppServices(config = config, httpFetcherOverride = fetcher)

            testApplication {
                application { onlineReaderModule(config, servicesOverride = services) }

                val (admin, alice, bob) = bootstrapUsers()

                val pubOk = createSource(admin.token, "PUBLIC", "PubOK", "https://ok-source.example")
                val pubEmpty = createSource(admin.token, "PUBLIC", "PubEmpty", "https://empty-source.example")
                val pubSsrf = createSource(admin.token, "PUBLIC", "PubSSRF", "https://ssrf-source.example")
                val pubErr = createSource(admin.token, "PUBLIC", "PubErr", "https://err-source.example")
                val alicePrivOk = createSource(alice.token, "PRIVATE", "AliceOK", "https://ok-source.example")
                val bobPrivErr = createSource(bob.token, "PRIVATE", "BobErr", "https://err-source.example")

                // USER denied on PUBLIC batch & single probe, and on another user's PRIVATE source.
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.post("/api/sources/probe") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                        contentType(ContentType.Application.Json)
                        setBody(json.encodeToString(SourceProbeRequest(scope = "PUBLIC")))
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.post("/api/sources/${pubOk.id}/probe") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                        contentType(ContentType.Application.Json)
                        setBody("{}")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.post("/api/sources/${bobPrivErr.id}/probe") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                        contentType(ContentType.Application.Json)
                        setBody("{}")
                    }.status,
                )

                // Batch cap > 100 rejected with 400.
                assertEquals(
                    HttpStatusCode.BadRequest,
                    client.post("/api/sources/probe") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                        contentType(ContentType.Application.Json)
                        setBody(
                            json.encodeToString(
                                SourceProbeRequest(
                                    scope = "PUBLIC",
                                    sourceIds = (1L..101L).toList(),
                                ),
                            ),
                        )
                    }.status,
                )

                // ADMIN batch probe classifies OK, EMPTY, SSRF_BLOCKED (unwrapped), and ERROR.
                val pubBatchResp = client.post("/api/sources/probe") {
                    header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            SourceProbeRequest(
                                scope = "PUBLIC",
                                keyword = "星",
                                autoDisable = true,
                                failureThreshold = 3,
                            ),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.OK, pubBatchResp.status)
                val pubBatch = json.decodeFromString<SourceProbeResponse>(pubBatchResp.bodyAsText())
                assertEquals(4, pubBatch.total)
                assertEquals(1, pubBatch.ok)
                assertEquals(1, pubBatch.empty)
                assertEquals(1, pubBatch.ssrfBlocked)
                assertEquals(1, pubBatch.error)
                assertEquals(0, pubBatch.autoDisabledCount)

                val byId = pubBatch.items.associateBy { it.sourceId }
                assertEquals("OK", byId.getValue(pubOk.id).status)
                assertEquals(1, byId.getValue(pubOk.id).matchedCount)
                assertEquals("EMPTY", byId.getValue(pubEmpty.id).status)
                assertEquals(1, byId.getValue(pubEmpty.id).consecutiveFailures)
                assertEquals("SSRF_BLOCKED", byId.getValue(pubSsrf.id).status)
                val ssrfErr = byId.getValue(pubSsrf.id).error.orEmpty()
                assertTrue(ssrfErr.contains("Blocked private host 127.0.0.1"), "Got: $ssrfErr")
                assertFalse(ssrfErr.contains("canceled due to", ignoreCase = true), "Got: $ssrfErr")
                assertEquals("ERROR", byId.getValue(pubErr.id).status)
                assertEquals(1, byId.getValue(pubErr.id).consecutiveFailures)

                // Alice's PRIVATE probe succeeds; Bob's fails once.
                val aliceSingleResp = client.post("/api/sources/${alicePrivOk.id}/probe") {
                    header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(SourceProbeSingleRequest(keyword = "星")))
                }
                assertEquals(HttpStatusCode.OK, aliceSingleResp.status)
                val aliceItem = json.decodeFromString<SourceProbeItemDto>(aliceSingleResp.bodyAsText())
                assertEquals("OK", aliceItem.status)
                assertEquals(0, aliceItem.consecutiveFailures)

                val bobSingleResp = client.post("/api/sources/${bobPrivErr.id}/probe") {
                    header(HttpHeaders.Authorization, "Bearer ${bob.token}")
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(SourceProbeSingleRequest(keyword = "星")))
                }
                assertEquals(HttpStatusCode.OK, bobSingleResp.status)
                val bobItem = json.decodeFromString<SourceProbeItemDto>(bobSingleResp.bodyAsText())
                assertEquals("ERROR", bobItem.status)
                assertEquals(1, bobItem.consecutiveFailures)

                // Trigger 2nd and 3rd failures on pubErr -> auto-disables on threshold 3.
                val second = json.decodeFromString<SourceProbeItemDto>(
                    client.post("/api/sources/${pubErr.id}/probe") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                        contentType(ContentType.Application.Json)
                        setBody(json.encodeToString(SourceProbeSingleRequest(autoDisable = true, failureThreshold = 3)))
                    }.bodyAsText(),
                )
                assertEquals(2, second.consecutiveFailures)
                assertFalse(second.autoDisabled)
                assertTrue(second.enabled)

                val third = json.decodeFromString<SourceProbeItemDto>(
                    client.post("/api/sources/${pubErr.id}/probe") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                        contentType(ContentType.Application.Json)
                        setBody(json.encodeToString(SourceProbeSingleRequest(autoDisable = true, failureThreshold = 3)))
                    }.bodyAsText(),
                )
                assertEquals(3, third.consecutiveFailures)
                assertTrue(third.autoDisabled)
                assertFalse(third.enabled)

                // Non-ADMIN GET /api/sources masks PUBLIC lastCheckError while ADMIN sees it.
                val aliceList = json.decodeFromString<List<BookSourceDto>>(
                    client.get("/api/sources") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                    }.bodyAsText(),
                )
                val pubErrForAlice = aliceList.first { it.id == pubErr.id }
                assertFalse(pubErrForAlice.enabled)
                assertNotNull(pubErrForAlice.autoDisabledAt)
                assertNull(pubErrForAlice.lastCheckError, "Non-admin must not see PUBLIC lastCheckError")
                assertEquals("SSRF_BLOCKED", aliceList.first { it.id == pubSsrf.id }.lastCheckStatus)
                assertNull(aliceList.first { it.id == pubSsrf.id }.lastCheckError)

                val adminList = json.decodeFromString<List<BookSourceDto>>(
                    client.get("/api/sources") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    }.bodyAsText(),
                )
                val pubErrForAdmin = adminList.first { it.id == pubErr.id }
                assertNotNull(pubErrForAdmin.lastCheckError)
                assertNotNull(pubErrForAdmin.autoDisabledAt)
                assertEquals(3, pubErrForAdmin.consecutiveCheckFailures)

                val bobList = json.decodeFromString<List<BookSourceDto>>(
                    client.get("/api/sources") {
                        header(HttpHeaders.Authorization, "Bearer ${bob.token}")
                    }.bodyAsText(),
                )
                assertNotNull(bobList.first { it.id == bobPrivErr.id }.lastCheckError)

                // Summary: PUBLIC readable by signed-in users; PRIVATE isolated per user.
                val pubSummary = json.decodeFromString<SourceProbeSummaryDto>(
                    client.get("/api/sources/probe/summary?scope=PUBLIC") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                    }.bodyAsText(),
                )
                assertEquals(4, pubSummary.total)
                assertEquals(3, pubSummary.enabled)
                assertEquals(1, pubSummary.autoDisabled)
                assertEquals(1, pubSummary.healthy)
                assertEquals(3, pubSummary.failing)
                assertEquals(0, pubSummary.neverChecked)

                val aliceSummary = json.decodeFromString<SourceProbeSummaryDto>(
                    client.get("/api/sources/probe/summary?scope=PRIVATE") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                    }.bodyAsText(),
                )
                assertEquals(1, aliceSummary.total)
                assertEquals(1, aliceSummary.healthy)
                assertEquals(0, aliceSummary.failing)

                val bobSummary = json.decodeFromString<SourceProbeSummaryDto>(
                    client.get("/api/sources/probe/summary?scope=PRIVATE") {
                        header(HttpHeaders.Authorization, "Bearer ${bob.token}")
                    }.bodyAsText(),
                )
                assertEquals(1, bobSummary.total)
                assertEquals(0, bobSummary.healthy)
                assertEquals(1, bobSummary.failing)

                // Manual PATCH { enabled: true } resets consecutiveCheckFailures, autoDisabledAt, and lastCheckError.
                val reEnableResp = client.patch("/api/sources/${pubErr.id}") {
                    header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    contentType(ContentType.Application.Json)
                    setBody(buildJsonObject { put("enabled", true) }.toString())
                }
                assertEquals(HttpStatusCode.OK, reEnableResp.status)
                val reEnabled = json.decodeFromString<BookSourceDto>(reEnableResp.bodyAsText())
                assertTrue(reEnabled.enabled)
                assertEquals(0, reEnabled.consecutiveCheckFailures)
                assertNull(reEnabled.autoDisabledAt)
                assertNull(reEnabled.lastCheckError)
                assertEquals(0, services.sourceHealthTracker.snapshot(pubErr.id.toString()).failStreak)

                // Automation status reports config & lastProbeAt.
                val statusResp = client.get("/api/sources/probe/status") {
                    header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                }
                assertEquals(HttpStatusCode.OK, statusResp.status)
                val status = json.decodeFromString<SourceAutomationStatusDto>(statusResp.bodyAsText())
                assertFalse(status.autoSyncEnabled)
                assertFalse(status.autoProbeEnabled)
                assertEquals(12, status.autoProbeIntervalHours)
                assertEquals(3, status.autoProbeFailureThreshold)
                assertNotNull(status.lastProbeAt)
                assertNull(status.lastSyncTickAt)
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `subscription sync deduplicates overlapping runs with 409 and scheduled due run updates lastSyncedAt`() {
        val tempDir = Files.createTempDirectory("or-probe-sub-sync")
        try {
            val config = testConfig(tempDir, autoSyncEnabled = false)
            val fetchCount = AtomicInteger(0)
            val enteredFetch = CompletableDeferred<Unit>()
            val releaseFetch = CompletableDeferred<Unit>()

            val subPayload = """
                [
                  {
                    "bookSourceName": "Synced Source",
                    "bookSourceUrl": "https://synced-source.example",
                    "bookSourceGroup": "auto",
                    "enabled": true,
                    "searchUrl": "https://synced-source.example/search?q={{key}}",
                    "ruleSearch": { "bookList": ".b", "name": ".t@text", "bookUrl": "a@href" }
                  }
                ]
            """.trimIndent()

            val fetcher = object : HttpFetcher {
                override fun fetch(request: HttpRequestSpec): HttpResponseData {
                    val callNo = fetchCount.incrementAndGet()
                    if (callNo == 1) {
                        enteredFetch.complete(Unit)
                        val deadline = System.currentTimeMillis() + 5_000L
                        while (!releaseFetch.isCompleted && System.currentTimeMillis() < deadline) {
                            Thread.sleep(10)
                        }
                    }
                    return HttpResponseData(
                        finalUrl = request.url,
                        statusCode = 200,
                        headers = mapOf("content-type" to listOf("application/json; charset=utf-8")),
                        body = subPayload,
                        contentType = "application/json; charset=utf-8",
                    )
                }
            }
            val services = AppServices(config = config, httpFetcherOverride = fetcher)

            testApplication {
                application { onlineReaderModule(config, servicesOverride = services) }

                val (admin, _, _) = bootstrapUsers()
                val createSubResp = client.post("/api/subscriptions") {
                    header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            CreateSubscriptionRequest(
                                scope = "PUBLIC",
                                name = "Demo Feed",
                                subscriptionUrl = "https://example.com/demo-feed.json",
                                enabled = true,
                                syncIntervalMinutes = 15,
                            ),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.Created, createSubResp.status)
                val sub = json.decodeFromString<SubscriptionDto>(createSubResp.bodyAsText())
                assertNull(sub.lastSyncedAt)

                // Start a scheduled due sync that blocks inside fetch.
                val batchResult = coroutineScope {
                    val scheduledDeferred = async(Dispatchers.IO) {
                        services.subscriptionSyncScheduler.runDueNow()
                    }
                    enteredFetch.await()

                    // Manual sync for the same subscription returns 409 Conflict immediately.
                    val busyResp = client.post("/api/subscriptions/${sub.id}/sync") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    }
                    assertEquals(HttpStatusCode.Conflict, busyResp.status)

                    releaseFetch.complete(Unit)
                    scheduledDeferred.await()
                }
                assertEquals(1, batchResult.dueCount)
                assertEquals(1, batchResult.executed)
                assertEquals(0, batchResult.failed)

                val syncedRow = transaction(services.dbHandle.database) {
                    SourceSubscriptionsTable.selectAll()
                        .where { SourceSubscriptionsTable.id eq sub.id }
                        .first()
                }
                assertNotNull(syncedRow[SourceSubscriptionsTable.lastSyncedAt])
                assertEquals("OK", syncedRow[SourceSubscriptionsTable.lastStatus])
                assertEquals(1, syncedRow[SourceSubscriptionsTable.lastAddedCount])
                assertNotNull(services.lastSyncTickAt.get())

                // Rewind lastSyncedAt past interval -> due run fires again; status endpoint exposes lastSyncTickAt.
                transaction(services.dbHandle.database) {
                    SourceSubscriptionsTable.update({ SourceSubscriptionsTable.id eq sub.id }) {
                        it[lastSyncedAt] = System.currentTimeMillis() - 16L * 60_000L
                    }
                }
                val secondBatch = services.subscriptionSyncScheduler.runDueNow()
                assertEquals(1, secondBatch.executed)
                assertEquals(2, fetchCount.get())

                val status = json.decodeFromString<SourceAutomationStatusDto>(
                    client.get("/api/sources/probe/status") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    }.bodyAsText(),
                )
                assertNotNull(status.lastSyncTickAt)
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `POST probe returns 429 when user search slot is saturated`() {
        val tempDir = Files.createTempDirectory("or-probe-429")
        try {
            val config = testConfig(tempDir, searchMaxActivePerUser = 1)
            val fetcher = object : HttpFetcher {
                override fun fetch(request: HttpRequestSpec): HttpResponseData {
                    throw SsrfBlockedException("blocked")
                }
            }
            val services = AppServices(config = config, httpFetcherOverride = fetcher)

            testApplication {
                application { onlineReaderModule(config, servicesOverride = services) }

                val (admin, _, _) = bootstrapUsers()
                assertTrue(services.tryAcquireSearchSlot(admin.user.id))
                try {
                    val resp = client.post("/api/sources/probe") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                        contentType(ContentType.Application.Json)
                        setBody(json.encodeToString(SourceProbeRequest(scope = "PUBLIC")))
                    }
                    assertEquals(HttpStatusCode.TooManyRequests, resp.status)
                    assertEquals("2", resp.headers[HttpHeaders.RetryAfter])
                } finally {
                    services.releaseSearchSlot(admin.user.id)
                }
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }
}
