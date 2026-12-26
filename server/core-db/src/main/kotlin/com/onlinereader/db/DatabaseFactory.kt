package com.onlinereader.db

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.io.Closeable
import java.nio.file.Files
import java.nio.file.Path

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

        return DatabaseHandle(db, hikari, config.type)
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
