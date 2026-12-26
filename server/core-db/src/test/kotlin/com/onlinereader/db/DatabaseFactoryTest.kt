package com.onlinereader.db

import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.nio.file.Files
import java.sql.DriverManager
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DatabaseFactoryTest {
    @Test
    fun `initializes SQLite in WAL mode with NORMAL synchronous and creates all schema tables`() {
        val tempDir = Files.createTempDirectory("online-reader-db-test")
        val dbFile = tempDir.resolve("reader.db")
        val handle = DatabaseFactory.init(
            DatabaseConfig(type = DbType.SQLITE, sqlitePath = dbFile.toString()),
        )

        try {
            handle.dataSource.connection.use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.executeQuery("PRAGMA journal_mode;").use { rs ->
                        assertTrue(rs.next())
                        assertEquals("wal", rs.getString(1).lowercase())
                    }
                    stmt.executeQuery("PRAGMA synchronous;").use { rs ->
                        assertTrue(rs.next())
                        // 1 == NORMAL in SQLite
                        assertEquals(1, rs.getInt(1))
                    }
                    val tableNames = mutableSetOf<String>()
                    stmt.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table';").use { rs ->
                        while (rs.next()) {
                            tableNames.add(rs.getString(1))
                        }
                    }
                    val expectedTables = setOf(
                        "users",
                        "invite_codes",
                        "book_sources",
                        "user_source_state",
                        "books",
                        "bookshelf_items",
                        "chapter_cache",
                        "user_bookmarks",
                        "bootstrap_lock",
                    )
                    assertTrue(
                        tableNames.containsAll(expectedTables),
                        "Missing tables: ${expectedTables - tableNames}",
                    )
                }
            }

            val insertedId = transaction(handle.database) {
                UsersTable.insert {
                    it[username] = "admin"
                    it[passwordHash] = "hash"
                    it[role] = "ADMIN"
                    it[createdAt] = System.currentTimeMillis()
                }[UsersTable.id]
            }

            val row = transaction(handle.database) {
                UsersTable.selectAll().where { UsersTable.id eq insertedId }.single()
            }
            val count = transaction(handle.database) {
                UsersTable.selectAll().count()
            }
            assertTrue(insertedId > 0)
            assertEquals(1L, count)
            assertEquals(0, row[UsersTable.tokenVersion])
            assertFalse(isPostgresDatabase(handle.database))
        } finally {
            handle.close()
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `migrates legacy SQLite users table missing token_version idempotently`() {
        val tempDir = Files.createTempDirectory("online-reader-db-migrate-test")
        val dbFile = tempDir.resolve("legacy.db")
        val normalizedPath = dbFile.toAbsolutePath().toString().replace('\\', '/')

        // Create legacy users table without token_version and insert a pre-existing row
        DriverManager.getConnection("jdbc:sqlite:$normalizedPath").use { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute(
                    """
                    CREATE TABLE users (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        username VARCHAR(64) NOT NULL UNIQUE,
                        password_hash VARCHAR(255) NOT NULL,
                        role VARCHAR(16) NOT NULL,
                        quota_bytes BIGINT NOT NULL DEFAULT 209715200,
                        disabled BOOLEAN NOT NULL DEFAULT 0,
                        created_at BIGINT NOT NULL
                    )
                    """.trimIndent(),
                )
                stmt.execute(
                    "INSERT INTO users (username, password_hash, role, created_at) " +
                        "VALUES ('legacy_admin', 'hash', 'ADMIN', 123456789)",
                )
            }
        }

        val firstHandle = DatabaseFactory.init(
            DatabaseConfig(type = DbType.SQLITE, sqlitePath = dbFile.toString()),
        )
        try {
            val migrated = transaction(firstHandle.database) {
                UsersTable.selectAll().where { UsersTable.username eq "legacy_admin" }.single()
            }
            assertEquals(0, migrated[UsersTable.tokenVersion])

            transaction(firstHandle.database) {
                UsersTable.update({ UsersTable.username eq "legacy_admin" }) {
                    it[tokenVersion] = 3
                }
            }

            // Calling ensureMigrations directly again must be a no-op
            DatabaseFactory.ensureMigrations(firstHandle.database, DbType.SQLITE)
        } finally {
            firstHandle.close()
        }

        // Re-initializing DatabaseFactory must stay idempotent and preserve token_version = 3
        val secondHandle = DatabaseFactory.init(
            DatabaseConfig(type = DbType.SQLITE, sqlitePath = dbFile.toString()),
        )
        try {
            val row = transaction(secondHandle.database) {
                UsersTable.selectAll().where { UsersTable.username eq "legacy_admin" }.single()
            }
            assertEquals(3, row[UsersTable.tokenVersion])

            val lockRowCount = transaction(secondHandle.database) {
                BootstrapLockTable.selectAll().count()
            }
            assertEquals(1L, lockRowCount)
        } finally {
            secondHandle.close()
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `withBootstrapLock serializes concurrent first-user bootstrap across handles`() {
        val tempDir = Files.createTempDirectory("online-reader-db-bootstrap-lock-test")
        val dbFile = tempDir.resolve("bootstrap.db")
        val handleA = DatabaseFactory.init(
            DatabaseConfig(type = DbType.SQLITE, sqlitePath = dbFile.toString()),
        )
        val handleB = DatabaseFactory.init(
            DatabaseConfig(type = DbType.SQLITE, sqlitePath = dbFile.toString()),
        )

        val workerCount = 8
        val executor = Executors.newFixedThreadPool(workerCount)
        val ready = CountDownLatch(workerCount)
        val start = CountDownLatch(1)
        val done = CountDownLatch(workerCount)
        val assignedRoles = CopyOnWriteArrayList<String>()
        val errors = CopyOnWriteArrayList<Throwable>()

        try {
            for (i in 0 until workerCount) {
                val targetDb = if (i % 2 == 0) handleA.database else handleB.database
                executor.submit {
                    ready.countDown()
                    try {
                        start.await()
                        val role = withBootstrapLock(targetDb) {
                            val existing = UsersTable.selectAll().count()
                            val assignedRole = if (existing == 0L) "ADMIN" else "USER"
                            // Small pause magnifies the race window if locking were broken
                            Thread.sleep(20)
                            UsersTable.insert {
                                it[username] = "user_$i"
                                it[passwordHash] = "hash"
                                it[UsersTable.role] = assignedRole
                                it[createdAt] = System.currentTimeMillis()
                            }
                            assignedRole
                        }
                        assignedRoles.add(role)
                    } catch (t: Throwable) {
                        errors.add(t)
                    } finally {
                        done.countDown()
                    }
                }
            }

            assertTrue(ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            assertTrue(done.await(30, TimeUnit.SECONDS))
            assertTrue(errors.isEmpty(), "Unexpected errors: $errors")
            assertEquals(1, assignedRoles.count { it == "ADMIN" })
            assertEquals(workerCount - 1, assignedRoles.count { it == "USER" })

            val persistedRoles = transaction(handleA.database) {
                UsersTable.selectAll().map { it[UsersTable.role] }
            }
            assertEquals(workerCount, persistedRoles.size)
            assertEquals(1, persistedRoles.count { it == "ADMIN" })
            assertEquals(workerCount - 1, persistedRoles.count { it == "USER" })
        } finally {
            executor.shutdownNow()
            handleA.close()
            handleB.close()
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `defines expected PostgreSQL advisory lock and migration statements`() {
        assertEquals(
            "SELECT pg_advisory_xact_lock($POSTGRES_BOOTSTRAP_ADVISORY_LOCK_KEY)",
            POSTGRES_BOOTSTRAP_ADVISORY_LOCK_SQL,
        )
        assertTrue(POSTGRES_ADD_TOKEN_VERSION_SQL.contains("IF NOT EXISTS token_version"))
        assertTrue(SQLITE_ADD_TOKEN_VERSION_SQL.contains("token_version"))
    }
}
