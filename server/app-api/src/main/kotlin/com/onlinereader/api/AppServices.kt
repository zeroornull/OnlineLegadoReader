package com.onlinereader.api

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
import java.io.Closeable
import java.time.Duration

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

    private val ownsBookSourceRunner: Boolean = bookSourceRunnerOverride == null
    val bookSourceRunner: BookSourceRunner = bookSourceRunnerOverride ?: BookSourceRunner()

    /**
     * Constructs a fresh isolated execution context scoped strictly to one `(userId, sourceId)` call.
     * Cookies, login headers, source variables, and Rhino cache bridges are never shared across users.
     */
    fun newUserSourceContext(userId: Long): UserSourceContext = UserSourceContext(userId = userId)

    override fun close() {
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
}
