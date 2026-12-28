package com.onlinereader.api

import com.onlinereader.db.DatabaseConfig
import com.onlinereader.db.DbType
import com.onlinereader.db.UsersTable
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ChangePasswordAndProxyIntegrationTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val authSecret = "change-password-and-xff-test-secret-32-chars!!"

    private fun testConfig(tempDir: Path): AppConfig = AppConfig(
        database = DatabaseConfig(
            type = DbType.SQLITE,
            sqlitePath = tempDir.resolve("auth-xff.db").toString(),
        ),
        dataDir = tempDir,
        authSecret = authSecret,
        requireInviteCode = true,
        corsAllowedOrigins = listOf("http://localhost:5173"),
    )

    @Test
    fun `POST auth password validates inputs, returns 400 on wrong password, revokes old tokens on success, and rejects API keys`() {
        val tempDir = Files.createTempDirectory("or-change-password-test")
        try {
            val config = testConfig(tempDir)
            val services = AppServices(config)

            testApplication {
                application {
                    onlineReaderModule(config, servicesOverride = services)
                }

                // Unauthenticated request -> 401
                val unauthResp = client.post("/api/auth/password") {
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(ChangePasswordRequest("InitialPass123", "UpdatedPass456")))
                }
                assertEquals(HttpStatusCode.Unauthorized, unauthResp.status)

                // Register first user (ADMIN) and obtain a second concurrent session token
                val regResp = client.post("/api/auth/register") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"username":"alice","password":"InitialPass123"}""")
                }
                assertEquals(HttpStatusCode.Created, regResp.status)
                val initialAuth = json.decodeFromString<AuthResponse>(regResp.bodyAsText())
                val oldToken1 = initialAuth.token

                val login2Resp = client.post("/api/auth/login") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"username":"alice","password":"InitialPass123"}""")
                }
                assertEquals(HttpStatusCode.OK, login2Resp.status)
                val oldToken2 = json.decodeFromString<AuthResponse>(login2Resp.bodyAsText()).token

                // Warm auth state cache for both old tokens before changing password
                assertEquals(
                    HttpStatusCode.OK,
                    client.get("/api/auth/me") { header(HttpHeaders.Authorization, "Bearer $oldToken1") }.status,
                )
                assertEquals(
                    HttpStatusCode.OK,
                    client.get("/api/auth/me") { header(HttpHeaders.Authorization, "Bearer $oldToken2") }.status,
                )

                // Wrong currentPassword -> 400 (NOT 401), old token stays valid
                val wrongResp = client.post("/api/auth/password") {
                    header(HttpHeaders.Authorization, "Bearer $oldToken1")
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(ChangePasswordRequest("WrongPass999!", "UpdatedPass456")))
                }
                assertEquals(HttpStatusCode.BadRequest, wrongResp.status)
                assertEquals("Current password is incorrect", json.decodeFromString<ErrorResponse>(wrongResp.bodyAsText()).error)
                assertEquals(
                    HttpStatusCode.OK,
                    client.get("/api/auth/me") { header(HttpHeaders.Authorization, "Bearer $oldToken1") }.status,
                )

                // Invalid new/current passwords -> 400
                val lengthCases = listOf(
                    ChangePasswordRequest("InitialPass123", "short"),
                    ChangePasswordRequest("InitialPass123", "        "),
                    ChangePasswordRequest("InitialPass123", "a".repeat(129)),
                    ChangePasswordRequest("", "UpdatedPass456"),
                    ChangePasswordRequest("a".repeat(129), "UpdatedPass456"),
                )
                for (req in lengthCases) {
                    val resp = client.post("/api/auth/password") {
                        header(HttpHeaders.Authorization, "Bearer $oldToken1")
                        contentType(ContentType.Application.Json)
                        setBody(json.encodeToString(req))
                    }
                    assertEquals(HttpStatusCode.BadRequest, resp.status, "Expected 400 for $req")
                    assertEquals(
                        "Password length must be between 8 and 128 characters",
                        json.decodeFromString<ErrorResponse>(resp.bodyAsText()).error,
                    )
                }

                // Identical newPassword -> 400
                val sameResp = client.post("/api/auth/password") {
                    header(HttpHeaders.Authorization, "Bearer $oldToken1")
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(ChangePasswordRequest("InitialPass123", "InitialPass123")))
                }
                assertEquals(HttpStatusCode.BadRequest, sameResp.status)
                assertEquals(
                    "New password must be different from current password",
                    json.decodeFromString<ErrorResponse>(sameResp.bodyAsText()).error,
                )

                // Oversized JSON payload (> 4 KiB) -> 400
                val hugeResp = client.post("/api/auth/password") {
                    header(HttpHeaders.Authorization, "Bearer $oldToken1")
                    contentType(ContentType.Application.Json)
                    setBody("""{"currentPassword":"InitialPass123","newPassword":"UpdatedPass456","pad":"${"x".repeat(5000)}"}""")
                }
                assertEquals(HttpStatusCode.BadRequest, hugeResp.status)

                // API key attempting POST /api/auth/password -> 403
                val apiKey = services.apiKeyRepo.createKey(
                    userId = initialAuth.user.id,
                    name = "test-key",
                    scopes = listOf("read", "search"),
                )
                val apiKeyResp = client.post("/api/auth/password") {
                    header(HttpHeaders.Authorization, "Bearer ${apiKey.plaintextKey}")
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(ChangePasswordRequest("InitialPass123", "UpdatedPass456")))
                }
                assertEquals(HttpStatusCode.Forbidden, apiKeyResp.status)
                assertEquals(
                    "API keys cannot change account password",
                    json.decodeFromString<ErrorResponse>(apiKeyResp.bodyAsText()).error,
                )

                // Valid password change -> 200 with { token, user }
                val changeResp = client.post("/api/auth/password") {
                    header(HttpHeaders.Authorization, "Bearer $oldToken1")
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(ChangePasswordRequest("InitialPass123", "UpdatedPass456")))
                }
                assertEquals(HttpStatusCode.OK, changeResp.status)
                val updatedAuth = json.decodeFromString<AuthResponse>(changeResp.bodyAsText())
                assertNotEquals(oldToken1, updatedAuth.token)
                assertEquals(initialAuth.user, updatedAuth.user)

                val dbVersion = transaction(services.dbHandle.database) {
                    UsersTable.selectAll()
                        .where { UsersTable.id eq initialAuth.user.id }
                        .single()[UsersTable.tokenVersion]
                }
                assertEquals(1, dbVersion)

                // Both old tokens are immediately revoked (401)
                assertEquals(
                    HttpStatusCode.Unauthorized,
                    client.get("/api/auth/me") { header(HttpHeaders.Authorization, "Bearer $oldToken1") }.status,
                )
                assertEquals(
                    HttpStatusCode.Unauthorized,
                    client.get("/api/auth/me") { header(HttpHeaders.Authorization, "Bearer $oldToken2") }.status,
                )

                // New token succeeds GET /api/auth/me (200)
                val meResp = client.get("/api/auth/me") {
                    header(HttpHeaders.Authorization, "Bearer ${updatedAuth.token}")
                }
                assertEquals(HttpStatusCode.OK, meResp.status)
                assertEquals(initialAuth.user, json.decodeFromString<UserProfile>(meResp.bodyAsText()))

                // Old password fails login (401)
                val oldLoginResp = client.post("/api/auth/login") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"username":"alice","password":"InitialPass123"}""")
                }
                assertEquals(HttpStatusCode.Unauthorized, oldLoginResp.status)

                // New password succeeds login (200)
                val newLoginResp = client.post("/api/auth/login") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"username":"alice","password":"UpdatedPass456"}""")
                }
                assertEquals(HttpStatusCode.OK, newLoginResp.status)
                assertEquals(initialAuth.user, json.decodeFromString<AuthResponse>(newLoginResp.bodyAsText()).user)
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `XForwardedHeaders recognizes same-origin HTTPS behind Traefik while rejecting cross-origin requests`() {
        val tempDir = Files.createTempDirectory("or-xff-cors-test")
        try {
            val config = testConfig(tempDir)
            testApplication {
                application {
                    onlineReaderModule(config)
                }

                // 1. Same-origin HTTPS behind Traefik (Host + X-Forwarded-Proto: https, no explicit port)
                val sameOriginHealth = client.get("/api/health") {
                    header(HttpHeaders.Host, "reader.example.com")
                    header(HttpHeaders.XForwardedProto, "https")
                    header(HttpHeaders.Origin, "https://reader.example.com")
                }
                assertEquals(HttpStatusCode.OK, sameOriginHealth.status)

                val sameOriginLogin = client.post("/api/auth/login") {
                    header(HttpHeaders.Host, "reader.example.com")
                    header(HttpHeaders.XForwardedProto, "https")
                    header(HttpHeaders.Origin, "https://reader.example.com")
                    contentType(ContentType.Application.Json)
                    setBody("""{"username":"nobody","password":"WrongPassword123"}""")
                }
                assertEquals(HttpStatusCode.Unauthorized, sameOriginLogin.status)

                // 2. Same-origin HTTPS with X-Forwarded-Host and X-Forwarded-Port
                val forwardedHostHealth = client.get("/api/health") {
                    header(HttpHeaders.Host, "10.42.0.15:8080")
                    header(HttpHeaders.XForwardedHost, "reader.example.com")
                    header(HttpHeaders.XForwardedProto, "https")
                    header(HttpHeaders.XForwardedPort, "443")
                    header(HttpHeaders.Origin, "https://reader.example.com")
                }
                assertEquals(HttpStatusCode.OK, forwardedHostHealth.status)

                // 3. Genuine cross-origin request is rejected with 403
                val evilHealth = client.get("/api/health") {
                    header(HttpHeaders.Host, "reader.example.com")
                    header(HttpHeaders.XForwardedProto, "https")
                    header(HttpHeaders.Origin, "https://evil.example.com")
                }
                assertEquals(HttpStatusCode.Forbidden, evilHealth.status)

                val evilLogin = client.post("/api/auth/login") {
                    header(HttpHeaders.Host, "reader.example.com")
                    header(HttpHeaders.XForwardedProto, "https")
                    header(HttpHeaders.Origin, "https://evil.example.com")
                    contentType(ContentType.Application.Json)
                    setBody("""{"username":"nobody","password":"WrongPassword123"}""")
                }
                assertEquals(HttpStatusCode.Forbidden, evilLogin.status)

                // 4. Configured dev origin in CORS_ALLOWED_ORIGINS continues to work
                val devOriginHealth = client.get("/api/health") {
                    header(HttpHeaders.Host, "127.0.0.1:8080")
                    header(HttpHeaders.Origin, "http://localhost:5173")
                }
                assertEquals(HttpStatusCode.OK, devOriginHealth.status)
                assertEquals(
                    "http://localhost:5173",
                    devOriginHealth.headers[HttpHeaders.AccessControlAllowOrigin],
                )
                assertTrue(devOriginHealth.bodyAsText().contains("\"status\":\"ok\""))
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }
}
