package com.onlinereader.cache

import com.github.benmanes.caffeine.cache.Caffeine
import com.github.benmanes.caffeine.cache.Ticker
import java.time.Duration
import java.util.Locale
import java.util.concurrent.TimeUnit

data class CachedSearchBatch<T>(
    val items: List<T>,
    val poolTotal: Int,
    val offset: Int,
    val remainingSources: Int,
    val hasMore: Boolean,
    val nextOffset: Int?,
    val totalSources: Int,
    val succeededSources: Int,
    val failedSources: Int,
    val skippedSources: Int,
    val elapsedMs: Long,
    val timedOutBudget: Boolean,
    val cachedAtMs: Long,
)

data class SearchCacheStats(
    val hitCount: Long = 0L,
    val missCount: Long = 0L,
    val evictionCount: Long = 0L,
    val size: Long = 0L,
)

/**
 * Short-TTL Caffeine-backed cache for batched search results with strict tenant isolation.
 *
 * - Use [publicKey] ONLY for searches touching zero `PRIVATE` sources.
 * - Use [userScopedKey] whenever any `PRIVATE` source participates in the search.
 * - Length-prefixed key encoding prevents cross-user or public/private delimiter collisions.
 * - Outage batches (`succeededSources == 0 && failedSources > 0`) are rejected by [shouldCache]
 *   and skipped by [put].
 */
class SearchResultCache<T>(
    val maxEntries: Long = DEFAULT_MAX_ENTRIES,
    val ttl: Duration = DEFAULT_TTL,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    init {
        require(maxEntries >= 0L) { "maxEntries must be >= 0" }
        require(!ttl.isNegative) { "ttl must not be negative" }
    }

    private val baseMs: Long = clockMs()
    private val ticker = Ticker { TimeUnit.MILLISECONDS.toNanos(clockMs() - baseMs) }

    private val cache = Caffeine.newBuilder()
        .maximumSize(maxEntries)
        .expireAfterWrite(ttl)
        .ticker(ticker)
        .recordStats()
        .build<String, CachedSearchBatch<T>>()

    fun get(key: String): CachedSearchBatch<T>? {
        if (key.isBlank()) return null
        return cache.getIfPresent(key)
    }

    /**
     * Stores [value] under [key] unless [shouldCache] returns `false` or [key] is blank.
     * Enforces that non-blank keys were created via [publicKey] or [userScopedKey].
     * Returns `true` if the entry was written to the cache.
     */
    fun put(key: String, value: CachedSearchBatch<T>): Boolean {
        if (key.isBlank()) return false
        require(key.startsWith(PUBLIC_PREFIX) || key.startsWith(PRIVATE_PREFIX)) {
            "Search cache key must be built via SearchResultCache.publicKey or userScopedKey"
        }
        if (!shouldCache(value)) return false
        cache.put(key, value.copy(items = value.items.toList()))
        return true
    }

    fun invalidatePublic() {
        cache.asMap().keys.removeIf { it.startsWith(PUBLIC_PREFIX) }
    }

    fun invalidateUser(userId: Long) {
        invalidateUser(userId.toString())
    }

    fun invalidateUser(userId: String) {
        require(userId.isNotBlank()) { "userId must not be blank" }
        val prefix = userPrefix(userId)
        cache.asMap().keys.removeIf { it.startsWith(prefix) }
    }

    fun invalidateAll() {
        cache.invalidateAll()
    }

    fun stats(): SearchCacheStats {
        cache.cleanUp()
        val s = cache.stats()
        return SearchCacheStats(
            hitCount = s.hitCount(),
            missCount = s.missCount(),
            evictionCount = s.evictionCount(),
            size = cache.estimatedSize(),
        )
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES: Long = 500L
        val DEFAULT_TTL: Duration = Duration.ofMinutes(5)

        private const val PUBLIC_PREFIX = "pub-search|"
        private const val PRIVATE_PREFIX = "priv-search|"
        private val WHITESPACE_RUN = Regex("\\s+")

        /**
         * Trims, collapses consecutive whitespace to a single space, and lowercases [keyword].
         * Returns `null` when the resulting keyword is blank.
         */
        fun normalizeKeyword(keyword: String): String? {
            val collapsed = keyword.trim().replace(WHITESPACE_RUN, " ").lowercase(Locale.ROOT)
            return collapsed.takeIf { it.isNotEmpty() }
        }

        /**
         * Builds a shared PUBLIC search cache key. Must ONLY be used when zero `PRIVATE`
         * sources are included in the search.
         */
        fun publicKey(
            normalizedKeyword: String,
            offset: Int = 0,
            limit: Int? = null,
        ): String {
            val normalized = requireNotNull(normalizeKeyword(normalizedKeyword)) {
                "keyword must not be blank"
            }
            require(offset >= 0) { "offset must be >= 0" }
            require(limit == null || limit >= 0) { "limit must be >= 0" }
            return buildString {
                append(PUBLIC_PREFIX)
                appendPart("k", normalized)
                append("o=").append(offset).append('|')
                append("l=").append(limit ?: "all").append('|')
            }
        }

        /**
         * Builds a tenant-isolated search cache key strictly namespaced by [userId].
         */
        fun userScopedKey(
            userId: Long,
            normalizedKeyword: String,
            offset: Int = 0,
            limit: Int? = null,
        ): String = userScopedKey(userId.toString(), normalizedKeyword, offset, limit)

        /**
         * Builds a tenant-isolated search cache key strictly namespaced by [userId].
         */
        fun userScopedKey(
            userId: String,
            normalizedKeyword: String,
            offset: Int = 0,
            limit: Int? = null,
        ): String {
            require(userId.isNotBlank()) { "userId must not be blank" }
            val normalized = requireNotNull(normalizeKeyword(normalizedKeyword)) {
                "keyword must not be blank"
            }
            require(offset >= 0) { "offset must be >= 0" }
            require(limit == null || limit >= 0) { "limit must be >= 0" }
            return buildString {
                append(userPrefix(userId))
                appendPart("k", normalized)
                append("o=").append(offset).append('|')
                append("l=").append(limit ?: "all").append('|')
            }
        }

        /**
         * Rejects transient outage batches where zero sources succeeded and at least one failed.
         */
        fun shouldCache(batch: CachedSearchBatch<*>): Boolean =
            !(batch.succeededSources == 0 && batch.failedSources > 0)

        private fun userPrefix(userId: String): String = buildString {
            append(PRIVATE_PREFIX)
            appendPart("u", userId)
        }

        private fun StringBuilder.appendPart(tag: String, value: String) {
            append(tag)
            append('=')
            append(value.length)
            append(':')
            append(value)
            append('|')
        }
    }
}
