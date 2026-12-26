package com.onlinereader.cache

import com.github.benmanes.caffeine.cache.Caffeine
import com.github.luben.zstd.Zstd
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration

@Serializable
data class CachedChapter(
    val cacheKey: String,
    val title: String,
    val content: String,
    val fetchedAt: Long,
)

interface L2ChapterStore {
    fun get(cacheKey: String): ByteArray?
    fun put(cacheKey: String, compressedPayload: ByteArray)
    fun delete(cacheKey: String)
}

interface ChapterCache {
    fun get(cacheKey: String): CachedChapter?
    fun put(chapter: CachedChapter)
    fun invalidate(cacheKey: String)
}

/**
 * Local disk L2 chapter store storing Zstd-compressed blobs under hashed filenames.
 */
class FileL2ChapterStore(
    private val rootDir: Path,
) : L2ChapterStore {
    init {
        Files.createDirectories(rootDir)
    }

    override fun get(cacheKey: String): ByteArray? {
        val file = pathFor(cacheKey)
        return if (Files.isRegularFile(file)) Files.readAllBytes(file) else null
    }

    override fun put(cacheKey: String, compressedPayload: ByteArray) {
        val file = pathFor(cacheKey)
        Files.createDirectories(file.parent)
        val tmp = file.resolveSibling("${file.fileName}.tmp")
        Files.write(tmp, compressedPayload)
        Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }

    override fun delete(cacheKey: String) {
        Files.deleteIfExists(pathFor(cacheKey))
    }

    private fun pathFor(cacheKey: String): Path {
        val hex = MessageDigest.getInstance("SHA-256")
            .digest(cacheKey.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return rootDir.resolve(hex.substring(0, 2)).resolve("$hex.zst")
    }
}

/**
 * Two-tier cache: L1 Caffeine hot cache + L2 Zstd-compressed persistent store.
 */
class TwoTierChapterCache(
    private val l2: L2ChapterStore,
    maxL1Entries: Long = 2_000,
    l1ExpireAfterAccess: Duration = Duration.ofMinutes(20),
    private val compressionLevel: Int = 3,
) : ChapterCache {

    private val json = Json { ignoreUnknownKeys = true }

    private val l1 = Caffeine.newBuilder()
        .maximumSize(maxL1Entries)
        .expireAfterAccess(l1ExpireAfterAccess)
        .build<String, CachedChapter>()

    override fun get(cacheKey: String): CachedChapter? {
        l1.getIfPresent(cacheKey)?.let { return it }
        val compressed = l2.get(cacheKey) ?: return null
        val decompressed = Zstd.decompress(compressed)
        val chapter = json.decodeFromString<CachedChapter>(decompressed.toString(Charsets.UTF_8))
        l1.put(cacheKey, chapter)
        return chapter
    }

    override fun put(chapter: CachedChapter) {
        val raw = json.encodeToString(CachedChapter.serializer(), chapter).toByteArray(Charsets.UTF_8)
        val compressed = Zstd.compress(raw, compressionLevel)
        l2.put(chapter.cacheKey, compressed)
        l1.put(chapter.cacheKey, chapter)
    }

    override fun invalidate(cacheKey: String) {
        l1.invalidate(cacheKey)
        l2.delete(cacheKey)
    }
}
