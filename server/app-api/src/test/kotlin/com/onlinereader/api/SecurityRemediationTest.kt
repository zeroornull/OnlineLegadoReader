package com.onlinereader.api

import com.onlinereader.crawler.HostCircuitOpenException
import com.onlinereader.crawler.HostRateLimiter
import com.onlinereader.crawler.SafeHttpClient
import com.onlinereader.db.DatabaseConfig
import com.onlinereader.db.DbType
import com.onlinereader.db.InviteCodesTable
import com.onlinereader.db.UsersTable
import com.onlinereader.source.http.HttpRequestSpec
import com.sun.net.httpserver.HttpServer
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
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class SecurityRemediationTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val validSecret = "security-test-secret-key-at-least-32-chars-ok!"

    private fun testConfig(
        tempDir: Path,
        staticWebDir: Path? = null,
        quotaBytes: Long = 200L * 1024 * 1024,
        maxImportPayloadBytes: Int = 5 * 1024 * 1024,
        authLoginRateLimitPerMin: Int = 30,
        authRegisterRateLimitPerMin: Int = 20,
    ): AppConfig = AppConfig(
        database = DatabaseConfig(
            type = DbType.SQLITE,
            sqlitePath = tempDir.resolve("sec.db").toString(),
        ),
        dataDir = tempDir,
        staticWebDir = staticWebDir,
        authSecret = validSecret,
        requireInviteCode = true,
        defaultUserQuotaBytes = quotaBytes,
        maxImportPayloadBytes = maxImportPayloadBytes,
        authLoginRateLimitPerMin = authLoginRateLimitPerMin,
        authRegisterRateLimitPerMin = authRegisterRateLimitPerMin,
    )

    @Test
    fun `C-1 rejects empty, short, low-variety, and placeholder AUTH_SECRET unless dev ephemeral flag allows empty`() {
        val tempDir = Files.createTempDirectory("or-c1-test")
        try {
            val baseEnv = mapOf("DATA_DIR" to tempDir.toString(), "ALLOW_PRIVATE_HOSTS" to "true")

            // Empty secret fails closed by default
            assertFailsWith<IllegalStateException> {
                AppConfig.fromEnv(baseEnv)
            }
            // Short secret fails closed even with dev flag
            assertFailsWith<IllegalStateException> {
                AppConfig.fromEnv(baseEnv + mapOf("AUTH_SECRET" to "too-short", "ALLOW_DEV_EPHEMERAL_SECRET" to "true"))
            }
            // Known placeholders fail closed
            val placeholders = listOf(
                "change-me-to-a-long-random-secret-in-production",
                "replace-with-a-random-32-char-secret",
                "your-secret-key-that-is-over-32-characters-long",
                "placeholder-secret-value-over-32-characters",
                "a".repeat(48),
            )
            for (bad in placeholders) {
                assertFailsWith<IllegalStateException>("Expected rejection for placeholder: $bad") {
                    AppConfig.fromEnv(baseEnv + ("AUTH_SECRET" to bad))
                }
            }
            // Direct AppConfig constructor also rejects weak secret
            assertFailsWith<IllegalArgumentException> {
                AppConfig(authSecret = "replace-with-a-random-32-char-secret")
            }

            // Empty secret succeeds ONLY with explicit ALLOW_DEV_EPHEMERAL_SECRET=true and keeps allowPrivateHosts=false
            val dev1 = AppConfig.fromEnv(baseEnv + ("ALLOW_DEV_EPHEMERAL_SECRET" to "true"))
            val dev2 = AppConfig.fromEnv(baseEnv + ("ALLOW_DEV_EPHEMERAL_SECRET" to "true"))
            assertTrue(dev1.authSecret.length >= 32)
            assertNotEquals(dev1.authSecret, dev2.authSecret)
            assertFalse(dev1.allowPrivateHosts)

            // Strong secret succeeds and keeps allowPrivateHosts=false
            val strong = AppConfig.fromEnv(baseEnv + ("AUTH_SECRET" to validSecret))
            assertEquals(validSecret, strong.authSecret)
            assertFalse(strong.allowPrivateHosts)
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `H-1 emits strict CSP and security headers on API health and SPA HTML`() {
        val tempDir = Files.createTempDirectory("or-h1-test")
        try {
            val webDir = tempDir.resolve("web")
            Files.createDirectories(webDir)
            Files.writeString(webDir.resolve("index.html"), "<!doctype html><html><body>OK</body></html>")

            val config = testConfig(tempDir, staticWebDir = webDir)
            val expectedCsp =
                "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline' blob:; " +
                    "font-src 'self' blob: data:; img-src 'self' blob: data: https: http:; " +
                    "media-src 'self' blob:; connect-src 'self'; object-src 'none'; " +
                    "base-uri 'self'; frame-src 'self' blob:; frame-ancestors 'none'"

            testApplication {
                application { onlineReaderModule(config) }

                for (path in listOf("/api/health", "/", "/reader/123")) {
                    val resp = client.get(path)
                    assertEquals(HttpStatusCode.OK, resp.status, "Unexpected status for $path")
                    assertEquals(expectedCsp, resp.headers["Content-Security-Policy"], "CSP mismatch on $path")
                    assertEquals(listOf("nosniff"), resp.headers.getAll("X-Content-Type-Options"), "nosniff mismatch on $path")
                    assertEquals("no-referrer", resp.headers["Referrer-Policy"], "Referrer-Policy mismatch on $path")
                    assertEquals("DENY", resp.headers["X-Frame-Options"], "X-Frame-Options mismatch on $path")
                    val csp = resp.headers["Content-Security-Policy"].orEmpty()
                    assertFalse(csp.contains("script-src 'self' 'unsafe-inline'"))
                    assertFalse(csp.contains("script-src 'self' blob:"))
                }
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `H-4 enforces POST body cap, rejects expired timeoutMs, honors short timeoutMs, and guards redirect hops`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        val baseUrl = "http://127.0.0.1:$port"
        val hits = AtomicInteger(0)

        server.createContext("/slow") { exchange ->
            hits.incrementAndGet()
            Thread.sleep(400L)
            val bytes = "slow-ok".toByteArray(StandardCharsets.UTF_8)
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.createContext("/redir") { exchange ->
            exchange.responseHeaders.add("Location", "http://localhost:$port/target")
            exchange.sendResponseHeaders(302, -1L)
            exchange.close()
        }
        server.createContext("/target") { exchange ->
            hits.incrementAndGet()
            val bytes = "target-ok".toByteArray(StandardCharsets.UTF_8)
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()

        try {
            SafeHttpClient(allowPrivateHosts = true).use { client ->
                val limiter = HostRateLimiter(minIntervalMs = 0L, failThreshold = 2, cooldownMs = 60_000L)
                val fetcher = CrawlerHttpFetcher(httpClient = client, rateLimiter = limiter)

                // Oversized POST body (> 1 MiB) rejected before network call
                val oversizedBody = "x".repeat(CrawlerHttpFetcher.DEFAULT_MAX_POST_BODY_BYTES + 1)
                assertFailsWith<IllegalArgumentException> {
                    fetcher.fetch(
                        HttpRequestSpec(url = "$baseUrl/slow", method = "POST", body = oversizedBody),
                    )
                }
                assertEquals(0, hits.get())

                // Expired deadlines (0 and negative) abort immediately without network call or clamping to 500ms
                assertFailsWith<SocketTimeoutException> {
                    fetcher.fetch(HttpRequestSpec(url = "$baseUrl/slow", timeoutMs = 0L))
                }
                assertFailsWith<SocketTimeoutException> {
                    fetcher.fetch(HttpRequestSpec(url = "$baseUrl/slow", timeoutMs = -50L))
                }
                assertEquals(0, hits.get())

                // Small remaining timeoutMs (e.g. 120ms) is NOT clamped up to 500ms (server sleeps 400ms)
                val startNanos = System.nanoTime()
                assertFailsWith<kotlinx.coroutines.TimeoutCancellationException> {
                    fetcher.fetch(HttpRequestSpec(url = "$baseUrl/slow", timeoutMs = 120L))
                }
                val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
                assertTrue(elapsedMs < 380L, "Expected timeout before 400ms server sleep, got ${elapsedMs}ms")

                // Open circuit breaker on redirect target host blocks redirect hop via perHopPermit
                // and does NOT charge failure against initial host (127.0.0.1).
                val initialBefore = limiter.snapshot("127.0.0.1").failStreak
                limiter.recordFailure("localhost")
                limiter.recordFailure("localhost") // trips circuit on localhost (failThreshold = 2)
                assertFailsWith<HostCircuitOpenException> {
                    fetcher.fetch(HttpRequestSpec(url = "$baseUrl/redir", timeoutMs = 3_000L))
                }
                assertEquals(initialBefore, limiter.snapshot("127.0.0.1").failStreak)
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `H-6 and L-3 enforce atomic single-use invite redemption and invite-before-duplicate check`() {
        val tempDir = Files.createTempDirectory("or-h6-test")
        try {
            val config = testConfig(tempDir)
            AppServices(config).use { services ->
                runBlocking {
                    // First user becomes ADMIN
                    val admin = services.authService.register(
                        RegisterRequest(username = "firstadmin", password = "Password123!"),
                    )
                    assertEquals("ADMIN", admin.user.role)

                    // L-3: duplicate username without invite code returns 403 (not 409)
                    val enumAttempt = assertFailsWith<AuthException> {
                        services.authService.register(
                            RegisterRequest(username = "firstadmin", password = "Password123!", inviteCode = null),
                        )
                    }
                    assertEquals(403, enumAttempt.statusCode)

                    // L-3: unknown username vs disabled user after wrong password both return 401
                    val unknownErr = assertFailsWith<AuthException> {
                        services.authService.login(LoginRequest(username = "doesnotexist", password = "WrongPassword1!"))
                    }
                    assertEquals(401, unknownErr.statusCode)

                    val singleInvite = services.authService.createInviteCode(
                        AuthPrincipal(admin.user.id, admin.user.username, admin.user.role),
                        CreateInviteRequest(maxUses = 1, ttlHours = 1),
                    )

                    // 8 concurrent registrations against the single-use invite -> strictly 1 succeeds, 7 fail with 403
                    val results = (1..8).map { idx ->
                        async(Dispatchers.IO) {
                            runCatching {
                                services.authService.register(
                                    RegisterRequest(
                                        username = "racer_$idx",
                                        password = "Password123!",
                                        inviteCode = singleInvite.code,
                                    ),
                                )
                            }
                        }
                    }.awaitAll()

                    val successes = results.count { it.isSuccess }
                    val failures = results.mapNotNull { it.exceptionOrNull() }
                    assertEquals(1, successes, "Expected exactly 1 successful registration")
                    assertEquals(7, failures.size)
                    assertTrue(failures.all { it is AuthException && it.statusCode == 403 })

                    val usedCount = transaction(services.dbHandle.database) {
                        InviteCodesTable.selectAll()
                            .where { InviteCodesTable.code eq singleInvite.code }
                            .single()[InviteCodesTable.usedCount]
                    }
                    assertEquals(1, usedCount)

                    // L-3: disabled user with WRONG password gets 401, with RIGHT password gets 403
                    val winnerId = results.first { it.isSuccess }.getOrThrow().user.id
                    val winnerName = results.first { it.isSuccess }.getOrThrow().user.username
                    services.authService.setUserDisabled(winnerId, true)
                    val wrongPwDisabled = assertFailsWith<AuthException> {
                        services.authService.login(LoginRequest(username = winnerName, password = "WrongPassword!"))
                    }
                    assertEquals(401, wrongPwDisabled.statusCode)
                    val rightPwDisabled = assertFailsWith<AuthException> {
                        services.authService.login(LoginRequest(username = winnerName, password = "Password123!"))
                    }
                    assertEquals(403, rightPwDisabled.statusCode)
                }
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `M-1 rejects query token on search stream and L-7 rejects unprefixed Authorization header`() {
        val tempDir = Files.createTempDirectory("or-m1-l7-test")
        try {
            val config = testConfig(tempDir)
            testApplication {
                application { onlineReaderModule(config) }

                val admin = json.decodeFromString<AuthResponse>(
                    client.post("/api/auth/register") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"username":"m1admin","password":"Password123!"}""")
                    }.bodyAsText(),
                )

                // M-1: ?token= fallback must be rejected with 401
                assertEquals(
                    HttpStatusCode.Unauthorized,
                    client.get("/api/search/stream?q=Star&token=${admin.token}").status,
                )

                // L-7: raw unprefixed token, Basic prefix, and lowercase/malformed schemes must be rejected
                assertEquals(
                    HttpStatusCode.Unauthorized,
                    client.get("/api/auth/me") {
                        header(HttpHeaders.Authorization, admin.token)
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.Unauthorized,
                    client.get("/api/auth/me") {
                        header(HttpHeaders.Authorization, "Basic ${admin.token}")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.Unauthorized,
                    client.get("/api/auth/me") {
                        header(HttpHeaders.Authorization, "bearer ${admin.token}")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.Unauthorized,
                    client.get("/api/auth/me") {
                        header(HttpHeaders.Authorization, "Bearer${admin.token}")
                    }.status,
                )
                // Valid Bearer header succeeds
                assertEquals(
                    HttpStatusCode.OK,
                    client.get("/api/auth/me") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    }.status,
                )
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `M-7 rejects disabled user, bumped tokenVersion, and legacy 4-field unversioned tokens immediately`() {
        val tempDir = Files.createTempDirectory("or-m7-test")
        try {
            val config = testConfig(tempDir)
            val services = AppServices(config)
            testApplication {
                application { onlineReaderModule(config, servicesOverride = services) }

                val user = json.decodeFromString<AuthResponse>(
                    client.post("/api/auth/register") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"username":"m7user","password":"Password123!"}""")
                    }.bodyAsText(),
                )

                // Legacy 4-field token (missing tokenVersion) signed with the same secret must be rejected
                val exp = (System.currentTimeMillis() / 1000L) + 3600L
                val legacyPayload = "${user.user.id}|${user.user.username}|${user.user.role}|$exp"
                val legacyB64 = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(legacyPayload.toByteArray(Charsets.UTF_8))
                val mac = Mac.getInstance("HmacSHA256").apply {
                    init(SecretKeySpec(validSecret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
                }
                val legacySig = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(mac.doFinal(legacyB64.toByteArray(Charsets.UTF_8)))
                assertEquals(
                    HttpStatusCode.Unauthorized,
                    client.get("/api/auth/me") {
                        header(HttpHeaders.Authorization, "Bearer $legacyB64.$legacySig")
                    }.status,
                )

                // Valid initially
                assertEquals(
                    HttpStatusCode.OK,
                    client.get("/api/auth/me") {
                        header(HttpHeaders.Authorization, "Bearer ${user.token}")
                    }.status,
                )

                // Revoking tokenVersion immediately rejects old token with 401
                services.authService.revokeUserTokens(user.user.id)
                assertEquals(
                    HttpStatusCode.Unauthorized,
                    client.get("/api/auth/me") {
                        header(HttpHeaders.Authorization, "Bearer ${user.token}")
                    }.status,
                )

                // Fresh login gets updated tv=1 and works
                val refreshed = json.decodeFromString<AuthResponse>(
                    client.post("/api/auth/login") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"username":"m7user","password":"Password123!"}""")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertEquals(
                    HttpStatusCode.OK,
                    client.get("/api/auth/me") {
                        header(HttpHeaders.Authorization, "Bearer ${refreshed.token}")
                    }.status,
                )

                // Disabling user immediately rejects token with 403
                services.authService.setUserDisabled(user.user.id, true)
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.get("/api/auth/me") {
                        header(HttpHeaders.Authorization, "Bearer ${refreshed.token}")
                    }.status,
                )

                // Re-enable and verify role demotion reflected on cache invalidation
                transaction(services.dbHandle.database) {
                    UsersTable.update({ UsersTable.id eq user.user.id }) {
                        it[disabled] = false
                        it[role] = "USER"
                    }
                }
                services.authService.invalidateUserAuthCache(user.user.id)
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.get("/api/admin/invites") {
                        header(HttpHeaders.Authorization, "Bearer ${refreshed.token}")
                    }.status,
                )
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `M-6 skips volume headers on prefetch without 500 and rejects direct volume request while M-8 refreshes PUBLIC metadata`() {
        val tempDir = Files.createTempDirectory("or-m6-m8-test")
        val chapterHits = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        val baseUrl = "http://127.0.0.1:$port"

        server.createContext("/book/vol") { exchange ->
            val html = """
                <html><body>
                  <h1 class="title">Authoritative Book Title</h1>
                  <span class="author">Real Author</span>
                  <div class="intro">Real intro</div>
                  <ul class="toc">
                    <li data-vol="false"><a href="$baseUrl/ch/0">Chapter 0</a></li>
                    <li data-vol="true"><a href="">Volume 2</a></li>
                    <li data-vol="false"><a href="$baseUrl/ch/2">Chapter 2</a></li>
                  </ul>
                </body></html>
            """.trimIndent().toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "text/html; charset=UTF-8")
            exchange.sendResponseHeaders(200, html.size.toLong())
            exchange.responseBody.use { it.write(html) }
        }
        server.createContext("/ch/0") { exchange ->
            chapterHits.incrementAndGet()
            val html = """<html><body><h2 class="t">Chapter 0</h2><div class="c"><p>First readable chapter</p></div></body></html>"""
                .toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "text/html; charset=UTF-8")
            exchange.sendResponseHeaders(200, html.size.toLong())
            exchange.responseBody.use { it.write(html) }
        }
        server.createContext("/ch/2") { exchange ->
            chapterHits.incrementAndGet()
            val html = """<html><body><h2 class="t">Chapter 2</h2><div class="c"><p>After volume header</p></div></body></html>"""
                .toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "text/html; charset=UTF-8")
            exchange.sendResponseHeaders(200, html.size.toLong())
            exchange.responseBody.use { it.write(html) }
        }
        server.start()

        try {
            val config = testConfig(tempDir).copy(allowPrivateHosts = true, prefetchAhead = 1)
            val services = AppServices(
                config = config,
                httpClientOverride = SafeHttpClient(allowPrivateHosts = true),
                rateLimiterOverride = HostRateLimiter(minIntervalMs = 0L),
            )
            val sourceJson = """
                {
                  "bookSourceName": "Volume Source",
                  "bookSourceUrl": "$baseUrl",
                  "ruleBookInfo": {
                    "name": ".title@text",
                    "author": ".author@text",
                    "intro": ".intro@text"
                  },
                  "ruleToc": {
                    "chapterList": ".toc li",
                    "chapterName": "a@text",
                    "chapterUrl": "a@href",
                    "isVolume": "@data-vol"
                  },
                  "ruleContent": {
                    "title": ".t@text",
                    "content": ".c@html"
                  }
                }
            """.trimIndent()

            testApplication {
                application { onlineReaderModule(config, servicesOverride = services) }

                val admin = json.decodeFromString<AuthResponse>(
                    client.post("/api/auth/register") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"username":"m6admin","password":"Password123!"}""")
                    }.bodyAsText(),
                )
                val source = json.decodeFromString<BookSourceDto>(
                    client.post("/api/sources") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                        contentType(ContentType.Application.Json)
                        setBody(
                            json.encodeToString(
                                CreateSourceRequest(
                                    scope = "PUBLIC",
                                    sourceUrl = baseUrl,
                                    name = "Volume Source",
                                    rawJson = sourceJson,
                                ),
                            ),
                        )
                    }.also { assertEquals(HttpStatusCode.Created, it.status) }.bodyAsText(),
                )

                // Add PUBLIC book with spoofed initial metadata (M-8)
                val shelf = json.decodeFromString<BookshelfItemDto>(
                    client.post("/api/bookshelf") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                        contentType(ContentType.Application.Json)
                        setBody(
                            json.encodeToString(
                                AddBookshelfRequest(
                                    sourceId = source.id,
                                    bookUrl = "$baseUrl/book/vol",
                                    name = "Spoofed Name",
                                    author = "Spoofed Author",
                                ),
                            ),
                        )
                    }.also { assertEquals(HttpStatusCode.Created, it.status) }.bodyAsText(),
                )

                // Reading chapter 0 immediately before volume header (idx=1) must return 200 (NOT 500!)
                val ch0 = json.decodeFromString<ChapterContentDto>(
                    client.get("/api/books/${shelf.bookId}/chapters/0") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertTrue(ch0.content.contains("First readable chapter"))

                // M-8: authoritative TOC fetch overwrote spoofed PUBLIC book name/author
                val detail = json.decodeFromString<BookDetailDto>(
                    client.get("/api/books/${shelf.bookId}") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertEquals("Authoritative Book Title", detail.name)
                assertEquals("Real Author", detail.author)

                // Direct request to volume header index returns 400
                assertEquals(
                    HttpStatusCode.BadRequest,
                    client.get("/api/books/${shelf.bookId}/chapters/1") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    }.status,
                )

                // Prefetch skipped volume header (idx=1) and prefetched chapter 2 (idx=2)
                val deadline = System.currentTimeMillis() + 2_000L
                while (chapterHits.get() < 2 && System.currentTimeMillis() < deadline) {
                    Thread.sleep(25L)
                }
                Thread.sleep(50L)
                val ch2 = json.decodeFromString<ChapterContentDto>(
                    client.get("/api/books/${shelf.bookId}/chapters/2") {
                        header(HttpHeaders.Authorization, "Bearer ${admin.token}")
                    }.also { assertEquals(HttpStatusCode.OK, it.status) }.bodyAsText(),
                )
                assertTrue(ch2.cached)
                assertTrue(ch2.content.contains("After volume header"))
            }
        } finally {
            server.stop(0)
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `L-1 rejects oversized and malformed POST and PATCH sources`() {
        val tempDir = Files.createTempDirectory("or-l1-test")
        try {
            val config = testConfig(tempDir, maxImportPayloadBytes = 1_024)
            testApplication {
                application { onlineReaderModule(config) }

                val user = json.decodeFromString<AuthResponse>(
                    client.post("/api/auth/register") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"username":"l1user","password":"Password123!"}""")
                    }.bodyAsText(),
                )

                // Malformed rawJson on POST
                assertEquals(
                    HttpStatusCode.BadRequest,
                    client.post("/api/sources") {
                        header(HttpHeaders.Authorization, "Bearer ${user.token}")
                        contentType(ContentType.Application.Json)
                        setBody(
                            json.encodeToString(
                                CreateSourceRequest(
                                    scope = "PRIVATE",
                                    sourceUrl = "https://l1.example",
                                    name = "Bad",
                                    rawJson = "{}",
                                ),
                            ),
                        )
                    }.status,
                )

                // Oversized rawJson on POST
                val bigComment = "a".repeat(2_048)
                assertEquals(
                    HttpStatusCode.BadRequest,
                    client.post("/api/sources") {
                        header(HttpHeaders.Authorization, "Bearer ${user.token}")
                        contentType(ContentType.Application.Json)
                        setBody(
                            json.encodeToString(
                                CreateSourceRequest(
                                    scope = "PRIVATE",
                                    sourceUrl = "https://l1.example",
                                    name = "Too Big",
                                    rawJson = """{"bookSourceName":"Big","bookSourceUrl":"https://l1.example","bookSourceComment":"$bigComment"}""",
                                ),
                            ),
                        )
                    }.status,
                )

                // Valid POST succeeds
                val created = json.decodeFromString<BookSourceDto>(
                    client.post("/api/sources") {
                        header(HttpHeaders.Authorization, "Bearer ${user.token}")
                        contentType(ContentType.Application.Json)
                        setBody(
                            json.encodeToString(
                                CreateSourceRequest(
                                    scope = "PRIVATE",
                                    sourceUrl = "https://l1.example",
                                    name = "Valid",
                                    rawJson = """{"bookSourceName":"Valid","bookSourceUrl":"https://l1.example"}""",
                                ),
                            ),
                        )
                    }.also { assertEquals(HttpStatusCode.Created, it.status) }.bodyAsText(),
                )

                // Malformed rawJson on PATCH rejected
                assertEquals(
                    HttpStatusCode.BadRequest,
                    client.patch("/api/sources/${created.id}") {
                        header(HttpHeaders.Authorization, "Bearer ${user.token}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"rawJson":"not-a-book-source"}""")
                    }.status,
                )

                // Oversized rawJson on PATCH rejected
                assertEquals(
                    HttpStatusCode.BadRequest,
                    client.patch("/api/sources/${created.id}") {
                        header(HttpHeaders.Authorization, "Bearer ${user.token}")
                        contentType(ContentType.Application.Json)
                        setBody(
                            """{"rawJson":"{\"bookSourceName\":\"Big\",\"bookSourceUrl\":\"https://l1.example\",\"bookSourceComment\":\"$bigComment\"}"}""",
                        )
                    }.status,
                )
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `M-2 enforces 16 KiB formFieldLimit, rejects immediately when quota full, and cleans up staging files`() {
        val tempDir = Files.createTempDirectory("or-m2-test")
        try {
            val config = testConfig(tempDir, quotaBytes = 100L)
            testApplication {
                application { onlineReaderModule(config) }

                val user = json.decodeFromString<AuthResponse>(
                    client.post("/api/auth/register") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"username":"m2user","password":"Password123!"}""")
                    }.bodyAsText(),
                )

                // Oversized non-file form field (> 16 KiB) rejected with 400 (never 500 or 50MB heap buffer)
                val hugeTitle = "T".repeat(20 * 1024)
                val formResp = client.post("/api/local-books/upload") {
                    header(HttpHeaders.Authorization, "Bearer ${user.token}")
                    setBody(
                        MultiPartFormDataContent(
                            formData {
                                append("title", hugeTitle)
                                append(
                                    "file",
                                    "第一章 开端\n内容正文".toByteArray(StandardCharsets.UTF_8),
                                    Headers.build {
                                        append(HttpHeaders.ContentType, "text/plain")
                                        append(HttpHeaders.ContentDisposition, """filename="small.txt"""")
                                    },
                                )
                            },
                        ),
                    )
                }
                assertEquals(HttpStatusCode.BadRequest, formResp.status)

                // Upload exceeding quota returns 413 and leaves no staging temp files behind
                val overQuotaResp = client.post("/api/local-books/upload") {
                    header(HttpHeaders.Authorization, "Bearer ${user.token}")
                    setBody(
                        MultiPartFormDataContent(
                            formData {
                                append(
                                    "file",
                                    "A".repeat(150).toByteArray(StandardCharsets.UTF_8),
                                    Headers.build {
                                        append(HttpHeaders.ContentType, "text/plain")
                                        append(HttpHeaders.ContentDisposition, """filename="big.txt"""")
                                    },
                                )
                            },
                        ),
                    )
                }
                assertEquals(HttpStatusCode.PayloadTooLarge, overQuotaResp.status)

                // Upload valid TXT that fills/almost fills quota, then reject next upload immediately when full
                val exactOk = client.post("/api/local-books/upload") {
                    header(HttpHeaders.Authorization, "Bearer ${user.token}")
                    setBody(
                        MultiPartFormDataContent(
                            formData {
                                append(
                                    "file",
                                    "B".repeat(100).toByteArray(StandardCharsets.UTF_8),
                                    Headers.build {
                                        append(HttpHeaders.ContentType, "text/plain")
                                        append(HttpHeaders.ContentDisposition, """filename="exact.txt"""")
                                    },
                                )
                            },
                        ),
                    )
                }
                assertEquals(HttpStatusCode.Created, exactOk.status)

                val fullResp = client.post("/api/local-books/upload") {
                    header(HttpHeaders.Authorization, "Bearer ${user.token}")
                    setBody(
                        MultiPartFormDataContent(
                            formData {
                                append(
                                    "file",
                                    "C".toByteArray(StandardCharsets.UTF_8),
                                    Headers.build {
                                        append(HttpHeaders.ContentType, "text/plain")
                                        append(HttpHeaders.ContentDisposition, """filename="onebyte.txt"""")
                                    },
                                )
                            },
                        ),
                    )
                }
                assertEquals(HttpStatusCode.PayloadTooLarge, fullResp.status)

                val stagingDir = tempDir.resolve("uploads").resolve(".tmp")
                if (Files.exists(stagingDir)) {
                    val leftovers = Files.list(stagingDir).use { it.toList() }
                    assertTrue(leftovers.isEmpty(), "Expected no leftover staging temp files, found: $leftovers")
                }
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `M-5 rate limits login endpoint`() {
        val tempDir = Files.createTempDirectory("or-m5-test")
        try {
            val config = testConfig(tempDir, authLoginRateLimitPerMin = 2)
            testApplication {
                application { onlineReaderModule(config) }

                client.post("/api/auth/register") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"username":"m5user","password":"Password123!"}""")
                }.also { assertEquals(HttpStatusCode.Created, it.status) }

                assertEquals(
                    HttpStatusCode.Unauthorized,
                    client.post("/api/auth/login") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"username":"m5user","password":"WrongPassword!"}""")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.Unauthorized,
                    client.post("/api/auth/login") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"username":"m5user","password":"WrongPassword!"}""")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.TooManyRequests,
                    client.post("/api/auth/login") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"username":"m5user","password":"WrongPassword!"}""")
                    }.status,
                )
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }
}
