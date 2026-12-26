package com.onlinereader.api

import com.onlinereader.db.DatabaseConfig
import com.onlinereader.db.DbType
import java.nio.file.Path
import java.security.SecureRandom
import java.util.Base64

data class AppConfig(
    val host: String = "0.0.0.0",
    val port: Int = 8080,
    val database: DatabaseConfig = DatabaseConfig(),
    val dataDir: Path = Path.of("data"),
    val staticWebDir: Path? = null,
    val authSecret: String,
    val tokenTtlSeconds: Long = 7L * 24 * 3600,
    val requireInviteCode: Boolean = true,
    val maxUploadBytes: Long = 50L * 1024 * 1024,
    val maxCoverBytes: Long = 5L * 1024 * 1024,
    val defaultUserQuotaBytes: Long = 200L * 1024 * 1024,
    val corsAllowedOrigins: List<String> = listOf("http://localhost:5173", "http://127.0.0.1:5173"),
    val l1CacheMaxEntries: Long = 2_000L,
    val l2CacheTtlHours: Long = 24L * 7,
    val l2CacheMaxEntryBytes: Int = 2 * 1024 * 1024,
    val searchMaxConcurrency: Int = 8,
    val searchPerSourceTimeoutMs: Long = 6_000L,
    val prefetchAhead: Int = 2,
    val prefetchMaxConcurrency: Int = 2,
    val maxImportPayloadBytes: Int = 5 * 1024 * 1024,
    /**
     * MUST remain false in production. Only tests constructing AppConfig directly may opt into
     * loopback fixtures via an injected SafeHttpClient/HttpFetcher.
     */
    val allowPrivateHosts: Boolean = false,
) {
    companion object {
        fun fromEnv(env: Map<String, String> = System.getenv()): AppConfig {
            val dataDir = Path.of(env["DATA_DIR"]?.takeIf { it.isNotBlank() } ?: "data")
            val dbType = when (env["DB_TYPE"]?.lowercase()) {
                "postgres", "postgresql" -> DbType.POSTGRES
                else -> DbType.SQLITE
            }
            val sqlitePath = env["SQLITE_PATH"]?.takeIf { it.isNotBlank() }
                ?: dataDir.resolve("online-reader.db").toString()

            val configuredSecret = env["AUTH_SECRET"]?.trim().orEmpty()
            val secret = if (configuredSecret.length >= 16) {
                configuredSecret
            } else {
                val randomBytes = ByteArray(32)
                SecureRandom().nextBytes(randomBytes)
                Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes)
            }

            val staticDir = env["STATIC_WEB_DIR"]?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
            val origins = env["CORS_ALLOWED_ORIGINS"]
                ?.split(",")
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?: listOf("http://localhost:5173", "http://127.0.0.1:5173")

            return AppConfig(
                host = env["HOST"]?.takeIf { it.isNotBlank() } ?: "0.0.0.0",
                port = env["PORT"]?.toIntOrNull() ?: 8080,
                database = DatabaseConfig(
                    type = dbType,
                    sqlitePath = sqlitePath,
                    postgresUrl = env["POSTGRES_URL"] ?: "jdbc:postgresql://localhost:5432/online_reader",
                    postgresUser = env["POSTGRES_USER"] ?: "reader",
                    postgresPassword = env["POSTGRES_PASSWORD"] ?: "",
                ),
                dataDir = dataDir,
                staticWebDir = staticDir,
                authSecret = secret,
                tokenTtlSeconds = env["TOKEN_TTL_SECONDS"]?.toLongOrNull() ?: (7L * 24 * 3600),
                requireInviteCode = env["REQUIRE_INVITE_CODE"]?.lowercase() != "false",
                maxUploadBytes = env["MAX_UPLOAD_BYTES"]?.toLongOrNull()?.coerceAtLeast(1L) ?: (50L * 1024 * 1024),
                defaultUserQuotaBytes = env["DEFAULT_USER_QUOTA_BYTES"]?.toLongOrNull()?.coerceAtLeast(1L)
                    ?: (200L * 1024 * 1024),
                corsAllowedOrigins = origins,
                l1CacheMaxEntries = env["L1_CACHE_MAX_ENTRIES"]?.toLongOrNull()?.coerceAtLeast(0L) ?: 2_000L,
                l2CacheTtlHours = env["L2_CACHE_TTL_HOURS"]?.toLongOrNull()?.coerceAtLeast(1L) ?: (24L * 7),
                searchMaxConcurrency = env["SEARCH_MAX_CONCURRENCY"]?.toIntOrNull()?.coerceIn(1, 32) ?: 8,
                searchPerSourceTimeoutMs = env["SEARCH_SOURCE_TIMEOUT_MS"]?.toLongOrNull()?.coerceIn(500L, 30_000L)
                    ?: 6_000L,
                prefetchAhead = env["PREFETCH_AHEAD"]?.toIntOrNull()?.coerceIn(0, 10) ?: 2,
                prefetchMaxConcurrency = env["PREFETCH_MAX_CONCURRENCY"]?.toIntOrNull()?.coerceIn(1, 8) ?: 2,
                // Always enforce SSRF protection in production configuration.
                allowPrivateHosts = false,
            )
        }
    }
}
