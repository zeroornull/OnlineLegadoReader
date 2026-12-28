package com.onlinereader.db

import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.nio.file.Files
import java.sql.DriverManager
import java.sql.SQLException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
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
                        "source_subscriptions",
                        "api_keys",
                        "user_highlights",
                        "reading_daily_stats",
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
    fun `migrates legacy Phase 1 SQLite schema to Phase 2 idempotently without data loss`() {
        val tempDir = Files.createTempDirectory("online-reader-db-phase2-migrate-test")
        val dbFile = tempDir.resolve("legacy-phase1.db")
        val normalizedPath = dbFile.toAbsolutePath().toString().replace('\\', '/')

        // Create legacy tables missing token_version, variables_enc, books update-check columns,
        // source_subscriptions, and api_keys, and populate pre-existing rows.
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
                    """
                    CREATE TABLE book_sources (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        scope VARCHAR(16) NOT NULL,
                        owner_id BIGINT REFERENCES users(id),
                        source_url VARCHAR(512) NOT NULL,
                        name VARCHAR(255) NOT NULL,
                        group_name VARCHAR(255),
                        raw_json TEXT NOT NULL,
                        source_hash VARCHAR(64) NOT NULL,
                        enabled BOOLEAN NOT NULL DEFAULT 1,
                        health_score DOUBLE NOT NULL DEFAULT 100.0,
                        avg_latency_ms INTEGER NOT NULL DEFAULT 0,
                        fail_streak INTEGER NOT NULL DEFAULT 0,
                        updated_at BIGINT NOT NULL
                    )
                    """.trimIndent(),
                )
                stmt.execute(
                    """
                    CREATE TABLE user_source_state (
                        user_id BIGINT NOT NULL REFERENCES users(id),
                        source_id BIGINT NOT NULL REFERENCES book_sources(id),
                        cookies_enc TEXT,
                        variables_json TEXT,
                        login_header_enc TEXT,
                        updated_at BIGINT NOT NULL,
                        PRIMARY KEY (user_id, source_id)
                    )
                    """.trimIndent(),
                )
                stmt.execute(
                    """
                    CREATE TABLE books (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        type VARCHAR(16) NOT NULL,
                        owner_id BIGINT REFERENCES users(id),
                        source_id BIGINT REFERENCES book_sources(id),
                        book_url VARCHAR(1024),
                        name VARCHAR(255) NOT NULL,
                        author VARCHAR(255) NOT NULL DEFAULT '',
                        cover_url VARCHAR(1024),
                        intro TEXT,
                        file_path VARCHAR(512),
                        file_hash VARCHAR(64),
                        file_size BIGINT NOT NULL DEFAULT 0,
                        latest_chapter VARCHAR(255),
                        updated_at BIGINT NOT NULL
                    )
                    """.trimIndent(),
                )
                stmt.execute(
                    """
                    CREATE TABLE bookshelf_items (
                        user_id BIGINT NOT NULL REFERENCES users(id),
                        book_id BIGINT NOT NULL REFERENCES books(id),
                        group_name VARCHAR(128) NOT NULL DEFAULT 'default',
                        progress_chapter_idx INTEGER NOT NULL DEFAULT 0,
                        progress_cfi VARCHAR(512),
                        progress_pct DOUBLE NOT NULL DEFAULT 0.0,
                        progress_text_pos INTEGER NOT NULL DEFAULT 0,
                        last_read_at BIGINT NOT NULL,
                        has_update BOOLEAN NOT NULL DEFAULT 0,
                        PRIMARY KEY (user_id, book_id)
                    )
                    """.trimIndent(),
                )
                stmt.execute(
                    "INSERT INTO users (username, password_hash, role, created_at) " +
                        "VALUES ('legacy_user', 'hash', 'USER', 1000)",
                )
                stmt.execute(
                    "INSERT INTO book_sources (scope, source_url, name, raw_json, source_hash, updated_at) " +
                        "VALUES ('PUBLIC', 'https://legacy.example.com', 'Legacy Source', '{}', 'h1', 1000)",
                )
                stmt.execute(
                    "INSERT INTO user_source_state (user_id, source_id, variables_json, updated_at) " +
                        "VALUES (1, 1, '{\"k\":\"v\"}', 1000)",
                )
                stmt.execute(
                    "INSERT INTO books (type, source_id, book_url, name, author, latest_chapter, updated_at) " +
                        "VALUES ('ONLINE', 1, 'https://legacy.example.com/b/1', 'Legacy Book', 'Author', 'Ch 10', 1000)",
                )
                stmt.execute(
                    "INSERT INTO bookshelf_items (user_id, book_id, group_name, progress_chapter_idx, last_read_at, has_update) " +
                        "VALUES (1, 1, 'reading', 4, 1500, 1)",
                )
            }
        }

        val firstHandle = DatabaseFactory.init(
            DatabaseConfig(type = DbType.SQLITE, sqlitePath = dbFile.toString()),
        )
        try {
            transaction(firstHandle.database) {
                val stateRow = UserSourceStateTable.selectAll().single()
                assertEquals("""{"k":"v"}""", stateRow[UserSourceStateTable.variablesJson])
                assertEquals(null, stateRow[UserSourceStateTable.variablesEnc])

                val bookRow = BooksTable.selectAll().single()
                assertEquals("Legacy Book", bookRow[BooksTable.name])
                assertEquals("Ch 10", bookRow[BooksTable.latestChapter])
                assertEquals(null, bookRow[BooksTable.lastCheckedAt])
                assertEquals(null, bookRow[BooksTable.lastCheckError])
                assertEquals(null, bookRow[BooksTable.latestChapterCount])

                BooksTable.update({ BooksTable.id eq bookRow[BooksTable.id] }) {
                    it[lastCheckedAt] = 2_000L
                    it[lastCheckError] = "timeout"
                    it[latestChapterCount] = 12
                }

                val shelfRow = BookshelfItemsTable.selectAll().single()
                assertEquals("reading", shelfRow[BookshelfItemsTable.groupName])
                assertEquals(4, shelfRow[BookshelfItemsTable.progressChapterIdx])
                assertTrue(shelfRow[BookshelfItemsTable.hasUpdate])
                assertNull(shelfRow[BookshelfItemsTable.lastSeenChapterCount])

                BookshelfItemsTable.update({
                    (BookshelfItemsTable.userId eq shelfRow[BookshelfItemsTable.userId])
                }) {
                    it[lastSeenChapterCount] = 10
                }
            }

            // Calling ensureMigrations directly again must remain idempotent.
            DatabaseFactory.ensureMigrations(firstHandle.database, DbType.SQLITE)
        } finally {
            firstHandle.close()
        }

        val secondHandle = DatabaseFactory.init(
            DatabaseConfig(type = DbType.SQLITE, sqlitePath = dbFile.toString()),
        )
        try {
            secondHandle.dataSource.connection.use { conn ->
                conn.createStatement().use { stmt ->
                    val tableNames = mutableSetOf<String>()
                    stmt.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table'").use { rs ->
                        while (rs.next()) {
                            tableNames.add(rs.getString(1))
                        }
                    }
                    assertTrue(tableNames.contains("source_subscriptions"))
                    assertTrue(tableNames.contains("api_keys"))
                }
            }

            transaction(secondHandle.database) {
                val bookRow = BooksTable.selectAll().single()
                assertEquals(2_000L, bookRow[BooksTable.lastCheckedAt])
                assertEquals("timeout", bookRow[BooksTable.lastCheckError])
                assertEquals(12, bookRow[BooksTable.latestChapterCount])

                val stateRow = UserSourceStateTable.selectAll().single()
                assertEquals("""{"k":"v"}""", stateRow[UserSourceStateTable.variablesJson])

                val shelfRow = BookshelfItemsTable.selectAll().single()
                assertEquals("reading", shelfRow[BookshelfItemsTable.groupName])
                assertEquals(4, shelfRow[BookshelfItemsTable.progressChapterIdx])
                assertTrue(shelfRow[BookshelfItemsTable.hasUpdate])
                assertEquals(10, shelfRow[BookshelfItemsTable.lastSeenChapterCount])

                // Verify new tables accept inserts cleanly.
                SourceSubscriptionsTable.insert {
                    it[scope] = "PUBLIC"
                    it[name] = "Main Feed"
                    it[subscriptionUrl] = "https://feed.example.com/sources.json"
                    it[createdAt] = 2_000L
                    it[updatedAt] = 2_000L
                }
                assertEquals(1L, SourceSubscriptionsTable.selectAll().count())
            }
        } finally {
            secondHandle.close()
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `enforces partial unique indexes on book_sources across public and private scopes`() {
        val tempDir = Files.createTempDirectory("online-reader-db-source-unique-test")
        val dbFile = tempDir.resolve("sources.db")
        val handle = DatabaseFactory.init(
            DatabaseConfig(type = DbType.SQLITE, sqlitePath = dbFile.toString()),
        )

        try {
            handle.dataSource.connection.use { conn ->
                val indexNames = mutableSetOf<String>()
                conn.createStatement().use { stmt ->
                    stmt.executeQuery("SELECT name FROM sqlite_master WHERE type = 'index'").use { rs ->
                        while (rs.next()) {
                            indexNames.add(rs.getString(1))
                        }
                    }
                }
                assertTrue(indexNames.contains(BOOK_SOURCES_PUBLIC_URL_UNIQUE_INDEX_NAME))
                assertTrue(indexNames.contains(BOOK_SOURCES_PRIVATE_OWNER_URL_UNIQUE_INDEX_NAME))
            }

            var userA = 0L
            var userB = 0L
            transaction(handle.database) {
                userA = UsersTable.insert {
                    it[username] = "alice"
                    it[passwordHash] = "hash"
                    it[role] = "USER"
                    it[createdAt] = 1_000L
                }[UsersTable.id]
                userB = UsersTable.insert {
                    it[username] = "bob"
                    it[passwordHash] = "hash"
                    it[role] = "USER"
                    it[createdAt] = 1_000L
                }[UsersTable.id]

                BookSourcesTable.insert {
                    it[scope] = "PUBLIC"
                    it[ownerId] = null
                    it[sourceUrl] = "https://shared.example.com"
                    it[name] = "Public Source"
                    it[rawJson] = "{}"
                    it[sourceHash] = "h1"
                    it[updatedAt] = 1_000L
                }
                // User A mirroring the same URL as PRIVATE is allowed.
                BookSourcesTable.insert {
                    it[scope] = "PRIVATE"
                    it[ownerId] = userA
                    it[sourceUrl] = "https://shared.example.com"
                    it[name] = "Alice Mirror"
                    it[rawJson] = "{}"
                    it[sourceHash] = "h2"
                    it[updatedAt] = 1_000L
                }
                // User B having the same PRIVATE URL is also allowed.
                BookSourcesTable.insert {
                    it[scope] = "PRIVATE"
                    it[ownerId] = userB
                    it[sourceUrl] = "https://shared.example.com"
                    it[name] = "Bob Mirror"
                    it[rawJson] = "{}"
                    it[sourceHash] = "h3"
                    it[updatedAt] = 1_000L
                }
            }

            // Duplicate (PUBLIC, source_url) must be rejected.
            val dupPublicError = assertFailsWith<Throwable> {
                transaction(handle.database) {
                    BookSourcesTable.insert {
                        it[scope] = "PUBLIC"
                        it[ownerId] = null
                        it[sourceUrl] = "https://shared.example.com"
                        it[name] = "Duplicate Public"
                        it[rawJson] = "{}"
                        it[sourceHash] = "h4"
                        it[updatedAt] = 2_000L
                    }
                }
            }
            assertTrue(
                generateSequence<Throwable>(dupPublicError) { it.cause }.any { it is SQLException },
                "Expected SQLException cause for duplicate PUBLIC source_url, got: $dupPublicError",
            )

            // Duplicate (PRIVATE, owner_id, source_url) must be rejected.
            val dupPrivateError = assertFailsWith<Throwable> {
                transaction(handle.database) {
                    BookSourcesTable.insert {
                        it[scope] = "PRIVATE"
                        it[ownerId] = userA
                        it[sourceUrl] = "https://shared.example.com"
                        it[name] = "Duplicate Alice Mirror"
                        it[rawJson] = "{}"
                        it[sourceHash] = "h5"
                        it[updatedAt] = 2_000L
                    }
                }
            }
            assertTrue(
                generateSequence<Throwable>(dupPrivateError) { it.cause }.any { it is SQLException },
                "Expected SQLException cause for duplicate PRIVATE (owner_id, source_url), got: $dupPrivateError",
            )

            // Calling ensureMigrations again remains idempotent.
            DatabaseFactory.ensureMigrations(handle.database, DbType.SQLITE)
            assertEquals(3L, transaction(handle.database) { BookSourcesTable.selectAll().count() })
        } finally {
            handle.close()
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `skips conflicting partial unique index when legacy duplicates exist without data loss`() {
        val tempDir = Files.createTempDirectory("online-reader-db-dup-sources-test")
        val dbFile = tempDir.resolve("legacy-dups.db")
        val normalizedPath = dbFile.toAbsolutePath().toString().replace('\\', '/')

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
                        token_version INTEGER NOT NULL DEFAULT 0,
                        created_at BIGINT NOT NULL
                    )
                    """.trimIndent(),
                )
                stmt.execute(
                    """
                    CREATE TABLE book_sources (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        scope VARCHAR(16) NOT NULL,
                        owner_id BIGINT REFERENCES users(id),
                        source_url VARCHAR(512) NOT NULL,
                        name VARCHAR(255) NOT NULL,
                        group_name VARCHAR(255),
                        raw_json TEXT NOT NULL,
                        source_hash VARCHAR(64) NOT NULL,
                        enabled BOOLEAN NOT NULL DEFAULT 1,
                        health_score DOUBLE NOT NULL DEFAULT 100.0,
                        avg_latency_ms INTEGER NOT NULL DEFAULT 0,
                        fail_streak INTEGER NOT NULL DEFAULT 0,
                        updated_at BIGINT NOT NULL
                    )
                    """.trimIndent(),
                )
                stmt.execute(
                    "INSERT INTO book_sources (scope, source_url, name, raw_json, source_hash, updated_at) " +
                        "VALUES ('PUBLIC', 'https://dup.example.com', 'Dup 1', '{}', 'h1', 1000)",
                )
                stmt.execute(
                    "INSERT INTO book_sources (scope, source_url, name, raw_json, source_hash, updated_at) " +
                        "VALUES ('PUBLIC', 'https://dup.example.com', 'Dup 2', '{}', 'h2', 2000)",
                )
            }
        }

        val handle = DatabaseFactory.init(
            DatabaseConfig(type = DbType.SQLITE, sqlitePath = dbFile.toString()),
        )
        try {
            // Both legacy rows must remain intact.
            assertEquals(2L, transaction(handle.database) { BookSourcesTable.selectAll().count() })

            val indexesBeforeCleanup = mutableSetOf<String>()
            handle.dataSource.connection.use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.executeQuery("SELECT name FROM sqlite_master WHERE type = 'index'").use { rs ->
                        while (rs.next()) {
                            indexesBeforeCleanup.add(rs.getString(1))
                        }
                    }
                }
            }
            assertFalse(indexesBeforeCleanup.contains(BOOK_SOURCES_PUBLIC_URL_UNIQUE_INDEX_NAME))
            assertTrue(indexesBeforeCleanup.contains(BOOK_SOURCES_PRIVATE_OWNER_URL_UNIQUE_INDEX_NAME))

            // Once deduplicated, re-running ensureMigrations creates the public partial unique index.
            handle.dataSource.connection.use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.execute("DELETE FROM book_sources WHERE id = 2")
                }
                conn.commit()
            }
            DatabaseFactory.ensureMigrations(handle.database, DbType.SQLITE)

            val indexesAfterCleanup = mutableSetOf<String>()
            handle.dataSource.connection.use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.executeQuery("SELECT name FROM sqlite_master WHERE type = 'index'").use { rs ->
                        while (rs.next()) {
                            indexesAfterCleanup.add(rs.getString(1))
                        }
                    }
                }
            }
            assertTrue(indexesAfterCleanup.contains(BOOK_SOURCES_PUBLIC_URL_UNIQUE_INDEX_NAME))
        } finally {
            handle.close()
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `migrates legacy Phase 2 SQLite schema to include Phase 3 tables and indexes idempotently`() {
        val tempDir = Files.createTempDirectory("online-reader-db-phase3-migrate-test")
        val dbFile = tempDir.resolve("legacy-phase2.db")
        val normalizedPath = dbFile.toAbsolutePath().toString().replace('\\', '/')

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
                        token_version INTEGER NOT NULL DEFAULT 0,
                        created_at BIGINT NOT NULL
                    )
                    """.trimIndent(),
                )
                stmt.execute(
                    """
                    CREATE TABLE books (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        type VARCHAR(16) NOT NULL,
                        owner_id BIGINT REFERENCES users(id),
                        source_id BIGINT,
                        book_url VARCHAR(1024),
                        name VARCHAR(255) NOT NULL,
                        author VARCHAR(255) NOT NULL DEFAULT '',
                        cover_url VARCHAR(1024),
                        intro TEXT,
                        file_path VARCHAR(512),
                        file_hash VARCHAR(64),
                        file_size BIGINT NOT NULL DEFAULT 0,
                        latest_chapter VARCHAR(255),
                        last_checked_at BIGINT,
                        last_check_error TEXT,
                        latest_chapter_count INTEGER,
                        updated_at BIGINT NOT NULL
                    )
                    """.trimIndent(),
                )
                stmt.execute(
                    "INSERT INTO users (username, password_hash, role, created_at) " +
                        "VALUES ('phase2_user', 'hash', 'USER', 1000)",
                )
                stmt.execute(
                    "INSERT INTO books (type, name, author, updated_at) " +
                        "VALUES ('ONLINE', 'Existing Book', 'Author', 1000)",
                )
            }
        }

        val firstHandle = DatabaseFactory.init(
            DatabaseConfig(type = DbType.SQLITE, sqlitePath = dbFile.toString()),
        )
        try {
            firstHandle.dataSource.connection.use { conn ->
                val tableNames = mutableSetOf<String>()
                val indexNames = mutableSetOf<String>()
                conn.createStatement().use { stmt ->
                    stmt.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table'").use { rs ->
                        while (rs.next()) tableNames.add(rs.getString(1))
                    }
                    stmt.executeQuery("SELECT name FROM sqlite_master WHERE type = 'index'").use { rs ->
                        while (rs.next()) indexNames.add(rs.getString(1))
                    }
                }
                assertTrue(tableNames.contains("user_highlights"))
                assertTrue(tableNames.contains("reading_daily_stats"))
                assertTrue(indexNames.contains(USER_HIGHLIGHTS_USER_BOOK_INDEX_NAME))
                assertTrue(indexNames.contains(USER_HIGHLIGHTS_BOOK_INDEX_NAME))
                assertTrue(indexNames.contains(READING_DAILY_STATS_USER_DATE_INDEX_NAME))
                assertTrue(indexNames.contains(READING_DAILY_STATS_BOOK_INDEX_NAME))

                // Verify defaults on raw SQL inserts too.
                conn.createStatement().use { stmt ->
                    stmt.execute(
                        "INSERT INTO user_highlights (user_id, book_id, chapter_idx, start_locator, excerpt, created_at, updated_at) " +
                            "VALUES (1, 1, 0, 'p:1', 'Quoted passage', 2000, 2000)",
                    )
                    stmt.execute(
                        "INSERT INTO reading_daily_stats (user_id, stat_date, book_id, updated_at) " +
                            "VALUES (1, '2026-12-26', 1, 2000)",
                    )
                }
                conn.commit()
            }

            // Verify calling ensureMigrations directly again is a safe no-op.
            DatabaseFactory.ensureMigrations(firstHandle.database, DbType.SQLITE)
        } finally {
            firstHandle.close()
        }

        val secondHandle = DatabaseFactory.init(
            DatabaseConfig(type = DbType.SQLITE, sqlitePath = dbFile.toString()),
        )
        try {
            transaction(secondHandle.database) {
                assertEquals("phase2_user", UsersTable.selectAll().single()[UsersTable.username])
                assertEquals("Existing Book", BooksTable.selectAll().single()[BooksTable.name])

                val highlight = UserHighlightsTable.selectAll().single()
                assertEquals("amber", highlight[UserHighlightsTable.color])
                assertEquals("Quoted passage", highlight[UserHighlightsTable.excerpt])

                val stat = ReadingDailyStatsTable.selectAll().single()
                assertEquals(0, stat[ReadingDailyStatsTable.durationSeconds])
                assertEquals(0, stat[ReadingDailyStatsTable.chaptersRead])
                assertEquals(0L, stat[ReadingDailyStatsTable.charsRead])
            }
        } finally {
            secondHandle.close()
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
        assertTrue(POSTGRES_ADD_USER_SOURCE_STATE_VARIABLES_ENC_SQL.contains("IF NOT EXISTS variables_enc"))
        assertTrue(SQLITE_ADD_USER_SOURCE_STATE_VARIABLES_ENC_SQL.contains("variables_enc"))
        assertTrue(POSTGRES_ADD_BOOKS_LAST_CHECKED_AT_SQL.contains("IF NOT EXISTS last_checked_at"))
        assertTrue(SQLITE_ADD_BOOKS_LAST_CHECKED_AT_SQL.contains("last_checked_at"))
        assertTrue(POSTGRES_ADD_BOOKS_LAST_CHECK_ERROR_SQL.contains("IF NOT EXISTS last_check_error"))
        assertTrue(SQLITE_ADD_BOOKS_LAST_CHECK_ERROR_SQL.contains("last_check_error"))
        assertTrue(POSTGRES_ADD_BOOKS_LATEST_CHAPTER_COUNT_SQL.contains("IF NOT EXISTS latest_chapter_count"))
        assertTrue(SQLITE_ADD_BOOKS_LATEST_CHAPTER_COUNT_SQL.contains("latest_chapter_count"))
        assertTrue(
            POSTGRES_ADD_BOOKSHELF_ITEMS_LAST_SEEN_CHAPTER_COUNT_SQL.contains(
                "IF NOT EXISTS last_seen_chapter_count",
            ),
        )
        assertTrue(SQLITE_ADD_BOOKSHELF_ITEMS_LAST_SEEN_CHAPTER_COUNT_SQL.contains("last_seen_chapter_count"))
        assertEquals(
            "CREATE UNIQUE INDEX IF NOT EXISTS idx_book_sources_public_url " +
                "ON book_sources (source_url) WHERE scope = 'PUBLIC'",
            CREATE_BOOK_SOURCES_PUBLIC_URL_UNIQUE_INDEX_SQL,
        )
        assertEquals(
            "CREATE UNIQUE INDEX IF NOT EXISTS idx_book_sources_private_owner_url " +
                "ON book_sources (owner_id, source_url) WHERE scope = 'PRIVATE'",
            CREATE_BOOK_SOURCES_PRIVATE_OWNER_URL_UNIQUE_INDEX_SQL,
        )
        assertTrue(SQLITE_CREATE_USER_HIGHLIGHTS_TABLE_SQL.contains("CREATE TABLE IF NOT EXISTS user_highlights"))
        assertTrue(SQLITE_CREATE_USER_HIGHLIGHTS_TABLE_SQL.contains("INTEGER PRIMARY KEY AUTOINCREMENT"))
        assertTrue(POSTGRES_CREATE_USER_HIGHLIGHTS_TABLE_SQL.contains("CREATE TABLE IF NOT EXISTS user_highlights"))
        assertTrue(POSTGRES_CREATE_USER_HIGHLIGHTS_TABLE_SQL.contains("BIGSERIAL PRIMARY KEY"))
        assertTrue(CREATE_READING_DAILY_STATS_TABLE_SQL.contains("CREATE TABLE IF NOT EXISTS reading_daily_stats"))
        assertTrue(CREATE_READING_DAILY_STATS_TABLE_SQL.contains("PRIMARY KEY (user_id, stat_date, book_id)"))
        assertEquals(
            "CREATE INDEX IF NOT EXISTS idx_user_highlights_user_book ON user_highlights (user_id, book_id)",
            CREATE_USER_HIGHLIGHTS_USER_BOOK_INDEX_SQL,
        )
        assertEquals(
            "CREATE INDEX IF NOT EXISTS idx_user_highlights_book_id ON user_highlights (book_id)",
            CREATE_USER_HIGHLIGHTS_BOOK_INDEX_SQL,
        )
        assertEquals(
            "CREATE INDEX IF NOT EXISTS idx_reading_daily_stats_user_date ON reading_daily_stats (user_id, stat_date)",
            CREATE_READING_DAILY_STATS_USER_DATE_INDEX_SQL,
        )
        assertEquals(
            "CREATE INDEX IF NOT EXISTS idx_reading_daily_stats_book_id ON reading_daily_stats (book_id)",
            CREATE_READING_DAILY_STATS_BOOK_INDEX_SQL,
        )
        assertTrue(POSTGRES_ADD_BOOK_SOURCES_LAST_CHECKED_AT_SQL.contains("IF NOT EXISTS last_checked_at"))
        assertTrue(SQLITE_ADD_BOOK_SOURCES_LAST_CHECKED_AT_SQL.contains("last_checked_at"))
        assertTrue(POSTGRES_ADD_BOOK_SOURCES_LAST_CHECK_STATUS_SQL.contains("IF NOT EXISTS last_check_status"))
        assertTrue(SQLITE_ADD_BOOK_SOURCES_LAST_CHECK_STATUS_SQL.contains("last_check_status"))
        assertTrue(POSTGRES_ADD_BOOK_SOURCES_LAST_CHECK_ERROR_SQL.contains("IF NOT EXISTS last_check_error"))
        assertTrue(SQLITE_ADD_BOOK_SOURCES_LAST_CHECK_ERROR_SQL.contains("last_check_error"))
        assertTrue(POSTGRES_ADD_BOOK_SOURCES_LAST_CHECK_LATENCY_MS_SQL.contains("IF NOT EXISTS last_check_latency_ms"))
        assertTrue(SQLITE_ADD_BOOK_SOURCES_LAST_CHECK_LATENCY_MS_SQL.contains("last_check_latency_ms"))
        assertTrue(
            POSTGRES_ADD_BOOK_SOURCES_CONSECUTIVE_CHECK_FAILURES_SQL.contains(
                "IF NOT EXISTS consecutive_check_failures",
            ),
        )
        assertTrue(
            SQLITE_ADD_BOOK_SOURCES_CONSECUTIVE_CHECK_FAILURES_SQL.contains("consecutive_check_failures"),
        )
        assertTrue(POSTGRES_ADD_BOOK_SOURCES_AUTO_DISABLED_AT_SQL.contains("IF NOT EXISTS auto_disabled_at"))
        assertTrue(SQLITE_ADD_BOOK_SOURCES_AUTO_DISABLED_AT_SQL.contains("auto_disabled_at"))
        assertEquals(
            "CREATE INDEX IF NOT EXISTS idx_book_sources_search_rank " +
                "ON book_sources (scope, enabled, last_check_status, last_check_latency_ms)",
            CREATE_BOOK_SOURCES_SEARCH_RANK_INDEX_SQL,
        )
        assertEquals(
            "CREATE INDEX IF NOT EXISTS idx_book_sources_private_rank " +
                "ON book_sources (owner_id, enabled, last_check_status, last_check_latency_ms)",
            CREATE_BOOK_SOURCES_PRIVATE_RANK_INDEX_SQL,
        )
    }

    @Test
    fun `migrates legacy book_sources table missing probe metadata columns idempotently`() {
        val tempDir = Files.createTempDirectory("online-reader-db-probe-migrate-test")
        val dbFile = tempDir.resolve("legacy-book-sources.db")
        val normalizedPath = dbFile.toAbsolutePath().toString().replace('\\', '/')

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
                        token_version INTEGER NOT NULL DEFAULT 0,
                        created_at BIGINT NOT NULL
                    )
                    """.trimIndent(),
                )
                stmt.execute(
                    """
                    CREATE TABLE book_sources (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        scope VARCHAR(16) NOT NULL,
                        owner_id BIGINT REFERENCES users(id),
                        source_url VARCHAR(512) NOT NULL,
                        name VARCHAR(255) NOT NULL,
                        group_name VARCHAR(255),
                        raw_json TEXT NOT NULL,
                        source_hash VARCHAR(64) NOT NULL,
                        enabled BOOLEAN NOT NULL DEFAULT 1,
                        health_score DOUBLE NOT NULL DEFAULT 100.0,
                        avg_latency_ms INTEGER NOT NULL DEFAULT 0,
                        fail_streak INTEGER NOT NULL DEFAULT 0,
                        updated_at BIGINT NOT NULL
                    )
                    """.trimIndent(),
                )
                stmt.execute(
                    "INSERT INTO users (username, password_hash, role, created_at) " +
                        "VALUES ('probe_user', 'hash', 'USER', 1000)",
                )
                stmt.execute(
                    "INSERT INTO book_sources (scope, source_url, name, raw_json, source_hash, enabled, health_score, avg_latency_ms, fail_streak, updated_at) " +
                        "VALUES ('PUBLIC', 'https://legacy-pub.example.com', 'Legacy Pub', '{\"a\":1}', 'hp1', 1, 88.5, 240, 1, 1000)",
                )
                stmt.execute(
                    "INSERT INTO book_sources (scope, owner_id, source_url, name, raw_json, source_hash, enabled, updated_at) " +
                        "VALUES ('PRIVATE', 1, 'https://legacy-priv.example.com', 'Legacy Priv', '{\"b\":2}', 'hp2', 0, 2000)",
                )
            }
        }

        val firstHandle = DatabaseFactory.init(
            DatabaseConfig(type = DbType.SQLITE, sqlitePath = dbFile.toString()),
        )
        try {
            transaction(firstHandle.database) {
                val rows = BookSourcesTable.selectAll().orderBy(BookSourcesTable.id).toList()
                assertEquals(2, rows.size)

                val pub = rows[0]
                assertEquals("Legacy Pub", pub[BookSourcesTable.name])
                assertEquals("""{"a":1}""", pub[BookSourcesTable.rawJson])
                assertTrue(pub[BookSourcesTable.enabled])
                assertEquals(88.5, pub[BookSourcesTable.healthScore])
                assertEquals(240, pub[BookSourcesTable.avgLatencyMs])
                assertEquals(1, pub[BookSourcesTable.failStreak])
                assertNull(pub[BookSourcesTable.lastCheckedAt])
                assertNull(pub[BookSourcesTable.lastCheckStatus])
                assertNull(pub[BookSourcesTable.lastCheckError])
                assertNull(pub[BookSourcesTable.lastCheckLatencyMs])
                assertEquals(0, pub[BookSourcesTable.consecutiveCheckFailures])
                assertNull(pub[BookSourcesTable.autoDisabledAt])

                val priv = rows[1]
                assertEquals("Legacy Priv", priv[BookSourcesTable.name])
                assertEquals("""{"b":2}""", priv[BookSourcesTable.rawJson])
                assertFalse(priv[BookSourcesTable.enabled])
                assertEquals(0, priv[BookSourcesTable.consecutiveCheckFailures])
                assertNull(priv[BookSourcesTable.autoDisabledAt])

                BookSourcesTable.update({ BookSourcesTable.id eq pub[BookSourcesTable.id] }) {
                    it[lastCheckedAt] = 5_000L
                    it[lastCheckStatus] = "TIMEOUT"
                    it[lastCheckError] = "read timed out"
                    it[lastCheckLatencyMs] = 3_000
                    it[consecutiveCheckFailures] = 2
                    it[autoDisabledAt] = null
                }
            }

            // Re-running ensureMigrations directly must remain a safe no-op.
            DatabaseFactory.ensureMigrations(firstHandle.database, DbType.SQLITE)
        } finally {
            firstHandle.close()
        }

        val secondHandle = DatabaseFactory.init(
            DatabaseConfig(type = DbType.SQLITE, sqlitePath = dbFile.toString()),
        )
        try {
            secondHandle.dataSource.connection.use { conn ->
                val columnNames = mutableSetOf<String>()
                conn.createStatement().use { stmt ->
                    stmt.executeQuery("PRAGMA table_info(\"book_sources\")").use { rs ->
                        while (rs.next()) {
                            columnNames.add(rs.getString("name"))
                        }
                    }
                }
                val expectedColumns = setOf(
                    "last_checked_at",
                    "last_check_status",
                    "last_check_error",
                    "last_check_latency_ms",
                    "consecutive_check_failures",
                    "auto_disabled_at",
                )
                assertTrue(
                    columnNames.containsAll(expectedColumns),
                    "Missing probe columns: ${expectedColumns - columnNames}",
                )
            }

            transaction(secondHandle.database) {
                val rows = BookSourcesTable.selectAll().orderBy(BookSourcesTable.id).toList()
                assertEquals(2, rows.size)
                val pub = rows[0]
                assertEquals(5_000L, pub[BookSourcesTable.lastCheckedAt])
                assertEquals("TIMEOUT", pub[BookSourcesTable.lastCheckStatus])
                assertEquals("read timed out", pub[BookSourcesTable.lastCheckError])
                assertEquals(3_000, pub[BookSourcesTable.lastCheckLatencyMs])
                assertEquals(2, pub[BookSourcesTable.consecutiveCheckFailures])
                assertNull(pub[BookSourcesTable.autoDisabledAt])

                val priv = rows[1]
                assertEquals("Legacy Priv", priv[BookSourcesTable.name])
                assertFalse(priv[BookSourcesTable.enabled])
                assertEquals(0, priv[BookSourcesTable.consecutiveCheckFailures])
            }
        } finally {
            secondHandle.close()
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `creates book_sources search and private rank indexes idempotently on fresh and legacy SQLite DBs`() {
        val freshDir = Files.createTempDirectory("online-reader-db-rank-idx-fresh")
        val freshHandle = DatabaseFactory.init(
            DatabaseConfig(type = DbType.SQLITE, sqlitePath = freshDir.resolve("fresh.db").toString()),
        )
        try {
            assertRankIndexes(freshHandle)
            // Calling ensureMigrations repeatedly must remain a safe no-op.
            DatabaseFactory.ensureMigrations(freshHandle.database, DbType.SQLITE)
            assertRankIndexes(freshHandle)
        } finally {
            freshHandle.close()
            freshDir.toFile().deleteRecursively()
        }

        val legacyDir = Files.createTempDirectory("online-reader-db-rank-idx-legacy")
        val legacyFile = legacyDir.resolve("legacy.db")
        val normalizedPath = legacyFile.toAbsolutePath().toString().replace('\\', '/')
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
                        token_version INTEGER NOT NULL DEFAULT 0,
                        created_at BIGINT NOT NULL
                    )
                    """.trimIndent(),
                )
                stmt.execute(
                    """
                    CREATE TABLE book_sources (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        scope VARCHAR(16) NOT NULL,
                        owner_id BIGINT REFERENCES users(id),
                        source_url VARCHAR(512) NOT NULL,
                        name VARCHAR(255) NOT NULL,
                        group_name VARCHAR(255),
                        raw_json TEXT NOT NULL,
                        source_hash VARCHAR(64) NOT NULL,
                        enabled BOOLEAN NOT NULL DEFAULT 1,
                        health_score DOUBLE NOT NULL DEFAULT 100.0,
                        avg_latency_ms INTEGER NOT NULL DEFAULT 0,
                        fail_streak INTEGER NOT NULL DEFAULT 0,
                        updated_at BIGINT NOT NULL
                    )
                    """.trimIndent(),
                )
                stmt.execute(
                    "INSERT INTO book_sources (scope, source_url, name, raw_json, source_hash, updated_at) " +
                        "VALUES ('PUBLIC', 'https://legacy-rank.example.com', 'Legacy Rank', '{}', 'hr1', 1000)",
                )
            }
        }

        val firstLegacyHandle = DatabaseFactory.init(
            DatabaseConfig(type = DbType.SQLITE, sqlitePath = legacyFile.toString()),
        )
        try {
            assertRankIndexes(firstLegacyHandle)
            DatabaseFactory.ensureMigrations(firstLegacyHandle.database, DbType.SQLITE)
            assertRankIndexes(firstLegacyHandle)
        } finally {
            firstLegacyHandle.close()
        }

        val secondLegacyHandle = DatabaseFactory.init(
            DatabaseConfig(type = DbType.SQLITE, sqlitePath = legacyFile.toString()),
        )
        try {
            assertRankIndexes(secondLegacyHandle)
            val row = transaction(secondLegacyHandle.database) {
                BookSourcesTable.selectAll().single()
            }
            assertEquals("Legacy Rank", row[BookSourcesTable.name])
            assertNull(row[BookSourcesTable.lastCheckStatus])
            assertNull(row[BookSourcesTable.lastCheckLatencyMs])
        } finally {
            secondLegacyHandle.close()
            legacyDir.toFile().deleteRecursively()
        }
    }

    private fun assertRankIndexes(handle: DatabaseHandle) {
        handle.dataSource.connection.use { conn ->
            val indexNames = mutableSetOf<String>()
            conn.createStatement().use { stmt ->
                stmt.executeQuery("SELECT name FROM sqlite_master WHERE type = 'index'").use { rs ->
                    while (rs.next()) {
                        indexNames.add(rs.getString(1))
                    }
                }
            }
            assertTrue(
                indexNames.contains(BOOK_SOURCES_SEARCH_RANK_INDEX_NAME),
                "Missing $BOOK_SOURCES_SEARCH_RANK_INDEX_NAME in $indexNames",
            )
            assertTrue(
                indexNames.contains(BOOK_SOURCES_PRIVATE_RANK_INDEX_NAME),
                "Missing $BOOK_SOURCES_PRIVATE_RANK_INDEX_NAME in $indexNames",
            )

            assertEquals(
                listOf("scope", "enabled", "last_check_status", "last_check_latency_ms"),
                sqliteIndexColumns(conn, BOOK_SOURCES_SEARCH_RANK_INDEX_NAME),
            )
            assertEquals(
                listOf("owner_id", "enabled", "last_check_status", "last_check_latency_ms"),
                sqliteIndexColumns(conn, BOOK_SOURCES_PRIVATE_RANK_INDEX_NAME),
            )
        }
    }

    private fun sqliteIndexColumns(conn: java.sql.Connection, indexName: String): List<String> {
        val columns = mutableListOf<String>()
        conn.createStatement().use { stmt ->
            stmt.executeQuery("PRAGMA index_info(\"$indexName\")").use { rs ->
                while (rs.next()) {
                    columns.add(rs.getString("name"))
                }
            }
        }
        return columns
    }
}
