package com.onlinereader.localbook

import java.io.BufferedOutputStream
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * Writes clean UTF-8 formatted TXT novel files that re-ingest cleanly via [TxtBookIndexService].
 *
 * Output format:
 * - Header: `《<cleanTitle>》\n` + optional `作者：<cleanAuthor>\n` + optional `简介：<cleanDesc>\n` + `\n`
 * - Chapters: clean heading (preserving existing `第X章` / `Chapter X` / special headings) +
 *   normalized paragraphs separated by blank lines, stripping duplicate leading title lines from the body.
 * - Control characters except `\n` and `\t` are stripped; writes atomically via a sibling temp file
 *   while enforcing `maxChapters` and `maxFileBytes` and computing a streaming SHA-256 digest.
 */
class TxtArchiveWriter(
    private val maxChapters: Int = DEFAULT_MAX_CHAPTERS,
    private val maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES,
) {
    init {
        require(maxChapters > 0) { "maxChapters must be positive" }
        require(maxFileBytes > 0L) { "maxFileBytes must be positive" }
    }

    fun writeToFile(spec: ArchiveBookSpec, targetPath: Path): ArchiveWriteResult {
        if (spec.chapters.isEmpty()) {
            throw BookValidationException("Cannot write TXT archive with no chapters")
        }
        if (spec.chapters.size > maxChapters) {
            throw BookValidationException(
                "TXT chapter count (${spec.chapters.size}) exceeds limit ($maxChapters)",
            )
        }

        val resolvedTarget = prepareArchiveTargetPath(targetPath)
        val cleanTitle = cleanHeaderTitle(spec.title)
        val cleanAuthor = spec.author?.let(::cleanSingleLineText)?.ifBlank { null }
        val cleanDescription = spec.description?.let(::cleanSingleLineText)?.ifBlank { null }

        val tempFile = createSiblingTempFile(resolvedTarget, ".txt-archive-")
        var committed = false

        try {
            val countingOut = CountingDigestOutputStream(
                delegate = BufferedOutputStream(
                    Files.newOutputStream(
                        tempFile,
                        StandardOpenOption.WRITE,
                        StandardOpenOption.TRUNCATE_EXISTING,
                    ),
                    16_384,
                ),
                maxBytes = maxFileBytes,
            )

            OutputStreamWriter(countingOut, StandardCharsets.UTF_8).use { writer ->
                writer.write("《")
                writer.write(cleanTitle)
                writer.write("》\n")
                if (cleanAuthor != null) {
                    writer.write("作者：")
                    writer.write(cleanAuthor)
                    writer.write("\n")
                }
                if (cleanDescription != null) {
                    writer.write("简介：")
                    writer.write(cleanDescription)
                    writer.write("\n")
                }
                writer.write("\n")

                spec.chapters.forEachIndexed { idx, chapter ->
                    val seq = idx + 1
                    val rawTitle = cleanSingleLineText(chapter.title)
                    val heading = formatChapterHeading(rawTitle, seq)

                    if (idx > 0) {
                        writer.write("\n")
                    }
                    writer.write(heading)
                    writer.write("\n")

                    val paragraphs = normalizeBodyParagraphs(
                        rawContent = chapter.content,
                        heading = heading,
                        rawCleanTitle = rawTitle,
                    )
                    if (paragraphs.isNotEmpty()) {
                        writer.write("\n")
                        paragraphs.forEachIndexed { pIdx, paragraph ->
                            if (pIdx > 0) {
                                writer.write("\n")
                            }
                            writer.write(paragraph)
                            writer.write("\n")
                        }
                    }
                }
            }

            val sizeBytes = countingOut.bytesWritten
            val sha256 = countingOut.sha256Hex()
            moveArchiveIntoPlace(tempFile, resolvedTarget)
            committed = true

            return ArchiveWriteResult(
                outputPath = resolvedTarget,
                sizeBytes = sizeBytes,
                chapterCount = spec.chapters.size,
                includedCover = false,
                sha256 = sha256,
            )
        } finally {
            if (!committed) {
                Files.deleteIfExists(tempFile)
            }
        }
    }

    private fun cleanHeaderTitle(raw: String): String {
        val cleaned = cleanSingleLineText(raw)
            .replace('《', ' ')
            .replace('》', ' ')
        val normalized = whitespaceRunRegex.replace(cleaned, " ").trim()
        return TxtChapterSplitter.cleanTitle(
            normalized.ifBlank { DEFAULT_TITLE },
            maxLength = TxtChapterSplitter.MAX_TITLE_LENGTH,
        ).ifBlank { DEFAULT_TITLE }
    }

    private fun formatChapterHeading(rawCleanTitle: String, fallbackNumber: Int): String {
        if (rawCleanTitle.isBlank()) {
            return "第${fallbackNumber}章"
        }
        TxtChapterSplitter.matchChapterTitle(rawCleanTitle)?.let { return it }

        val missingSpaceMatch = chineseHeadingMissingSpaceRegex.matchEntire(rawCleanTitle)
        if (missingSpaceMatch != null) {
            val spaced = "${missingSpaceMatch.groupValues[1]} ${missingSpaceMatch.groupValues[2]}"
            return TxtChapterSplitter.cleanTitle(spaced, maxLength = TxtChapterSplitter.MAX_TITLE_LENGTH)
        }

        return TxtChapterSplitter.cleanTitle(
            "第${fallbackNumber}章 $rawCleanTitle",
            maxLength = TxtChapterSplitter.MAX_TITLE_LENGTH,
        )
    }

    private fun normalizeBodyParagraphs(
        rawContent: String,
        heading: String,
        rawCleanTitle: String,
    ): List<String> {
        val normalizedContent = stripControlChars(rawContent, preserveNewlineAndTab = true)
        val normalizedHeading = collapseHorizontalSpaces(heading)
        val normalizedRawTitle = collapseHorizontalSpaces(rawCleanTitle)

        val paragraphs = mutableListOf<String>()
        var skippingLeadingTitles = true

        for (rawLine in normalizedContent.split('\n')) {
            val paragraph = rawLine.trim()
            if (paragraph.isEmpty()) continue
            if (skippingLeadingTitles) {
                val comparable = collapseHorizontalSpaces(paragraph)
                if (comparable == normalizedHeading ||
                    (normalizedRawTitle.isNotEmpty() && comparable == normalizedRawTitle)
                ) {
                    continue
                }
                skippingLeadingTitles = false
            }
            paragraphs.add(paragraph)
        }
        return paragraphs
    }

    companion object {
        const val DEFAULT_MAX_CHAPTERS: Int = 5_000
        const val DEFAULT_MAX_FILE_BYTES: Long = 50L * 1024 * 1024

        private const val DEFAULT_TITLE = "Untitled"
        private val whitespaceRunRegex = Regex("""\s+""")
        private val chineseHeadingMissingSpaceRegex = Regex(
            """^(第[零一二三四五六七八九十百千万亿两〇0-9]{1,12}[章节回卷集部篇])([^\s:：、.\-—–·(（\[【].*)$""",
        )

        private fun cleanSingleLineText(raw: String): String {
            val stripped = stripControlChars(raw, preserveNewlineAndTab = false)
            return whitespaceRunRegex.replace(stripped, " ").trim()
        }

        private fun collapseHorizontalSpaces(text: String): String =
            whitespaceRunRegex.replace(text, " ").trim()

        internal fun stripControlChars(raw: String, preserveNewlineAndTab: Boolean): String {
            val sb = StringBuilder(raw.length)
            var i = 0
            while (i < raw.length) {
                val ch = raw[i]
                val code = ch.code
                when {
                    ch == '\r' -> {
                        if (i + 1 < raw.length && raw[i + 1] == '\n') {
                            i++
                        }
                        sb.append(if (preserveNewlineAndTab) '\n' else ' ')
                    }
                    ch == '\n' || ch == '\t' -> {
                        sb.append(if (preserveNewlineAndTab) ch else ' ')
                    }
                    code < 0x20 || code == 0x7F || code == 0xFEFF -> {
                        // Drop control characters and BOM
                    }
                    else -> sb.append(ch)
                }
                i++
            }
            return sb.toString()
        }
    }
}
