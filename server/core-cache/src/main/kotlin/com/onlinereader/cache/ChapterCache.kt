package com.onlinereader.cache

import com.github.benmanes.caffeine.cache.Caffeine
import com.github.luben.zstd.Zstd
import com.github.luben.zstd.ZstdInputStream
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.exists

enum class CacheScope {
    PUBLIC,
    PRIVATE,
}

/**
 * Unambiguous, collision-resistant cache key builder separating PUBLIC shared cache
 * entries (`sourceId + bookKey + chapterUrl`) from PRIVATE user-scoped entries
 * (`userId + sourceId + bookKey + chapterUrl`). Length-prefixing prevents delimiter
 * injection or cross-user key collisions regardless of characters in identifiers.
 */
object ChapterCacheKey {
    private const val PUBLIC_CHAPTER_PREFIX = "pub|"
    private const val PRIVATE_CHAPTER_PREFIX = "priv|"
    private const val PUBLIC_TOC_PREFIX = "pub-toc|"
    private const val PRIVATE_TOC_PREFIX = "priv-toc|"

    fun publicChapterKey(sourceId: String, bookKey: String, chapterUrl: String): String {
        requireNonBlank("sourceId", sourceId)
        requireNonBlank("bookKey", bookKey)
        requireNonBlank("chapterUrl", chapterUrl)
        return buildString {
            append(PUBLIC_CHAPTER_PREFIX)
            appendPart("s", sourceId)
            appendPart("b", bookKey)
            appendPart("c", chapterUrl)
        }
    }

    fun privateChapterKey(
        userId: String,
        sourceId: String,
        bookKey: String,
        chapterUrl: String,
    ): String {
        requireNonBlank("userId", userId)
        requireNonBlank("sourceId", sourceId)
        requireNonBlank("bookKey", bookKey)
        requireNonBlank("chapterUrl", chapterUrl)
        return buildString {
            append(PRIVATE_CHAPTER_PREFIX)
            appendPart("u", userId)
            appendPart("s", sourceId)
            appendPart("b", bookKey)
            appendPart("c", chapterUrl)
        }
    }

    fun chapterKey(
        scope: CacheScope,
        sourceId: String,
        bookKey: String,
        chapterUrl: String,
        userId: String? = null,
    ): String = when (scope) {
        CacheScope.PUBLIC -> publicChapterKey(sourceId, bookKey, chapterUrl)
        CacheScope.PRIVATE -> {
            require(!userId.isNullOrBlank()) { "userId is required for PRIVATE cache keys" }
            privateChapterKey(userId, sourceId, bookKey, chapterUrl)
        }
    }

    fun publicTocKey(sourceId: String, bookKey: String): String {
        requireNonBlank("sourceId", sourceId)
        requireNonBlank("bookKey", bookKey)
        return buildString {
            append(PUBLIC_TOC_PREFIX)
            appendPart("s", sourceId)
            appendPart("b", bookKey)
        }
    }

    fun privateTocKey(userId: String, sourceId: String, bookKey: String): String {
        requireNonBlank("userId", userId)
        requireNonBlank("sourceId", sourceId)
        requireNonBlank("bookKey", bookKey)
        return buildString {
            append(PRIVATE_TOC_PREFIX)
            appendPart("u", userId)
            appendPart("s", sourceId)
            appendPart("b", bookKey)
        }
    }

    fun tocKey(
        scope: CacheScope,
        sourceId: String,
        bookKey: String,
        userId: String? = null,
    ): String = when (scope) {
        CacheScope.PUBLIC -> publicTocKey(sourceId, bookKey)
        CacheScope.PRIVATE -> {
            require(!userId.isNullOrBlank()) { "userId is required for PRIVATE TOC cache keys" }
            privateTocKey(userId, sourceId, bookKey)
        }
    }

    fun scopeOf(cacheKey: String): CacheScope? = when {
        cacheKey.startsWith(PUBLIC_CHAPTER_PREFIX) || cacheKey.startsWith(PUBLIC_TOC_PREFIX) -> CacheScope.PUBLIC
        cacheKey.startsWith(PRIVATE_CHAPTER_PREFIX) || cacheKey.startsWith(PRIVATE_TOC_PREFIX) -> CacheScope.PRIVATE
        else -> null
    }

    fun isTocKey(cacheKey: String): Boolean =
        cacheKey.startsWith(PUBLIC_TOC_PREFIX) || cacheKey.startsWith(PRIVATE_TOC_PREFIX)

    private fun StringBuilder.appendPart(tag: String, value: String) {
        append(tag)
        append('=')
        append(value.length)
        append(':')
        append(value)
        append('|')
    }

    private fun requireNonBlank(name: String, value: String) {
        require(value.isNotBlank()) { "$name must not be blank" }
    }
}

/**
 * Controls how strictly [PlainTextGuard] validates cached chapter/intro text.
 */
enum class ChapterContentMode {
    /**
     * Strict default guard rejecting any HTML document root or `<script>` opening tag.
     */
    PLAIN_TEXT,

    /**
     * Opt-in mode for technical/programming books that discuss literal inline tags such as
     * `<html>` or `<script>`. Uses an O(N) non-backtracking scanner across the full text to reject
     * `<!doctype html`, leading structural/embedded tags, opening tags with attributes, and
     * closing structural/embedded tags (`html`, `head`, `body`, `script`, `style`, `iframe`,
     * `object`, `embed`, `svg`).
     */
    TECHNICAL_TEXT,
}

/**
 * Cache sanity guard preventing raw HTML documents from being persisted into plain-text chapter
 * cache.
 *
 * **Note:** This is NOT an HTML sanitizer; XSS protection on the frontend is enforced via Vue text
 * interpolation.
 */
object PlainTextGuard {
    private val rawHtmlDocPattern = Regex(
        """<!doctype\s+html\b|<\s*html(?:\s|>)|<\s*head(?:\s|>)|<\s*body(?:\s|>)|<\s*script(?:\s|>)""",
        RegexOption.IGNORE_CASE,
    )

    private val technicalWatchTags = arrayOf(
        "html",
        "head",
        "body",
        "script",
        "style",
        "iframe",
        "object",
        "embed",
        "svg",
    )

    fun looksLikeRawHtml(
        text: String,
        mode: ChapterContentMode = ChapterContentMode.PLAIN_TEXT,
    ): Boolean {
        if (text.isEmpty()) return false
        return when (mode) {
            ChapterContentMode.PLAIN_TEXT -> {
                val sample = if (text.length > 8192) text.substring(0, 8192) else text
                rawHtmlDocPattern.containsMatchIn(sample)
            }
            ChapterContentMode.TECHNICAL_TEXT -> looksLikeRawHtmlTechnical(text)
        }
    }

    fun assertNotRawHtml(
        label: String,
        text: String,
        mode: ChapterContentMode = ChapterContentMode.PLAIN_TEXT,
    ) {
        require(!looksLikeRawHtml(text, mode)) {
            "Refusing to cache raw HTML document in $label; extract plain text first"
        }
    }

    /**
     * Single-pass O(N) ASCII case-insensitive scanner with zero backtracking regexes.
     * Scans the entire [text] so HTML payloads or attributed/closing tags past 8 KiB are still
     * rejected while bare inline prose mentions (e.g. `` `<html>` `` or `与 <script> 概念`) pass.
     */
    private fun looksLikeRawHtmlTechnical(text: String): Boolean {
        val len = text.length
        var i = 0
        var sawNonWhitespace = false
        while (i < len) {
            val ch = text[i]
            if (ch != '<') {
                if (!ch.isWhitespace()) {
                    sawNonWhitespace = true
                }
                i++
                continue
            }

            val isLeading = !sawNonWhitespace
            sawNonWhitespace = true

            var p = i + 1
            while (p < len && isAsciiWhitespace(text[p])) {
                p++
            }
            if (p >= len) return false
            if (text[p] == '<') {
                i = p
                continue
            }

            if (text[p] == '!') {
                if (matchesAsciiIgnoreCase(text, p + 1, "doctype")) {
                    var q = p + 1 + "doctype".length
                    val wsStart = q
                    while (q < len && isAsciiWhitespace(text[q])) {
                        q++
                    }
                    if (q > wsStart && matchesAsciiIgnoreCase(text, q, "html")) {
                        val afterHtml = q + "html".length
                        if (afterHtml >= len || !isWordChar(text[afterHtml])) {
                            return true
                        }
                    }
                }
                i = p + 1
                continue
            }

            val isClosing = text[p] == '/'
            if (isClosing) {
                p++
                while (p < len && isAsciiWhitespace(text[p])) {
                    p++
                }
                if (p >= len) return false
                if (text[p] == '<') {
                    i = p
                    continue
                }
            }

            val tagLen = matchWatchTag(text, p)
            if (tagLen <= 0) {
                i = p
                continue
            }

            val afterTag = p + tagLen
            if (afterTag >= len) {
                return isClosing || isLeading
            }

            val boundary = text[afterTag]
            if (boundary != '>' && boundary != '/' && !isAsciiWhitespace(boundary)) {
                i = afterTag
                continue
            }

            if (isClosing) {
                if (boundary == '>') return true
                if (isAsciiWhitespace(boundary)) {
                    var q = afterTag
                    while (q < len && isAsciiWhitespace(text[q])) {
                        q++
                    }
                    if (q < len && text[q] == '>') return true
                    i = q
                    continue
                }
                i = afterTag
                continue
            }

            if (isLeading) return true

            if (boundary == '>') {
                i = afterTag + 1
                continue
            }

            val nextIndex = scanTagForAttribute(text, afterTag)
            if (nextIndex < 0) return true
            i = nextIndex
        }
        return false
    }

    /**
     * Scans past whitespace/slashes following an opening watched tag name looking for an HTML
     * attribute assignment (`attr=...`). Returns `-1` if an attribute assignment is found;
     * otherwise returns the next monotonic index (`>= start`) for the outer loop.
     */
    private fun scanTagForAttribute(text: String, start: Int): Int {
        val len = text.length
        var q = start
        while (q < len) {
            while (q < len && (isAsciiWhitespace(text[q]) || text[q] == '/')) {
                q++
            }
            if (q >= len) return len
            val c = text[q]
            if (c == '>') return q + 1
            if (c == '<') return q
            if (!isAsciiLetter(c) && c != '_') return q

            val nameEnd = readAttributeNameEnd(text, q)
            q = nameEnd
            while (q < len && isAsciiWhitespace(text[q])) {
                q++
            }
            if (q >= len) return len
            val next = text[q]
            if (next == '=') return -1
            if (next == '>') return q + 1
            if (next == '<') return q
            if (next == '/') continue
            if (q > nameEnd && (isAsciiLetter(next) || next == '_')) continue
            return q
        }
        return len
    }

    private fun matchWatchTag(text: String, start: Int): Int {
        for (tag in technicalWatchTags) {
            if (matchesAsciiIgnoreCase(text, start, tag)) {
                return tag.length
            }
        }
        return 0
    }

    private fun matchesAsciiIgnoreCase(text: String, start: Int, lowerAsciiTarget: String): Boolean {
        val targetLen = lowerAsciiTarget.length
        if (start + targetLen > text.length) return false
        for (offset in 0 until targetLen) {
            val raw = text[start + offset]
            val lower = if (raw in 'A'..'Z') raw + 32 else raw
            if (lower != lowerAsciiTarget[offset]) return false
        }
        return true
    }

    private fun isAsciiWhitespace(ch: Char): Boolean =
        ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r' || ch == '\u000C'

    private fun isAsciiLetter(ch: Char): Boolean =
        ch in 'a'..'z' || ch in 'A'..'Z'

    private fun isWordChar(ch: Char): Boolean =
        isAsciiLetter(ch) || ch in '0'..'9' || ch == '_'

    private fun readAttributeNameEnd(text: String, start: Int): Int {
        var idx = start + 1
        while (idx < text.length) {
            val ch = text[idx]
            if (isWordChar(ch) || ch == '-' || ch == ':') {
                idx++
            } else {
                break
            }
        }
        return idx
    }
}

@Serializable
data class CachedChapter(
    val cacheKey: String,
    val title: String,
    val content: String,
    val fetchedAt: Long,
)

@Serializable
data class CachedTocEntry(
    val index: Int,
    val title: String,
    val url: String,
    val isVolume: Boolean = false,
)

@Serializable
data class CachedToc(
    val cacheKey: String,
    val bookKey: String,
    val sourceId: String,
    val title: String? = null,
    val author: String? = null,
    val coverUrl: String? = null,
    val intro: String? = null,
    val chapters: List<CachedTocEntry>,
    val fetchedAt: Long,
)

data class L2EvictionStats(
    val deletedEntries: Int = 0,
    val deletedBytes: Long = 0L,
    val remainingEntries: Int = 0,
    val remainingBytes: Long = 0L,
)

data class CacheStatsSnapshot(
    val l1HitCount: Long = 0L,
    val l1MissCount: Long = 0L,
    val l1EvictionCount: Long = 0L,
    val l2HitCount: Long = 0L,
    val l2MissCount: Long = 0L,
    val l2EntryCount: Int = 0,
    val l2TotalBytes: Long = 0L,
    val tocL1HitCount: Long = 0L,
    val tocL1MissCount: Long = 0L,
    val pinnedEntries: Long = 0L,
    val pinnedBytes: Long = 0L,
)

interface L2ChapterStore {
    fun get(cacheKey: String): ByteArray?
    fun put(cacheKey: String, compressedPayload: ByteArray)
    fun delete(cacheKey: String)

    fun exists(cacheKey: String): Boolean = get(cacheKey) != null
    fun existsUnexpired(
        cacheKey: String,
        maxAge: Duration,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = exists(cacheKey)

    fun pin(
        cacheKey: String,
        pinOwner: String = DEFAULT_PIN_OWNER,
        maxPinnedBytes: Long = Long.MAX_VALUE,
    ): Boolean = false

    fun unpin(
        cacheKey: String,
        pinOwner: String = DEFAULT_PIN_OWNER,
    ): Boolean = false

    fun isPinned(
        cacheKey: String,
        pinOwner: String? = null,
    ): Boolean = false

    fun pinnedBytes(): Long = 0L
    fun pinnedEntryCount(): Long = 0L
    fun evictExpired(maxAge: Duration, nowMs: Long = System.currentTimeMillis()): Int = 0
    fun trimToMaxBytes(maxTotalBytes: Long): L2EvictionStats = L2EvictionStats()
    fun totalBytes(): Long = 0L
    fun entryCount(): Int = 0

    companion object {
        const val DEFAULT_PIN_OWNER: String = "global"
    }
}

interface ChapterCache {
    fun get(cacheKey: String): CachedChapter?
    fun get(cacheKey: String, allowExpiredIfPinned: Boolean): CachedChapter? = get(cacheKey)
    fun put(chapter: CachedChapter)
    fun put(
        chapter: CachedChapter,
        pinned: Boolean,
        pinOwner: String? = null,
    ): Boolean {
        put(chapter)
        return false
    }

    fun invalidate(cacheKey: String)

    fun pin(cacheKey: String, pinOwner: String = L2ChapterStore.DEFAULT_PIN_OWNER): Boolean = false
    fun unpin(cacheKey: String, pinOwner: String = L2ChapterStore.DEFAULT_PIN_OWNER): Boolean = false
    fun unpinAll(
        cacheKeys: Collection<String>,
        pinOwner: String = L2ChapterStore.DEFAULT_PIN_OWNER,
    ): Int = 0

    fun isPinned(cacheKey: String, pinOwner: String? = null): Boolean = false
    fun pinBytes(): Long = 0L

    fun hasChapter(cacheKey: String): Boolean = contains(cacheKey)
    fun countCachedChapters(cacheKeys: Collection<String>): Int {
        if (cacheKeys.isEmpty()) return 0
        val unique = HashSet<String>(cacheKeys.size)
        var count = 0
        for (key in cacheKeys) {
            if (unique.add(key) && hasChapter(key)) {
                count++
            }
        }
        return count
    }

    fun contains(cacheKey: String): Boolean = get(cacheKey) != null
    fun getToc(cacheKey: String): CachedToc? = null
    fun putToc(toc: CachedToc) {}
    fun invalidateToc(cacheKey: String) {
        invalidate(cacheKey)
    }
    fun evictExpired(maxAge: Duration, nowMs: Long = System.currentTimeMillis()): Int = 0
    fun trimL2ToMaxBytes(maxTotalBytes: Long): L2EvictionStats = L2EvictionStats()
    fun stats(): CacheStatsSnapshot = CacheStatsSnapshot()
}

/**
 * Local disk L2 store storing Zstd-compressed payloads under two-level SHA-256 sharded
 * filenames with path-traversal verification, atomic write-then-move, per-entry size cap,
 * multi-owner `.pin` protection files, TTL sweep, and total-size eviction.
 */
class FileL2ChapterStore(
    rootDir: Path,
    val maxEntryBytes: Int = DEFAULT_MAX_ENTRY_BYTES,
    private val clockMs: () -> Long = System::currentTimeMillis,
) : L2ChapterStore {
    private val normalizedRoot: Path = rootDir.toAbsolutePath().normalize()
    private val pinLock = Any()
    private var pinTotalsLoaded: Boolean = false
    private var cachedPinnedBytes: Long = 0L
    private var cachedPinnedEntries: Long = 0L

    init {
        require(maxEntryBytes > 0) { "maxEntryBytes must be > 0" }
        Files.createDirectories(normalizedRoot)
    }

    override fun get(cacheKey: String): ByteArray? {
        val file = pathFor(cacheKey)
        return try {
            if (!Files.isRegularFile(file)) return null
            val size = Files.size(file)
            if (size > maxEntryBytes) {
                throw IllegalStateException("L2 cache entry exceeds maxEntryBytes ($size > $maxEntryBytes)")
            }
            Files.readAllBytes(file)
        } catch (_: NoSuchFileException) {
            null
        }
    }

    override fun exists(cacheKey: String): Boolean = Files.isRegularFile(pathFor(cacheKey))

    override fun existsUnexpired(
        cacheKey: String,
        maxAge: Duration,
        nowMs: Long,
    ): Boolean {
        require(!maxAge.isNegative) { "maxAge must not be negative" }
        val file = pathFor(cacheKey)
        return try {
            val attrs = Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes::class.java)
            if (!attrs.isRegularFile) return false
            nowMs - attrs.lastModifiedTime().toMillis() < maxAge.toMillis()
        } catch (_: NoSuchFileException) {
            false
        }
    }

    override fun put(cacheKey: String, compressedPayload: ByteArray) {
        require(compressedPayload.size <= maxEntryBytes) {
            "Compressed L2 payload (${compressedPayload.size} bytes) exceeds maxEntryBytes ($maxEntryBytes)"
        }
        val file = pathFor(cacheKey)
        val pinFile = siblingPinPath(file)
        val parent = file.parent
        Files.createDirectories(parent)
        val tmp = parent.resolve(".${file.fileName}.${UUID.randomUUID()}.tmp")
        try {
            Files.write(tmp, compressedPayload)
            Files.setLastModifiedTime(tmp, FileTime.fromMillis(clockMs()))
            synchronized(pinLock) {
                val trackPin = pinTotalsLoaded && hasNonEmptyPinLocked(pinFile)
                val oldSize = if (trackPin) safeFileSize(file) else 0L
                val hadFile = trackPin && Files.isRegularFile(file)
                moveAtomicWithFallback(tmp, file)
                if (trackPin) {
                    if (hadFile) {
                        cachedPinnedBytes = (cachedPinnedBytes - oldSize + compressedPayload.size.toLong())
                            .coerceAtLeast(0L)
                    } else {
                        // A non-empty orphan .pin regained its .zst file; recompute totals on next read.
                        pinTotalsLoaded = false
                    }
                }
            }
        } catch (t: Throwable) {
            try {
                Files.deleteIfExists(tmp)
            } catch (_: Exception) {
                // ignore cleanup errors
            }
            throw t
        }
    }

    override fun delete(cacheKey: String) {
        val zstFile = pathFor(cacheKey)
        val pinFile = siblingPinPath(zstFile)
        synchronized(pinLock) {
            val trackPin = pinTotalsLoaded && hasNonEmptyPinLocked(pinFile)
            val oldSize = if (trackPin) safeFileSize(zstFile) else 0L
            val deletedZst = Files.deleteIfExists(zstFile)
            Files.deleteIfExists(pinFile)
            if (trackPin && deletedZst) {
                cachedPinnedEntries = (cachedPinnedEntries - 1L).coerceAtLeast(0L)
                cachedPinnedBytes = (cachedPinnedBytes - oldSize).coerceAtLeast(0L)
            }
        }
    }

    override fun pin(
        cacheKey: String,
        pinOwner: String,
        maxPinnedBytes: Long,
    ): Boolean {
        val owner = validatePinOwner(pinOwner)
        require(maxPinnedBytes >= 0L) { "maxPinnedBytes must be >= 0" }
        val zstFile = pathFor(cacheKey)
        val pinFile = siblingPinPath(zstFile)
        synchronized(pinLock) {
            if (!Files.isRegularFile(zstFile)) return false
            val owners = readPinOwners(pinFile)
            if (owner in owners) return true

            val wasPinned = owners.isNotEmpty()
            val fileSize = safeFileSize(zstFile)
            if (!wasPinned) {
                ensurePinTotalsLoadedLocked()
                if (
                    maxPinnedBytes == 0L ||
                    cachedPinnedBytes > maxPinnedBytes ||
                    fileSize > maxPinnedBytes - cachedPinnedBytes
                ) {
                    return false
                }
            }
            owners.add(owner)
            writePinOwnersAtomic(pinFile, owners)
            if (!wasPinned) {
                cachedPinnedEntries++
                cachedPinnedBytes += fileSize
            }
            return true
        }
    }

    override fun unpin(cacheKey: String, pinOwner: String): Boolean {
        val owner = validatePinOwner(pinOwner)
        val zstFile = pathFor(cacheKey)
        val pinFile = siblingPinPath(zstFile)
        synchronized(pinLock) {
            if (!Files.isRegularFile(pinFile)) return false
            val owners = readPinOwners(pinFile)
            if (!owners.remove(owner)) return false
            if (owners.isEmpty()) {
                val zstExists = Files.isRegularFile(zstFile)
                val zstSize = if (pinTotalsLoaded && zstExists) safeFileSize(zstFile) else 0L
                Files.deleteIfExists(pinFile)
                if (pinTotalsLoaded && zstExists) {
                    cachedPinnedEntries = (cachedPinnedEntries - 1L).coerceAtLeast(0L)
                    cachedPinnedBytes = (cachedPinnedBytes - zstSize).coerceAtLeast(0L)
                }
            } else {
                writePinOwnersAtomic(pinFile, owners)
            }
            return true
        }
    }

    override fun isPinned(cacheKey: String, pinOwner: String?): Boolean {
        val owner = pinOwner?.let(::validatePinOwner)
        val zstFile = pathFor(cacheKey)
        val pinFile = siblingPinPath(zstFile)
        synchronized(pinLock) {
            if (!Files.isRegularFile(pinFile) || !Files.isRegularFile(zstFile)) return false
            val owners = readPinOwners(pinFile)
            return if (owner == null) owners.isNotEmpty() else owner in owners
        }
    }

    override fun pinnedBytes(): Long = synchronized(pinLock) {
        ensurePinTotalsLoadedLocked()
        cachedPinnedBytes
    }

    override fun pinnedEntryCount(): Long = synchronized(pinLock) {
        ensurePinTotalsLoadedLocked()
        cachedPinnedEntries
    }

    override fun evictExpired(maxAge: Duration, nowMs: Long): Int {
        require(!maxAge.isNegative) { "maxAge must not be negative" }
        val maxAgeMs = maxAge.toMillis()
        var deleted = 0
        val scan = scanStore(includeTmp = true)
        for (entry in scan.files) {
            val ageMs = nowMs - entry.lastModifiedMs
            if (entry.isTmp) {
                if (ageMs >= maxOf(maxAgeMs, TMP_STALE_FALLBACK_MS)) {
                    try {
                        Files.deleteIfExists(entry.path)
                    } catch (_: NoSuchFileException) {
                        // already removed
                    }
                }
                continue
            }
            if (ageMs < maxAgeMs) continue
            val pinFile = siblingPinPath(entry.path)
            synchronized(pinLock) {
                if (pinFile in scan.pinFiles || Files.isRegularFile(pinFile)) {
                    return@synchronized
                }
                try {
                    if (Files.deleteIfExists(entry.path)) {
                        deleted++
                    }
                } catch (_: NoSuchFileException) {
                    // already removed
                }
            }
        }
        pruneEmptyShardDirs()
        return deleted
    }

    override fun trimToMaxBytes(maxTotalBytes: Long): L2EvictionStats {
        require(maxTotalBytes >= 0L) { "maxTotalBytes must be >= 0" }
        val scan = scanStore(includeTmp = false)
        var totalBytes = scan.files.sumOf { it.size }
        var remainingEntries = scan.files.size
        if (totalBytes <= maxTotalBytes) {
            return L2EvictionStats(
                deletedEntries = 0,
                deletedBytes = 0L,
                remainingEntries = remainingEntries,
                remainingBytes = totalBytes,
            )
        }

        val sorted = scan.files.sortedWith(
            compareBy<StoredFile> { it.lastModifiedMs }
                .thenBy { it.path.toString() },
        )
        var deletedEntries = 0
        var deletedBytes = 0L
        for (entry in sorted) {
            if (totalBytes <= maxTotalBytes) break
            val pinFile = siblingPinPath(entry.path)
            synchronized(pinLock) {
                if (pinFile in scan.pinFiles || Files.isRegularFile(pinFile)) {
                    return@synchronized
                }
                try {
                    if (Files.deleteIfExists(entry.path)) {
                        totalBytes -= entry.size
                        deletedBytes += entry.size
                        deletedEntries++
                        remainingEntries--
                    }
                } catch (_: NoSuchFileException) {
                    // already removed
                }
            }
        }
        pruneEmptyShardDirs()
        return L2EvictionStats(
            deletedEntries = deletedEntries,
            deletedBytes = deletedBytes,
            remainingEntries = remainingEntries.coerceAtLeast(0),
            remainingBytes = totalBytes.coerceAtLeast(0L),
        )
    }

    override fun totalBytes(): Long = scanStore(includeTmp = false).files.sumOf { it.size }

    override fun entryCount(): Int = scanStore(includeTmp = false).files.size

    /**
     * Resolves [cacheKey] to a two-level SHA-256 sharded path strictly inside [rootDir].
     */
    fun pathFor(cacheKey: String): Path {
        require(cacheKey.isNotBlank()) { "cacheKey must not be blank" }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(cacheKey.toByteArray(Charsets.UTF_8))
        val hex = buildString(digest.size * 2) {
            for (b in digest) {
                val v = b.toInt() and 0xFF
                append(HEX_CHARS[v ushr 4])
                append(HEX_CHARS[v and 0x0F])
            }
        }
        val candidate = normalizedRoot
            .resolve(hex.substring(0, 2))
            .resolve(hex.substring(2, 4))
            .resolve("$hex.zst")
            .normalize()
        check(candidate.startsWith(normalizedRoot) && candidate != normalizedRoot) {
            "Resolved L2 path escaped cache root directory"
        }
        return candidate
    }

    private data class StoredFile(
        val path: Path,
        val size: Long,
        val lastModifiedMs: Long,
        val isTmp: Boolean,
    )

    private data class StoreScan(
        val files: List<StoredFile>,
        val pinFiles: Set<Path>,
    )

    private fun scanStore(includeTmp: Boolean): StoreScan {
        if (!Files.isDirectory(normalizedRoot)) return StoreScan(emptyList(), emptySet())
        val files = ArrayList<StoredFile>()
        val pinFiles = HashSet<Path>()
        Files.walk(normalizedRoot).use { stream ->
            stream.forEach { path ->
                val name = path.fileName?.toString() ?: return@forEach
                val isPin = name.endsWith(".pin")
                val isZst = name.endsWith(".zst")
                val isTmp = name.endsWith(".tmp")
                if (!isPin && !isZst && !(includeTmp && isTmp)) return@forEach
                try {
                    if (!Files.isRegularFile(path)) return@forEach
                    if (isPin) {
                        pinFiles.add(path.normalize())
                        return@forEach
                    }
                    val attrs = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java)
                    files.add(
                        StoredFile(
                            path = path.normalize(),
                            size = attrs.size(),
                            lastModifiedMs = attrs.lastModifiedTime().toMillis(),
                            isTmp = isTmp,
                        ),
                    )
                } catch (_: NoSuchFileException) {
                    // ignore concurrently removed file
                }
            }
        }
        return StoreScan(files, pinFiles)
    }

    private fun ensurePinTotalsLoadedLocked() {
        if (pinTotalsLoaded) return
        var entries = 0L
        var bytes = 0L
        if (Files.isDirectory(normalizedRoot)) {
            Files.walk(normalizedRoot).use { stream ->
                stream.forEach { path ->
                    val name = path.fileName?.toString() ?: return@forEach
                    if (!name.endsWith(".pin")) return@forEach
                    try {
                        if (!Files.isRegularFile(path)) return@forEach
                        val zstFile = siblingZstPath(path)
                        if (!Files.isRegularFile(zstFile)) return@forEach
                        if (readPinOwners(path).isEmpty()) return@forEach
                        entries++
                        bytes += safeFileSize(zstFile)
                    } catch (_: NoSuchFileException) {
                        // ignore concurrently removed file
                    }
                }
            }
        }
        cachedPinnedEntries = entries
        cachedPinnedBytes = bytes
        pinTotalsLoaded = true
    }

    private fun siblingPinPath(zstPath: Path): Path {
        val name = zstPath.fileName.toString()
        require(name.endsWith(".zst")) { "Expected .zst file path, got '$name'" }
        val candidate = zstPath.parent.resolve("${name.removeSuffix(".zst")}.pin").normalize()
        check(candidate.startsWith(normalizedRoot) && candidate != normalizedRoot) {
            "Resolved L2 pin path escaped cache root directory"
        }
        return candidate
    }

    private fun siblingZstPath(pinPath: Path): Path {
        val name = pinPath.fileName.toString()
        require(name.endsWith(".pin")) { "Expected .pin file path, got '$name'" }
        val candidate = pinPath.parent.resolve("${name.removeSuffix(".pin")}.zst").normalize()
        check(candidate.startsWith(normalizedRoot) && candidate != normalizedRoot) {
            "Resolved L2 data path escaped cache root directory"
        }
        return candidate
    }

    private fun hasNonEmptyPinLocked(pinFile: Path): Boolean =
        Files.isRegularFile(pinFile) && readPinOwners(pinFile).isNotEmpty()

    private fun readPinOwners(pinFile: Path): MutableSet<String> {
        if (!Files.isRegularFile(pinFile)) return sortedSetOf()
        return try {
            val owners = sortedSetOf<String>()
            Files.readAllLines(pinFile, Charsets.UTF_8).forEach { line ->
                val trimmed = line.trim()
                if (trimmed.isNotEmpty()) {
                    owners.add(trimmed)
                }
            }
            owners
        } catch (_: NoSuchFileException) {
            sortedSetOf()
        }
    }

    private fun writePinOwnersAtomic(pinFile: Path, owners: Set<String>) {
        val parent = pinFile.parent
        Files.createDirectories(parent)
        val tmp = parent.resolve(".${pinFile.fileName}.${UUID.randomUUID()}.tmp")
        try {
            Files.write(tmp, owners.joinToString("\n").toByteArray(Charsets.UTF_8))
            Files.setLastModifiedTime(tmp, FileTime.fromMillis(clockMs()))
            moveAtomicWithFallback(tmp, pinFile)
        } catch (t: Throwable) {
            try {
                Files.deleteIfExists(tmp)
            } catch (_: Exception) {
                // ignore cleanup errors
            }
            throw t
        }
    }

    private fun moveAtomicWithFallback(source: Path, target: Path) {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun safeFileSize(path: Path): Long = try {
        if (Files.isRegularFile(path)) Files.size(path) else 0L
    } catch (_: NoSuchFileException) {
        0L
    }

    private fun validatePinOwner(pinOwner: String): String {
        require(pinOwner.isNotBlank()) { "pinOwner must not be blank" }
        require('\n' !in pinOwner && '\r' !in pinOwner) { "pinOwner must not contain newline characters" }
        return pinOwner.trim()
    }

    private fun pruneEmptyShardDirs() {
        if (!normalizedRoot.exists()) return
        val dirs = ArrayList<Path>()
        Files.walk(normalizedRoot).use { stream ->
            stream.forEach { path ->
                if (path != normalizedRoot && Files.isDirectory(path)) {
                    dirs.add(path)
                }
            }
        }
        dirs.sortByDescending { it.nameCount }
        for (dir in dirs) {
            try {
                Files.list(dir).use { entries ->
                    if (!entries.findAny().isPresent) {
                        Files.deleteIfExists(dir)
                    }
                }
            } catch (_: Exception) {
                // ignore non-empty or concurrently deleted dir
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_ENTRY_BYTES: Int = 2 * 1024 * 1024
        private const val TMP_STALE_FALLBACK_MS: Long = 3_600_000L
        private val HEX_CHARS = "0123456789abcdef".toCharArray()
    }
}

/**
 * Two-tier cache: L1 Caffeine hot cache + L2 Zstd-compressed persistent store.
 * Supports both plain-text chapters and book TOC/metadata entries, enforces bounded
 * Zstd decompression, optional L2 TTL expiration on read, and raw-HTML rejection.
 */
class TwoTierChapterCache(
    private val l2: L2ChapterStore,
    maxL1Entries: Long = 2_000,
    l1ExpireAfterAccess: Duration = Duration.ofMinutes(20),
    private val compressionLevel: Int = 3,
    private val l2Ttl: Duration? = null,
    private val maxUncompressedBytes: Int = DEFAULT_MAX_UNCOMPRESSED_BYTES,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val rejectRawHtml: Boolean = true,
    private val contentMode: ChapterContentMode = ChapterContentMode.PLAIN_TEXT,
    private val maxPinnedBytes: Long = DEFAULT_MAX_PINNED_BYTES,
) : ChapterCache {

    init {
        require(maxL1Entries >= 0L) { "maxL1Entries must be >= 0" }
        require(maxUncompressedBytes > 0) { "maxUncompressedBytes must be > 0" }
        require(l2Ttl == null || !l2Ttl.isNegative) { "l2Ttl must not be negative" }
        require(maxPinnedBytes >= 0L) { "maxPinnedBytes must be >= 0" }
    }

    private val json = Json { ignoreUnknownKeys = true }

    private val l1HitCount = AtomicLong(0L)
    private val l1MissCount = AtomicLong(0L)
    private val l2HitCount = AtomicLong(0L)
    private val l2MissCount = AtomicLong(0L)
    private val tocL1HitCount = AtomicLong(0L)
    private val tocL1MissCount = AtomicLong(0L)

    private val l1 = Caffeine.newBuilder()
        .maximumSize(maxL1Entries)
        .expireAfterAccess(l1ExpireAfterAccess)
        .recordStats()
        .build<String, CachedChapter>()

    private val l1Toc = Caffeine.newBuilder()
        .maximumSize(maxOf(200L, maxL1Entries / 4))
        .expireAfterAccess(l1ExpireAfterAccess)
        .recordStats()
        .build<String, CachedToc>()

    override fun get(cacheKey: String): CachedChapter? =
        get(cacheKey, allowExpiredIfPinned = true)

    override fun get(cacheKey: String, allowExpiredIfPinned: Boolean): CachedChapter? {
        require(cacheKey.isNotBlank()) { "cacheKey must not be blank" }
        l1.getIfPresent(cacheKey)?.let { cached ->
            val expired = isExpired(cached.fetchedAt)
            if (!expired || (allowExpiredIfPinned && l2.isPinned(cacheKey))) {
                l1HitCount.incrementAndGet()
                return cached
            }
            if (allowExpiredIfPinned) {
                invalidate(cacheKey)
            }
            l1MissCount.incrementAndGet()
            return null
        }

        l1MissCount.incrementAndGet()
        val compressed = l2.get(cacheKey) ?: run {
            l2MissCount.incrementAndGet()
            return null
        }
        val chapter = try {
            val raw = decompressBounded(compressed)
            json.decodeFromString(CachedChapter.serializer(), raw.toString(Charsets.UTF_8))
        } catch (_: Exception) {
            l2MissCount.incrementAndGet()
            return null
        }
        if (chapter.cacheKey != cacheKey) {
            invalidate(cacheKey)
            l2MissCount.incrementAndGet()
            return null
        }
        if (isExpired(chapter.fetchedAt)) {
            if (!allowExpiredIfPinned) {
                l2MissCount.incrementAndGet()
                return null
            }
            if (!l2.isPinned(cacheKey)) {
                invalidate(cacheKey)
                l2MissCount.incrementAndGet()
                return null
            }
        }
        l2HitCount.incrementAndGet()
        l1.put(cacheKey, chapter)
        return chapter
    }

    override fun put(chapter: CachedChapter) {
        require(chapter.cacheKey.isNotBlank()) { "chapter.cacheKey must not be blank" }
        if (rejectRawHtml) {
            PlainTextGuard.assertNotRawHtml("chapter '${chapter.cacheKey}'", chapter.content, contentMode)
        }
        val raw = json.encodeToString(CachedChapter.serializer(), chapter).toByteArray(Charsets.UTF_8)
        require(raw.size <= maxUncompressedBytes) {
            "Uncompressed chapter payload (${raw.size} bytes) exceeds limit ($maxUncompressedBytes)"
        }
        val compressed = Zstd.compress(raw, compressionLevel)
        l2.put(chapter.cacheKey, compressed)
        l1.put(chapter.cacheKey, chapter)
    }

    override fun put(
        chapter: CachedChapter,
        pinned: Boolean,
        pinOwner: String?,
    ): Boolean {
        put(chapter)
        if (!pinned) return false
        val owner = pinOwner ?: L2ChapterStore.DEFAULT_PIN_OWNER
        return l2.pin(chapter.cacheKey, owner, maxPinnedBytes)
    }

    override fun pin(cacheKey: String, pinOwner: String): Boolean {
        require(cacheKey.isNotBlank()) { "cacheKey must not be blank" }
        return l2.pin(cacheKey, pinOwner, maxPinnedBytes)
    }

    override fun unpin(cacheKey: String, pinOwner: String): Boolean {
        require(cacheKey.isNotBlank()) { "cacheKey must not be blank" }
        return l2.unpin(cacheKey, pinOwner)
    }

    override fun unpinAll(cacheKeys: Collection<String>, pinOwner: String): Int {
        if (cacheKeys.isEmpty()) return 0
        val unique = HashSet<String>(cacheKeys.size)
        var unpinned = 0
        for (key in cacheKeys) {
            if (unique.add(key) && unpin(key, pinOwner)) {
                unpinned++
            }
        }
        return unpinned
    }

    override fun isPinned(cacheKey: String, pinOwner: String?): Boolean {
        require(cacheKey.isNotBlank()) { "cacheKey must not be blank" }
        return l2.isPinned(cacheKey, pinOwner)
    }

    override fun pinBytes(): Long = l2.pinnedBytes()

    override fun hasChapter(cacheKey: String): Boolean {
        require(cacheKey.isNotBlank()) { "cacheKey must not be blank" }
        val inL1 = l1.policy().getIfPresentQuietly(cacheKey)
        if (inL1 != null && !isExpired(inL1.fetchedAt)) {
            return true
        }
        if (l2.isPinned(cacheKey)) {
            return true
        }
        if (inL1 != null) {
            return false
        }
        val ttl = l2Ttl ?: return l2.exists(cacheKey)
        return l2.existsUnexpired(cacheKey, ttl, clockMs())
    }

    override fun contains(cacheKey: String): Boolean {
        require(cacheKey.isNotBlank()) { "cacheKey must not be blank" }
        l1.getIfPresent(cacheKey)?.let { cached ->
            return if (!isExpired(cached.fetchedAt) || l2.isPinned(cacheKey)) {
                true
            } else {
                invalidate(cacheKey)
                false
            }
        }
        l1Toc.getIfPresent(cacheKey)?.let { cached ->
            return if (!isExpired(cached.fetchedAt) || l2.isPinned(cacheKey)) {
                true
            } else {
                invalidateToc(cacheKey)
                false
            }
        }
        return if (l2Ttl == null) {
            l2.exists(cacheKey)
        } else if (l2.isPinned(cacheKey)) {
            true
        } else {
            // Check fetchedAt against TTL when configured
            if (ChapterCacheKey.isTocKey(cacheKey)) {
                getToc(cacheKey) != null
            } else {
                get(cacheKey) != null
            }
        }
    }

    override fun invalidate(cacheKey: String) {
        l1.invalidate(cacheKey)
        l2.delete(cacheKey)
    }

    override fun getToc(cacheKey: String): CachedToc? {
        require(cacheKey.isNotBlank()) { "cacheKey must not be blank" }
        l1Toc.getIfPresent(cacheKey)?.let { cached ->
            if (!isExpired(cached.fetchedAt) || l2.isPinned(cacheKey)) {
                tocL1HitCount.incrementAndGet()
                return cached
            }
            invalidateToc(cacheKey)
            tocL1MissCount.incrementAndGet()
            return null
        }

        tocL1MissCount.incrementAndGet()
        val compressed = l2.get(cacheKey) ?: run {
            l2MissCount.incrementAndGet()
            return null
        }
        val toc = try {
            val raw = decompressBounded(compressed)
            json.decodeFromString(CachedToc.serializer(), raw.toString(Charsets.UTF_8))
        } catch (_: Exception) {
            l2MissCount.incrementAndGet()
            return null
        }
        if (toc.cacheKey != cacheKey || (isExpired(toc.fetchedAt) && !l2.isPinned(cacheKey))) {
            invalidateToc(cacheKey)
            l2MissCount.incrementAndGet()
            return null
        }
        l2HitCount.incrementAndGet()
        l1Toc.put(cacheKey, toc)
        return toc
    }

    override fun putToc(toc: CachedToc) {
        require(toc.cacheKey.isNotBlank()) { "toc.cacheKey must not be blank" }
        require(toc.bookKey.isNotBlank()) { "toc.bookKey must not be blank" }
        require(toc.sourceId.isNotBlank()) { "toc.sourceId must not be blank" }
        if (rejectRawHtml && toc.intro != null) {
            PlainTextGuard.assertNotRawHtml("TOC intro '${toc.cacheKey}'", toc.intro, contentMode)
        }
        val raw = json.encodeToString(CachedToc.serializer(), toc).toByteArray(Charsets.UTF_8)
        require(raw.size <= maxUncompressedBytes) {
            "Uncompressed TOC payload (${raw.size} bytes) exceeds limit ($maxUncompressedBytes)"
        }
        val compressed = Zstd.compress(raw, compressionLevel)
        l2.put(toc.cacheKey, compressed)
        l1Toc.put(toc.cacheKey, toc)
    }

    override fun invalidateToc(cacheKey: String) {
        l1Toc.invalidate(cacheKey)
        l2.delete(cacheKey)
    }

    override fun evictExpired(maxAge: Duration, nowMs: Long): Int {
        require(!maxAge.isNegative) { "maxAge must not be negative" }
        val maxAgeMs = maxAge.toMillis()
        l1.asMap().entries.removeIf { (key, value) ->
            nowMs - value.fetchedAt >= maxAgeMs && !l2.isPinned(key)
        }
        l1Toc.asMap().entries.removeIf { (key, value) ->
            nowMs - value.fetchedAt >= maxAgeMs && !l2.isPinned(key)
        }
        return l2.evictExpired(maxAge, nowMs)
    }

    override fun trimL2ToMaxBytes(maxTotalBytes: Long): L2EvictionStats =
        l2.trimToMaxBytes(maxTotalBytes)

    override fun stats(): CacheStatsSnapshot {
        l1.cleanUp()
        return CacheStatsSnapshot(
            l1HitCount = l1HitCount.get(),
            l1MissCount = l1MissCount.get(),
            l1EvictionCount = l1.stats().evictionCount(),
            l2HitCount = l2HitCount.get(),
            l2MissCount = l2MissCount.get(),
            l2EntryCount = l2.entryCount(),
            l2TotalBytes = l2.totalBytes(),
            tocL1HitCount = tocL1HitCount.get(),
            tocL1MissCount = tocL1MissCount.get(),
            pinnedEntries = l2.pinnedEntryCount(),
            pinnedBytes = l2.pinnedBytes(),
        )
    }

    private fun isExpired(fetchedAtMs: Long): Boolean {
        val ttl = l2Ttl ?: return false
        return clockMs() - fetchedAtMs >= ttl.toMillis()
    }

    private fun decompressBounded(compressed: ByteArray): ByteArray {
        val frameSize = Zstd.getFrameContentSize(compressed)
        if (frameSize > maxUncompressedBytes.toLong()) {
            throw IllegalStateException(
                "Zstd frame content size ($frameSize) exceeds limit ($maxUncompressedBytes)",
            )
        }
        if (frameSize > 0L) {
            return Zstd.decompress(compressed, frameSize.toInt())
        }
        if (frameSize == 0L) {
            return ByteArray(0)
        }
        // Fallback for frames without content size header: stream with hard cap.
        ZstdInputStream(ByteArrayInputStream(compressed)).use { zin ->
            val buffer = ByteArray(8192)
            val out = ByteArrayOutputStream()
            var total = 0
            while (true) {
                val read = zin.read(buffer)
                if (read == -1) break
                total += read
                if (total > maxUncompressedBytes) {
                    throw IllegalStateException(
                        "Decompressed Zstd payload exceeded limit ($maxUncompressedBytes)",
                    )
                }
                out.write(buffer, 0, read)
            }
            return out.toByteArray()
        }
    }

    companion object {
        const val DEFAULT_MAX_UNCOMPRESSED_BYTES: Int = 4 * 1024 * 1024
        const val DEFAULT_MAX_PINNED_BYTES: Long = 512L * 1024L * 1024L
    }
}
