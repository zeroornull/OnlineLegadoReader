package com.onlinereader.api

import com.onlinereader.db.DatabaseConfig
import com.onlinereader.db.DbType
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
import kotlinx.serialization.json.Json
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ApiSmokeTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `health, first-user-admin registration, invite code gate, and public vs private source isolation`() {
        val tempDir = Files.createTempDirectory("online-reader-api-test")
        try {
            val config = AppConfig(
                database = DatabaseConfig(
                    type = DbType.SQLITE,
                    sqlitePath = tempDir.resolve("test.db").toString(),
                ),
                dataDir = tempDir,
                authSecret = "test-secret-key-at-least-32-chars-long!",
                requireInviteCode = true,
            )

            testApplication {
                application {
                    onlineReaderModule(config)
                }

                // 1. Health endpoint
                val healthResp = client.get("/api/health")
                assertEquals(HttpStatusCode.OK, healthResp.status)
                assertTrue(healthResp.bodyAsText().contains("\"status\":\"ok\""))

                // 2. First user becomes ADMIN without invite code
                val adminReg = client.post("/api/auth/register") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"username":"admin1","password":"StrongPassword123"}""")
                }
                assertEquals(HttpStatusCode.Created, adminReg.status)
                val adminAuth = json.decodeFromString<AuthResponse>(adminReg.bodyAsText())
                assertEquals("ADMIN", adminAuth.user.role)

                // 3. Second user without invite code is rejected
                val deniedReg = client.post("/api/auth/register") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"username":"reader1","password":"StrongPassword123"}""")
                }
                assertEquals(HttpStatusCode.Forbidden, deniedReg.status)

                // 4. Admin creates an invite code and second user registers as USER
                val inviteResp = client.post("/api/admin/invites") {
                    header(HttpHeaders.Authorization, "Bearer ${adminAuth.token}")
                    contentType(ContentType.Application.Json)
                    setBody("""{"maxUses":2,"ttlHours":24}""")
                }
                assertEquals(HttpStatusCode.Created, inviteResp.status)
                val invite = json.decodeFromString<InviteCodeDto>(inviteResp.bodyAsText())

                val userReg = client.post("/api/auth/register") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"username":"reader1","password":"StrongPassword123","inviteCode":"${invite.code}"}""")
                }
                assertEquals(HttpStatusCode.Created, userReg.status)
                val userAuth = json.decodeFromString<AuthResponse>(userReg.bodyAsText())
                assertEquals("USER", userAuth.user.role)

                // 5. Regular USER cannot create PUBLIC source, but can create PRIVATE source
                val pubDenied = client.post("/api/sources") {
                    header(HttpHeaders.Authorization, "Bearer ${userAuth.token}")
                    contentType(ContentType.Application.Json)
                    setBody("""{"scope":"PUBLIC","sourceUrl":"https://example.org","name":"Unauthorized","rawJson":"{}"}""")
                }
                assertEquals(HttpStatusCode.Forbidden, pubDenied.status)

                val privOk = client.post("/api/sources") {
                    header(HttpHeaders.Authorization, "Bearer ${userAuth.token}")
                    contentType(ContentType.Application.Json)
                    setBody(
                        """{"scope":"PRIVATE","sourceUrl":"https://private.example","name":"My Private","rawJson":"{\"bookSourceName\":\"My Private\",\"bookSourceUrl\":\"https://private.example\"}"}""",
                    )
                }
                assertEquals(HttpStatusCode.Created, privOk.status)

                // 6. Admin cannot see reader1's PRIVATE source in /api/sources
                val adminSources = json.decodeFromString<List<BookSourceDto>>(
                    client.get("/api/sources") {
                        header(HttpHeaders.Authorization, "Bearer ${adminAuth.token}")
                    }.bodyAsText(),
                )
                assertTrue(adminSources.none { it.name == "My Private" })

                val userSources = json.decodeFromString<List<BookSourceDto>>(
                    client.get("/api/sources") {
                        header(HttpHeaders.Authorization, "Bearer ${userAuth.token}")
                    }.bodyAsText(),
                )
                assertTrue(userSources.any { it.name == "My Private" && it.scope == "PRIVATE" })
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }
}
