package com.onlinereader.db

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.slf4j.LoggerFactory
import java.io.Closeable
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection

const val BOOTSTRAP_LOCK_ROW_ID: Int = 1
const val POSTGRES_BOOTSTRAP_ADVISORY_LOCK_KEY: Long = 0x4F52_424F_4F54_0001L

internal const val POSTGRES_BOOTSTRAP_ADVISORY_LOCK_SQL: String =
    "SELECT pg_advisory_xact_lock($POSTGRES_BOOTSTRAP_ADVISORY_LOCK_KEY)"
internal const val POSTGRES_ADD_TOKEN_VERSION_SQL: String =
    "ALTER TABLE users ADD COLUMN IF NOT EXISTS token_version INTEGER NOT NULL DEFAULT 0"
internal const val SQLITE_ADD_TOKEN_VERSION_SQL: String =
    "ALTER TABLE \"users\" ADD COLUMN \"token_version\" INTEGER NOT NULL DEFAULT 0"

internal const val POSTGRES_ADD_USER_SOURCE_STATE_VARIABLES_ENC_SQL: String =
    "ALTER TABLE user_source_state ADD COLUMN IF NOT EXISTS variables_enc TEXT"
internal const val SQLITE_ADD_USER_SOURCE_STATE_VARIABLES_ENC_SQL: String =
    "ALTER TABLE \"user_source_state\" ADD COLUMN \"variables_enc\" TEXT"

internal const val POSTGRES_ADD_BOOKS_LAST_CHECKED_AT_SQL: String =
    "ALTER TABLE books ADD COLUMN IF NOT EXISTS last_checked_at BIGINT"
internal const val SQLITE_ADD_BOOKS_LAST_CHECKED_AT_SQL: String =
    "ALTER TABLE \"books\" ADD COLUMN \"last_checked_at\" BIGINT"

internal const val POSTGRES_ADD_BOOKS_LAST_CHECK_ERROR_SQL: String =
    "ALTER TABLE books ADD COLUMN IF NOT EXISTS last_check_error TEXT"
internal const val SQLITE_ADD_BOOKS_LAST_CHECK_ERROR_SQL: String =
    "ALTER TABLE \"books\" ADD COLUMN \"last_check_error\" TEXT"

internal const val POSTGRES_ADD_BOOKS_LATEST_CHAPTER_COUNT_SQL: String =
    "ALTER TABLE books ADD COLUMN IF NOT EXISTS latest_chapter_count INTEGER"
internal const val SQLITE_ADD_BOOKS_LATEST_CHAPTER_COUNT_SQL: String =
    "ALTER TABLE \"books\" ADD COLUMN \"latest_chapter_count\" INTEGER"

internal const val POSTGRES_ADD_BOOKSHELF_ITEMS_LAST_SEEN_CHAPTER_COUNT_SQL: String =
    "ALTER TABLE bookshelf_items ADD COLUMN IF NOT EXISTS last_seen_chapter_count INTEGER"
internal const val SQLITE_ADD_BOOKSHELF_ITEMS_LAST_SEEN_CHAPTER_COUNT_SQL: String =
    "ALTER TABLE \"bookshelf_items\" ADD COLUMN \"last_seen_chapter_count\" INTEGER"

internal const val POSTGRES_ADD_BOOK_SOURCES_LAST_CHECKED_AT_SQL: String =
    "ALTER TABLE book_sources ADD COLUMN IF NOT EXISTS last_checked_at BIGINT"
internal const val SQLITE_ADD_BOOK_SOURCES_LAST_CHECKED_AT_SQL: String =
    "ALTER TABLE \"book_sources\" ADD COLUMN \"last_checked_at\" BIGINT"

internal const val POSTGRES_ADD_BOOK_SOURCES_LAST_CHECK_STATUS_SQL: String =
    "ALTER TABLE book_sources ADD COLUMN IF NOT EXISTS last_check_status VARCHAR(32)"
internal const val SQLITE_ADD_BOOK_SOURCES_LAST_CHECK_STATUS_SQL: String =
    "ALTER TABLE \"book_sources\" ADD COLUMN \"last_check_status\" VARCHAR(32)"

internal const val POSTGRES_ADD_BOOK_SOURCES_LAST_CHECK_ERROR_SQL: String =
    "ALTER TABLE book_sources ADD COLUMN IF NOT EXISTS last_check_error TEXT"
internal const val SQLITE_ADD_BOOK_SOURCES_LAST_CHECK_ERROR_SQL: String =
    "ALTER TABLE \"book_sources\" ADD COLUMN \"last_check_error\" TEXT"

internal const val POSTGRES_ADD_BOOK_SOURCES_LAST_CHECK_LATENCY_MS_SQL: String =
    "ALTER TABLE book_sources ADD COLUMN IF NOT EXISTS last_check_latency_ms INTEGER"
internal const val SQLITE_ADD_BOOK_SOURCES_LAST_CHECK_LATENCY_MS_SQL: String =
    "ALTER TABLE \"book_sources\" ADD COLUMN \"last_check_latency_ms\" INTEGER"

internal const val POSTGRES_ADD_BOOK_SOURCES_CONSECUTIVE_CHECK_FAILURES_SQL: String =
    "ALTER TABLE book_sources ADD COLUMN IF NOT EXISTS consecutive_check_failures INTEGER NOT NULL DEFAULT 0"
internal const val SQLITE_ADD_BOOK_SOURCES_CONSECUTIVE_CHECK_FAILURES_SQL: String =
    "ALTER TABLE \"book_sources\" ADD COLUMN \"consecutive_check_failures\" INTEGER NOT NULL DEFAULT 0"

internal const val POSTGRES_ADD_BOOK_SOURCES_AUTO_DISABLED_AT_SQL: String =
    "ALTER TABLE book_sources ADD COLUMN IF NOT EXISTS auto_disabled_at BIGINT"
internal const val SQLITE_ADD_BOOK_SOURCES_AUTO_DISABLED_AT_SQL: String =
    "ALTER TABLE \"book_sources\" ADD COLUMN \"auto_disabled_at\" BIGINT"

internal const val BOOK_SOURCES_PUBLIC_URL_UNIQUE_INDEX_NAME: String =
    "idx_book_sources_public_url"
internal const val BOOK_SOURCES_PRIVATE_OWNER_URL_UNIQUE_INDEX_NAME: String =
    "idx_book_sources_private_owner_url"
internal const val BOOK_SOURCES_SEARCH_RANK_INDEX_NAME: String =
    "idx_book_sources_search_rank"
internal const val BOOK_SOURCES_PRIVATE_RANK_INDEX_NAME: String =
    "idx_book_sources_private_rank"

internal const val CREATE_BOOK_SOURCES_PUBLIC_URL_UNIQUE_INDEX_SQL: String =
    "CREATE UNIQUE INDEX IF NOT EXISTS $BOOK_SOURCES_PUBLIC_URL_UNIQUE_INDEX_NAME " +
        "ON book_sources (source_url) WHERE scope = 'PUBLIC'"
internal const val CREATE_BOOK_SOURCES_PRIVATE_OWNER_URL_UNIQUE_INDEX_SQL: String =
    "CREATE UNIQUE INDEX IF NOT EXISTS $BOOK_SOURCES_PRIVATE_OWNER_URL_UNIQUE_INDEX_NAME " +
        "ON book_sources (owner_id, source_url) WHERE scope = 'PRIVATE'"
internal const val CREATE_BOOK_SOURCES_SEARCH_RANK_INDEX_SQL: String =
    "CREATE INDEX IF NOT EXISTS $BOOK_SOURCES_SEARCH_RANK_INDEX_NAME " +
        "ON book_sources (scope, enabled, last_check_status, last_check_latency_ms)"
internal const val CREATE_BOOK_SOURCES_PRIVATE_RANK_INDEX_SQL: String =
    "CREATE INDEX IF NOT EXISTS $BOOK_SOURCES_PRIVATE_RANK_INDEX_NAME " +
        "ON book_sources (owner_id, enabled, last_check_status, last_check_latency_ms)"

internal const val USER_HIGHLIGHTS_USER_BOOK_INDEX_NAME: String =
    "idx_user_highlights_user_book"
internal const val USER_HIGHLIGHTS_BOOK_INDEX_NAME: String =
    "idx_user_highlights_book_id"
internal const val READING_DAILY_STATS_USER_DATE_INDEX_NAME: String =
    "idx_reading_daily_stats_user_date"
internal const val READING_DAILY_STATS_BOOK_INDEX_NAME: String =
    "idx_reading_daily_stats_book_id"

internal val SQLITE_CREATE_USER_HIGHLIGHTS_TABLE_SQL: String =
    """
    CREATE TABLE IF NOT EXISTS user_highlights (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        user_id BIGINT NOT NULL REFERENCES users(id),
        book_id BIGINT NOT NULL REFERENCES books(id),
        chapter_idx INTEGER NOT NULL,
        start_locator TEXT NOT NULL,
        end_locator TEXT,
        excerpt TEXT NOT NULL,
        note TEXT,
        color VARCHAR(24) NOT NULL DEFAULT 'amber',
        created_at BIGINT NOT NULL,
        updated_at BIGINT NOT NULL
    )
    """.trimIndent()

internal val POSTGRES_CREATE_USER_HIGHLIGHTS_TABLE_SQL: String =
    """
    CREATE TABLE IF NOT EXISTS user_highlights (
        id BIGSERIAL PRIMARY KEY,
        user_id BIGINT NOT NULL REFERENCES users(id),
        book_id BIGINT NOT NULL REFERENCES books(id),
        chapter_idx INTEGER NOT NULL,
        start_locator TEXT NOT NULL,
        end_locator TEXT,
        excerpt TEXT NOT NULL,
        note TEXT,
        color VARCHAR(24) NOT NULL DEFAULT 'amber',
        created_at BIGINT NOT NULL,
        updated_at BIGINT NOT NULL
    )
    """.trimIndent()

internal const val CREATE_USER_HIGHLIGHTS_USER_BOOK_INDEX_SQL: String =
    "CREATE INDEX IF NOT EXISTS $USER_HIGHLIGHTS_USER_BOOK_INDEX_NAME " +
        "ON user_highlights (user_id, book_id)"
internal const val CREATE_USER_HIGHLIGHTS_BOOK_INDEX_SQL: String =
    "CREATE INDEX IF NOT EXISTS $USER_HIGHLIGHTS_BOOK_INDEX_NAME " +
        "ON user_highlights (book_id)"

internal val CREATE_READING_DAILY_STATS_TABLE_SQL: String =
    """
    CREATE TABLE IF NOT EXISTS reading_daily_stats (
        user_id BIGINT NOT NULL REFERENCES users(id),
        stat_date VARCHAR(10) NOT NULL,
        book_id BIGINT NOT NULL REFERENCES books(id),
        duration_seconds INTEGER NOT NULL DEFAULT 0,
        chapters_read INTEGER NOT NULL DEFAULT 0,
        chars_read BIGINT NOT NULL DEFAULT 0,
        updated_at BIGINT NOT NULL,
        PRIMARY KEY (user_id, stat_date, book_id)
    )
    """.trimIndent()

internal const val CREATE_READING_DAILY_STATS_USER_DATE_INDEX_SQL: String =
    "CREATE INDEX IF NOT EXISTS $READING_DAILY_STATS_USER_DATE_INDEX_NAME " +
        "ON reading_daily_stats (user_id, stat_date)"
internal const val CREATE_READING_DAILY_STATS_BOOK_INDEX_SQL: String =
    "CREATE INDEX IF NOT EXISTS $READING_DAILY_STATS_BOOK_INDEX_NAME " +
        "ON reading_daily_stats (book_id)"

private const val COUNT_DUPLICATE_PUBLIC_BOOK_SOURCES_SQL: String =
    "SELECT COUNT(*) FROM (" +
        "SELECT source_url FROM book_sources " +
        "WHERE scope = 'PUBLIC' " +
        "GROUP BY source_url " +
        "HAVING COUNT(*) > 1" +
        ") dup"
private const val COUNT_DUPLICATE_PRIVATE_BOOK_SOURCES_SQL: String =
    "SELECT COUNT(*) FROM (" +
        "SELECT owner_id, source_url FROM book_sources " +
        "WHERE scope = 'PRIVATE' AND owner_id IS NOT NULL " +
        "GROUP BY owner_id, source_url " +
        "HAVING COUNT(*) > 1" +
        ") dup"

private val logger = LoggerFactory.getLogger(DatabaseFactory::class.java)

class DatabaseHandle(
    val database: Database,
    val dataSource: HikariDataSource,
    val dbType: DbType,
) : Closeable {
    override fun close() {
        dataSource.close()
    }
}

object DatabaseFactory {
    fun init(config: DatabaseConfig): DatabaseHandle {
        val hikari = when (config.type) {
            DbType.SQLITE -> buildSqlitePool(config)
            DbType.POSTGRES -> buildPostgresPool(config)
        }
        val db = Database.connect(hikari)

        transaction(db) {
            SchemaUtils.create(*ALL_TABLES)
        }
        ensureMigrations(db, config.type)
        seedBootstrapLockRow(db)

        return DatabaseHandle(db, hikari, config.type)
    }

    /**
     * Runs idempotent additive migrations for existing databases created before newer
     * tables, columns, or indexes (such as `users.token_version`, `user_source_state.variables_enc`,
     * `books` update-check columns, `bookshelf_items.last_seen_chapter_count`,
     * `book_sources` probe metadata columns, partial unique indexes, and search/private
     * ranking composite indexes, `source_subscriptions`, `api_keys`, `user_highlights`,
     * and `reading_daily_stats`) were introduced.
     */
    fun ensureMigrations(database: Database, dbType: DbType) {
        transaction(database) {
            SchemaUtils.create(SourceSubscriptionsTable, ApiKeysTable)
            val conn = connection.connection as Connection
            when (dbType) {
                DbType.SQLITE -> {
                    addColumnIfMissingSqlite(conn, "users", "token_version", SQLITE_ADD_TOKEN_VERSION_SQL)
                    addColumnIfMissingSqlite(
                        conn,
                        "user_source_state",
                        "variables_enc",
                        SQLITE_ADD_USER_SOURCE_STATE_VARIABLES_ENC_SQL,
                    )
                    addColumnIfMissingSqlite(conn, "books", "last_checked_at", SQLITE_ADD_BOOKS_LAST_CHECKED_AT_SQL)
                    addColumnIfMissingSqlite(conn, "books", "last_check_error", SQLITE_ADD_BOOKS_LAST_CHECK_ERROR_SQL)
                    addColumnIfMissingSqlite(
                        conn,
                        "books",
                        "latest_chapter_count",
                        SQLITE_ADD_BOOKS_LATEST_CHAPTER_COUNT_SQL,
                    )
                    addColumnIfMissingSqlite(
                        conn,
                        "bookshelf_items",
                        "last_seen_chapter_count",
                        SQLITE_ADD_BOOKSHELF_ITEMS_LAST_SEEN_CHAPTER_COUNT_SQL,
                    )
                    addColumnIfMissingSqlite(
                        conn,
                        "book_sources",
                        "last_checked_at",
                        SQLITE_ADD_BOOK_SOURCES_LAST_CHECKED_AT_SQL,
                    )
                    addColumnIfMissingSqlite(
                        conn,
                        "book_sources",
                        "last_check_status",
                        SQLITE_ADD_BOOK_SOURCES_LAST_CHECK_STATUS_SQL,
                    )
                    addColumnIfMissingSqlite(
                        conn,
                        "book_sources",
                        "last_check_error",
                        SQLITE_ADD_BOOK_SOURCES_LAST_CHECK_ERROR_SQL,
                    )
                    addColumnIfMissingSqlite(
                        conn,
                        "book_sources",
                        "last_check_latency_ms",
                        SQLITE_ADD_BOOK_SOURCES_LAST_CHECK_LATENCY_MS_SQL,
                    )
                    addColumnIfMissingSqlite(
                        conn,
                        "book_sources",
                        "consecutive_check_failures",
                        SQLITE_ADD_BOOK_SOURCES_CONSECUTIVE_CHECK_FAILURES_SQL,
                    )
                    addColumnIfMissingSqlite(
                        conn,
                        "book_sources",
                        "auto_disabled_at",
                        SQLITE_ADD_BOOK_SOURCES_AUTO_DISABLED_AT_SQL,
                    )
                    ensureBookSourcesUniqueIndexes(conn, dbType)
                    ensureBookSourcesRankIndexes(conn, dbType)
                    ensurePhase3Tables(conn, dbType)
                }
                DbType.POSTGRES -> {
                    addColumnIfMissingPostgres(conn, "users", "token_version", POSTGRES_ADD_TOKEN_VERSION_SQL)
                    addColumnIfMissingPostgres(
                        conn,
                        "user_source_state",
                        "variables_enc",
                        POSTGRES_ADD_USER_SOURCE_STATE_VARIABLES_ENC_SQL,
                    )
                    addColumnIfMissingPostgres(
                        conn,
                        "books",
                        "last_checked_at",
                        POSTGRES_ADD_BOOKS_LAST_CHECKED_AT_SQL,
                    )
                    addColumnIfMissingPostgres(
                        conn,
                        "books",
                        "last_check_error",
                        POSTGRES_ADD_BOOKS_LAST_CHECK_ERROR_SQL,
                    )
                    addColumnIfMissingPostgres(
                        conn,
                        "books",
                        "latest_chapter_count",
                        POSTGRES_ADD_BOOKS_LATEST_CHAPTER_COUNT_SQL,
                    )
                    addColumnIfMissingPostgres(
                        conn,
                        "bookshelf_items",
                        "last_seen_chapter_count",
                        POSTGRES_ADD_BOOKSHELF_ITEMS_LAST_SEEN_CHAPTER_COUNT_SQL,
                    )
                    addColumnIfMissingPostgres(
                        conn,
                        "book_sources",
                        "last_checked_at",
                        POSTGRES_ADD_BOOK_SOURCES_LAST_CHECKED_AT_SQL,
                    )
                    addColumnIfMissingPostgres(
                        conn,
                        "book_sources",
                        "last_check_status",
                        POSTGRES_ADD_BOOK_SOURCES_LAST_CHECK_STATUS_SQL,
                    )
                    addColumnIfMissingPostgres(
                        conn,
                        "book_sources",
                        "last_check_error",
                        POSTGRES_ADD_BOOK_SOURCES_LAST_CHECK_ERROR_SQL,
                    )
                    addColumnIfMissingPostgres(
                        conn,
                        "book_sources",
                        "last_check_latency_ms",
                        POSTGRES_ADD_BOOK_SOURCES_LAST_CHECK_LATENCY_MS_SQL,
                    )
                    addColumnIfMissingPostgres(
                        conn,
                        "book_sources",
                        "consecutive_check_failures",
                        POSTGRES_ADD_BOOK_SOURCES_CONSECUTIVE_CHECK_FAILURES_SQL,
                    )
                    addColumnIfMissingPostgres(
                        conn,
                        "book_sources",
                        "auto_disabled_at",
                        POSTGRES_ADD_BOOK_SOURCES_AUTO_DISABLED_AT_SQL,
                    )
                    ensureBookSourcesUniqueIndexes(conn, dbType)
                    ensureBookSourcesRankIndexes(conn, dbType)
                    ensurePhase3Tables(conn, dbType)
                }
            }
        }
    }

    private fun ensureBookSourcesRankIndexes(conn: Connection, dbType: DbType) {
        val tableExists = when (dbType) {
            DbType.SQLITE -> sqliteTableExists(conn, "book_sources")
            DbType.POSTGRES -> postgresTableExists(conn, "book_sources")
        }
        if (!tableExists) return

        conn.createStatement().use { stmt ->
            stmt.execute(CREATE_BOOK_SOURCES_SEARCH_RANK_INDEX_SQL)
            stmt.execute(CREATE_BOOK_SOURCES_PRIVATE_RANK_INDEX_SQL)
        }
    }

    private fun ensurePhase3Tables(conn: Connection, dbType: DbType) {
        val createHighlightsSql = when (dbType) {
            DbType.SQLITE -> SQLITE_CREATE_USER_HIGHLIGHTS_TABLE_SQL
            DbType.POSTGRES -> POSTGRES_CREATE_USER_HIGHLIGHTS_TABLE_SQL
        }
        conn.createStatement().use { stmt ->
            stmt.execute(createHighlightsSql)
            stmt.execute(CREATE_USER_HIGHLIGHTS_USER_BOOK_INDEX_SQL)
            stmt.execute(CREATE_USER_HIGHLIGHTS_BOOK_INDEX_SQL)
            stmt.execute(CREATE_READING_DAILY_STATS_TABLE_SQL)
            stmt.execute(CREATE_READING_DAILY_STATS_USER_DATE_INDEX_SQL)
            stmt.execute(CREATE_READING_DAILY_STATS_BOOK_INDEX_SQL)
        }
    }

    /**
     * Creates partial unique indexes on `book_sources` once the table exists.
     * Pre-checks for legacy duplicate groups so PostgreSQL transactions are never aborted
     * and existing foreign-key-referenced rows are never silently deleted.
     */
    private fun ensureBookSourcesUniqueIndexes(conn: Connection, dbType: DbType) {
        val tableExists = when (dbType) {
            DbType.SQLITE -> sqliteTableExists(conn, "book_sources")
            DbType.POSTGRES -> postgresTableExists(conn, "book_sources")
        }
        if (!tableExists) return

        createPartialUniqueIndexIfClean(
            conn = conn,
            dbType = dbType,
            indexName = BOOK_SOURCES_PUBLIC_URL_UNIQUE_INDEX_NAME,
            duplicateCountSql = COUNT_DUPLICATE_PUBLIC_BOOK_SOURCES_SQL,
            createIndexSql = CREATE_BOOK_SOURCES_PUBLIC_URL_UNIQUE_INDEX_SQL,
            scopeDescription = "(scope='PUBLIC', source_url)",
        )
        createPartialUniqueIndexIfClean(
            conn = conn,
            dbType = dbType,
            indexName = BOOK_SOURCES_PRIVATE_OWNER_URL_UNIQUE_INDEX_NAME,
            duplicateCountSql = COUNT_DUPLICATE_PRIVATE_BOOK_SOURCES_SQL,
            createIndexSql = CREATE_BOOK_SOURCES_PRIVATE_OWNER_URL_UNIQUE_INDEX_SQL,
            scopeDescription = "(scope='PRIVATE', owner_id, source_url)",
        )
    }

    private fun createPartialUniqueIndexIfClean(
        conn: Connection,
        dbType: DbType,
        indexName: String,
        duplicateCountSql: String,
        createIndexSql: String,
        scopeDescription: String,
    ) {
        val indexExists = when (dbType) {
            DbType.SQLITE -> sqliteIndexExists(conn, indexName)
            DbType.POSTGRES -> postgresIndexExists(conn, indexName)
        }
        if (indexExists) return

        val duplicateGroups = conn.createStatement().use { stmt ->
            stmt.executeQuery(duplicateCountSql).use { rs ->
                if (rs.next()) rs.getLong(1) else 0L
            }
        }
        if (duplicateGroups > 0L) {
            logger.warn(
                "Skipping unique index {} because {} duplicate book_sources group(s) exist for {}. " +
                    "Deduplicate legacy rows while preserving rows referenced by books/user_source_state, " +
                    "then restart to create the index.",
                indexName,
                duplicateGroups,
                scopeDescription,
            )
            return
        }

        conn.createStatement().use { stmt ->
            stmt.execute(createIndexSql)
        }
    }

    private fun addColumnIfMissingSqlite(
        conn: Connection,
        tableName: String,
        columnName: String,
        alterSql: String,
    ) {
        if (sqliteTableExists(conn, tableName) && !sqliteHasColumn(conn, tableName, columnName)) {
            conn.createStatement().use { stmt ->
                stmt.execute(alterSql)
            }
        }
    }

    private fun addColumnIfMissingPostgres(
        conn: Connection,
        tableName: String,
        columnName: String,
        alterSql: String,
    ) {
        if (postgresTableExists(conn, tableName) && !postgresHasColumn(conn, tableName, columnName)) {
            conn.createStatement().use { stmt ->
                stmt.execute(alterSql)
            }
        }
    }

    private fun seedBootstrapLockRow(database: Database) {
        transaction(database) {
            val conn = connection.connection as Connection
            conn.prepareStatement(
                "INSERT INTO bootstrap_lock (id, updated_at) VALUES (?, ?) ON CONFLICT (id) DO NOTHING",
            ).use { ps ->
                ps.setInt(1, BOOTSTRAP_LOCK_ROW_ID)
                ps.setLong(2, 0L)
                ps.executeUpdate()
            }
        }
    }

    private fun sqliteTableExists(conn: Connection, tableName: String): Boolean {
        conn.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND lower(name) = lower(?)",
        ).use { ps ->
            ps.setString(1, tableName)
            ps.executeQuery().use { rs ->
                return rs.next()
            }
        }
    }

    private fun sqliteIndexExists(conn: Connection, indexName: String): Boolean {
        conn.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type = 'index' AND lower(name) = lower(?)",
        ).use { ps ->
            ps.setString(1, indexName)
            ps.executeQuery().use { rs ->
                return rs.next()
            }
        }
    }

    private fun postgresIndexExists(conn: Connection, indexName: String): Boolean {
        conn.prepareStatement(
            """
            SELECT 1
            FROM pg_indexes
            WHERE schemaname = current_schema()
              AND lower(indexname) = lower(?)
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, indexName)
            ps.executeQuery().use { rs ->
                return rs.next()
            }
        }
    }

    private fun sqliteHasColumn(conn: Connection, tableName: String, columnName: String): Boolean {
        conn.createStatement().use { stmt ->
            stmt.executeQuery("PRAGMA table_info(\"$tableName\")").use { rs ->
                while (rs.next()) {
                    if (rs.getString("name").equals(columnName, ignoreCase = true)) {
                        return true
                    }
                }
            }
        }
        return false
    }

    private fun postgresTableExists(conn: Connection, tableName: String): Boolean {
        conn.prepareStatement(
            """
            SELECT 1
            FROM information_schema.tables
            WHERE table_schema = current_schema()
              AND table_name = ?
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, tableName)
            ps.executeQuery().use { rs ->
                return rs.next()
            }
        }
    }

    private fun postgresHasColumn(conn: Connection, tableName: String, columnName: String): Boolean {
        conn.prepareStatement(
            """
            SELECT 1
            FROM information_schema.columns
            WHERE table_schema = current_schema()
              AND table_name = ?
              AND column_name = ?
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, tableName)
            ps.setString(2, columnName)
            ps.executeQuery().use { rs ->
                return rs.next()
            }
        }
    }

    private fun buildSqlitePool(config: DatabaseConfig): HikariDataSource {
        val path = Path.of(config.sqlitePath).toAbsolutePath()
        path.parent?.let { Files.createDirectories(it) }

        val normalizedPath = path.toString().replace('\\', '/')
        val hc = HikariConfig().apply {
            jdbcUrl = "jdbc:sqlite:$normalizedPath?journal_mode=WAL&synchronous=NORMAL&foreign_keys=ON&busy_timeout=5000"
            driverClassName = "org.sqlite.JDBC"
            // Single writer connection keeps SQLite WAL write contention predictable
            maximumPoolSize = 1
            isAutoCommit = false
            transactionIsolation = "TRANSACTION_SERIALIZABLE"
        }
        return HikariDataSource(hc)
    }

    private fun buildPostgresPool(config: DatabaseConfig): HikariDataSource {
        val hc = HikariConfig().apply {
            jdbcUrl = config.postgresUrl
            username = config.postgresUser
            password = config.postgresPassword
            driverClassName = "org.postgresql.Driver"
            maximumPoolSize = config.maxPoolSize.coerceAtLeast(2)
            isAutoCommit = false
            transactionIsolation = "TRANSACTION_REPEATABLE_READ"
        }
        return HikariDataSource(hc)
    }
}

internal fun isPostgresDatabase(db: Database): Boolean =
    db.vendor.equals("postgresql", ignoreCase = true) ||
        db.dialect.name.contains("postgres", ignoreCase = true)

/**
 * Executes [block] inside a top-level serialized transaction suitable for race-free
 * first-user-admin bootstrap and single-use invite consumption.
 *
 * - On PostgreSQL: opens a `TRANSACTION_READ_COMMITTED` transaction and acquires
 *   `pg_advisory_xact_lock(POSTGRES_BOOTSTRAP_ADVISORY_LOCK_KEY)` as the very first
 *   statement so subsequent queries inside [block] see commits made by the prior lock holder.
 * - On SQLite: upserts the single row in [BootstrapLockTable] as the very first statement
 *   to upgrade the connection immediately to a RESERVED write lock, serializing callers both
 *   in-process (via the single-writer Hikari pool) and across processes (via `busy_timeout`).
 *
 * Do not call inside an existing PostgreSQL transaction with isolation stricter than
 * `TRANSACTION_READ_COMMITTED`.
 */
fun <T> withBootstrapLock(db: Database, block: Transaction.() -> T): T {
    if (isPostgresDatabase(db)) {
        val currentTx = TransactionManager.currentOrNull()
        if (currentTx != null &&
            currentTx.db === db &&
            currentTx.transactionIsolation > Connection.TRANSACTION_READ_COMMITTED
        ) {
            throw IllegalStateException(
                "withBootstrapLock must be called outside a REPEATABLE_READ/SERIALIZABLE " +
                    "PostgreSQL transaction so post-lock reads observe committed rows.",
            )
        }
        return transaction(
            db = db,
            transactionIsolation = Connection.TRANSACTION_READ_COMMITTED,
        ) {
            exec(POSTGRES_BOOTSTRAP_ADVISORY_LOCK_SQL)
            block()
        }
    }

    return transaction(db = db) {
        val conn = connection.connection as Connection
        conn.prepareStatement(
            "INSERT INTO bootstrap_lock (id, updated_at) VALUES (?, ?) " +
                "ON CONFLICT (id) DO UPDATE SET updated_at = excluded.updated_at",
        ).use { ps ->
            ps.setInt(1, BOOTSTRAP_LOCK_ROW_ID)
            ps.setLong(2, System.currentTimeMillis())
            ps.executeUpdate()
        }
        block()
    }
}
