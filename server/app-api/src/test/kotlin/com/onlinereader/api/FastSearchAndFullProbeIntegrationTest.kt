package com.onlinereader.api

import com.onlinereader.crawler.SsrfBlockedException
import com.onlinereader.db.DatabaseConfig
import com.onlinereader.db.DbType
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
import kotlinx.coroutines.delay
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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

class FastSearchAndFullProbeIntegrationTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val authSecret = "item83-fast-search-probe-test-secret-32chars!!"

    private fun testConfig(
        tempDir: Path,
        searchMaxConcurrency: Int = 24,
        searchPerSourceTimeoutMs: Long = 2_500L,
        searchDefaultLimit: Int = 30,
        searchDefaultBudgetMs: Long = 8_000L,
        searchCacheTtlSeconds: Long = 300L,
    ): AppConfig = AppConfig(
        database = DatabaseConfig(
            type = DbType.SQLITE,
            sqlitePath = tempDir.resolve("fast-search.db").toString(),
        ),
        dataDir = tempDir,
        authSecret = authSecret,
        requireInviteCode = true,
        autoSyncEnabled = false,
        autoProbeEnabled = false,
        searchMaxConcurrency = searchMaxConcurrency,
        searchPerSourceTimeoutMs = searchPerSourceTimeoutMs,
        searchDefaultLimit = searchDefaultLimit,
        searchDefaultBudgetMs = searchDefaultBudgetMs,
        searchCacheTtlSeconds = searchCacheTtlSeconds,
        allowPrivateHosts = false,
    )

    private fun sampleSourceJson(name: String, baseUrl: String): String = """
        {
          "bookSourceName": "$name",
          "bookSourceUrl": "$baseUrl",
          "bookSourceGroup": "p6",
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

    private fun htmlResults(url: String, bookTitle: String, author: String = "Tester"): HttpResponseData =
        HttpResponseData(
            finalUrl = url,
            statusCode = 200,
            headers = mapOf("content-type" to listOf("text/html; charset=utf-8")),
            body = """<html><body><div class="book"><a class="title" href="$url/book/1">$bookTitle</a><span class="author">$author</span></div></body></html>""",
            contentType = "text/html; charset=utf-8",
        )

    private data class ParsedSseEvent(val event: String, val data: String)

    private fun parseSseEvents(raw: String): List<ParsedSseEvent> {
        val events = mutableListOf<ParsedSseEvent>()
        var currentEvent = "message"
        val dataLines = mutableListOf<String>()
        for (rawLine in raw.replace("\r\n", "\n").split('\n')) {
            if (rawLine.isEmpty()) {
                if (dataLines.isNotEmpty()) {
                    events.add(ParsedSseEvent(currentEvent, dataLines.joinToString("\n")))
                }
                currentEvent = "message"
                dataLines.clear()
                continue
            }
            if (rawLine.startsWith(":")) continue
            val colon = rawLine.indexOf(':')
            if (colon < 0) continue
            val field = rawLine.substring(0, colon)
            val value = rawLine.substring(colon + 1).removePrefix(" ")
            when (field) {
                "event" -> currentEvent = value
                "data" -> dataLines.add(value)
            }
        }
        if (dataLines.isNotEmpty()) {
            events.add(ParsedSseEvent(currentEvent, dataLines.joinToString("\n")))
        }
        return events
    }

    private suspend fun ApplicationTestBuilder.bootstrapUsers(): Triple<AuthResponse, AuthResponse, AuthResponse> {
        val adminResp = client.post("/api/auth/register") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(RegisterRequest("admin_p6", "AdminPass123!")))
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

        val aliceResp = client.post("/api/auth/register") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(RegisterRequest("alice_p6", "AlicePass123!", invite.code)))
        }
        assertEquals(HttpStatusCode.Created, aliceResp.status)
        val alice = json.decodeFromString<AuthResponse>(aliceResp.bodyAsText())

        val bobResp = client.post("/api/auth/register") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(RegisterRequest("bob_p6", "BobPass12345!", invite.code)))
        }
        assertEquals(HttpStatusCode.Created, bobResp.status)
        val bob = json.decodeFromString<AuthResponse>(bobResp.bodyAsText())

        return Triple(admin, alice, bob)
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
                        groupName = "p6",
                        rawJson = sampleSourceJson(name, sourceUrl),
                        enabled = true,
                    ),
                ),
            )
        }
        assertEquals(HttpStatusCode.Created, resp.status, "createSource failed: ${resp.bodyAsText()}")
        return json.decodeFromString<BookSourceDto>(resp.bodyAsText())
    }

    private suspend fun ApplicationTestBuilder.streamSearch(
        token: String,
        query: String,
        offset: Int? = null,
        limit: Int? = null,
        budgetMs: Long? = null,
    ): Pair<List<SearchResultDto>, SearchDoneEventDto> {
        val params = buildList {
            add("q=$query")
            if (offset != null) add("offset=$offset")
            if (limit != null) add("limit=$limit")
            if (budgetMs != null) add("budgetMs=$budgetMs")
        }.joinToString("&")

        val resp = client.get("/api/search/stream?$params") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(HttpStatusCode.OK, resp.status, "search stream failed: ${resp.bodyAsText()}")
        val events = parseSseEvents(resp.bodyAsText())
        val items = events
            .filter { it.event == "result" }
            .flatMap { json.decodeFromString<List<SearchResultDto>>(it.data) }
        val doneEvent = events.lastOrNull { it.event == "done" }
            ?: error("Missing done SSE event in: ${resp.bodyAsText()}")
        val done = json.decodeFromString<SearchDoneEventDto>(doneEvent.data)
        return items to done
    }

    @Test
    fun `AppConfig fromEnv applies fast search defaults clamps bounds and keeps SSRF closed`() {
        val secret = "strong-random-test-secret-for-item83-0123456789!"
        val defaults = AppConfig.fromEnv(mapOf("AUTH_SECRET" to secret))
        assertEquals(24, defaults.searchMaxConcurrency)
        assertEquals(2_500L, defaults.searchPerSourceTimeoutMs)
        assertEquals(30, defaults.searchDefaultLimit)
        assertEquals(8_000L, defaults.searchDefaultBudgetMs)
        assertEquals(300L, defaults.searchCacheTtlSeconds)
        assertFalse(defaults.allowPrivateHosts)
        assertFalse(defaults.ssrfAllowFakeIp)
        assertNull(defaults.outboundProxyUrl)

        val clamped = AppConfig.fromEnv(
            mapOf(
                "AUTH_SECRET" to secret,
                "SEARCH_MAX_CONCURRENCY" to "999",
                "SEARCH_PER_SOURCE_TIMEOUT_MS" to "100",
                "SEARCH_DEFAULT_LIMIT" to "500",
                "SEARCH_DEFAULT_BUDGET_MS" to "500",
                "SEARCH_CACHE_TTL_SECONDS" to "0",
                "ALLOW_PRIVATE_HOSTS" to "true",
            ),
        )
        assertEquals(32, clamped.searchMaxConcurrency)
        assertEquals(500L, clamped.searchPerSourceTimeoutMs)
        assertEquals(200, clamped.searchDefaultLimit)
        assertEquals(1_000L, clamped.searchDefaultBudgetMs)
        assertEquals(0L, clamped.searchCacheTtlSeconds)
        assertFalse(clamped.allowPrivateHosts)
    }

    @Test
    fun `prioritized Top-N paged search returns verified OK sources before unchecked and failing sources`() {
        val tempDir = Files.createTempDirectory("or-p6-paged-search")
        try {
            val config = testConfig(tempDir, searchCacheTtlSeconds = 0L)
            val fetcher = object : HttpFetcher {
                override fun fetch(request: HttpRequestSpec): HttpResponseData {
                    val url = request.url
                    return when {
                        url.startsWith("https://failing.example") -> throw IOException("upstream failure")
                        url.startsWith("https://unchecked.example") -> htmlResults(url, "Unchecked Book")
                        url.startsWith("https://ok-slow.example") -> {
                            Thread.sleep(60)
                            htmlResults(url, "OkSlow Book")
                        }
                        url.startsWith("https://ok-fast.example") -> {
                            Thread.sleep(5)
                            htmlResults(url, "OkFast Book")
                        }
                        else -> error("Unexpected URL: $url")
                    }
                }
            }
            val firstServices = AppServices(config = config, httpFetcherOverride = fetcher)

            testApplication {
                application { onlineReaderModule(config, servicesOverride = firstServices) }

                val (admin, alice, _) = bootstrapUsers()
                // Insert failing and unchecked FIRST so id order would put them first unless ranked properly.
                val failing = createSource(admin.token, "PUBLIC", "Failing", "https://failing.example")
                createSource(admin.token, "PUBLIC", "Unchecked", "https://unchecked.example")
                val okSlow = createSource(admin.token, "PUBLIC", "OkSlow", "https://ok-slow.example")
                val okFast = createSource(admin.token, "PUBLIC", "OkFast", "https://ok-fast.example")

                // Probe failing, okSlow, and okFast (leave unchecked as NULL).
                assertEquals(
                    HttpStatusCode.OK,
                    client.post("/api/sources/${failing.id}/probe") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                        contentType(ContentType.Application.Json)
                        setBody(json.encodeToString(SourceProbeSingleRequest(autoDisable = false)))
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.OK,
                    client.post("/api/sources/${okSlow.id}/probe") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                        contentType(ContentType.Application.Json)
                        setBody(json.encodeToString(SourceProbeSingleRequest(autoDisable = false)))
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.OK,
                    client.post("/api/sources/${okFast.id}/probe") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                        contentType(ContentType.Application.Json)
                        setBody(json.encodeToString(SourceProbeSingleRequest(autoDisable = false)))
                    }.status,
                )

                // Batch 0: limit=2, offset=0 -> returns the two OK sources with hasMore=true, nextOffset=2.
                val (batch0Items, batch0Done) = streamSearch(alice.token, "star", offset = 0, limit = 2)
                assertEquals(4, batch0Done.poolTotal)
                assertEquals(0, batch0Done.offset)
                assertEquals(2, batch0Done.totalSources)
                assertEquals(2, batch0Done.remainingSources)
                assertTrue(batch0Done.hasMore)
                assertEquals(2, batch0Done.nextOffset)
                assertFalse(batch0Done.cached)
                assertFalse(batch0Done.timedOutBudget)
                assertEquals(setOf("OkFast Book", "OkSlow Book"), batch0Items.map { it.name }.toSet())

                // Batch 1: limit=2, offset=2 -> returns unchecked + failing with hasMore=false, nextOffset=null.
                val (batch1Items, batch1Done) = streamSearch(alice.token, "star", offset = 2, limit = 2)
                assertEquals(4, batch1Done.poolTotal)
                assertEquals(2, batch1Done.offset)
                assertEquals(2, batch1Done.totalSources)
                assertEquals(0, batch1Done.remainingSources)
                assertFalse(batch1Done.hasMore)
                assertNull(batch1Done.nextOffset)
                assertEquals(setOf("Unchecked Book"), batch1Items.map { it.name }.toSet())
                assertEquals(1, batch1Done.failedSources)
            }

            // Simulate JVM restart (fresh empty in-memory SourceHealthTracker): DB ranking still puts OK first!
            val restartedServices = AppServices(config = config, httpFetcherOverride = fetcher)
            testApplication {
                application { onlineReaderModule(config, servicesOverride = restartedServices) }
                val loginResp = client.post("/api/auth/login") {
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(LoginRequest("alice_p6", "AlicePass123!")))
                }
                assertEquals(HttpStatusCode.OK, loginResp.status)
                val alice = json.decodeFromString<AuthResponse>(loginResp.bodyAsText())

                val (batch0Items, batch0Done) = streamSearch(alice.token, "restart", offset = 0, limit = 2)
                assertEquals(4, batch0Done.poolTotal)
                assertTrue(batch0Done.hasMore)
                assertEquals(2, batch0Done.nextOffset)
                assertEquals(setOf("OkFast Book", "OkSlow Book"), batch0Items.map { it.name }.toSet())
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `search cache serves repeat hits isolates private sources and invalidates on edit and probe`() {
        val tempDir = Files.createTempDirectory("or-p6-search-cache")
        try {
            val config = testConfig(tempDir, searchCacheTtlSeconds = 300L)
            val fetchCalls = AtomicInteger(0)
            val fetcher = object : HttpFetcher {
                override fun fetch(request: HttpRequestSpec): HttpResponseData {
                    fetchCalls.incrementAndGet()
                    val url = request.url
                    return when {
                        url.startsWith("https://pub-cache.example") -> htmlResults(url, "Public Cached Book")
                        url.startsWith("https://alice-priv.example") -> htmlResults(url, "Alice Secret Book")
                        else -> error("Unexpected URL: $url")
                    }
                }
            }
            val services = AppServices(config = config, httpFetcherOverride = fetcher)

            testApplication {
                application { onlineReaderModule(config, servicesOverride = services) }
                val (admin, alice, bob) = bootstrapUsers()

                val pub = createSource(admin.token, "PUBLIC", "PubCache", "https://pub-cache.example")
                val alicePriv = createSource(alice.token, "PRIVATE", "AlicePriv", "https://alice-priv.example")

                // Alice (has PRIVATE source) searches -> cache miss (2 calls).
                val (aliceFirst, aliceFirstDone) = streamSearch(alice.token, "galaxy", offset = 0, limit = 10)
                assertFalse(aliceFirstDone.cached)
                assertEquals(2, fetchCalls.get())
                assertEquals(setOf("Public Cached Book", "Alice Secret Book"), aliceFirst.map { it.name }.toSet())

                // Alice repeats search -> cache HIT (0 new fetcher calls, cached=true).
                val (aliceSecond, aliceSecondDone) = streamSearch(alice.token, "galaxy", offset = 0, limit = 10)
                assertTrue(aliceSecondDone.cached)
                assertEquals(2, fetchCalls.get())
                assertEquals(setOf("Public Cached Book", "Alice Secret Book"), aliceSecond.map { it.name }.toSet())

                // Bob (no PRIVATE sources) searches -> cache MISS under publicKey (1 call), never sees Alice's secret book.
                val (bobFirst, bobFirstDone) = streamSearch(bob.token, "galaxy", offset = 0, limit = 10)
                assertFalse(bobFirstDone.cached)
                assertEquals(3, fetchCalls.get())
                assertEquals(setOf("Public Cached Book"), bobFirst.map { it.name }.toSet())

                // Bob repeats -> cache HIT (0 new calls).
                val (bobSecond, bobSecondDone) = streamSearch(bob.token, "galaxy", offset = 0, limit = 10)
                assertTrue(bobSecondDone.cached)
                assertEquals(3, fetchCalls.get())
                assertEquals(setOf("Public Cached Book"), bobSecond.map { it.name }.toSet())

                // Alice edits her PRIVATE source -> invalidates ONLY Alice's cache, Bob stays cached!
                assertEquals(
                    HttpStatusCode.OK,
                    client.patch("/api/sources/${alicePriv.id}") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                        contentType(ContentType.Application.Json)
                        setBody(buildJsonObject { put("name", "AlicePrivRenamed") }.toString())
                    }.status,
                )
                val (_, aliceAfterPrivEdit) = streamSearch(alice.token, "galaxy", offset = 0, limit = 10)
                assertFalse(aliceAfterPrivEdit.cached)
                assertEquals(5, fetchCalls.get())
                val (_, bobStillCached) = streamSearch(bob.token, "galaxy", offset = 0, limit = 10)
                assertTrue(bobStillCached.cached)
                assertEquals(5, fetchCalls.get())

                // Re-warm Alice cache, then probe PUBLIC source -> invalidates ALL entries.
                val (_, aliceWarmed) = streamSearch(alice.token, "galaxy", offset = 0, limit = 10)
                assertTrue(aliceWarmed.cached)
                assertEquals(
                    HttpStatusCode.OK,
                    client.post("/api/sources/${pub.id}/probe") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                        contentType(ContentType.Application.Json)
                        setBody(json.encodeToString(SourceProbeSingleRequest(autoDisable = false)))
                    }.status,
                )
                val callsAfterProbe = fetchCalls.get()
                val (_, aliceAfterPubProbe) = streamSearch(alice.token, "galaxy", offset = 0, limit = 10)
                assertFalse(aliceAfterPubProbe.cached)
                assertEquals(callsAfterProbe + 2, fetchCalls.get())
                val (_, bobAfterPubProbe) = streamSearch(bob.token, "galaxy", offset = 0, limit = 10)
                assertFalse(bobAfterPubProbe.cached)
                assertEquals(callsAfterProbe + 3, fetchCalls.get())
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `search totalBudgetMs cuts off slow sources and reports timedOutBudget and hasMore`() {
        val tempDir = Files.createTempDirectory("or-p6-budget")
        try {
            val config = testConfig(
                tempDir = tempDir,
                searchMaxConcurrency = 1,
                searchPerSourceTimeoutMs = 5_000L,
                searchCacheTtlSeconds = 0L,
            )
            val fetcher = object : HttpFetcher {
                override fun fetch(request: HttpRequestSpec): HttpResponseData {
                    Thread.sleep(3_000L)
                    return htmlResults(request.url, "Late Book")
                }
            }
            val services = AppServices(config = config, httpFetcherOverride = fetcher)

            testApplication {
                application { onlineReaderModule(config, servicesOverride = services) }
                val (admin, alice, _) = bootstrapUsers()
                createSource(admin.token, "PUBLIC", "Slow1", "https://slow1.example")
                createSource(admin.token, "PUBLIC", "Slow2", "https://slow2.example")

                val (_, done) = streamSearch(alice.token, "slow", offset = 0, limit = 2, budgetMs = 1_000L)
                assertTrue(done.timedOutBudget, "Expected timedOutBudget=true, got $done")
                assertTrue(done.hasMore, "Expected hasMore=true, got $done")
                assertEquals(2, done.poolTotal)
                assertNotNull(done.nextOffset)
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `full pool probe lifecycle supports 204 403 409 completion counts and cancel`() {
        val tempDir = Files.createTempDirectory("or-p6-full-probe")
        try {
            val config = testConfig(tempDir)
            val gateEntered = CompletableDeferred<Unit>()
            val gateRelease = CompletableDeferred<Unit>()
            val gateActive = AtomicInteger(0)

            val fetcher = object : HttpFetcher {
                override fun fetch(request: HttpRequestSpec): HttpResponseData {
                    val url = request.url
                    if (url.startsWith("https://cancel-slow.example") && gateActive.get() == 1) {
                        gateEntered.complete(Unit)
                        val deadline = System.currentTimeMillis() + 10_000L
                        while (!gateRelease.isCompleted && System.currentTimeMillis() < deadline) {
                            Thread.sleep(20)
                        }
                        return htmlResults(url, "Cancelled Book")
                    }
                    return when {
                        url.startsWith("https://fp-ok.example") -> htmlResults(url, "OK Book")
                        url.startsWith("https://fp-ssrf.example") -> throw IOException(
                            "canceled due to com.onlinereader.crawler.SsrfBlockedException: Blocked private IP",
                            SsrfBlockedException("Blocked private IP"),
                        )
                        url.startsWith("https://fp-err.example") -> throw IOException("network error")
                        else -> htmlResults(url, "Other OK Book")
                    }
                }
            }
            val services = AppServices(config = config, httpFetcherOverride = fetcher)

            testApplication {
                application { onlineReaderModule(config, servicesOverride = services) }
                val (admin, alice, _) = bootstrapUsers()

                // No job yet -> 204 No Content, cancel -> 404 Not Found.
                assertEquals(
                    HttpStatusCode.NoContent,
                    client.get("/api/sources/probe/full/status?scope=PUBLIC") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.NotFound,
                    client.post("/api/sources/probe/full/cancel") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                        contentType(ContentType.Application.Json)
                        setBody(json.encodeToString(FullPoolProbeCancelRequest(scope = "PUBLIC")))
                    }.status,
                )

                // USER gets 403 on PUBLIC start and cancel.
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.post("/api/sources/probe/full") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                        contentType(ContentType.Application.Json)
                        setBody(json.encodeToString(FullPoolProbeRequest(scope = "PUBLIC")))
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.post("/api/sources/probe/full/cancel") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                        contentType(ContentType.Application.Json)
                        setBody(json.encodeToString(FullPoolProbeCancelRequest(scope = "PUBLIC")))
                    }.status,
                )

                createSource(admin.token, "PUBLIC", "FpOk", "https://fp-ok.example")
                createSource(admin.token, "PUBLIC", "FpSsrf", "https://fp-ssrf.example")
                createSource(admin.token, "PUBLIC", "FpErr", "https://fp-err.example")
                createSource(admin.token, "PUBLIC", "CancelSlow", "https://cancel-slow.example")

                // First run with gate held (autoDisable=false so all 4 stay enabled for the full sweep).
                gateActive.set(1)
                val startCancelResp = client.post("/api/sources/probe/full") {
                    header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            FullPoolProbeRequest(
                                scope = "PUBLIC",
                                keyword = "星",
                                autoDisable = false,
                                failureThreshold = 3,
                                chunkSize = 10,
                            ),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.Accepted, startCancelResp.status)
                gateEntered.await()

                // USER may read PUBLIC full-pool probe status read-only.
                assertEquals(
                    HttpStatusCode.OK,
                    client.get("/api/sources/probe/full/status?scope=PUBLIC") {
                        header(HttpHeaders.Authorization, "Bearer ${alice.token}")
                    }.status,
                )

                val dupResp = client.post("/api/sources/probe/full") {
                    header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(FullPoolProbeRequest(scope = "PUBLIC")))
                }
                assertEquals(HttpStatusCode.Conflict, dupResp.status)

                val cancelResp = client.post("/api/sources/probe/full/cancel") {
                    header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(FullPoolProbeCancelRequest(scope = "PUBLIC")))
                }
                assertEquals(HttpStatusCode.OK, cancelResp.status)
                val cancelledStatus = json.decodeFromString<FullPoolProbeStatusDto>(cancelResp.bodyAsText())
                assertTrue(cancelledStatus.cancelled)
                assertFalse(cancelledStatus.running)
                gateRelease.complete(Unit)

                // Wait briefly for cancelled worker to unwind cleanly, then run full sweep to completion.
                delay(150)
                gateActive.set(0)
                val startResp = client.post("/api/sources/probe/full") {
                    header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            FullPoolProbeRequest(
                                scope = "PUBLIC",
                                keyword = "星",
                                autoDisable = true,
                                failureThreshold = 1,
                                chunkSize = 10,
                            ),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.Accepted, startResp.status)

                var finalStatus: FullPoolProbeStatusDto? = null
                val deadline = System.currentTimeMillis() + 10_000L
                while (System.currentTimeMillis() < deadline) {
                    val statusResp = client.get("/api/sources/probe/full/status?scope=PUBLIC") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    }
                    assertEquals(HttpStatusCode.OK, statusResp.status)
                    val parsed = json.decodeFromString<FullPoolProbeStatusDto>(statusResp.bodyAsText())
                    if (!parsed.running) {
                        finalStatus = parsed
                        break
                    }
                    delay(50)
                }
                assertNotNull(finalStatus)
                assertFalse(finalStatus.running)
                assertFalse(finalStatus.cancelled)
                assertEquals(4, finalStatus.total)
                assertEquals(4, finalStatus.processed)
                assertEquals(2, finalStatus.ok)
                assertEquals(1, finalStatus.ssrfBlocked)
                assertEquals(1, finalStatus.error)
                assertEquals(2, finalStatus.autoDisabledCount)
                assertNotNull(finalStatus.finishedAt)
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }
}
