package com.onlinereader.db

import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.nio.file.Files
import java.sql.Connection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UserSourceStateRepositoryTest {
    private data class Fixture(
        val tempDir: java.nio.file.Path,
        val handle: DatabaseHandle,
        val userA: Long,
        val userB: Long,
        val source1: Long,
        val source2: Long,
    ) : AutoCloseable {
        override fun close() {
            handle.close()
            tempDir.toFile().deleteRecursively()
        }
    }

    private fun createFixture(): Fixture {
        val tempDir = Files.createTempDirectory("online-reader-state-repo-test")
        val handle = DatabaseFactory.init(
            DatabaseConfig(type = DbType.SQLITE, sqlitePath = tempDir.resolve("state.db").toString()),
        )
        val now = 1_700_000_000_000L
        var userA = 0L
        var userB = 0L
        var source1 = 0L
        var source2 = 0L
        transaction(handle.database) {
            userA = UsersTable.insert {
                it[username] = "alice"
                it[passwordHash] = "hash"
                it[role] = "USER"
                it[createdAt] = now
            }[UsersTable.id]
            userB = UsersTable.insert {
                it[username] = "bob"
                it[passwordHash] = "hash"
                it[role] = "USER"
                it[createdAt] = now
            }[UsersTable.id]
            source1 = BookSourcesTable.insert {
                it[scope] = "PUBLIC"
                it[sourceUrl] = "https://src1.example.com"
                it[name] = "Source 1"
                it[rawJson] = "{}"
                it[sourceHash] = "hash1"
                it[updatedAt] = now
            }[BookSourcesTable.id]
            source2 = BookSourcesTable.insert {
                it[scope] = "PUBLIC"
                it[sourceUrl] = "https://src2.example.com"
                it[name] = "Source 2"
                it[rawJson] = "{}"
                it[sourceHash] = "hash2"
                it[updatedAt] = now
            }[BookSourcesTable.id]
        }
        return Fixture(tempDir, handle, userA, userB, source1, source2)
    }

    @Test
    fun `encrypts cookies, login header, and variables at rest without storing plaintext`() {
        createFixture().use { fx ->
            var clockMs = 1_700_000_123_000L
            val cipher = SecretCipher.fromEncodedKey(SecretCipher.generateKeyBase64())
            val repo = UserSourceStateRepository(fx.handle.database, cipher, clock = { clockMs })

            val input = UserSourceStateInput(
                cookies = "SESSIONID=super-secret-cookie-value; theme=dark",
                variablesJson = """{"apiToken":"tok_secret_987654"}""",
                loginHeader = """{"Authorization":"Bearer secret-login-token"}""",
            )
            assertFalse(input.toString().contains("super-secret-cookie-value"))
            assertFalse(input.toString().contains("tok_secret_987654"))
            assertFalse(input.toString().contains("secret-login-token"))

            val saved = repo.upsert(fx.userA, fx.source1, input)
            assertEquals(clockMs, saved.updatedAt)
            assertFalse(saved.toString().contains("super-secret-cookie-value"))
            assertFalse(saved.toString().contains("tok_secret_987654"))
            assertFalse(saved.toString().contains("secret-login-token"))

            // Verify raw database columns do NOT contain plaintext secrets.
            var rawCookiesEnc: String? = null
            var rawVarsJson: String? = null
            var rawVarsEnc: String? = null
            var rawHeaderEnc: String? = null
            fx.handle.dataSource.connection.use { conn ->
                conn.prepareStatement(
                    "SELECT cookies_enc, variables_json, variables_enc, login_header_enc " +
                        "FROM user_source_state WHERE user_id = ? AND source_id = ?",
                ).use { ps ->
                    ps.setLong(1, fx.userA)
                    ps.setLong(2, fx.source1)
                    ps.executeQuery().use { rs ->
                        assertTrue(rs.next())
                        rawCookiesEnc = rs.getString(1)
                        rawVarsJson = rs.getString(2)
                        rawVarsEnc = rs.getString(3)
                        rawHeaderEnc = rs.getString(4)
                    }
                }
            }

            assertNotNull(rawCookiesEnc)
            assertNotNull(rawVarsEnc)
            assertNotNull(rawHeaderEnc)
            assertNull(rawVarsJson)
            assertTrue(SecretCipher.isEncryptedEnvelope(rawCookiesEnc))
            assertTrue(SecretCipher.isEncryptedEnvelope(rawVarsEnc))
            assertTrue(SecretCipher.isEncryptedEnvelope(rawHeaderEnc))
            assertFalse(rawCookiesEnc.contains("super-secret-cookie-value"))
            assertFalse(rawVarsEnc.contains("tok_secret_987654"))
            assertFalse(rawHeaderEnc.contains("secret-login-token"))

            val loaded = repo.get(fx.userA, fx.source1)
            assertNotNull(loaded)
            assertEquals(input.cookies, loaded.cookies)
            assertEquals(input.variablesJson, loaded.variablesJson)
            assertEquals(input.loginHeader, loaded.loginHeader)
            assertEquals(clockMs, loaded.updatedAt)

            // Upsert again re-encrypts with a new IV and allows clearing individual fields.
            clockMs += 5_000L
            repo.upsert(
                fx.userA,
                fx.source1,
                UserSourceStateInput(cookies = input.cookies, variablesJson = null, loginHeader = null),
            )
            var secondCookiesEnc: String? = null
            fx.handle.dataSource.connection.use { conn ->
                conn.prepareStatement(
                    "SELECT cookies_enc, variables_enc, login_header_enc " +
                        "FROM user_source_state WHERE user_id = ? AND source_id = ?",
                ).use { ps ->
                    ps.setLong(1, fx.userA)
                    ps.setLong(2, fx.source1)
                    ps.executeQuery().use { rs ->
                        assertTrue(rs.next())
                        secondCookiesEnc = rs.getString(1)
                        assertNull(rs.getString(2))
                        assertNull(rs.getString(3))
                    }
                }
            }
            assertNotEquals(rawCookiesEnc, secondCookiesEnc)
            val updated = repo.get(fx.userA, fx.source1)
            assertNotNull(updated)
            assertEquals(input.cookies, updated.cookies)
            assertNull(updated.variablesJson)
            assertNull(updated.loginHeader)
            assertEquals(clockMs, updated.updatedAt)
        }
    }

    @Test
    fun `detects cross-user, cross-source, and cross-field ciphertext swapping via AAD`() {
        createFixture().use { fx ->
            val cipher = SecretCipher.fromEncodedKey(SecretCipher.generateKeyBase64())
            val repo = UserSourceStateRepository(fx.handle.database, cipher)

            repo.upsert(
                fx.userA,
                fx.source1,
                UserSourceStateInput(
                    cookies = "alice-cookie",
                    variablesJson = """{"k":"alice"}""",
                    loginHeader = "Bearer alice",
                ),
            )
            repo.upsert(
                fx.userB,
                fx.source1,
                UserSourceStateInput(cookies = "bob-cookie"),
            )
            repo.upsert(
                fx.userA,
                fx.source2,
                UserSourceStateInput(cookies = "alice-src2-cookie"),
            )

            // Copy Alice's cookies_enc into Bob's row for the same source -> must fail auth.
            fx.handle.dataSource.connection.use { conn ->
                val aliceCookiesEnc = readRawColumn(conn, fx.userA, fx.source1, "cookies_enc")
                conn.prepareStatement(
                    "UPDATE user_source_state SET cookies_enc = ? WHERE user_id = ? AND source_id = ?",
                ).use { ps ->
                    ps.setString(1, aliceCookiesEnc)
                    ps.setLong(2, fx.userB)
                    ps.setLong(3, fx.source1)
                    ps.executeUpdate()
                }
                conn.commit()
            }
            assertFailsWith<SecretDecryptionException> {
                repo.get(fx.userB, fx.source1)
            }

            // Copy Alice's source1 cookies_enc into Alice's source2 row -> must fail auth.
            fx.handle.dataSource.connection.use { conn ->
                val aliceSrc1Cookies = readRawColumn(conn, fx.userA, fx.source1, "cookies_enc")
                conn.prepareStatement(
                    "UPDATE user_source_state SET cookies_enc = ? WHERE user_id = ? AND source_id = ?",
                ).use { ps ->
                    ps.setString(1, aliceSrc1Cookies)
                    ps.setLong(2, fx.userA)
                    ps.setLong(3, fx.source2)
                    ps.executeUpdate()
                }
                conn.commit()
            }
            assertFailsWith<SecretDecryptionException> {
                repo.get(fx.userA, fx.source2)
            }

            // Copy Alice's source1 cookies_enc into login_header_enc on the same row -> must fail auth.
            fx.handle.dataSource.connection.use { conn ->
                val aliceSrc1Cookies = readRawColumn(conn, fx.userA, fx.source1, "cookies_enc")
                conn.prepareStatement(
                    "UPDATE user_source_state SET login_header_enc = ? WHERE user_id = ? AND source_id = ?",
                ).use { ps ->
                    ps.setString(1, aliceSrc1Cookies)
                    ps.setLong(2, fx.userA)
                    ps.setLong(3, fx.source1)
                    ps.executeUpdate()
                }
                conn.commit()
            }
            assertFailsWith<SecretDecryptionException> {
                repo.get(fx.userA, fx.source1)
            }
        }
    }

    @Test
    fun `enforces strict user scoping on get and delete operations`() {
        createFixture().use { fx ->
            val cipher = SecretCipher.fromEncodedKey(SecretCipher.generateKeyBase64())
            val repo = UserSourceStateRepository(fx.handle.database, cipher)

            repo.upsert(fx.userA, fx.source1, UserSourceStateInput(cookies = "a-s1"))
            repo.upsert(fx.userA, fx.source2, UserSourceStateInput(cookies = "a-s2"))
            repo.upsert(fx.userB, fx.source1, UserSourceStateInput(cookies = "b-s1"))
            repo.upsert(fx.userB, fx.source2, UserSourceStateInput(cookies = "b-s2"))

            assertEquals("a-s1", repo.get(fx.userA, fx.source1)?.cookies)
            assertEquals("b-s1", repo.get(fx.userB, fx.source1)?.cookies)

            assertTrue(repo.delete(fx.userA, fx.source1))
            assertFalse(repo.delete(fx.userA, fx.source1))
            assertNull(repo.get(fx.userA, fx.source1))
            assertEquals("b-s1", repo.get(fx.userB, fx.source1)?.cookies)

            assertEquals(1, repo.deleteAllForUser(fx.userA))
            assertNull(repo.get(fx.userA, fx.source2))
            assertEquals("b-s1", repo.get(fx.userB, fx.source1)?.cookies)
            assertEquals("b-s2", repo.get(fx.userB, fx.source2)?.cookies)

            repo.upsert(fx.userA, fx.source1, UserSourceStateInput(cookies = "a-s1-again"))
            assertEquals(2, repo.deleteAllForSource(fx.source1))
            assertNull(repo.get(fx.userA, fx.source1))
            assertNull(repo.get(fx.userB, fx.source1))
            assertEquals("b-s2", repo.get(fx.userB, fx.source2)?.cookies)
        }
    }

    @Test
    fun `reads legacy variables_json and migrates it to encrypted variables_enc on upsert`() {
        createFixture().use { fx ->
            val cipher = SecretCipher.fromEncodedKey(SecretCipher.generateKeyBase64())
            val repo = UserSourceStateRepository(fx.handle.database, cipher)

            fx.handle.dataSource.connection.use { conn ->
                conn.prepareStatement(
                    "INSERT INTO user_source_state (user_id, source_id, variables_json, updated_at) VALUES (?, ?, ?, ?)",
                ).use { ps ->
                    ps.setLong(1, fx.userA)
                    ps.setLong(2, fx.source1)
                    ps.setString(3, """{"legacy":"yes"}""")
                    ps.setLong(4, 1_000L)
                    ps.executeUpdate()
                }
                conn.commit()
            }

            val legacy = repo.get(fx.userA, fx.source1)
            assertNotNull(legacy)
            assertEquals("""{"legacy":"yes"}""", legacy.variablesJson)

            repo.upsert(fx.userA, fx.source1, UserSourceStateInput(variablesJson = """{"migrated":"yes"}"""))
            fx.handle.dataSource.connection.use { conn ->
                assertNull(readRawColumn(conn, fx.userA, fx.source1, "variables_json"))
                val enc = readRawColumn(conn, fx.userA, fx.source1, "variables_enc")
                assertNotNull(enc)
                assertTrue(SecretCipher.isEncryptedEnvelope(enc))
                assertFalse(enc.contains("migrated"))
            }
            assertEquals("""{"migrated":"yes"}""", repo.get(fx.userA, fx.source1)?.variablesJson)
        }
    }

    @Test
    fun `fails closed when encryption key is missing instead of storing plaintext`() {
        createFixture().use { fx ->
            val unconfiguredRepo = UserSourceStateRepository(fx.handle.database, cipher = null)
            assertFalse(unconfiguredRepo.isEncryptionConfigured)

            assertFailsWith<SecretKeyConfigurationException> {
                unconfiguredRepo.upsert(fx.userA, fx.source1, UserSourceStateInput(cookies = "must-not-store"))
            }
            assertFailsWith<SecretKeyConfigurationException> {
                unconfiguredRepo.get(fx.userA, fx.source1)
            }

            var rowCount = -1
            fx.handle.dataSource.connection.use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.executeQuery("SELECT COUNT(*) FROM user_source_state").use { rs ->
                        assertTrue(rs.next())
                        rowCount = rs.getInt(1)
                    }
                }
            }
            assertEquals(0, rowCount)

            // Deletion still works without the encryption key (for user/source cleanup).
            val configuredRepo = UserSourceStateRepository(
                fx.handle.database,
                SecretCipher.fromEncodedKey(SecretCipher.generateKeyBase64()),
            )
            configuredRepo.upsert(fx.userA, fx.source1, UserSourceStateInput(cookies = "exists"))
            assertTrue(unconfiguredRepo.delete(fx.userA, fx.source1))
        }
    }

    private fun readRawColumn(conn: Connection, userId: Long, sourceId: Long, column: String): String? {
        conn.prepareStatement(
            "SELECT $column FROM user_source_state WHERE user_id = ? AND source_id = ?",
        ).use { ps ->
            ps.setLong(1, userId)
            ps.setLong(2, sourceId)
            ps.executeQuery().use { rs ->
                assertTrue(rs.next())
                return rs.getString(1)
            }
        }
    }
}
