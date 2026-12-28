package com.onlinereader.api

import com.github.benmanes.caffeine.cache.Cache
import com.github.benmanes.caffeine.cache.Caffeine
import com.onlinereader.cache.BookCacheJobRunner
import com.onlinereader.cache.CachedChapter
import com.onlinereader.cache.CachedToc
import com.onlinereader.cache.ChapterPrefetcher
import com.onlinereader.cache.FileL2ChapterStore
import com.onlinereader.cache.SearchResultCache
import com.onlinereader.cache.TwoTierChapterCache
import com.onlinereader.crawler.BookUpdateScheduler
import com.onlinereader.crawler.ChapterFallbackResolver
import com.onlinereader.crawler.FullPoolProbeRunner
import com.onlinereader.crawler.HostRateLimiter
import com.onlinereader.crawler.SafeHttpClient
import com.onlinereader.crawler.SearchFanoutScheduler
import com.onlinereader.crawler.SingleFlight
import com.onlinereader.crawler.SourceCircuitBreaker
import com.onlinereader.crawler.SourceFallbackSelector
import com.onlinereader.crawler.SourceHealthTracker
import com.onlinereader.crawler.SourceProbeScheduler
import com.onlinereader.crawler.SsrfGuard
import com.onlinereader.crawler.SubscriptionSyncScheduler
import com.onlinereader.db.ApiKeyRepository
import com.onlinereader.db.BookSourcesTable
import com.onlinereader.db.DatabaseFactory
import com.onlinereader.db.DatabaseHandle
import com.onlinereader.db.MaintenanceRepository
import com.onlinereader.db.ReadingStatsRepository
import com.onlinereader.db.SecretCipher
import com.onlinereader.db.SourceProbeRepository
import com.onlinereader.db.UserHighlightRepository
import com.onlinereader.db.UserSourceStateRepository
import com.onlinereader.localbook.EpubArchiveWriter
import com.onlinereader.localbook.EpubMetadataExtractor
import com.onlinereader.localbook.EpubValidator
import com.onlinereader.localbook.LocalBookStorage
import com.onlinereader.localbook.TxtArchiveWriter
import com.onlinereader.localbook.TxtBookIndexService
import com.onlinereader.source.debug.BookSourceDebugger
import com.onlinereader.source.http.CdpWebViewFetcher
import com.onlinereader.source.http.HttpFetcher
import com.onlinereader.source.http.InMemoryUserCookieStore
import com.onlinereader.source.http.InMemoryUserVariableStore
import com.onlinereader.source.http.UserSourceContext
import com.onlinereader.source.http.WebViewFetcher
import com.onlinereader.source.runner.BookSourceRunner
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.slf4j.LoggerFactory
import java.io.Closeable
import java.time.Duration
import java.util.Objects
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Lightweight bounded fixed-window rate limiter backed by Caffeine so auth abuse cannot grow heap unboundedly.
 */
class FixedWindowRateLimiter(
    private val maxRequests: Int,
    private val windowMs: Long = 60_000L,
    maxKeys: Long = 20_000L,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private class Bucket(var windowStartMs: Long, var count: Int)

    private val buckets: Cache<String, Bucket> = Caffeine.newBuilder()
        .maximumSize(maxKeys)
        .expireAfterAccess(Duration.ofMillis((windowMs * 2L).coerceAtLeast(60_000L)))
        .build()

    fun tryAcquire(key: String): Boolean {
        val now = clockMs()
        val bucket = buckets.get(key) { Bucket(now, 0) }
        synchronized(bucket) {
            if (now - bucket.windowStartMs >= windowMs) {
                bucket.windowStartMs = now
                bucket.count = 0
            }
            if (bucket.count >= maxRequests) {
                return false
            }
            bucket.count++
            return true
        }
    }
}

/**
 * Shared production service graph wired once per Ktor application instance and closed cleanly on shutdown.
 *
 * Security invariants:
 * - Production [SafeHttpClient] defaults to `allowPrivateHosts = false`.
 * - [SearchFanoutScheduler] runs with `rateLimiter = null` because [CrawlerHttpFetcher] acquires
 *   per-host permits around every outbound request (preventing nested permit deadlocks).
 * - [UserSourceContext] is created fresh per `(userId, sourceId)` call via [newUserSourceContext].
 */
class AppServices(
    val config: AppConfig,
    httpClientOverride: SafeHttpClient? = null,
    httpFetcherOverride: HttpFetcher? = null,
    rateLimiterOverride: HostRateLimiter? = null,
    sourceHealthTrackerOverride: SourceHealthTracker? = null,
    bookSourceRunnerOverride: BookSourceRunner? = null,
    webViewFetcherOverride: WebViewFetcher? = null,
) : Closeable {

    val dbHandle: DatabaseHandle = DatabaseFactory.init(config.database)

    val secretCipher: SecretCipher? = config.sourceStateEncKey
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.let { SecretCipher.fromEncodedKey(it, authSecret = config.authSecret) }

    val userSourceStateRepo: UserSourceStateRepository = UserSourceStateRepository(
        database = dbHandle.database,
        cipher = secretCipher,
    )

    val apiKeyRepo: ApiKeyRepository = ApiKeyRepository(
        database = dbHandle.database,
    )

    val userHighlightRepo: UserHighlightRepository = UserHighlightRepository(
        database = dbHandle.database,
    )

    val readingStatsRepo: ReadingStatsRepository = ReadingStatsRepository(
        database = dbHandle.database,
    )

    val maintenanceRepo: MaintenanceRepository = MaintenanceRepository(
        database = dbHandle.database,
    )

    val sourceProbeRepo: SourceProbeRepository = SourceProbeRepository(
        database = dbHandle.database,
    )

    val lastProbeAt: AtomicReference<Long?> = AtomicReference(null)
    val lastSyncTickAt: AtomicReference<Long?> = AtomicReference(null)

    private val logger = LoggerFactory.getLogger(AppServices::class.java)

    val authService: AuthService = AuthService(
        db = dbHandle.database,
        secret = config.authSecret,
        tokenTtlSeconds = config.tokenTtlSeconds,
        requireInviteCode = config.requireInviteCode,
        defaultQuotaBytes = config.defaultUserQuotaBytes,
        apiKeyRepo = apiKeyRepo,
    )

    val registerRateLimiter: FixedWindowRateLimiter = FixedWindowRateLimiter(
        maxRequests = config.authRegisterRateLimitPerMin,
    )
    val loginIpRateLimiter: FixedWindowRateLimiter = FixedWindowRateLimiter(
        maxRequests = config.authLoginRateLimitPerMin,
    )
    val loginUserRateLimiter: FixedWindowRateLimiter = FixedWindowRateLimiter(
        maxRequests = config.authLoginUserRateLimitPerMin,
    )
    val apiKeyCreateRateLimiter: FixedWindowRateLimiter = FixedWindowRateLimiter(
        maxRequests = 30,
    )
    val subscriptionCreateRateLimiter: FixedWindowRateLimiter = FixedWindowRateLimiter(
        maxRequests = 30,
    )
    val subscriptionSyncRateLimiter: FixedWindowRateLimiter = FixedWindowRateLimiter(
        maxRequests = 10,
    )
    val readingHeartbeatRateLimiter: FixedWindowRateLimiter = FixedWindowRateLimiter(
        maxRequests = 60,
    )

    private val activeSearchesByUser = ConcurrentHashMap<Long, AtomicInteger>()
    private val lastHealthPersistBySource = ConcurrentHashMap<Long, Long>()
    private val lastHealthStreakBySource = ConcurrentHashMap<Long, Int>()
    private val sourceStateMutexes = Array(SOURCE_STATE_LOCK_STRIPES) { Mutex() }
    private val lastUserBookCheckMs: Cache<String, Long> = Caffeine.newBuilder()
        .maximumSize(20_000L)
        .expireAfterWrite(Duration.ofMillis(BOOK_UPDATE_COOLDOWN_MS))
        .build()

    suspend fun <T> withSourceStateLock(userId: Long, sourceId: Long, block: suspend () -> T): T {
        val stripe = Math.floorMod(Objects.hash(userId, sourceId), sourceStateMutexes.size)
        return sourceStateMutexes[stripe].withLock { block() }
    }

    fun isBookCheckOnCooldown(userId: Long, bookId: Long, nowMs: Long = System.currentTimeMillis()): Boolean {
        val last = lastUserBookCheckMs.getIfPresent("$userId:$bookId") ?: return false
        return nowMs - last < BOOK_UPDATE_COOLDOWN_MS
    }

    fun recordBookCheck(userId: Long, bookId: Long, nowMs: Long = System.currentTimeMillis()) {
        lastUserBookCheckMs.put("$userId:$bookId", nowMs)
    }

    fun tryAcquireSearchSlot(userId: Long): Boolean {
        val counter = activeSearchesByUser.computeIfAbsent(userId) { AtomicInteger(0) }
        while (true) {
            val current = counter.get()
            if (current >= config.searchMaxActivePerUser) {
                return false
            }
            if (counter.compareAndSet(current, current + 1)) {
                return true
            }
        }
    }

    fun releaseSearchSlot(userId: Long) {
        val counter = activeSearchesByUser[userId] ?: return
        val remaining = counter.decrementAndGet()
        if (remaining <= 0) {
            activeSearchesByUser.remove(userId, counter)
        }
    }

    fun shouldPersistSourceHealth(sourceId: Long, failStreak: Int, nowMs: Long = System.currentTimeMillis()): Boolean {
        val prevStreak = lastHealthStreakBySource.put(sourceId, failStreak)
        val prevTs = lastHealthPersistBySource[sourceId] ?: 0L
        val recoveredFromFailure = prevStreak != null && prevStreak > 0 && failStreak == 0
        val crossedThreshold = (prevStreak ?: 0) < 5 && failStreak >= 5
        val elapsed = nowMs - prevTs
        if (recoveredFromFailure || crossedThreshold || elapsed >= HEALTH_PERSIST_DEBOUNCE_MS) {
            lastHealthPersistBySource[sourceId] = nowMs
            return true
        }
        return false
    }

    fun clearSourceHealthPersistState(sourceId: Long) {
        lastHealthPersistBySource.remove(sourceId)
        lastHealthStreakBySource.remove(sourceId)
    }

    suspend fun persistSourceHealthIfNeeded(sourceId: Long) {
        val snap = sourceHealthTracker.snapshot(sourceId.toString())
        val now = System.currentTimeMillis()
        if (!shouldPersistSourceHealth(sourceId, snap.failStreak, now)) {
            return
        }
        dbQuery(dbHandle.database) {
            BookSourcesTable.update({ BookSourcesTable.id eq sourceId }) {
                it[healthScore] = snap.healthScore
                if (snap.successCount > 0L) {
                    it[avgLatencyMs] = snap.avgLatencyMs.toInt().coerceAtLeast(0)
                }
                it[failStreak] = snap.failStreak
                it[updatedAt] = now
            }
        }
    }

    val bookStorage: LocalBookStorage = LocalBookStorage(config.dataDir.resolve("uploads"))
    val txtBookIndexService: TxtBookIndexService = TxtBookIndexService(bookStorage)
    val epubValidator: EpubValidator = EpubValidator(maxFileBytes = config.maxUploadBytes)
    val epubMetadataExtractor: EpubMetadataExtractor = EpubMetadataExtractor(
        validator = epubValidator,
        maxCoverBytes = config.maxCoverBytes,
    )
    val epubArchiveWriter: EpubArchiveWriter = EpubArchiveWriter(
        maxFileBytes = config.maxUploadBytes,
        maxCoverBytes = config.maxCoverBytes,
    )
    val txtArchiveWriter: TxtArchiveWriter = TxtArchiveWriter(
        maxFileBytes = config.maxUploadBytes,
    )

    private val ownsHttpClient: Boolean = httpClientOverride == null
    val httpClient: SafeHttpClient = httpClientOverride ?: SafeHttpClient(
        allowPrivateHosts = config.allowPrivateHosts,
        allowBenchmarkFakeIp = config.ssrfAllowFakeIp,
        outboundProxyUrl = config.outboundProxyUrl,
    )

    val rateLimiter: HostRateLimiter = rateLimiterOverride ?: HostRateLimiter(
        maxGlobalConcurrency = maxOf(32, config.searchMaxConcurrency + 8),
    )

    val httpFetcher: HttpFetcher = httpFetcherOverride ?: CrawlerHttpFetcher(
        httpClient = httpClient,
        rateLimiter = rateLimiter,
    )

    val sourceHealthTracker: SourceHealthTracker = sourceHealthTrackerOverride ?: SourceHealthTracker(
        circuitBreaker = SourceCircuitBreaker(),
    )

    // rateLimiter is intentionally null here because CrawlerHttpFetcher enforces per-host permits
    // on every outbound HTTP call (search, TOC pagination, content pagination, and JS ajax).
    val searchScheduler: SearchFanoutScheduler = SearchFanoutScheduler(
        healthTracker = sourceHealthTracker,
        rateLimiter = null,
        maxConcurrency = config.searchMaxConcurrency,
        perSourceTimeoutMs = config.searchPerSourceTimeoutMs,
    )

    val bookUpdateScheduler: BookUpdateScheduler = BookUpdateScheduler(
        healthTracker = sourceHealthTracker,
        rateLimiter = null,
        maxConcurrency = config.searchMaxConcurrency.coerceAtMost(4),
        perBookTimeoutMs = config.searchPerSourceTimeoutMs,
    )

    val sourceFallbackSelector: SourceFallbackSelector = SourceFallbackSelector(
        healthTracker = sourceHealthTracker,
    )

    val chapterFallbackResolver: ChapterFallbackResolver = ChapterFallbackResolver(
        healthTracker = sourceHealthTracker,
        maxFallbackSources = 3,
        perSourceTimeoutMs = 3_500L,
        totalTimeoutMs = 8_000L,
    )

    val sourceProbeScheduler: SourceProbeScheduler = SourceProbeScheduler(
        healthTracker = sourceHealthTracker,
        maxConcurrency = 8,
        perSourceTimeoutMs = 4_000L,
    )

    val searchResultCache: SearchResultCache<SearchResultDto> = SearchResultCache(
        maxEntries = SearchResultCache.DEFAULT_MAX_ENTRIES,
        ttl = Duration.ofSeconds(config.searchCacheTtlSeconds.coerceAtLeast(1L)),
    )

    val fullPoolProbeRunner: FullPoolProbeRunner = FullPoolProbeRunner()

    val bookCacheJobRunner: BookCacheJobRunner = BookCacheJobRunner()

    /**
     * Invalidates cached search batches affected by mutations in [scope].
     * PUBLIC changes clear all entries because mixed user-scoped entries also include PUBLIC sources.
     */
    fun invalidateSearchCachesForScope(scope: String, ownerId: Long?) {
        when (scope.trim().uppercase()) {
            "PUBLIC" -> searchResultCache.invalidateAll()
            "PRIVATE" -> {
                if (ownerId != null) {
                    searchResultCache.invalidateUser(ownerId)
                } else {
                    searchResultCache.invalidateAll()
                }
            }
            else -> searchResultCache.invalidateAll()
        }
    }

    val subscriptionSyncScheduler: SubscriptionSyncScheduler = SubscriptionSyncScheduler(
        dueLoader = {
            val now = System.currentTimeMillis()
            lastSyncTickAt.set(now)
            sourceProbeRepo.listDueSubscriptions(
                nowMs = now,
                minIntervalMinutes = SourceProbeRepository.DEFAULT_MIN_SYNC_INTERVAL_MINUTES,
                limit = SubscriptionSyncScheduler.DEFAULT_MAX_BATCH_SIZE,
            ).map { it.id.toString() }
        },
        syncOne = { idStr ->
            val id = idStr.toLongOrNull() ?: return@SubscriptionSyncScheduler
            performSubscriptionSyncUnlocked(
                subscriptionId = id,
                callerIsAdmin = false,
            )
        },
        maxConcurrency = 2,
        onError = { subscriptionId, err ->
            logger.warn(
                "Scheduled subscription sync failed (subscriptionId={}): {}",
                subscriptionId ?: "loader",
                err.javaClass.simpleName,
            )
        },
    )

    val webViewFetcher: WebViewFetcher? = webViewFetcherOverride
        ?: config.webviewCdpUrl
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { endpoint ->
                CdpWebViewFetcher(
                    cdpEndpoint = endpoint,
                    urlValidator = { url ->
                        SsrfGuard.validateUrl(
                            url,
                            allowPrivateHosts = false,
                            allowBenchmarkFakeIp = config.ssrfAllowFakeIp,
                        )
                    },
                    addressValidator = { host, addrs ->
                        SsrfGuard.validateAddresses(
                            host,
                            addrs,
                            allowBenchmarkFakeIp = config.ssrfAllowFakeIp,
                        )
                    },
                    maxConcurrentTabs = config.webviewMaxConcurrentTabs,
                )
            }

    val bookSourceDebugger: BookSourceDebugger = BookSourceDebugger()

    val chapterSingleFlight: SingleFlight<String, CachedChapter> = SingleFlight()
    val tocSingleFlight: SingleFlight<String, CachedToc> = SingleFlight()

    val l2ChapterStore: FileL2ChapterStore = FileL2ChapterStore(
        rootDir = config.dataDir.resolve("cache").resolve("chapters"),
        maxEntryBytes = config.l2CacheMaxEntryBytes,
    )

    val chapterCache: TwoTierChapterCache = TwoTierChapterCache(
        l2 = l2ChapterStore,
        maxL1Entries = config.l1CacheMaxEntries,
        l2Ttl = Duration.ofHours(config.l2CacheTtlHours),
    )

    val chapterPrefetcher: ChapterPrefetcher = ChapterPrefetcher(
        cache = chapterCache,
        singleFlight = chapterSingleFlight,
        maxConcurrency = config.prefetchMaxConcurrency,
        prefetchAhead = config.prefetchAhead,
    )

    private val maintenanceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val cacheEvictionJob: Job = maintenanceScope.launch {
        val intervalMs = Duration.ofMinutes(config.l2CacheEvictIntervalMinutes.coerceAtLeast(1L)).toMillis()
        while (isActive) {
            delay(intervalMs)
            try {
                runCacheMaintenanceNow()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // best-effort periodic L2 eviction
            }
        }
    }

    fun runCacheMaintenanceNow(nowMs: Long = System.currentTimeMillis()) {
        val maxAge = Duration.ofHours(config.l2CacheTtlHours.coerceAtLeast(1L))
        chapterCache.evictExpired(maxAge, nowMs)
        chapterCache.trimL2ToMaxBytes(config.l2CacheMaxTotalBytes)
        val healthIdleMs = Duration.ofMinutes(config.sourceHealthEvictMaxIdleMinutes.coerceAtLeast(1L)).toMillis()
        sourceHealthTracker.evictStale(healthIdleMs, nowMs)
    }

    private val ownsBookSourceRunner: Boolean = bookSourceRunnerOverride == null
    val bookSourceRunner: BookSourceRunner = bookSourceRunnerOverride ?: BookSourceRunner()

    init {
        if (config.autoSyncEnabled) {
            subscriptionSyncScheduler.startPeriodic(
                checkIntervalMs = Duration.ofMinutes(config.autoSyncCheckMinutes.coerceIn(1L, 1440L)).toMillis(),
                initialDelayMs = AUTO_SYNC_INITIAL_DELAY_MS,
            )
        }
        if (config.autoProbeEnabled) {
            sourceProbeScheduler.startPeriodic(
                intervalMs = Duration.ofHours(config.autoProbeIntervalHours.coerceIn(1, 168).toLong()).toMillis(),
                initialDelayMs = AUTO_PROBE_INITIAL_DELAY_MS,
                runOnce = {
                    runScheduledPublicSourceProbe()
                },
                onError = { err ->
                    logger.warn("Scheduled PUBLIC source probe failed: {}", err.javaClass.simpleName)
                },
            )
        }
    }

    suspend fun runScheduledPublicSourceProbe(): SourceProbeResponse {
        val enabledPublicRows = dbQuery(dbHandle.database) {
            BookSourcesTable.selectAll()
                .where {
                    (BookSourcesTable.scope eq "PUBLIC") and
                        (BookSourcesTable.enabled eq true)
                }
                .orderBy(BookSourcesTable.id to SortOrder.ASC)
                .toList()
        }
        val response = executeSourceProbeBatch(
            rows = enabledPublicRows,
            keyword = config.autoProbeKeyword,
            autoDisableEnabled = true,
            failureThreshold = config.autoProbeFailureThreshold,
            callerUserId = null,
        )
        lastProbeAt.set(System.currentTimeMillis())
        return response
    }

    /**
     * Constructs a fresh isolated execution context scoped strictly to one `(userId, sourceId)` call.
     * Cookies, login headers, source variables, and Rhino cache bridges are never shared across users.
     */
    fun newUserSourceContext(
        userId: Long,
        sourceId: Long? = null,
        sourceUrl: String? = null,
    ): UserSourceContext {
        val cookieStore = InMemoryUserCookieStore()
        var variableStore = InMemoryUserVariableStore()
        var loginHeader: String? = null

        if (sourceId != null && userSourceStateRepo.isEncryptionConfigured) {
            val saved = userSourceStateRepo.get(userId, sourceId)
            if (saved != null) {
                loginHeader = saved.loginHeader?.takeIf { it.isNotBlank() }
                val rawCookies = saved.cookies?.trim().orEmpty()
                if (rawCookies.isNotEmpty()) {
                    if (rawCookies.startsWith("{")) {
                        val parsedObj = runCatching { stateJson.parseToJsonElement(rawCookies) as? JsonObject }.getOrNull()
                        if (parsedObj != null) {
                            parsedObj.forEach { (hostKey, elem) ->
                                val value = (elem as? JsonPrimitive)?.contentOrNull
                                if (!value.isNullOrBlank()) {
                                    cookieStore.setCookie(hostKey, value)
                                }
                            }
                        } else if (!sourceUrl.isNullOrBlank()) {
                            cookieStore.setCookie(sourceUrl, rawCookies)
                        }
                    } else if (!sourceUrl.isNullOrBlank()) {
                        cookieStore.setCookie(sourceUrl, rawCookies)
                    }
                }
                val rawVars = saved.variablesJson?.trim().orEmpty()
                if (rawVars.isNotEmpty()) {
                    val parsedVars = runCatching { stateJson.parseToJsonElement(rawVars) as? JsonObject }.getOrNull()
                    if (parsedVars != null) {
                        val map = LinkedHashMap<String, String>()
                        parsedVars.forEach { (k, v) ->
                            val str = (v as? JsonPrimitive)?.contentOrNull
                            if (str != null) map[k] = str
                        }
                        variableStore = InMemoryUserVariableStore(map)
                    }
                }
            }
        }

        return UserSourceContext(
            userId = userId,
            cookieStore = cookieStore,
            variableStore = variableStore,
            loginHeader = loginHeader,
            webViewFetcher = webViewFetcher,
        )
    }

    override fun close() {
        closeQuietly { cacheEvictionJob.cancel() }
        closeQuietly { maintenanceScope.cancel() }
        closeQuietly { subscriptionSyncScheduler.close() }
        closeQuietly { fullPoolProbeRunner.close() }
        closeQuietly { bookCacheJobRunner.close() }
        closeQuietly { sourceProbeScheduler.close() }
        closeQuietly { bookUpdateScheduler.close() }
        closeQuietly { chapterPrefetcher.close() }
        if (ownsBookSourceRunner) {
            closeQuietly { bookSourceRunner.close() }
        }
        if (ownsHttpClient) {
            closeQuietly { httpClient.close() }
        }
        closeQuietly { dbHandle.close() }
    }

    private inline fun closeQuietly(block: () -> Unit) {
        try {
            block()
        } catch (_: Throwable) {
            // best-effort shutdown
        }
    }

    private companion object {
        const val HEALTH_PERSIST_DEBOUNCE_MS: Long = 5_000L
        const val SOURCE_STATE_LOCK_STRIPES: Int = 256
        const val BOOK_UPDATE_COOLDOWN_MS: Long = 60_000L
        const val AUTO_SYNC_INITIAL_DELAY_MS: Long = 60_000L
        const val AUTO_PROBE_INITIAL_DELAY_MS: Long = 120_000L
        val stateJson: Json = Json { ignoreUnknownKeys = true }
    }
}
