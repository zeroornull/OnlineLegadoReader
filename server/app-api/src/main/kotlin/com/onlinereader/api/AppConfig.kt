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
    val corsAllowedOrigins: List<String> = listOf("http://localhost:5173", "http://127.0.0.1:5173"),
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
                maxUploadBytes = env["MAX_UPLOAD_BYTES"]?.toLongOrNull() ?: (50L * 1024 * 1024),
                corsAllowedOrigins = origins,
            )
        }
    }
}
