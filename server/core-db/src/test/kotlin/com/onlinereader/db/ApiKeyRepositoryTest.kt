package com.onlinereader.db

import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ApiKeyRepositoryTest {
    private data class Fixture(
        val tempDir: java.nio.file.Path,
        val handle: DatabaseHandle,
        val userA: Long,
        val userB: Long,
    ) : AutoCloseable {
        override fun close() {
            handle.close()
            tempDir.toFile().deleteRecursively()
        }
    }

    private fun createFixture(): Fixture {
        val tempDir = Files.createTempDirectory("online-reader-apikey-test")
        val handle = DatabaseFactory.init(
            DatabaseConfig(type = DbType.SQLITE, sqlitePath = tempDir.resolve("apikeys.db").toString()),
        )
        var userA = 0L
        var userB = 0L
        transaction(handle.database) {
            userA = UsersTable.insert {
                it[username] = "alice"
                it[passwordHash] = "hash"
                it[role] = "USER"
                it[createdAt] = 1_700_000_000_000L
            }[UsersTable.id]
            userB = UsersTable.insert {
                it[username] = "bob"
                it[passwordHash] = "hash"
                it[role] = "USER"
                it[createdAt] = 1_700_000_000_000L
            }[UsersTable.id]
        }
        return Fixture(tempDir, handle, userA, userB)
    }

    @Test
    fun `returns plaintext key once on creation and persists only SHA-256 hash`() {
        createFixture().use { fx ->
            var now = 1_700_000_000_000L
            val repo = ApiKeyRepository(fx.handle.database, clock = { now })

            val created = repo.createKey(
                userId = fx.userA,
                name = "  CLI Reader  ",
                scopes = listOf("Read", "bookshelf", "read", "  search  "),
                expiresAt = now + 60_000L,
            )
            val second = repo.createKey(
                userId = fx.userA,
                name = "Backup Key",
                scopes = listOf("read"),
            )

            assertNotEquals(created.plaintextKey, second.plaintextKey)
            assertTrue(created.plaintextKey.startsWith(ApiKeyRepository.API_KEY_PREFIX))
            // or_live_ (8 chars) + 32 random bytes base64url unpadded (43 chars) = 51 chars
            assertEquals(51, created.plaintextKey.length)
            assertEquals(created.plaintextKey.take(12), created.key.keyPrefix)
            assertEquals("CLI Reader", created.key.name)
            assertEquals(listOf("read", "bookshelf", "search"), created.key.scopes)
            assertNull(created.key.lastUsedAt)
            assertFalse(created.key.revoked)
            assertFalse(created.toString().contains(created.plaintextKey))

            var storedPrefix = ""
            var storedHash = ""
            var storedScopes = ""
            fx.handle.dataSource.connection.use { conn ->
                conn.prepareStatement("SELECT key_prefix, key_hash, scopes FROM api_keys WHERE id = ?").use { ps ->
                    ps.setLong(1, created.key.id)
                    ps.executeQuery().use { rs ->
                        assertTrue(rs.next())
                        storedPrefix = rs.getString(1)
                        storedHash = rs.getString(2)
                        storedScopes = rs.getString(3)
                    }
                }
            }

            assertEquals(created.key.keyPrefix, storedPrefix)
            assertEquals(ApiKeyRepository.hashKey(created.plaintextKey), storedHash)
            assertEquals("read,bookshelf,search", storedScopes)
            assertNotEquals(created.plaintextKey, storedHash)
            assertFalse(storedHash.contains(created.plaintextKey.removePrefix(ApiKeyRepository.API_KEY_PREFIX)))

            // listKeys returns metadata only and never leaks hash or plaintext.
            val listed = repo.listKeys(fx.userA)
            assertEquals(2, listed.size)
            assertEquals(second.key.id, listed[0].id)
            assertEquals(created.key.id, listed[1].id)
            assertTrue(repo.listKeys(fx.userB).isEmpty())
        }
    }

    @Test
    fun `verifies active, expired, revoked, and invalid keys accurately`() {
        createFixture().use { fx ->
            var now = 1_700_000_000_000L
            val repo = ApiKeyRepository(fx.handle.database, clock = { now })

            val active = repo.createKey(
                userId = fx.userA,
                name = "Active Key",
                scopes = listOf("read", "search"),
                expiresAt = now + 10_000L,
            )

            // Invalid inputs
            assertNull(repo.verifyKey(""))
            assertNull(repo.verifyKey("wrong_prefix_12345"))
            assertNull(repo.verifyKey(ApiKeyRepository.API_KEY_PREFIX + "nonexistent"))
            val mutated = active.plaintextKey.dropLast(1) + if (active.plaintextKey.last() == 'a') 'b' else 'a'
            assertNull(repo.verifyKey(mutated))
            assertNull(repo.verifyKey(active.plaintextKey + "x".repeat(300)))

            // touchLastUsed = false does not update lastUsedAt
            val unchecked = repo.verifyKey(active.plaintextKey, touchLastUsed = false)
            assertNotNull(unchecked)
            assertNull(unchecked.lastUsedAt)

            // Active verification updates lastUsedAt
            now += 1_000L
            val verified = repo.verifyKey(active.plaintextKey)
            assertNotNull(verified)
            assertEquals(fx.userA, verified.userId)
            assertEquals(active.key.id, verified.id)
            assertEquals(now, verified.lastUsedAt)
            assertEquals(now, repo.listKeys(fx.userA).single().lastUsedAt)

            // Expired key rejected (expiresAt <= now)
            now = active.key.expiresAt!!
            assertNull(repo.verifyKey(active.plaintextKey))

            // Non-expiring key remains valid until revoked
            val permanent = repo.createKey(
                userId = fx.userA,
                name = "Permanent Key",
                scopes = listOf("bookshelf"),
            )
            assertNotNull(repo.verifyKey(permanent.plaintextKey))

            // Cross-user revoke fails and leaves key active
            assertFalse(repo.revokeKey(fx.userB, permanent.key.id))
            assertNotNull(repo.verifyKey(permanent.plaintextKey))

            // Owner revoke succeeds once; repeat revoke returns false
            assertTrue(repo.revokeKey(fx.userA, permanent.key.id))
            assertFalse(repo.revokeKey(fx.userA, permanent.key.id))
            assertNull(repo.verifyKey(permanent.plaintextKey))
            assertTrue(repo.listKeys(fx.userA).first { it.id == permanent.key.id }.revoked)
        }
    }

    @Test
    fun `rejects invalid key creation arguments`() {
        createFixture().use { fx ->
            val now = 1_700_000_000_000L
            val repo = ApiKeyRepository(fx.handle.database, clock = { now })

            assertFailsWith<IllegalArgumentException> {
                repo.createKey(fx.userA, "   ", listOf("read"))
            }
            assertFailsWith<IllegalArgumentException> {
                repo.createKey(fx.userA, "a".repeat(129), listOf("read"))
            }
            assertFailsWith<IllegalArgumentException> {
                repo.createKey(fx.userA, "Empty scopes", emptyList())
            }
            assertFailsWith<IllegalArgumentException> {
                repo.createKey(fx.userA, "Bad scope", listOf("read write"))
            }
            assertFailsWith<IllegalArgumentException> {
                repo.createKey(fx.userA, "Expired", listOf("read"), expiresAt = now)
            }
            assertFailsWith<IllegalArgumentException> {
                repo.createKey(fx.userA, "Past", listOf("read"), expiresAt = now - 1L)
            }
        }
    }
}
