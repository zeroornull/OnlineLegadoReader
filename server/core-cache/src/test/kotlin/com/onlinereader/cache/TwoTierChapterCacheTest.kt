package com.onlinereader.cache

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class TwoTierChapterCacheTest {
    @Test
    fun `persists Zstd-compressed chapters in L2 and serves across L1 cold start`() {
        val dir = Files.createTempDirectory("online-reader-cache-test")
        try {
            val l2 = FileL2ChapterStore(dir)
            val cacheA = TwoTierChapterCache(l2)
            val chapter = CachedChapter(
                cacheKey = "public:book1:ch1",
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

            cacheB.invalidate(chapter.cacheKey)
            assertNull(cacheB.get(chapter.cacheKey))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
