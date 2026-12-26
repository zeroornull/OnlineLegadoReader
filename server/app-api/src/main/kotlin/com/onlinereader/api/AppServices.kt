package com.onlinereader.api

import com.github.benmanes.caffeine.cache.Cache
import com.github.benmanes.caffeine.cache.Caffeine
import com.onlinereader.cache.CachedChapter
import com.onlinereader.cache.CachedToc
import com.onlinereader.cache.ChapterPrefetcher
import com.onlinereader.cache.FileL2ChapterStore
import com.onlinereader.cache.TwoTierChapterCache
import com.onlinereader.crawler.HostRateLimiter
import com.onlinereader.crawler.SafeHttpClient
import com.onlinereader.crawler.SearchFanoutScheduler
import com.onlinereader.crawler.SingleFlight
import com.onlinereader.crawler.SourceCircuitBreaker
import com.onlinereader.crawler.SourceHealthTracker
import com.onlinereader.db.DatabaseFactory
import com.onlinereader.db.DatabaseHandle
import com.onlinereader.localbook.EpubMetadataExtractor
import com.onlinereader.localbook.EpubValidator
import com.onlinereader.localbook.LocalBookStorage
import com.onlinereader.localbook.TxtBookIndexService
import com.onlinereader.source.http.HttpFetcher
import com.onlinereader.source.http.UserSourceContext
import com.onlinereader.source.runner.BookSourceRunner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.Closeable
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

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
) : Closeable {

    val dbHandle: DatabaseHandle = DatabaseFactory.init(config.database)

    val authService: AuthService = AuthService(
        db = dbHandle.database,
        secret = config.authSecret,
        tokenTtlSeconds = config.tokenTtlSeconds,
        requireInviteCode = config.requireInviteCode,
        defaultQuotaBytes = config.defaultUserQuotaBytes,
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

    private val activeSearchesByUser = ConcurrentHashMap<Long, AtomicInteger>()
    private val lastHealthPersistBySource = ConcurrentHashMap<Long, Long>()
    private val lastHealthStreakBySource = ConcurrentHashMap<Long, Int>()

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

    val bookStorage: LocalBookStorage = LocalBookStorage(config.dataDir.resolve("uploads"))
    val txtBookIndexService: TxtBookIndexService = TxtBookIndexService(bookStorage)
    val epubValidator: EpubValidator = EpubValidator(maxFileBytes = config.maxUploadBytes)
    val epubMetadataExtractor: EpubMetadataExtractor = EpubMetadataExtractor(
        validator = epubValidator,
        maxCoverBytes = config.maxCoverBytes,
    )

    private val ownsHttpClient: Boolean = httpClientOverride == null
    val httpClient: SafeHttpClient = httpClientOverride ?: SafeHttpClient(
        allowPrivateHosts = config.allowPrivateHosts,
    )

    val rateLimiter: HostRateLimiter = rateLimiterOverride ?: HostRateLimiter()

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
    }

    private val ownsBookSourceRunner: Boolean = bookSourceRunnerOverride == null
    val bookSourceRunner: BookSourceRunner = bookSourceRunnerOverride ?: BookSourceRunner()

    /**
     * Constructs a fresh isolated execution context scoped strictly to one `(userId, sourceId)` call.
     * Cookies, login headers, source variables, and Rhino cache bridges are never shared across users.
     */
    fun newUserSourceContext(userId: Long): UserSourceContext = UserSourceContext(userId = userId)

    override fun close() {
        closeQuietly { cacheEvictionJob.cancel() }
        closeQuietly { maintenanceScope.cancel() }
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
    }
}
