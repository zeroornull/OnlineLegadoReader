package com.onlinereader.cache

import com.github.luben.zstd.Zstd
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TwoTierChapterCacheTest {
    @Test
    fun `persists Zstd-compressed chapters in L2 and serves across L1 cold start`() {
        val dir = Files.createTempDirectory("online-reader-cache-test")
        try {
            val l2 = FileL2ChapterStore(dir)
            val cacheA = TwoTierChapterCache(l2)
            val chapter = CachedChapter(
                cacheKey = ChapterCacheKey.publicChapterKey("src1", "book1", "https://example.com/ch/1"),
                title = "第一章 初见",
                content = "这是一段用于测试 Zstd 压缩和二级缓存的章节正文。\n".repeat(40),
                fetchedAt = 1_700_000_000_000L,
            )
            cacheA.put(chapter)

            // Cold L1 instance reading back from L2 Zstd disk store
            val cacheB = TwoTierChapterCache(l2)
            val restored = cacheB.get(chapter.cacheKey)
            assertNotNull(restored)
            assertEquals(chapter, restored)
            assertTrue(cacheB.contains(chapter.cacheKey))

            // Verify zero stray .tmp files and two-level SHA-256 sharded path strictly inside root
            val allFiles = Files.walk(dir).use { s -> s.filter { Files.isRegularFile(it) }.toList() }
            assertEquals(1, allFiles.size)
            assertTrue(allFiles.single().fileName.toString().endsWith(".zst"))
            assertTrue(allFiles.single().normalize().startsWith(dir.toAbsolutePath().normalize()))

            cacheB.invalidate(chapter.cacheKey)
            assertNull(cacheB.get(chapter.cacheKey))
            assertFalse(cacheB.contains(chapter.cacheKey))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `isolates PUBLIC and PRIVATE cache keys across users and blocks delimiter injection`() {
        val dir = Files.createTempDirectory("online-reader-scope-test")
        try {
            val l2 = FileL2ChapterStore(dir)
            val cache = TwoTierChapterCache(l2)

            val pubKey = ChapterCacheKey.publicChapterKey("s1", "b1", "/ch/1")
            val u1Key = ChapterCacheKey.privateChapterKey("user1", "s1", "b1", "/ch/1")
            val u2Key = ChapterCacheKey.privateChapterKey("user2", "s1", "b1", "/ch/1")

            assertEquals(CacheScope.PUBLIC, ChapterCacheKey.scopeOf(pubKey))
            assertEquals(CacheScope.PRIVATE, ChapterCacheKey.scopeOf(u1Key))
            assertNotEquals(pubKey, u1Key)
            assertNotEquals(u1Key, u2Key)

            // PRIVATE without userId must fail
            assertFailsWith<IllegalArgumentException> {
                ChapterCacheKey.chapterKey(CacheScope.PRIVATE, "s1", "b1", "/ch/1", userId = null)
            }
            assertFailsWith<IllegalArgumentException> {
                ChapterCacheKey.tocKey(CacheScope.PRIVATE, "s1", "b1", userId = "  ")
            }

            // Delimiter-injection cannot collide across field boundaries
            val kA = ChapterCacheKey.privateChapterKey("u1|s=2", "x", "b", "/c")
            val kB = ChapterCacheKey.privateChapterKey("u1", "s=2|x", "b", "/c")
            assertNotEquals(kA, kB)

            // Path-traversal strings are safely hashed inside root
            val traversalKey = ChapterCacheKey.publicChapterKey("../../etc", "../passwd", "../../secret")
            val resolved = l2.pathFor(traversalKey)
            assertTrue(resolved.startsWith(dir.toAbsolutePath().normalize()))

            cache.put(CachedChapter(pubKey, "Public", "public-body", 1_000L))
            cache.put(CachedChapter(u1Key, "U1", "user1-secret", 1_000L))
            cache.put(CachedChapter(u2Key, "U2", "user2-secret", 1_000L))

            assertEquals("public-body", cache.get(pubKey)?.content)
            assertEquals("user1-secret", cache.get(u1Key)?.content)
            assertEquals("user2-secret", cache.get(u2Key)?.content)

            cache.invalidate(u1Key)
            assertNull(cache.get(u1Key))
            assertEquals("public-body", cache.get(pubKey)?.content)
            assertEquals("user2-secret", cache.get(u2Key)?.content)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `stores TOC metadata separately from chapters and rejects raw HTML documents`() {
        val dir = Files.createTempDirectory("online-reader-toc-test")
        try {
            val l2 = FileL2ChapterStore(dir)
            val cache = TwoTierChapterCache(l2)

            val tocKey = ChapterCacheKey.publicTocKey("src1", "book1")
            val toc = CachedToc(
                cacheKey = tocKey,
                bookKey = "book1",
                sourceId = "src1",
                title = "示例书籍",
                author = "测试作者",
                intro = "纯文本简介",
                chapters = listOf(
                    CachedTocEntry(0, "第一卷", "", isVolume = true),
                    CachedTocEntry(1, "第一章", "https://example.com/1"),
                    CachedTocEntry(2, "第二章", "https://example.com/2"),
                ),
                fetchedAt = 1_700_000_000_000L,
            )
            cache.putToc(toc)
            assertTrue(cache.contains(tocKey))

            val coldCache = TwoTierChapterCache(l2)
            assertEquals(toc, coldCache.getToc(tocKey))
            coldCache.invalidateToc(tocKey)
            assertNull(coldCache.getToc(tocKey))

            // Reject raw HTML pages
            val chKey = ChapterCacheKey.publicChapterKey("src1", "book1", "/ch/raw")
            assertFailsWith<IllegalArgumentException> {
                cache.put(
                    CachedChapter(
                        cacheKey = chKey,
                        title = "Bad",
                        content = "<!DOCTYPE html><html><body><p>raw</p></body></html>",
                        fetchedAt = 1_000L,
                    ),
                )
            }
            assertFailsWith<IllegalArgumentException> {
                cache.putToc(toc.copy(intro = "<html><script>alert(1)</script></html>"))
            }
            // Normal angle-bracket dialogue in novels stays allowed
            val dialogue = CachedChapter(chKey, "Dialogue", "【系统提示】<<<警告：能量过载>>>", 1_000L)
            cache.put(dialogue)
            assertEquals(dialogue, cache.get(chKey))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `enforces entry size cap, decompression cap, TTL sweep, and max-bytes eviction`() {
        val dir = Files.createTempDirectory("online-reader-evict-test")
        try {
            val clock = AtomicLong(1_000L)
            val l2 = FileL2ChapterStore(dir, maxEntryBytes = 1024, clockMs = { clock.get() })
            val cache = TwoTierChapterCache(
                l2 = l2,
                l2Ttl = Duration.ofSeconds(10),
                maxUncompressedBytes = 4096,
                clockMs = { clock.get() },
            )

            // Reject oversized compressed L2 write
            assertFailsWith<IllegalArgumentException> {
                l2.put("too-big", ByteArray(1025) { 1 })
            }

            // Reject oversized Zstd frame on read (decompression bomb protection)
            val bombRaw = ByteArray(5000) { 'Z'.code.toByte() }
            val bombCompressed = Zstd.compress(bombRaw, 3)
            assertTrue(bombCompressed.size < 1024)
            l2.put("bomb-key", bombCompressed)
            assertNull(cache.get("bomb-key"))
            l2.delete("bomb-key")

            val k1 = ChapterCacheKey.publicChapterKey("s", "b", "/1")
            val k2 = ChapterCacheKey.publicChapterKey("s", "b", "/2")
            val k3 = ChapterCacheKey.publicChapterKey("s", "b", "/3")

            clock.set(1_000L)
            cache.put(CachedChapter(k1, "1", "a".repeat(200) + "1", clock.get()))

            clock.set(5_000L)
            cache.put(CachedChapter(k2, "2", "b".repeat(200) + "2", clock.get()))

            clock.set(8_000L)
            cache.put(CachedChapter(k3, "3", "c".repeat(200) + "3", clock.get()))
            assertEquals(3, l2.entryCount())

            // At t=12_000ms: k1 (age 11s) is expired by 10s TTL; k2 (7s) and k3 (4s) stay
            clock.set(12_000L)
            val expiredDeleted = cache.evictExpired(Duration.ofSeconds(10), nowMs = clock.get())
            assertEquals(1, expiredDeleted)
            assertFalse(l2.exists(k1))
            assertTrue(l2.exists(k2))
            assertTrue(l2.exists(k3))

            // Read-time TTL check on TOC and chapter
            val tocKey = ChapterCacheKey.publicTocKey("s", "b")
            cache.putToc(CachedToc(tocKey, "b", "s", chapters = listOf(CachedTocEntry(0, "1", "/1")), fetchedAt = 1_000L))
            assertFalse(cache.contains(tocKey))

            // Trim L2 down to fit only 1 of the remaining 2 chapters -> oldest (k2) evicted first
            val k3Size = l2.get(k3)!!.size.toLong()
            val stats = cache.trimL2ToMaxBytes(k3Size)
            assertEquals(1, stats.deletedEntries)
            assertEquals(1, stats.remainingEntries)
            assertFalse(l2.exists(k2))
            assertTrue(l2.exists(k3))

            // Trim to 0 removes everything and prunes empty shard dirs
            cache.trimL2ToMaxBytes(0L)
            assertEquals(0, l2.entryCount())
            assertEquals(0L, l2.totalBytes())
            val remainingDirs = Files.list(dir).use { it.toList() }
            assertTrue(remainingDirs.isEmpty())
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `stats tracks L1 hits, misses, evictions, L2 hits, misses, size, and TOC L1 hits and misses`() {
        val dir = Files.createTempDirectory("online-reader-stats-test")
        try {
            val l2 = FileL2ChapterStore(dir)
            val cache = TwoTierChapterCache(l2, maxL1Entries = 1)

            val k1 = ChapterCacheKey.publicChapterKey("s", "b", "/1")
            val k2 = ChapterCacheKey.publicChapterKey("s", "b", "/2")
            val kMissing = ChapterCacheKey.publicChapterKey("s", "b", "/missing")
            val tocKey = ChapterCacheKey.publicTocKey("s", "b")

            // Miss on both L1 and L2
            assertNull(cache.get(kMissing))

            val ch1 = CachedChapter(k1, "Ch 1", "content-one-".repeat(20), 1_000L)
            val ch2 = CachedChapter(k2, "Ch 2", "content-two-".repeat(20), 1_000L)
            cache.put(ch1)
            // L1 hit on ch1
            assertNotNull(cache.get(k1))

            // Inserting ch2 exceeds maxL1Entries=1; calling stats() runs Caffeine maintenance so eviction completes deterministically
            cache.put(ch2)
            assertTrue(cache.stats().l1EvictionCount >= 1L)
            assertEquals(ch1, cache.get(k1)) // L1 miss -> L2 hit (and evicts ch2)

            val toc = CachedToc(tocKey, "b", "s", chapters = listOf(CachedTocEntry(0, "Ch 1", "/1")), fetchedAt = 1_000L)
            cache.putToc(toc)
            assertNotNull(cache.getToc(tocKey)) // TOC L1 hit

            val coldCache = TwoTierChapterCache(l2, maxL1Entries = 2)
            assertNotNull(coldCache.getToc(tocKey)) // TOC L1 miss -> L2 hit
            assertNotNull(coldCache.getToc(tocKey)) // TOC L1 hit

            val stats = cache.stats()
            assertEquals(1L, stats.l1HitCount)
            assertEquals(2L, stats.l1MissCount)
            assertTrue(stats.l1EvictionCount >= 1L)
            assertEquals(1L, stats.l2HitCount)
            assertEquals(1L, stats.l2MissCount)
            assertEquals(3, stats.l2EntryCount)
            assertTrue(stats.l2TotalBytes > 0L)
            assertEquals(1L, stats.tocL1HitCount)
            assertEquals(0L, stats.tocL1MissCount)

            val coldStats = coldCache.stats()
            assertEquals(1L, coldStats.tocL1HitCount)
            assertEquals(1L, coldStats.tocL1MissCount)
            assertEquals(1L, coldStats.l2HitCount)
            assertEquals(0L, coldStats.l2MissCount)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `PlainTextGuard keeps default mode strict while TECHNICAL_TEXT allows prose tag mentions and blocks HTML documents`() {
        val dir = Files.createTempDirectory("online-reader-mode-test")
        try {
            val prose = "第一章 网页基础\n每个网页通常以 <html> 作为根元素，并包含 <head>、<body> 与 <script> 概念。"
            val fullDoc = "<!DOCTYPE html><html><head><title>404</title></head><body>Not Found</body></html>"
            val errorPageWithPrefix = "Error 502\n<html><body>Bad Gateway</body></html>"
            val leadingRoot = "  <html lang=\"zh-CN\">\n<head>"
            val scriptPayload = "Notice\n<script>window.location='/verify'</script>"
            val scriptAttrTruncated = "Please wait\n<script type=\"text/javascript\">var x = 1;"
            val closingTag = "Some text </html>"

            // Default PLAIN_TEXT stays strict
            assertTrue(PlainTextGuard.looksLikeRawHtml(prose))
            assertTrue(PlainTextGuard.looksLikeRawHtml(fullDoc))
            assertTrue(PlainTextGuard.looksLikeRawHtml(scriptPayload))

            // TECHNICAL_TEXT allows inline prose discussing tag names
            assertFalse(PlainTextGuard.looksLikeRawHtml(prose, ChapterContentMode.TECHNICAL_TEXT))

            // TECHNICAL_TEXT still blocks real HTML documents, roots, closing tags, scripts, and attributed tags
            listOf(fullDoc, errorPageWithPrefix, leadingRoot, scriptPayload, scriptAttrTruncated, closingTag).forEach { sample ->
                assertTrue(
                    PlainTextGuard.looksLikeRawHtml(sample, ChapterContentMode.TECHNICAL_TEXT),
                    "Expected TECHNICAL_TEXT to reject: $sample",
                )
            }

            val l2 = FileL2ChapterStore(dir)
            val techCache = TwoTierChapterCache(l2, contentMode = ChapterContentMode.TECHNICAL_TEXT)
            val k = ChapterCacheKey.publicChapterKey("tech-src", "html-book", "/ch/1")
            techCache.put(CachedChapter(k, "HTML 入门", prose, 1_000L))
            assertEquals(prose, techCache.get(k)?.content)

            assertFailsWith<IllegalArgumentException> {
                techCache.put(CachedChapter(k, "Error", errorPageWithPrefix, 1_000L))
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `TECHNICAL_TEXT scanner stays linear on adversarial script floods and checks beyond 8 KiB`() {
        // 1. Adversarial repeated "<script " tokens must finish in milliseconds (zero quadratic backtracking)
        val adversarialLeading = "<script ".repeat(2_000)
        val adversarialMidBody = "Intro text\n" + "<script ".repeat(2_000)
        val adversarialWithAttrPrefix = "Intro text\n" + "<script a ".repeat(2_000)

        val startNanos = System.nanoTime()
        assertTrue(PlainTextGuard.looksLikeRawHtml(adversarialLeading, ChapterContentMode.TECHNICAL_TEXT))
        assertFalse(PlainTextGuard.looksLikeRawHtml(adversarialMidBody, ChapterContentMode.TECHNICAL_TEXT))
        assertFalse(PlainTextGuard.looksLikeRawHtml(adversarialWithAttrPrefix, ChapterContentMode.TECHNICAL_TEXT))
        val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
        assertTrue(elapsedMs < 500L, "Expected linear scan to finish well under 500ms, took ${elapsedMs}ms")

        // 2. Full HTML error docs rejected in both PLAIN_TEXT and TECHNICAL_TEXT
        val fullErrorDocs = listOf(
            "<!doctype html><html><head><title>502</title></head><body>Bad Gateway</body></html>",
            "<!DOCTYPE HTML><HTML><BODY>Error</BODY></HTML>",
            "Prefix notice\n<script>alert(1)</script>",
            "Prefix notice\n<SCRIPT async src=\"https://evil.example/x.js\"></SCRIPT>",
            "Prefix notice\n<style>body{display:none}</style>",
            "Prefix notice\n<iframe src=\"https://evil.example\"></iframe>",
            "Prefix notice\n<object data=\"x.swf\"></object>",
            "Prefix notice\n<embed src=\"x.swf\">",
            "Prefix notice\n<svg onload=\"alert(1)\">",
        )
        for (doc in fullErrorDocs) {
            assertTrue(
                PlainTextGuard.looksLikeRawHtml(doc, ChapterContentMode.TECHNICAL_TEXT),
                "Expected TECHNICAL_TEXT to reject: $doc",
            )
        }
        assertTrue(PlainTextGuard.looksLikeRawHtml(fullErrorDocs[0], ChapterContentMode.PLAIN_TEXT))
        assertTrue(PlainTextGuard.looksLikeRawHtml(fullErrorDocs[2], ChapterContentMode.PLAIN_TEXT))

        // 3. Payloads placed past 8 KiB are still detected in TECHNICAL_TEXT (no 8 KiB truncation blind spot)
        val padding = "技术教程正文段落。".repeat(1_200) // > 10 KiB
        assertTrue(
            PlainTextGuard.looksLikeRawHtml(
                "$padding\n<script type=\"text/javascript\">var x = 1;",
                ChapterContentMode.TECHNICAL_TEXT,
            ),
        )
        assertTrue(
            PlainTextGuard.looksLikeRawHtml(
                "$padding\n<script>alert(1)</script>",
                ChapterContentMode.TECHNICAL_TEXT,
            ),
        )
        assertTrue(
            PlainTextGuard.looksLikeRawHtml(
                "$padding\n<!doctype html><html><body>err</body></html>",
                ChapterContentMode.TECHNICAL_TEXT,
            ),
        )

        // 4. Benign technical prose mentioning backticked `<html>` or `<div>` passes in TECHNICAL_TEXT
        val techProse = listOf(
            "第一章 文档结构\n使用 `<html>` 作为文档根标签。",
            "HTML uses <div> elements for layout containers and <header> for page headers.",
            "SVG 图形可以通过 <svg> 标签嵌入，样式由 <style> 标签说明。",
        )
        for (sample in techProse) {
            assertFalse(
                PlainTextGuard.looksLikeRawHtml(sample, ChapterContentMode.TECHNICAL_TEXT),
                "Expected TECHNICAL_TEXT to allow benign prose: $sample",
            )
        }
    }
}
