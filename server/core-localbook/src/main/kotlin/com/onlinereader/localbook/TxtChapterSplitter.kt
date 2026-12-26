package com.onlinereader.localbook

import kotlinx.serialization.Serializable
import org.mozilla.universalchardet.UniversalDetector
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.Path

@Serializable
data class TxtChapterMeta(
    val index: Int,
    val title: String,
    val startLine: Int,
    val endLine: Int, // exclusive
)

/**
 * Streaming TXT charset detection and chapter indexer.
 * Reads line-by-line without loading entire large TXT files into memory.
 */
object TxtChapterSplitter {
    private val chapterHeadingRegex = Regex(
        """^\s*(?:第[零一二三四五六七八九十百千万两0-9]{1,9}[章回节卷集部篇](?:[\s:：、.\-].*)?|Chapter\s+\d+(?:[\s:：.\-].*)?|序章.*|楔子.*|尾声.*|番外.*)$""",
        RegexOption.IGNORE_CASE,
    )

    fun detectCharset(path: Path, sampleBytes: Int = 64 * 1024): Charset {
        val sample = Files.newInputStream(path).use { input ->
            val buf = ByteArray(sampleBytes)
            val read = input.read(buf)
            if (read <= 0) ByteArray(0) else buf.copyOf(read)
        }
        return detectCharsetFromBytes(sample)
    }

    fun detectCharsetFromBytes(sample: ByteArray): Charset {
        if (sample.size >= 3 &&
            sample[0] == 0xEF.toByte() &&
            sample[1] == 0xBB.toByte() &&
            sample[2] == 0xBF.toByte()
        ) {
            return Charsets.UTF_8
        }
        if (sample.size >= 2 && sample[0] == 0xFF.toByte() && sample[1] == 0xFE.toByte()) {
            return Charsets.UTF_16LE
        }
        if (sample.size >= 2 && sample[0] == 0xFE.toByte() && sample[1] == 0xFF.toByte()) {
            return Charsets.UTF_16BE
        }

        val detector = UniversalDetector(null)
        detector.handleData(sample, 0, sample.size)
        detector.dataEnd()
        val detected = detector.detectedCharset?.uppercase()
        detector.reset()

        return when {
            detected == null -> if (isValidUtf8(sample)) Charsets.UTF_8 else Charset.forName("GB18030")
            detected.startsWith("GB") -> Charset.forName("GB18030")
            detected == "UTF-8" -> Charsets.UTF_8
            else -> runCatching { Charset.forName(detected) }.getOrDefault(Charsets.UTF_8)
        }
    }

    /**
     * Streams the file line-by-line to produce a lightweight chapter index.
     */
    fun indexChapters(
        path: Path,
        charset: Charset = detectCharset(path),
        fallbackChunkLines: Int = 400,
    ): List<TxtChapterMeta> {
        val chapters = mutableListOf<TxtChapterMeta>()
        var currentTitle: String? = null
        var currentStart = 0
        var lineNumber = 0

        BufferedReader(InputStreamReader(Files.newInputStream(path), charset)).use { reader ->
            while (true) {
                val rawLine = reader.readLine() ?: break
                val line = if (lineNumber == 0) rawLine.removePrefix("\uFEFF") else rawLine
                val trimmed = line.trim()

                if (trimmed.length in 1..80 && chapterHeadingRegex.matches(trimmed)) {
                    if (currentTitle != null && lineNumber > currentStart) {
                        chapters.add(TxtChapterMeta(chapters.size, currentTitle, currentStart, lineNumber))
                    } else if (currentTitle == null && lineNumber > 0) {
                        chapters.add(TxtChapterMeta(chapters.size, "前言", 0, lineNumber))
                    }
                    currentTitle = trimmed
                    currentStart = lineNumber
                }
                lineNumber++
            }
        }

        if (currentTitle != null) {
            chapters.add(TxtChapterMeta(chapters.size, currentTitle, currentStart, lineNumber))
            return chapters
        }

        // Fallback when TXT contains no recognizable chapter headings
        if (lineNumber == 0) return emptyList()
        val fallback = mutableListOf<TxtChapterMeta>()
        var start = 0
        while (start < lineNumber) {
            val end = (start + fallbackChunkLines).coerceAtMost(lineNumber)
            fallback.add(TxtChapterMeta(fallback.size, "第 ${fallback.size + 1} 节", start, end))
            start = end
        }
        return fallback
    }

    /**
     * Streams only the requested chapter's line range from disk.
     */
    fun readChapter(path: Path, charset: Charset, chapter: TxtChapterMeta): String {
        val sb = StringBuilder()
        BufferedReader(InputStreamReader(Files.newInputStream(path), charset)).use { reader ->
            var lineNumber = 0
            while (lineNumber < chapter.endLine) {
                val line = reader.readLine() ?: break
                if (lineNumber >= chapter.startLine) {
                    val cleaned = if (lineNumber == 0) line.removePrefix("\uFEFF") else line
                    sb.append(cleaned).append('\n')
                }
                lineNumber++
            }
        }
        return sb.toString().trimEnd()
    }

    private fun isValidUtf8(bytes: ByteArray): Boolean {
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
            true
        } catch (_: Exception) {
            false
        }
    }
}
