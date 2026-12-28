package com.onlinereader.api

import com.onlinereader.crawler.SafeHttpClient
import com.onlinereader.db.DatabaseConfig
import com.onlinereader.db.DbType
import com.onlinereader.db.SecretCipher
import java.net.URI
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
    val l2CacheMaxTotalBytes: Long = 2L * 1024 * 1024 * 1024,
    val l2CacheEvictIntervalMinutes: Long = 30L,
    val searchMaxConcurrency: Int = 24,
    val searchPerSourceTimeoutMs: Long = 2_500L,
    val searchDefaultLimit: Int = 30,
    val searchDefaultBudgetMs: Long = 8_000L,
    val searchCacheTtlSeconds: Long = 300L,
    val searchMaxActivePerUser: Int = 2,
    val authRegisterRateLimitPerMin: Int = 20,
    val authLoginRateLimitPerMin: Int = 30,
    val authLoginUserRateLimitPerMin: Int = 15,
    val prefetchAhead: Int = 2,
    val prefetchMaxConcurrency: Int = 2,
    /**
     * Maximum concurrent chapter fetches for whole-book offline cache jobs (clamped 1..4).
     * Defaults to 1 (strict serial per host) to avoid aggressive site rate-limiting.
     */
    val cacheJobMaxConcurrency: Int = 1,
    /**
     * Minimum interval in milliseconds between chapter fetches inside offline cache jobs
     * (clamped 0..10_000). Applied without slowing down multi-host search fanout.
     */
    val cacheJobMinIntervalMs: Long = 500L,
    val maxImportPayloadBytes: Int = 5 * 1024 * 1024,
    val sourceStateEncKey: String? = null,
    val webviewCdpUrl: String? = null,
    val webviewMaxConcurrentTabs: Int = 2,
    val sourceHealthEvictMaxIdleMinutes: Long = 24L * 60L,
    /**
     * Explicit opt-in for RFC 2544 (`198.18.0.0/15`) and RFC 5180 (`2001:2::/48`) Fake-IP/benchmark
     * pools used by local TUN proxies (e.g. Clash/Mihomo/Sing-box). Keep false on public servers.
     */
    val ssrfAllowFakeIp: Boolean = false,
    /**
     * Optional explicit outbound HTTP proxy (`http://host:port`, optional Basic auth userinfo).
     * Target URLs still undergo SSRF syntax and IP-literal checks on every redirect hop.
     */
    val outboundProxyUrl: String? = null,
    /**
     * Periodically sync enabled subscriptions whose `syncIntervalMinutes` (>= 15m) has elapsed.
     */
    val autoSyncEnabled: Boolean = true,
    /**
     * How often the background subscription sync scheduler checks for due subscriptions (1..1440 min).
     */
    val autoSyncCheckMinutes: Long = 5L,
    /**
     * Periodically probe enabled PUBLIC book sources and auto-disable consistently failing ones.
     * Defaults to false so deployments do not unexpectedly crawl until opted in.
     */
    val autoProbeEnabled: Boolean = false,
    /**
     * Interval between automatic PUBLIC book-source probe runs (1..168 hours).
     */
    val autoProbeIntervalHours: Int = 12,
    /**
     * Consecutive non-OK probe results required before auto-disabling an enabled source (1..10).
     */
    val autoProbeFailureThreshold: Int = 3,
    /**
     * Default search keyword used during automatic (and fallback manual) source probes (max 32 chars).
     */
    val autoProbeKeyword: String = DEFAULT_AUTO_PROBE_KEYWORD,
    /**
     * MUST remain false in production. Only tests constructing AppConfig directly may opt into
     * loopback fixtures via an injected SafeHttpClient/HttpFetcher.
     */
    val allowPrivateHosts: Boolean = false,
) {
    init {
        require(!isWeakOrPlaceholderSecret(authSecret)) {
            "AUTH_SECRET must be at least $MIN_AUTH_SECRET_LENGTH characters and must not be a placeholder value."
        }
        val encKey = sourceStateEncKey?.trim().orEmpty()
        if (encKey.isNotEmpty()) {
            SecretCipher.fromEncodedKey(encKey, authSecret = authSecret)
        }
        val cdp = webviewCdpUrl?.trim().orEmpty()
        if (cdp.isNotEmpty()) {
            val uri = runCatching { URI(cdp) }.getOrNull()
                ?: throw IllegalArgumentException("Invalid WEBVIEW_CDP_URL: $cdp")
            val scheme = uri.scheme?.lowercase()
            require((scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()) {
                "WEBVIEW_CDP_URL must be an http/https URL with a host."
            }
        }
        val proxy = outboundProxyUrl?.trim().orEmpty()
        if (proxy.isNotEmpty()) {
            SafeHttpClient.parseOutboundProxy(proxy)
        }
    }

    companion object {
        const val MIN_AUTH_SECRET_LENGTH: Int = 32
        const val DEFAULT_AUTO_PROBE_KEYWORD: String = "星"

        private val KNOWN_PLACEHOLDER_EXACT = setOf(
            "secret",
            "password",
            "changeme",
            "todo",
            "change-me-please",
            "change-me-to-a-long-random-secret-in-production",
            "replace-with-a-random-32-char-secret",
            "replace-with-a-random-secret",
        )

        private val KNOWN_PLACEHOLDER_PREFIXES = listOf(
            "change-me",
            "changeme",
            "change_me",
            "replace-with",
            "replace_with",
            "your-secret",
            "your_secret",
            "example-secret",
            "example_secret",
            "default-secret",
            "default_secret",
            "placeholder",
            "dev-secret",
            "dev_secret",
            "secret-key",
            "secret_key",
            "<",
        )

        fun isPlaceholderSecret(secret: String): Boolean {
            val lower = secret.trim().lowercase()
            if (lower in KNOWN_PLACEHOLDER_EXACT) return true
            if (KNOWN_PLACEHOLDER_PREFIXES.any { lower.startsWith(it) }) return true
            return false
        }

        fun isWeakOrPlaceholderSecret(secret: String): Boolean {
            val trimmed = secret.trim()
            if (trimmed.length < MIN_AUTH_SECRET_LENGTH) return true
            if (isPlaceholderSecret(trimmed)) return true
            if (trimmed.toSet().size < 6) return true
            return false
        }

        private fun resolveAuthSecret(env: Map<String, String>): String {
            val configuredSecret = env["AUTH_SECRET"]?.trim().orEmpty()
            val allowDevEphemeral = env["ALLOW_DEV_EPHEMERAL_SECRET"]
                ?.trim()
                ?.equals("true", ignoreCase = true) == true

            if (configuredSecret.isEmpty()) {
                if (allowDevEphemeral) {
                    val randomBytes = ByteArray(32)
                    SecureRandom().nextBytes(randomBytes)
                    return Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes)
                }
                throw IllegalStateException(
                    "AUTH_SECRET is required and must be at least $MIN_AUTH_SECRET_LENGTH random characters " +
                        "(or set ALLOW_DEV_EPHEMERAL_SECRET=true for local development).",
                )
            }

            if (isPlaceholderSecret(configuredSecret)) {
                throw IllegalStateException(
                    "AUTH_SECRET must not use a known placeholder value; generate >= $MIN_AUTH_SECRET_LENGTH random characters.",
                )
            }
            if (configuredSecret.length < MIN_AUTH_SECRET_LENGTH) {
                throw IllegalStateException(
                    "AUTH_SECRET must be at least $MIN_AUTH_SECRET_LENGTH characters long (got ${configuredSecret.length}).",
                )
            }
            if (configuredSecret.toSet().size < 6) {
                throw IllegalStateException(
                    "AUTH_SECRET has insufficient character variety; generate >= $MIN_AUTH_SECRET_LENGTH random characters.",
                )
            }
            return configuredSecret
        }

        fun fromEnv(env: Map<String, String> = System.getenv()): AppConfig {
            val dataDir = Path.of(env["DATA_DIR"]?.takeIf { it.isNotBlank() } ?: "data")
            val dbType = when (env["DB_TYPE"]?.lowercase()) {
                "postgres", "postgresql" -> DbType.POSTGRES
                else -> DbType.SQLITE
            }
            val sqlitePath = env["SQLITE_PATH"]?.takeIf { it.isNotBlank() }
                ?: dataDir.resolve("online-reader.db").toString()

            val secret = resolveAuthSecret(env)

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
                l2CacheMaxTotalBytes = env["L2_CACHE_MAX_TOTAL_BYTES"]?.toLongOrNull()?.coerceAtLeast(1024L * 1024L)
                    ?: (2L * 1024 * 1024 * 1024),
                l2CacheEvictIntervalMinutes = env["L2_CACHE_EVICT_INTERVAL_MINUTES"]?.toLongOrNull()?.coerceAtLeast(1L)
                    ?: 30L,
                searchMaxConcurrency = env["SEARCH_MAX_CONCURRENCY"]?.toIntOrNull()?.coerceIn(1, 32) ?: 24,
                searchPerSourceTimeoutMs = (env["SEARCH_PER_SOURCE_TIMEOUT_MS"] ?: env["SEARCH_SOURCE_TIMEOUT_MS"])
                    ?.toLongOrNull()
                    ?.coerceIn(500L, 15_000L)
                    ?: 2_500L,
                searchDefaultLimit = env["SEARCH_DEFAULT_LIMIT"]?.toIntOrNull()?.coerceIn(1, 200) ?: 30,
                searchDefaultBudgetMs = env["SEARCH_DEFAULT_BUDGET_MS"]?.toLongOrNull()?.coerceIn(1_000L, 60_000L)
                    ?: 8_000L,
                searchCacheTtlSeconds = env["SEARCH_CACHE_TTL_SECONDS"]?.toLongOrNull()?.coerceIn(0L, 3_600L)
                    ?: 300L,
                searchMaxActivePerUser = env["SEARCH_MAX_ACTIVE_PER_USER"]?.toIntOrNull()?.coerceIn(1, 16) ?: 2,
                authRegisterRateLimitPerMin = env["AUTH_REGISTER_RATE_LIMIT_PER_MIN"]?.toIntOrNull()?.coerceIn(1, 1000)
                    ?: 20,
                authLoginRateLimitPerMin = env["AUTH_LOGIN_RATE_LIMIT_PER_MIN"]?.toIntOrNull()?.coerceIn(1, 1000)
                    ?: 30,
                authLoginUserRateLimitPerMin = env["AUTH_LOGIN_USER_RATE_LIMIT_PER_MIN"]?.toIntOrNull()?.coerceIn(1, 1000)
                    ?: 15,
                prefetchAhead = env["PREFETCH_AHEAD"]?.toIntOrNull()?.coerceIn(0, 10) ?: 2,
                prefetchMaxConcurrency = env["PREFETCH_MAX_CONCURRENCY"]?.toIntOrNull()?.coerceIn(1, 8) ?: 2,
                cacheJobMaxConcurrency = env["CACHE_JOB_MAX_CONCURRENCY"]
                    ?.trim()
                    ?.toIntOrNull()
                    ?.coerceIn(1, 4)
                    ?: 1,
                cacheJobMinIntervalMs = env["CACHE_JOB_MIN_INTERVAL_MS"]
                    ?.trim()
                    ?.toLongOrNull()
                    ?.coerceIn(0L, 10_000L)
                    ?: 500L,
                sourceStateEncKey = env[SecretCipher.ENV_VAR_NAME]?.trim()?.takeIf { it.isNotEmpty() },
                webviewCdpUrl = env["WEBVIEW_CDP_URL"]?.trim()?.takeIf { it.isNotEmpty() },
                webviewMaxConcurrentTabs = env["WEBVIEW_MAX_CONCURRENT_TABS"]?.toIntOrNull()?.coerceIn(1, 16) ?: 2,
                sourceHealthEvictMaxIdleMinutes = env["SOURCE_HEALTH_EVICT_MAX_IDLE_MINUTES"]
                    ?.toLongOrNull()
                    ?.coerceAtLeast(1L)
                    ?: (24L * 60L),
                ssrfAllowFakeIp = env["SSRF_ALLOW_FAKE_IP"]
                    ?.trim()
                    ?.equals("true", ignoreCase = true) == true,
                outboundProxyUrl = env["OUTBOUND_PROXY_URL"]?.trim()?.takeIf { it.isNotEmpty() },
                autoSyncEnabled = env["AUTO_SUBSCRIPTION_SYNC_ENABLED"]?.trim()?.lowercase() != "false",
                autoSyncCheckMinutes = env["AUTO_SUBSCRIPTION_SYNC_CHECK_MINUTES"]
                    ?.trim()
                    ?.toLongOrNull()
                    ?.coerceIn(1L, 1440L)
                    ?: 5L,
                autoProbeEnabled = env["AUTO_PROBE_ENABLED"]
                    ?.trim()
                    ?.equals("true", ignoreCase = true) == true,
                autoProbeIntervalHours = env["AUTO_PROBE_INTERVAL_HOURS"]
                    ?.trim()
                    ?.toIntOrNull()
                    ?.coerceIn(1, 168)
                    ?: 12,
                autoProbeFailureThreshold = env["AUTO_PROBE_FAILURE_THRESHOLD"]
                    ?.trim()
                    ?.toIntOrNull()
                    ?.coerceIn(1, 10)
                    ?: 3,
                autoProbeKeyword = env["AUTO_PROBE_KEYWORD"]
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?.take(32)
                    ?: DEFAULT_AUTO_PROBE_KEYWORD,
                // Always enforce SSRF protection in production configuration.
                allowPrivateHosts = false,
            )
        }
    }
}
