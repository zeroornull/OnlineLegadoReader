package com.onlinereader.localbook

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

@Serializable
data class TxtChapterIndexEntry(
    val index: Int,
    val title: String,
    val byteStart: Long,
    val byteEnd: Long, // exclusive UTF-8 byte offset inside normalized UTF-8 file
    val charCount: Int,
)

@Serializable
data class TxtBookIndex(
    val version: Int = INDEX_VERSION,
    val bookId: String,
    val storedFilename: String,
    val originalFilename: String,
    val detectedCharset: String,
    val normalizedCharset: String = "UTF-8",
    val sha256: String,
    val normalizedSha256: String,
    val originalSizeBytes: Long,
    val fileSizeBytes: Long,
    val totalChars: Long,
    val inferredTitle: String,
    val inferredAuthor: String? = null,
    val usedFallbackChunking: Boolean = false,
    val chapters: List<TxtChapterIndexEntry>,
) {
    companion object {
        const val INDEX_VERSION: Int = 1
    }
}

@Serializable
data class TxtChapterPage(
    val bookId: String,
    val totalChapters: Int,
    val offset: Int,
    val limit: Int,
    val chapters: List<TxtChapterIndexEntry>,
)

@Serializable
data class TxtChapterContent(
    val index: Int,
    val title: String,
    val content: String,
    val charCount: Int,
    val byteStart: Long,
    val byteEnd: Long,
)

data class LocalTxtIngestResult(
    val bookId: String,
    val storedFilename: String,
    val filePath: Path,
    val indexFilename: String,
    val indexPath: Path,
    val sha256: String,
    val normalizedSha256: String,
    val originalSizeBytes: Long,
    val fileSizeBytes: Long,
    val detectedCharset: String,
    val chapterCount: Int,
    val totalChars: Long,
    val inferredTitle: String,
    val inferredAuthor: String?,
    val usedFallbackChunking: Boolean,
)

/**
 * Streaming TXT ingestion, persistent UTF-8 byte-offset chapter indexing, and O(1) random reads.
 *
 * All uploaded files are decoded using the detected charset and normalized to UTF-8 with `\n`
 * line endings in a single streaming pass while recording exact UTF-8 byte offsets per chapter.
 * Random chapter reads use `FileChannel.read(buffer, byteStart)` so reading chapter 3000 costs
 * the same O(1) disk seek as reading chapter 0 and can never split a multi-byte character.
 */
class TxtBookIndexService(
    private val storage: LocalBookStorage,
    private val fallbackMinChunkChars: Int = 8_000,
    private val fallbackTargetChunkChars: Int = 10_000,
    private val fallbackMaxChunkChars: Int = 12_000,
    private val maxSingleChapterChars: Int = 200_000,
    private val maxLineChars: Int = TxtChapterSplitter.DEFAULT_MAX_LINE_CHARS,
    private val maxChapterReadBytes: Long = 4L * 1024 * 1024,
    private val maxChapters: Int = DEFAULT_MAX_CHAPTERS,
    private val maxIndexBytes: Long = DEFAULT_MAX_INDEX_BYTES,
) {
    init {
        require(fallbackMinChunkChars in 1..fallbackTargetChunkChars) {
            "fallbackMinChunkChars must be in 1..fallbackTargetChunkChars"
        }
        require(fallbackTargetChunkChars <= fallbackMaxChunkChars) {
            "fallbackTargetChunkChars must be <= fallbackMaxChunkChars"
        }
        require(maxSingleChapterChars >= fallbackMaxChunkChars) {
            "maxSingleChapterChars must be >= fallbackMaxChunkChars"
        }
        require(maxChapters > 0) {
            "maxChapters must be positive"
        }
        require(maxIndexBytes in 1L until MAX_LOADABLE_INDEX_BYTES) {
            "maxIndexBytes must be in 1 until $MAX_LOADABLE_INDEX_BYTES"
        }
    }

    /**
     * Streams, validates, detects charset, normalizes to UTF-8, indexes chapters, and stores
     * `<bookId>.txt` + `<bookId>.idx.json` atomically inside [storage].
     */
    fun ingestTxt(
        inputStream: InputStream,
        originalFilename: String,
        maxBytes: Long = 50L * 1024 * 1024,
        bookId: String = storage.allocateBookId(),
        usedBytes: Long = 0L,
        maxQuotaBytes: Long? = null,
    ): LocalTxtIngestResult {
        val safeOriginalName = sanitizeOriginalFilename(originalFilename)
        if (!safeOriginalName.lowercase().endsWith(".txt")) {
            throw BookValidationException("Only .txt files are accepted for TXT uploads")
        }
        if (maxBytes <= 0L) {
            throw BookValidationException("Upload byte limit must be positive")
        }
        storage.txtFilename(bookId)
        storage.indexFilename(bookId)

        val rawTemp = storage.streamToTempFile(inputStream, maxBytes, prefix = "txt-raw-")
        return ingestTxtFromFileInternal(
            rawTempFile = rawTemp.path,
            originalFilename = safeOriginalName,
            maxBytes = maxBytes,
            bookId = bookId,
            usedBytes = usedBytes,
            maxQuotaBytes = maxQuotaBytes,
            deleteSourceOnFinish = true,
            knownSizeBytes = rawTemp.sizeBytes,
            knownSha256 = rawTemp.sha256,
        )
    }

    /**
     * Validates, detects charset, normalizes to UTF-8, indexes chapters, and stores `<bookId>.txt` +
     * `<bookId>.idx.json` directly from an already-staged [rawTempFile] without creating a duplicate
     * raw copy on disk.
     *
     * When [deleteSourceOnFinish] is `true`, [rawTempFile] is deleted once read or on failure.
     */
    fun ingestTxtFromFile(
        rawTempFile: Path,
        originalFilename: String,
        maxBytes: Long = 50L * 1024 * 1024,
        bookId: String = storage.allocateBookId(),
        usedBytes: Long = 0L,
        maxQuotaBytes: Long? = null,
        deleteSourceOnFinish: Boolean = false,
    ): LocalTxtIngestResult = ingestTxtFromFileInternal(
        rawTempFile = rawTempFile,
        originalFilename = originalFilename,
        maxBytes = maxBytes,
        bookId = bookId,
        usedBytes = usedBytes,
        maxQuotaBytes = maxQuotaBytes,
        deleteSourceOnFinish = deleteSourceOnFinish,
        knownSizeBytes = null,
        knownSha256 = null,
    )

    private fun ingestTxtFromFileInternal(
        rawTempFile: Path,
        originalFilename: String,
        maxBytes: Long,
        bookId: String,
        usedBytes: Long,
        maxQuotaBytes: Long?,
        deleteSourceOnFinish: Boolean,
        knownSizeBytes: Long?,
        knownSha256: String?,
    ): LocalTxtIngestResult {
        var normalizedTemp: Path? = null
        var committedTxt = false
        var sourceDeleted = false

        try {
            val safeOriginalName = sanitizeOriginalFilename(originalFilename)
            if (!safeOriginalName.lowercase().endsWith(".txt")) {
                throw BookValidationException("Only .txt files are accepted for TXT uploads")
            }
            if (maxBytes <= 0L) {
                throw BookValidationException("Upload byte limit must be positive")
            }
            val storedTxtName = storage.txtFilename(bookId)
            val storedIdxName = storage.indexFilename(bookId)

            if (!Files.isRegularFile(rawTempFile, LinkOption.NOFOLLOW_LINKS)) {
                throw BookValidationException("Uploaded TXT temp file does not exist or is invalid")
            }

            val rawSizeBytes = knownSizeBytes ?: Files.size(rawTempFile)
            if (rawSizeBytes <= 0L) {
                throw BookValidationException("Uploaded TXT file is empty")
            }
            if (rawSizeBytes > maxBytes) {
                throw BookValidationException("Upload exceeds maximum allowed size ($maxBytes bytes)")
            }
            if (maxQuotaBytes != null) {
                storage.checkUserQuota(usedBytes, rawSizeBytes, maxQuotaBytes)
            }

            val rawSha256 = knownSha256 ?: storage.computeSha256(rawTempFile)
            val detectedCharset = TxtChapterSplitter.detectCharset(rawTempFile)
            val maxNormalizedBytes = if (maxBytes > Long.MAX_VALUE / 3L) Long.MAX_VALUE else maxBytes * 3L

            normalizedTemp = storage.createStagingTempFile("txt-utf8-")
            val buildResult = normalizeAndIndex(
                rawPath = rawTempFile,
                normalizedPath = normalizedTemp,
                charset = detectedCharset,
                maxNormalizedBytes = maxNormalizedBytes,
            )

            // Release the staged raw upload as soon as normalization finishes to minimize peak disk usage.
            if (deleteSourceOnFinish) {
                sourceDeleted = deleteRegularOrSymlinkQuietly(rawTempFile)
            }

            if (buildResult.totalNonWhitespaceChars == 0L) {
                throw BookValidationException("Uploaded TXT file contains no readable text")
            }
            if (maxQuotaBytes != null) {
                storage.checkUserQuota(usedBytes, buildResult.normalizedSizeBytes, maxQuotaBytes)
            }

            val (inferredTitle, inferredAuthor) = inferTitleAndAuthor(
                originalFilename = safeOriginalName,
                preambleLines = buildResult.preambleLines,
            )

            fun buildIndex(chapters: List<TxtChapterIndexEntry>, usedFallback: Boolean): TxtBookIndex =
                TxtBookIndex(
                    version = TxtBookIndex.INDEX_VERSION,
                    bookId = bookId,
                    storedFilename = storedTxtName,
                    originalFilename = safeOriginalName,
                    detectedCharset = detectedCharset.name(),
                    normalizedCharset = "UTF-8",
                    sha256 = rawSha256,
                    normalizedSha256 = buildResult.normalizedSha256,
                    originalSizeBytes = rawSizeBytes,
                    fileSizeBytes = buildResult.normalizedSizeBytes,
                    totalChars = buildResult.totalChars,
                    inferredTitle = inferredTitle,
                    inferredAuthor = inferredAuthor,
                    usedFallbackChunking = usedFallback,
                    chapters = chapters,
                )

            var chosenChapters = buildResult.chapters
            var usedFallback = buildResult.usedFallbackChunking
            var bookIndex = buildIndex(chosenChapters, usedFallback)
            var indexBytes = json.encodeToString(bookIndex).toByteArray(Charsets.UTF_8)

            // Guarantee .idx.json stays strictly within maxIndexBytes and maxChapters.
            if (!usedFallback && (chosenChapters.size > maxChapters || indexBytes.size.toLong() > maxIndexBytes)) {
                val fallback = buildResult.fallbackChapters
                    ?: throw BookValidationException(
                        "TXT chapter index exceeds safety limit (chapters=${chosenChapters.size}/$maxChapters, bytes=${indexBytes.size}/$maxIndexBytes)",
                    )
                chosenChapters = fallback
                usedFallback = true
                bookIndex = buildIndex(chosenChapters, true)
                indexBytes = json.encodeToString(bookIndex).toByteArray(Charsets.UTF_8)
            }

            if (chosenChapters.size > maxChapters || indexBytes.size.toLong() > maxIndexBytes) {
                throw BookValidationException(
                    "TXT chapter index exceeds safety limit (chapters=${chosenChapters.size}/$maxChapters, bytes=${indexBytes.size}/$maxIndexBytes)",
                )
            }

            val finalTxtPath = storage.moveStagedFile(normalizedTemp, storedTxtName)
            normalizedTemp = null
            committedTxt = true
            val finalIdxPath = storage.storeSidecarBytes(storedIdxName, indexBytes)

            return LocalTxtIngestResult(
                bookId = bookId,
                storedFilename = storedTxtName,
                filePath = finalTxtPath,
                indexFilename = storedIdxName,
                indexPath = finalIdxPath,
                sha256 = rawSha256,
                normalizedSha256 = buildResult.normalizedSha256,
                originalSizeBytes = rawSizeBytes,
                fileSizeBytes = buildResult.normalizedSizeBytes,
                detectedCharset = detectedCharset.name(),
                chapterCount = chosenChapters.size,
                totalChars = buildResult.totalChars,
                inferredTitle = inferredTitle,
                inferredAuthor = inferredAuthor,
                usedFallbackChunking = usedFallback,
            )
        } catch (t: Throwable) {
            if (committedTxt) {
                try {
                    storage.deleteBookById(bookId)
                } catch (_: Exception) {
                    // Best-effort rollback of partially committed book files
                }
            }
            throw t
        } finally {
            if (deleteSourceOnFinish && !sourceDeleted) {
                deleteRegularOrSymlinkQuietly(rawTempFile)
            }
            if (normalizedTemp != null) {
                Files.deleteIfExists(normalizedTemp)
            }
        }
    }

    fun loadIndexByBookId(bookId: String): TxtBookIndex {
        val indexPath = storage.resolveSafe(storage.indexFilename(bookId))
        return loadIndex(indexPath)
    }

    fun loadIndex(indexPath: Path): TxtBookIndex = Companion.loadIndex(indexPath)

    fun listChaptersByBookId(bookId: String, offset: Int = 0, limit: Int = 100): TxtChapterPage {
        val indexPath = storage.resolveSafe(storage.indexFilename(bookId))
        return listChapters(indexPath, offset, limit)
    }

    fun listChapters(indexPath: Path, offset: Int = 0, limit: Int = 100): TxtChapterPage =
        Companion.listChapters(indexPath, offset, limit)

    fun readChapter(bookId: String, chapterIndex: Int): TxtChapterContent {
        val index = loadIndexByBookId(bookId)
        val txtPath = storage.resolveSafe(index.storedFilename)
        return readChapterFromIndex(txtPath, index, chapterIndex, maxChapterReadBytes)
    }

    fun readChapter(indexPath: Path, chapterIndex: Int): TxtChapterContent {
        verifyInsideStorage(indexPath)
        val index = loadIndex(indexPath)
        val txtPath = storage.resolveSafe(index.storedFilename)
        return readChapterFromIndex(txtPath, index, chapterIndex, maxChapterReadBytes)
    }

    private fun verifyInsideStorage(path: Path) {
        if (!Files.isRegularFile(path)) {
            throw BookValidationException("TXT index file does not exist")
        }
        val realRoot = storage.rootPath()
        val realPath = path.toRealPath()
        if (!realPath.startsWith(realRoot) || realPath.parent != realRoot) {
            throw BookValidationException("Index path is outside configured book storage")
        }
    }

    private fun normalizeAndIndex(
        rawPath: Path,
        normalizedPath: Path,
        charset: Charset,
        maxNormalizedBytes: Long,
    ): NormalizeBuildResult {
        val digest = MessageDigest.getInstance("SHA-256")
        val headingBuilder = ChapterAccumulator()
        val fallbackBuilder = FallbackChunkAccumulator(
            minChars = fallbackMinChunkChars,
            targetChars = fallbackTargetChunkChars,
            maxChars = fallbackMaxChunkChars,
            maxChunks = maxChapters,
            maxIndexBytes = maxIndexBytes,
        )
        val preambleLines = mutableListOf<String>()

        var currentByteOffset = 0L
        var totalChars = 0L
        var totalNonWhitespaceChars = 0L
        var sawHeading = false
        var headingOverflowed = false
        var estimatedHeadingIndexBytes = INDEX_ENVELOPE_OVERHEAD_BYTES
        var lineIndex = 0
        val effectiveMaxLineChars = minOf(maxLineChars, fallbackMaxChunkChars).coerceAtLeast(16)

        var currentChapterTitle: String? = null
        var currentChapterStartByte = 0L
        var currentChapterStartChar = 0L
        var currentChapterLastNonBlankEndByte = 0L
        var currentChapterLastNonBlankEndChar = 0L
        var currentChapterSubPart = 0
        var currentChapterBaseTitle = ""

        val chapters = mutableListOf<TxtChapterIndexEntry>()

        fun tripHeadingOverflow() {
            headingOverflowed = true
            currentChapterTitle = null
            chapters.clear()
            if (fallbackBuilder.isOverflowed) {
                throw BookValidationException(
                    "TXT chapter index exceeds safety limit (maxChapters=$maxChapters, maxIndexBytes=$maxIndexBytes)",
                )
            }
        }

        fun emitChapter(title: String, byteStart: Long, byteEnd: Long, charCount: Long) {
            if (headingOverflowed || byteEnd < byteStart) return
            val entry = TxtChapterIndexEntry(
                index = chapters.size,
                title = title,
                byteStart = byteStart,
                byteEnd = byteEnd,
                charCount = charCount.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
            )
            val nextBytes = estimatedHeadingIndexBytes + estimateJsonEntryBytes(entry)
            if (chapters.size >= maxChapters || nextBytes > maxIndexBytes) {
                tripHeadingOverflow()
                return
            }
            estimatedHeadingIndexBytes = nextBytes
            chapters.add(entry)
        }

        fun closeCurrentHeadingChapter() {
            if (headingOverflowed) {
                currentChapterTitle = null
                return
            }
            val activeTitle = currentChapterTitle ?: return
            emitChapter(
                title = activeTitle,
                byteStart = currentChapterStartByte,
                byteEnd = currentChapterLastNonBlankEndByte,
                charCount = currentChapterLastNonBlankEndChar - currentChapterStartChar,
            )
            currentChapterTitle = null
        }

        BufferedOutputStream(
            Files.newOutputStream(
                normalizedPath,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING,
            ),
            16_384,
        ).use { out ->
            TxtChapterSplitter.openBoundedReader(rawPath, charset, maxLineChars = effectiveMaxLineChars).use { reader ->
                while (true) {
                    val segment = reader.readSegment() ?: break
                    val lineText = if (lineIndex == 0) segment.text.removePrefix("\uFEFF") else segment.text
                    val isBlank = lineText.isBlank()

                    if (lineIndex < 30 && !sawHeading && preambleLines.size < 30 && !isBlank) {
                        preambleLines.add(TxtChapterSplitter.cleanTitle(lineText, maxLength = 160))
                    }

                    val textBytes = lineText.toByteArray(Charsets.UTF_8)
                    val writeNewline = segment.endsWithNewline
                    val segmentBytesLen = textBytes.size.toLong() + (if (writeNewline) 1L else 0L)
                    if (currentByteOffset + segmentBytesLen > maxNormalizedBytes) {
                        throw BookValidationException(
                            "Normalized TXT size exceeds safety limit ($maxNormalizedBytes bytes)",
                        )
                    }

                    val lineStartByte = currentByteOffset
                    val lineStartChar = totalChars

                    out.write(textBytes)
                    digest.update(textBytes)
                    if (writeNewline) {
                        out.write('\n'.code)
                        digest.update(NEWLINE_BYTE)
                    }

                    val lineEndByteWithoutNewline = lineStartByte + textBytes.size
                    val lineEndCharWithoutNewline = lineStartChar + lineText.length
                    currentByteOffset += segmentBytesLen
                    totalChars += lineText.length.toLong() + (if (writeNewline) 1L else 0L)
                    if (!isBlank) {
                        totalNonWhitespaceChars += lineText.count { !it.isWhitespace() }
                    }

                    // Always keep paragraph-boundary fallback chunks ready so an oversized heading index
                    // can fall back seamlessly in a single streaming pass without re-reading disk.
                    fallbackBuilder.observeLine(
                        lineStartByte = lineStartByte,
                        lineStartChar = lineStartChar,
                        lineEndByteWithoutNewline = lineEndByteWithoutNewline,
                        lineEndCharWithoutNewline = lineEndCharWithoutNewline,
                        isBlank = isBlank,
                        isContinuation = segment.isContinuation,
                    )
                    if (headingOverflowed && fallbackBuilder.isOverflowed) {
                        throw BookValidationException(
                            "TXT chapter index exceeds safety limit (maxChapters=$maxChapters, maxIndexBytes=$maxIndexBytes)",
                        )
                    }

                    if (!headingOverflowed) {
                        // Check chapter headings only on physical line starts
                        val headingTitle = if (!segment.isContinuation) {
                            TxtChapterSplitter.matchChapterTitle(lineText)
                        } else {
                            null
                        }

                        if (headingTitle != null) {
                            if (!sawHeading) {
                                sawHeading = true
                                // Save non-blank preamble as 前言
                                if (headingBuilder.hasNonBlankContent) {
                                    emitChapter(
                                        title = "前言",
                                        byteStart = headingBuilder.startByte,
                                        byteEnd = headingBuilder.lastNonBlankEndByte,
                                        charCount = headingBuilder.lastNonBlankEndChar - headingBuilder.startChar,
                                    )
                                }
                            } else {
                                closeCurrentHeadingChapter()
                            }
                            if (!headingOverflowed) {
                                currentChapterBaseTitle = headingTitle
                                currentChapterSubPart = 1
                                currentChapterTitle = headingTitle
                                currentChapterStartByte = lineStartByte
                                currentChapterStartChar = lineStartChar
                                currentChapterLastNonBlankEndByte = lineEndByteWithoutNewline
                                currentChapterLastNonBlankEndChar = lineEndCharWithoutNewline
                            }
                        } else if (!sawHeading) {
                            headingBuilder.observeLine(
                                lineStartByte = lineStartByte,
                                lineStartChar = lineStartChar,
                                lineEndByteWithoutNewline = lineEndByteWithoutNewline,
                                lineEndCharWithoutNewline = lineEndCharWithoutNewline,
                                isBlank = isBlank,
                            )
                        } else {
                            // Inside an explicit heading chapter; guard against huge single-chapter files
                            val activeCharsIfAdded = lineEndCharWithoutNewline - currentChapterStartChar
                            if (!isBlank && activeCharsIfAdded > maxSingleChapterChars && currentChapterLastNonBlankEndByte > currentChapterStartByte) {
                                // Split current oversized chapter cleanly at the previous line boundary
                                val firstTitle = if (currentChapterSubPart == 1) {
                                    TxtChapterSplitter.cleanTitle("$currentChapterBaseTitle (1)")
                                } else {
                                    currentChapterTitle!!
                                }
                                emitChapter(
                                    title = firstTitle,
                                    byteStart = currentChapterStartByte,
                                    byteEnd = currentChapterLastNonBlankEndByte,
                                    charCount = currentChapterLastNonBlankEndChar - currentChapterStartChar,
                                )
                                if (!headingOverflowed) {
                                    currentChapterSubPart++
                                    currentChapterTitle = TxtChapterSplitter.cleanTitle("$currentChapterBaseTitle ($currentChapterSubPart)")
                                    currentChapterStartByte = lineStartByte
                                    currentChapterStartChar = lineStartChar
                                }
                            }
                            if (!isBlank && !headingOverflowed) {
                                currentChapterLastNonBlankEndByte = lineEndByteWithoutNewline
                                currentChapterLastNonBlankEndChar = lineEndCharWithoutNewline
                            }
                        }
                    }

                    lineIndex++
                }
            }
            out.flush()
        }

        val fallbackChapters = fallbackBuilder.finish()
        if (sawHeading && !headingOverflowed) {
            closeCurrentHeadingChapter()
        }

        val useHeading = sawHeading && !headingOverflowed
        val finalChapters = if (useHeading) {
            chapters
        } else {
            fallbackChapters ?: throw BookValidationException(
                "TXT chapter index exceeds safety limit (maxChapters=$maxChapters, maxIndexBytes=$maxIndexBytes)",
            )
        }

        return NormalizeBuildResult(
            chapters = finalChapters,
            fallbackChapters = fallbackChapters,
            usedFallbackChunking = !useHeading,
            normalizedSizeBytes = currentByteOffset,
            normalizedSha256 = digest.digest().toHexLower(),
            totalChars = totalChars,
            totalNonWhitespaceChars = totalNonWhitespaceChars,
            preambleLines = preambleLines,
        )
    }

    private class ChapterAccumulator {
        var hasNonBlankContent: Boolean = false
        var startByte: Long = 0L
        var startChar: Long = 0L
        var lastNonBlankEndByte: Long = 0L
        var lastNonBlankEndChar: Long = 0L

        fun observeLine(
            lineStartByte: Long,
            lineStartChar: Long,
            lineEndByteWithoutNewline: Long,
            lineEndCharWithoutNewline: Long,
            isBlank: Boolean,
        ) {
            if (isBlank) return
            if (!hasNonBlankContent) {
                hasNonBlankContent = true
                startByte = lineStartByte
                startChar = lineStartChar
            }
            lastNonBlankEndByte = lineEndByteWithoutNewline
            lastNonBlankEndChar = lineEndCharWithoutNewline
        }
    }

    /**
     * Paragraph-boundary fallback chunker for headerless TXT files.
     * Targets ~[targetChars] (default 10,000) chars per chunk:
     * - After [minChars] (default 8,000), splits cleanly at the next blank line (paragraph boundary).
     * - After [targetChars] (default 10,000), splits at the next line boundary even without blank lines.
     * - At [maxChars] (default 12,000), splits at the current segment boundary (huge single-line guard).
     */
    private class FallbackChunkAccumulator(
        private val minChars: Int,
        private val targetChars: Int,
        private val maxChars: Int,
        private val maxChunks: Int,
        private val maxIndexBytes: Long,
    ) {
        private val chunks = mutableListOf<TxtChapterIndexEntry>()
        private var inChunk = false
        private var startByte = 0L
        private var startChar = 0L
        private var lastNonBlankEndByte = 0L
        private var lastNonBlankEndChar = 0L
        private var estimatedBytes = INDEX_ENVELOPE_OVERHEAD_BYTES
        var isOverflowed: Boolean = false
            private set

        fun observeLine(
            lineStartByte: Long,
            lineStartChar: Long,
            lineEndByteWithoutNewline: Long,
            lineEndCharWithoutNewline: Long,
            isBlank: Boolean,
            isContinuation: Boolean,
        ) {
            if (isOverflowed) return
            if (!inChunk) {
                if (isBlank) return
                inChunk = true
                startByte = lineStartByte
                startChar = lineStartChar
                lastNonBlankEndByte = lineEndByteWithoutNewline
                lastNonBlankEndChar = lineEndCharWithoutNewline
                return
            }

            val currentLen = lastNonBlankEndChar - startChar
            if (isBlank) {
                if (currentLen >= minChars) {
                    emitCurrent()
                }
                return
            }

            val candidateLen = lineEndCharWithoutNewline - startChar
            if (candidateLen > maxChars || (currentLen >= targetChars && !isContinuation)) {
                emitCurrent()
                if (isOverflowed) return
                inChunk = true
                startByte = lineStartByte
                startChar = lineStartChar
                lastNonBlankEndByte = lineEndByteWithoutNewline
                lastNonBlankEndChar = lineEndCharWithoutNewline
                return
            }

            lastNonBlankEndByte = lineEndByteWithoutNewline
            lastNonBlankEndChar = lineEndCharWithoutNewline
        }

        fun finish(): List<TxtChapterIndexEntry>? {
            if (inChunk && !isOverflowed) {
                emitCurrent()
            }
            return if (isOverflowed) null else chunks
        }

        private fun emitCurrent() {
            val charCount = (lastNonBlankEndChar - startChar).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
            val entry = TxtChapterIndexEntry(
                index = chunks.size,
                title = "第 ${chunks.size + 1} 节",
                byteStart = startByte,
                byteEnd = lastNonBlankEndByte,
                charCount = charCount,
            )
            val nextBytes = estimatedBytes + estimateJsonEntryBytes(entry)
            if (chunks.size >= maxChunks || nextBytes > maxIndexBytes) {
                isOverflowed = true
                chunks.clear()
                inChunk = false
                return
            }
            estimatedBytes = nextBytes
            chunks.add(entry)
            inChunk = false
        }
    }

    private data class NormalizeBuildResult(
        val chapters: List<TxtChapterIndexEntry>,
        val fallbackChapters: List<TxtChapterIndexEntry>?,
        val usedFallbackChunking: Boolean,
        val normalizedSizeBytes: Long,
        val normalizedSha256: String,
        val totalChars: Long,
        val totalNonWhitespaceChars: Long,
        val preambleLines: List<String>,
    )

    companion object {
        const val DEFAULT_MAX_CHAPTERS: Int = 50_000
        const val MAX_LOADABLE_INDEX_BYTES: Long = 32L * 1024 * 1024
        const val DEFAULT_MAX_INDEX_BYTES: Long = 16L * 1024 * 1024
        private const val INDEX_ENVELOPE_OVERHEAD_BYTES: Long = 512L
        private val NEWLINE_BYTE = byteArrayOf('\n'.code.toByte())
        private val json = Json {
            ignoreUnknownKeys = true
            prettyPrint = false
        }

        private const val MAX_STANDALONE_TITLE_PREAMBLE_LINES: Int = 12

        private val authorLineRegex = Regex("""^(?:作者|Author|撰文|著)\s*[:：]\s*(.+)$""", RegexOption.IGNORE_CASE)
        private val titleLineRegex = Regex("""^(?:书名|書名|Title)\s*[:：]\s*(.+)$""", RegexOption.IGNORE_CASE)
        private val standaloneBookTitleRegex = Regex(
            """^《([^《》]{1,80})》(?:\s*(?:作者|Author|撰文|著)\s*[:：]\s*(.+)|\s+by(?:\s*[:：]\s*|\s+)(.+))?$""",
            RegexOption.IGNORE_CASE,
        )
        private val filenameAuthorRegex = Regex("""作者\s*[:：\s]\s*([^\s/\\|_()（）\[\]]{1,40})""")
        private val filenameBookMarkRegex = Regex("""《([^》]{1,80})》""")

        private fun deleteRegularOrSymlinkQuietly(path: Path): Boolean = runCatching {
            if (Files.isSymbolicLink(path) || Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                Files.deleteIfExists(path)
            } else {
                false
            }
        }.getOrDefault(false)

        private fun estimateJsonEntryBytes(entry: TxtChapterIndexEntry): Long {
            // Fixed syntax: {"index":,"title":"","byteStart":,"byteEnd":,"charCount":},
            var bytes = 59L +
                decimalLength(entry.index.toLong()) +
                decimalLength(entry.byteStart) +
                decimalLength(entry.byteEnd) +
                decimalLength(entry.charCount.toLong())
            val title = entry.title
            var i = 0
            while (i < title.length) {
                val ch = title[i]
                when {
                    ch == '"' || ch == '\\' -> bytes += 2L
                    ch.code < 0x20 -> bytes += 6L
                    ch.code < 0x80 -> bytes += 1L
                    ch.code < 0x800 -> bytes += 2L
                    Character.isHighSurrogate(ch) && i + 1 < title.length && Character.isLowSurrogate(title[i + 1]) -> {
                        bytes += 4L
                        i++
                    }
                    else -> bytes += 3L
                }
                i++
            }
            return bytes
        }

        private fun decimalLength(value: Long): Long {
            var v = if (value < 0L) -value else value
            var len = if (value < 0L) 2L else 1L
            while (v >= 10L) {
                v /= 10L
                len++
            }
            return len
        }

        fun loadIndex(indexPath: Path): TxtBookIndex {
            if (!Files.isRegularFile(indexPath)) {
                throw BookValidationException("TXT index file does not exist")
            }
            val size = Files.size(indexPath)
            if (size <= 0L || size > MAX_LOADABLE_INDEX_BYTES) {
                throw BookValidationException("TXT index file size ($size bytes) is invalid")
            }
            return try {
                json.decodeFromString<TxtBookIndex>(Files.readString(indexPath, Charsets.UTF_8))
            } catch (e: Exception) {
                throw BookValidationException("Corrupted TXT chapter index file", e)
            }
        }

        fun listChapters(indexPath: Path, offset: Int = 0, limit: Int = 100): TxtChapterPage {
            if (offset < 0) {
                throw BookValidationException("Chapter list offset cannot be negative")
            }
            if (limit <= 0) {
                throw BookValidationException("Chapter list limit must be positive")
            }
            val cappedLimit = limit.coerceAtMost(1_000)
            val index = loadIndex(indexPath)
            val total = index.chapters.size
            val slice = if (offset >= total) {
                emptyList()
            } else {
                val end = (offset.toLong() + cappedLimit.toLong()).coerceAtMost(total.toLong()).toInt()
                index.chapters.subList(offset, end)
            }
            return TxtChapterPage(
                bookId = index.bookId,
                totalChapters = total,
                offset = offset,
                limit = cappedLimit,
                chapters = slice,
            )
        }

        /**
         * O(1) random chapter read directly from a normalized UTF-8 file using exact byte offsets.
         * Decodes with strict UTF-8 validation so offset/encoding corruption fails loudly.
         */
        fun readChapterFromFile(
            utf8File: Path,
            entry: TxtChapterIndexEntry,
            maxChapterBytes: Long = 4L * 1024 * 1024,
        ): TxtChapterContent {
            if (!Files.isRegularFile(utf8File)) {
                throw BookValidationException("Normalized TXT file does not exist")
            }
            val length = entry.byteEnd - entry.byteStart
            if (entry.byteStart < 0L || length < 0L) {
                throw BookValidationException("Invalid chapter byte offsets: ${entry.byteStart}..${entry.byteEnd}")
            }
            if (length > maxChapterBytes) {
                throw BookValidationException("Chapter byte length ($length) exceeds limit ($maxChapterBytes)")
            }
            val content = if (length == 0L) {
                ""
            } else {
                FileChannel.open(utf8File, StandardOpenOption.READ).use { channel ->
                    val fileSize = channel.size()
                    if (entry.byteEnd > fileSize) {
                        throw BookValidationException(
                            "Chapter byte range ${entry.byteStart}..${entry.byteEnd} exceeds file size $fileSize",
                        )
                    }
                    val bytes = ByteArray(length.toInt())
                    val buffer = ByteBuffer.wrap(bytes)
                    var pos = entry.byteStart
                    while (buffer.hasRemaining()) {
                        val read = channel.read(buffer, pos)
                        if (read == -1) break
                        pos += read
                    }
                    if (buffer.hasRemaining()) {
                        throw BookValidationException("Unexpected EOF reading chapter ${entry.index}")
                    }
                    try {
                        Charsets.UTF_8.newDecoder()
                            .onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT)
                            .decode(ByteBuffer.wrap(bytes))
                            .toString()
                    } catch (e: Exception) {
                        throw BookValidationException("Corrupted UTF-8 sequence in chapter ${entry.index}", e)
                    }
                }
            }
            return TxtChapterContent(
                index = entry.index,
                title = entry.title,
                content = content,
                charCount = content.length,
                byteStart = entry.byteStart,
                byteEnd = entry.byteEnd,
            )
        }

        private fun readChapterFromIndex(
            txtPath: Path,
            index: TxtBookIndex,
            chapterIndex: Int,
            maxChapterBytes: Long,
        ): TxtChapterContent {
            val entry = index.chapters.getOrNull(chapterIndex)
                ?: throw BookValidationException("Chapter index $chapterIndex out of range (total=${index.chapters.size})")
            return readChapterFromFile(txtPath, entry, maxChapterBytes)
        }

        internal fun sanitizeOriginalFilename(originalFilename: String): String {
            val base = originalFilename.replace('\\', '/').substringAfterLast('/').trim()
            if (base.isEmpty()) {
                throw BookValidationException("Uploaded filename is empty")
            }
            return base
        }

        internal fun inferTitleAndAuthor(
            originalFilename: String,
            preambleLines: List<String>,
        ): Pair<String, String?> {
            val stem = originalFilename.substringBeforeLast('.').trim()
            val filenameAuthor = filenameAuthorRegex.find(stem)?.groupValues?.getOrNull(1)?.let {
                TxtChapterSplitter.cleanTitle(it, maxLength = 60).ifBlank { null }
            }
            val filenameTitle = filenameBookMarkRegex.find(stem)?.groupValues?.getOrNull(1)?.let {
                TxtChapterSplitter.cleanTitle(it, maxLength = 100).ifBlank { null }
            }

            var explicitTitle: String? = null
            var explicitAuthor: String? = null
            var standaloneTitle: String? = null
            var standaloneAuthor: String? = null

            for ((idx, line) in preambleLines.withIndex()) {
                if (explicitTitle == null) {
                    titleLineRegex.matchEntire(line)?.groupValues?.getOrNull(1)?.let {
                        explicitTitle = TxtChapterSplitter.cleanTitle(it, maxLength = 100).ifBlank { null }
                    }
                }
                if (explicitAuthor == null) {
                    authorLineRegex.matchEntire(line)?.groupValues?.getOrNull(1)?.let {
                        explicitAuthor = TxtChapterSplitter.cleanTitle(it, maxLength = 60).ifBlank { null }
                    }
                }
                if (idx < MAX_STANDALONE_TITLE_PREAMBLE_LINES && standaloneTitle == null) {
                    val normalizedLine = line.replace('\u3000', ' ').trim()
                    standaloneBookTitleRegex.matchEntire(normalizedLine)?.let { match ->
                        val candidateTitle = TxtChapterSplitter.cleanTitle(
                            match.groupValues[1],
                            maxLength = TxtChapterSplitter.MAX_TITLE_LENGTH,
                        ).ifBlank { null }
                        if (candidateTitle != null) {
                            standaloneTitle = candidateTitle
                            if (standaloneAuthor == null) {
                                val rawAuthor = match.groupValues[2].ifBlank { match.groupValues[3] }
                                if (rawAuthor.isNotBlank()) {
                                    standaloneAuthor = TxtChapterSplitter.cleanTitle(rawAuthor, maxLength = 60)
                                        .ifBlank { null }
                                }
                            }
                        }
                    }
                }
                if (explicitTitle != null && explicitAuthor != null) break
            }

            val resolvedTitle = explicitTitle
                ?: standaloneTitle
                ?: filenameTitle
                ?: run {
                    val cleanedStem = stem
                        .replace(filenameAuthorRegex, "")
                        .trim(' ', '-', '_', '—', '–', '【', '】', '[', ']')
                    TxtChapterSplitter.cleanTitle(cleanedStem.ifBlank { stem }, maxLength = 100)
                        .ifBlank { "Untitled" }
                }
            val resolvedAuthor = explicitAuthor ?: standaloneAuthor ?: filenameAuthor
            return resolvedTitle to resolvedAuthor
        }
    }
}
