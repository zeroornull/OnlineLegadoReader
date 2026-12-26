package com.onlinereader.db

import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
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

            val count = transaction(handle.database) {
                UsersTable.selectAll().count()
            }
            assertTrue(insertedId > 0)
            assertEquals(1L, count)
        } finally {
            handle.close()
            tempDir.toFile().deleteRecursively()
        }
    }
}
