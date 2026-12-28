package com.onlinereader.cache

import java.time.Duration
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SearchResultCacheTest {
    private fun sampleBatch(
        items: List<String> = listOf("book-1"),
        succeededSources: Int = 2,
        failedSources: Int = 0,
        skippedSources: Int = 0,
        cachedAtMs: Long = 1_000L,
    ) = CachedSearchBatch(
        items = items,
        poolTotal = 10,
        offset = 0,
        remainingSources = 8,
        hasMore = true,
        nextOffset = 2,
        totalSources = succeededSources + failedSources + skippedSources,
        succeededSources = succeededSources,
        failedSources = failedSources,
        skippedSources = skippedSources,
        elapsedMs = 42L,
        timedOutBudget = false,
        cachedAtMs = cachedAtMs,
    )

    @Test
    fun `isolates PUBLIC and PRIVATE userScopedKey namespaces without collisions`() {
        val cache = SearchResultCache<String>()
        val pubKey = SearchResultCache.publicKey("斗破 苍穹", offset = 0, limit = 30)
        val user1Key = SearchResultCache.userScopedKey(1, "斗破 苍穹", offset = 0, limit = 30)
        val user2Key = SearchResultCache.userScopedKey(2, "斗破 苍穹", offset = 0, limit = 30)
        val user10Key = SearchResultCache.userScopedKey(10, "斗破 苍穹", offset = 0, limit = 30)
        val user1StringKey = SearchResultCache.userScopedKey("1", "斗破 苍穹", offset = 0, limit = 30)

        assertEquals(user1Key, user1StringKey)
        assertNotEquals(pubKey, user1Key)
        assertNotEquals(user1Key, user2Key)
        assertNotEquals(user1Key, user10Key)

        // Attempt delimiter spoofing via keyword or userId.
        val spoofPub = SearchResultCache.publicKey("u=1:1|k=斗破 苍穹", offset = 0, limit = 30)
        assertNotEquals(spoofPub, user1Key)
        val pubNoLimit = SearchResultCache.publicKey("斗破 苍穹", offset = 0, limit = null)
        val pubZeroLimit = SearchResultCache.publicKey("斗破 苍穹", offset = 0, limit = 0)
        assertNotEquals(pubKey, pubNoLimit)
        assertNotEquals(pubNoLimit, pubZeroLimit)

        assertTrue(cache.put(pubKey, sampleBatch(items = listOf("public-hit"))))
        assertTrue(cache.put(user1Key, sampleBatch(items = listOf("user1-hit"))))
        assertTrue(cache.put(user2Key, sampleBatch(items = listOf("user2-hit"))))
        assertTrue(cache.put(user10Key, sampleBatch(items = listOf("user10-hit"))))

        assertEquals(listOf("public-hit"), cache.get(pubKey)?.items)
        assertEquals(listOf("user1-hit"), cache.get(user1Key)?.items)
        assertEquals(listOf("user2-hit"), cache.get(user2Key)?.items)
        assertEquals(listOf("user10-hit"), cache.get(user10Key)?.items)

        // invalidatePublic must NOT wipe user-scoped entries.
        cache.invalidatePublic()
        assertNull(cache.get(pubKey))
        assertEquals(listOf("user1-hit"), cache.get(user1Key)?.items)
        assertEquals(listOf("user2-hit"), cache.get(user2Key)?.items)
        assertEquals(listOf("user10-hit"), cache.get(user10Key)?.items)

        // Re-populate PUBLIC, then invalidateUser(1) must NOT wipe user 2, user 10, or PUBLIC.
        assertTrue(cache.put(pubKey, sampleBatch(items = listOf("public-hit-2"))))
        cache.invalidateUser(1)
        assertNull(cache.get(user1Key))
        assertEquals(listOf("public-hit-2"), cache.get(pubKey)?.items)
        assertEquals(listOf("user2-hit"), cache.get(user2Key)?.items)
        assertEquals(listOf("user10-hit"), cache.get(user10Key)?.items)

        cache.invalidateAll()
        assertNull(cache.get(pubKey))
        assertNull(cache.get(user2Key))
        assertNull(cache.get(user10Key))
        assertEquals(0L, cache.stats().size)
    }

    @Test
    fun `normalizes keywords and rejects blank keywords and unscoped keys`() {
        assertEquals("hello world", SearchResultCache.normalizeKeyword("  Hello \t\n  WORLD  "))
        assertNull(SearchResultCache.normalizeKeyword("   \t\n  "))

        val k1 = SearchResultCache.publicKey("  Lord   OF\tMysteries  ", offset = 0, limit = 30)
        val k2 = SearchResultCache.publicKey("lord of mysteries", offset = 0, limit = 30)
        assertEquals(k1, k2)

        assertFailsWith<IllegalArgumentException> {
            SearchResultCache.publicKey("   ", offset = 0, limit = 30)
        }
        assertFailsWith<IllegalArgumentException> {
            SearchResultCache.userScopedKey(1, "\t\n", offset = 0, limit = 30)
        }
        assertFailsWith<IllegalArgumentException> {
            SearchResultCache.userScopedKey("  ", "novel", offset = 0, limit = 30)
        }

        val cache = SearchResultCache<String>()
        assertNull(cache.get("   "))
        assertFalse(cache.put("   ", sampleBatch()))
        assertFailsWith<IllegalArgumentException> {
            cache.put("raw-unscoped-key", sampleBatch())
        }
    }

    @Test
    fun `enforces TTL expiration and tracks stats`() {
        val clock = AtomicLong(10_000L)
        val cache = SearchResultCache<String>(
            maxEntries = 10,
            ttl = Duration.ofMinutes(5),
            clockMs = { clock.get() },
        )
        val key = SearchResultCache.publicKey("凡人修仙传", offset = 0, limit = 30)

        assertNull(cache.get(key))
        assertTrue(cache.put(key, sampleBatch(items = listOf("hit"), cachedAtMs = clock.get())))

        clock.addAndGet(Duration.ofMinutes(4).toMillis())
        assertEquals(listOf("hit"), cache.get(key)?.items)

        clock.addAndGet(Duration.ofMinutes(2).toMillis())
        assertNull(cache.get(key))

        val stats = cache.stats()
        assertEquals(1L, stats.hitCount)
        assertEquals(2L, stats.missCount)
        assertEquals(0L, stats.size)
    }

    @Test
    fun `shouldCache rejects all-failed outage batches and put skips them`() {
        val cache = SearchResultCache<String>()
        val key = SearchResultCache.publicKey("庆余年", offset = 0, limit = 30)

        val outage = sampleBatch(items = emptyList(), succeededSources = 0, failedSources = 3, skippedSources = 1)
        assertFalse(SearchResultCache.shouldCache(outage))
        assertFalse(cache.put(key, outage))
        assertNull(cache.get(key))

        val partialSuccess = sampleBatch(items = listOf("ok"), succeededSources = 1, failedSources = 4, skippedSources = 0)
        assertTrue(SearchResultCache.shouldCache(partialSuccess))
        assertTrue(cache.put(key, partialSuccess))
        assertEquals(listOf("ok"), cache.get(key)?.items)

        val allSkipped = sampleBatch(items = emptyList(), succeededSources = 0, failedSources = 0, skippedSources = 2)
        assertTrue(SearchResultCache.shouldCache(allSkipped))
    }
}
