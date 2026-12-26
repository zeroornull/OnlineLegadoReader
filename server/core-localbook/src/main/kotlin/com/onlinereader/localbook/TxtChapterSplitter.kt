package com.onlinereader.localbook

import kotlinx.serialization.Serializable
import org.mozilla.universalchardet.UniversalDetector
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.Reader
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CoderResult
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

internal data class LineSegment(
    val text: String,
    val endsWithNewline: Boolean,
    val isContinuation: Boolean,
)

/**
 * Memory-bounded streaming line reader.
 * - Normalizes `\r\n`, `\r`, and `\n` line terminators uniformly.
 * - Never buffers an unbounded single line in memory; splits oversized lines cleanly on
 *   punctuation/whitespace boundaries without splitting UTF-16 surrogate pairs.
 */
internal class BoundedLineReader(
    private val reader: Reader,
    private val maxLineChars: Int = 16_384,
) : AutoCloseable {
    private val buffer = CharArray(maxLineChars)
    private var pushedBackChar: Int = -1
    private var pendingContinuation: Boolean = false
    private var eof: Boolean = false

    init {
        require(maxLineChars >= 16) { "maxLineChars must be at least 16" }
    }

    fun readSegment(): LineSegment? {
        if (eof && pushedBackChar == -1) return null

        val isContinuation = pendingContinuation
        var length = 0
        var endsWithNewline = false

        while (length < maxLineChars) {
            val ch = nextChar()
            if (ch == -1) {
                eof = true
                break
            }
            if (ch == '\n'.code) {
                endsWithNewline = true
                break
            }
            if (ch == '\r'.code) {
                val peek = nextChar()
                if (peek != '\n'.code && peek != -1) {
                    pushedBackChar = peek
                } else if (peek == -1) {
                    eof = true
                }
                endsWithNewline = true
                break
            }
            buffer[length++] = ch.toChar()
        }

        if (length == 0 && !endsWithNewline && eof) {
            return null
        }

        if (endsWithNewline || eof) {
            pendingContinuation = false
            return LineSegment(String(buffer, 0, length), endsWithNewline = endsWithNewline, isContinuation = isContinuation)
        }

        // Hit maxLineChars without finding a newline. Peek ahead to see if line actually ends here.
        val peek = nextChar()
        if (peek == -1) {
            eof = true
            pendingContinuation = false
            return LineSegment(String(buffer, 0, length), endsWithNewline = false, isContinuation = isContinuation)
        }
        if (peek == '\n'.code) {
            pendingContinuation = false
            return LineSegment(String(buffer, 0, length), endsWithNewline = true, isContinuation = isContinuation)
        }
        if (peek == '\r'.code) {
            val afterCr = nextChar()
            if (afterCr != '\n'.code && afterCr != -1) {
                pushedBackChar = afterCr
            } else if (afterCr == -1) {
                eof = true
            }
            pendingContinuation = false
            return LineSegment(String(buffer, 0, length), endsWithNewline = true, isContinuation = isContinuation)
        }

        // Line continues beyond maxLineChars: try splitting cleanly on sentence punctuation or whitespace
        // in the second half of the buffer so huge single lines don't chop words mid-token, and never
        // split a UTF-16 surrogate pair.
        var splitAt = -1
        val searchStart = length / 2
        for (i in length - 1 downTo searchStart) {
            val c = buffer[i]
            if (c == '。' || c == '！' || c == '？' || c == '；' ||
                c == '.' || c == '!' || c == '?' || c == ';' ||
                c == ' ' || c == '\t' || c == '\u3000'
            ) {
                splitAt = i + 1
                break
            }
        }
        if (splitAt > 0 && splitAt < length) {
            val carryLen = length - splitAt + 1
            val carry = CharArray(carryLen)
            System.arraycopy(buffer, splitAt, carry, 0, length - splitAt)
            carry[carryLen - 1] = peek.toChar()
            residualPrefix = carry
            residualPos = 0
            pendingContinuation = true
            return LineSegment(String(buffer, 0, splitAt), endsWithNewline = false, isContinuation = isContinuation)
        }

        if (Character.isHighSurrogate(buffer[length - 1]) && Character.isLowSurrogate(peek.toChar())) {
            val carried = buffer[length - 1]
            residualPrefix = charArrayOf(carried, peek.toChar())
            residualPos = 0
            pendingContinuation = true
            return LineSegment(String(buffer, 0, length - 1), endsWithNewline = false, isContinuation = isContinuation)
        }

        pushedBackChar = peek
        pendingContinuation = true
        return LineSegment(String(buffer, 0, length), endsWithNewline = false, isContinuation = isContinuation)
    }

    private var residualPrefix: CharArray? = null
    private var residualPos: Int = 0

    private fun nextChar(): Int {
        val residual = residualPrefix
        if (residual != null && residualPos < residual.size) {
            val ch = residual[residualPos++].code
            if (residualPos >= residual.size) {
                residualPrefix = null
                residualPos = 0
            }
            return ch
        }
        if (pushedBackChar != -1) {
            val ch = pushedBackChar
            pushedBackChar = -1
            return ch
        }
        return reader.read()
    }

    override fun close() {
        reader.close()
    }
}

/**
 * Streaming TXT charset detection and chapter indexer.
 * Reads incrementally without loading entire large TXT files into memory.
 */
object TxtChapterSplitter {
    const val MAX_TITLE_LENGTH: Int = 80
    const val DEFAULT_SAMPLE_BYTES: Int = 64 * 1024
    const val DEFAULT_FALLBACK_CHUNK_LINES: Int = 400
    const val DEFAULT_MAX_LINE_CHARS: Int = 16_384

    private val gb18030Charset: Charset = Charset.forName("GB18030")
    private val big5Charset: Charset = Charset.forName("Big5")

    private val chineseNumberedHeadingRegex = Regex(
        """^第[零一二三四五六七八九十百千万亿两〇0-9]{1,12}[章节回卷集部篇](?:$|[\s:：、.\-—–·(（\[【].*)$""",
    )
    private val chineseSpecialBareRegex = Regex(
        """^(?:序章|序言|序幕|引子|楔子|前言|后记|尾声|终章|结语|番外|内容简介|作品简介|内容提要|作品相关)(?:篇|之[零一二三四五六七八九十0-9]+|[零一二三四五六七八九十0-9]+)?(?:$|[\s:：、.\-—–·(（\[【].*)$""",
    )
    private val englishNumberedHeadingRegex = Regex(
        """^(?:Chapter|Ch\.?|Volume|Vol\.?|Book|Part)\s+(?:\d{1,6}|[IVXLCDM]{1,8})(?:$|[\s:：.\-—–].*)$""",
        RegexOption.IGNORE_CASE,
    )
    private val englishSpecialExactRegex = Regex(
        """^(?:Prologue|Epilogue|Preface|Afterword|Foreword|Interlude|Extra)(?:\s+(?:\d{1,6}|[IVXLCDM]{1,8}))?(?:$|[\s:：.\-—–].*)$""",
        RegexOption.IGNORE_CASE,
    )
    private val whitespaceRunRegex = Regex("""\s+""")
    private val dividerNoiseRegex = Regex("""^[\-=*_~·•★☆#◆◇]+$""")

    fun detectCharset(path: Path, sampleBytes: Int = DEFAULT_SAMPLE_BYTES): Charset {
        val sample = Files.newInputStream(path).use { input ->
            input.readNBytes(sampleBytes.coerceAtLeast(1))
        }
        val wasTruncated = sample.size >= sampleBytes
        return detectCharsetFromBytes(sample, allowTrailingIncomplete = wasTruncated)
    }

    fun detectCharsetFromBytes(sample: ByteArray, allowTrailingIncomplete: Boolean = false): Charset {
        if (sample.isEmpty()) return Charsets.UTF_8

        // 1. Check explicit BOMs (check 4-byte BOMs before 2-byte BOMs!)
        detectBomCharset(sample)?.let { return it }

        // 2. Run streaming UniversalDetector in 8KB chunks
        val detector = UniversalDetector(null)
        var offset = 0
        val chunkSize = 8192
        while (offset < sample.size && !detector.isDone) {
            val len = minOf(chunkSize, sample.size - offset)
            detector.handleData(sample, offset, len)
            offset += len
        }
        detector.dataEnd()
        val detected = detector.detectedCharset?.uppercase()
        detector.reset()

        // 3. Respect confident UTF-8 / CJK detections first
        when (detected) {
            "UTF-8" -> if (isValidUtf8(sample, allowTrailingIncomplete)) return Charsets.UTF_8
            "US-ASCII" -> if (isValidUtf8(sample, allowTrailingIncomplete)) return Charsets.UTF_8
            "UTF-16LE" -> return Charsets.UTF_16LE
            "UTF-16BE" -> return Charsets.UTF_16BE
            "UTF-32LE" -> return Charset.forName("UTF-32LE")
            "UTF-32BE" -> return Charset.forName("UTF-32BE")
            "GB18030", "GBK", "GB2312", "EUC-CN" -> return gb18030Charset
            "BIG5", "BIG5-HKSCS" -> return big5Charset
            "HZ-GB-2312" -> return runCatching { Charset.forName("HZ-GB-2312") }.getOrDefault(gb18030Charset)
        }

        // 4. For UTF-8 files (including short texts where UniversalDetector returns null/Latin)
        if (isValidUtf8(sample, allowTrailingIncomplete)) {
            return Charsets.UTF_8
        }

        // 5. Heuristic UTF-16 without BOM if alternating NUL pattern is dominant
        detectUtf16WithoutBom(sample)?.let { return it }

        // 6. Trust other specific non-Latin detections if they decode cleanly
        if (detected != null &&
            detected != "WINDOWS-1252" &&
            detected != "ISO-8859-1" &&
            detected != "MACROMAN" &&
            detected != "IBM850"
        ) {
            val candidate = runCatching { Charset.forName(detected) }.getOrNull()
            if (candidate != null && decodeStrictSuccess(sample, candidate, allowTrailingIncomplete)) {
                return candidate
            }
        }

        // 7. Fallback scoring between GB18030 and Big5 (Traditional Chinese)
        return detectLegacyChineseCharset(sample, allowTrailingIncomplete)
    }

    /**
     * Checks whether a line (already stripped of trailing newline) is a chapter heading
     * and returns its cleaned, length-bounded title, or `null` if not a heading.
     */
    fun matchChapterTitle(rawLine: String): String? {
        val cleaned = cleanTitleText(rawLine)
        if (cleaned.isEmpty() || cleaned.length > MAX_TITLE_LENGTH) return null
        if (dividerNoiseRegex.matches(cleaned)) return null

        val matched = when {
            chineseNumberedHeadingRegex.matches(cleaned) -> true
            chineseSpecialBareRegex.matches(cleaned) -> true
            englishNumberedHeadingRegex.matches(cleaned) -> true
            englishSpecialExactRegex.matches(cleaned) -> true
            else -> false
        }
        if (!matched) return null

        // Filter out prose sentences that happen to start with a heading keyword
        if (cleaned.length > 25 && (cleaned.contains('。') || cleaned.contains('，'))) {
            return null
        }
        return cleaned
    }

    /**
     * Normalizes a candidate title string by removing control chars, collapsing whitespace,
     * and capping length at [maxLength].
     */
    fun cleanTitle(raw: String, maxLength: Int = MAX_TITLE_LENGTH): String {
        val normalized = cleanTitleText(raw)
        if (normalized.length <= maxLength) return normalized
        if (maxLength <= 1) return normalized.take(maxLength)
        return normalized.take(maxLength - 1).trimEnd() + "…"
    }

    /**
     * Streams the file line-by-line to produce a lightweight chapter index (backwards-compatible API).
     */
    fun indexChapters(
        path: Path,
        charset: Charset = detectCharset(path),
        fallbackChunkLines: Int = DEFAULT_FALLBACK_CHUNK_LINES,
    ): List<TxtChapterMeta> {
        val safeFallbackLines = fallbackChunkLines.coerceAtLeast(1)
        val chapters = mutableListOf<TxtChapterMeta>()
        var currentTitle: String? = null
        var currentStart = 0
        var hasNonBlankInPreamble = false
        var lineNumber = 0

        openBoundedReader(path, charset).use { reader ->
            while (true) {
                val segment = reader.readSegment() ?: break
                val line = if (lineNumber == 0) segment.text.removePrefix("\uFEFF") else segment.text
                if (!segment.isContinuation) {
                    val headingTitle = matchChapterTitle(line)
                    if (headingTitle != null) {
                        if (currentTitle != null && lineNumber > currentStart) {
                            chapters.add(TxtChapterMeta(chapters.size, currentTitle, currentStart, lineNumber))
                        } else if (currentTitle == null && hasNonBlankInPreamble && lineNumber > 0) {
                            chapters.add(TxtChapterMeta(chapters.size, "前言", 0, lineNumber))
                        }
                        currentTitle = headingTitle
                        currentStart = lineNumber
                    } else if (currentTitle == null && line.isNotBlank()) {
                        hasNonBlankInPreamble = true
                    }
                } else if (currentTitle == null && line.isNotBlank()) {
                    hasNonBlankInPreamble = true
                }
                lineNumber++
            }
        }

        if (currentTitle != null) {
            chapters.add(TxtChapterMeta(chapters.size, currentTitle, currentStart, lineNumber))
            return chapters
        }

        // Fallback when TXT contains no recognizable chapter headings
        if (lineNumber == 0 || !hasNonBlankInPreamble) return emptyList()
        val fallback = mutableListOf<TxtChapterMeta>()
        var start = 0
        while (start < lineNumber) {
            val end = (start + safeFallbackLines).coerceAtMost(lineNumber)
            fallback.add(TxtChapterMeta(fallback.size, "第 ${fallback.size + 1} 节", start, end))
            start = end
        }
        return fallback
    }

    /**
     * Streams only the requested chapter's line range from disk (backwards-compatible API).
     */
    fun readChapter(path: Path, charset: Charset, chapter: TxtChapterMeta): String {
        if (chapter.endLine <= chapter.startLine) return ""
        val sb = StringBuilder()
        openBoundedReader(path, charset).use { reader ->
            var lineNumber = 0
            while (lineNumber < chapter.endLine) {
                val segment = reader.readSegment() ?: break
                if (lineNumber >= chapter.startLine) {
                    val cleaned = if (lineNumber == 0) segment.text.removePrefix("\uFEFF") else segment.text
                    sb.append(cleaned)
                    if (segment.endsWithNewline) {
                        sb.append('\n')
                    }
                }
                lineNumber++
            }
        }
        return sb.toString().trimEnd()
    }

    internal fun openBoundedReader(
        path: Path,
        charset: Charset,
        maxLineChars: Int = DEFAULT_MAX_LINE_CHARS,
    ): BoundedLineReader {
        val decoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
        val inputReader = BufferedReader(InputStreamReader(Files.newInputStream(path), decoder), 16_384)
        return BoundedLineReader(inputReader, maxLineChars = maxLineChars)
    }

    private fun cleanTitleText(raw: String): String {
        val sb = StringBuilder(raw.length.coerceAtMost(MAX_TITLE_LENGTH * 2))
        for (ch in raw) {
            if (ch == '\uFEFF') continue
            if (ch.code < 0x20 || ch.code == 0x7F) {
                sb.append(' ')
            } else {
                sb.append(ch)
            }
        }
        return whitespaceRunRegex.replace(sb.toString(), " ").trim()
    }

    private fun detectBomCharset(sample: ByteArray): Charset? {
        if (sample.size >= 4) {
            if (sample[0] == 0xFF.toByte() &&
                sample[1] == 0xFE.toByte() &&
                sample[2] == 0x00.toByte() &&
                sample[3] == 0x00.toByte()
            ) {
                return Charset.forName("UTF-32LE")
            }
            if (sample[0] == 0x00.toByte() &&
                sample[1] == 0x00.toByte() &&
                sample[2] == 0xFE.toByte() &&
                sample[3] == 0xFF.toByte()
            ) {
                return Charset.forName("UTF-32BE")
            }
            if (sample[0] == 0x84.toByte() &&
                sample[1] == 0x31.toByte() &&
                sample[2] == 0x95.toByte() &&
                sample[3] == 0x33.toByte()
            ) {
                return gb18030Charset
            }
        }
        if (sample.size >= 3 &&
            sample[0] == 0xEF.toByte() &&
            sample[1] == 0xBB.toByte() &&
            sample[2] == 0xBF.toByte()
        ) {
            return Charsets.UTF_8
        }
        if (sample.size >= 2) {
            if (sample[0] == 0xFF.toByte() && sample[1] == 0xFE.toByte()) {
                return Charsets.UTF_16LE
            }
            if (sample[0] == 0xFE.toByte() && sample[1] == 0xFF.toByte()) {
                return Charsets.UTF_16BE
            }
        }
        return null
    }

    private fun detectUtf16WithoutBom(sample: ByteArray): Charset? {
        if (sample.size < 8) return null
        val pairs = minOf(sample.size / 2, 1024)
        var evenZeros = 0
        var oddZeros = 0
        for (i in 0 until pairs) {
            if (sample[i * 2] == 0.toByte()) evenZeros++
            if (sample[i * 2 + 1] == 0.toByte()) oddZeros++
        }
        val threshold = (pairs * 0.6).toInt()
        if (oddZeros >= threshold && evenZeros < pairs * 0.1) return Charsets.UTF_16LE
        if (evenZeros >= threshold && oddZeros < pairs * 0.1) return Charsets.UTF_16BE
        return null
    }

    private fun detectLegacyChineseCharset(sample: ByteArray, allowTrailingIncomplete: Boolean): Charset {
        val gbOk = decodeStrictSuccess(sample, gb18030Charset, allowTrailingIncomplete)
        val big5Ok = decodeStrictSuccess(sample, big5Charset, allowTrailingIncomplete)
        return when {
            gbOk && !big5Ok -> gb18030Charset
            big5Ok && !gbOk -> big5Charset
            !gbOk && !big5Ok -> gb18030Charset
            else -> {
                // Both decode cleanly: compare common Chinese punctuation/character score
                val gbText = decodeWithReplace(sample, gb18030Charset)
                val big5Text = decodeWithReplace(sample, big5Charset)
                if (scoreChineseText(big5Text) > scoreChineseText(gbText) + 4) big5Charset else gb18030Charset
            }
        }
    }

    private fun scoreChineseText(text: String): Int {
        var score = 0
        for (ch in text) {
            when (ch) {
                '的', '了', '在', '是', '我', '有', '和', '就', '不', '人', '都', '一', '这', '這', '們', '们',
                '說', '说', '來', '来', '時', '时', '個', '个', '為', '为', '會', '会', '過', '过', '對', '对',
                '第', '章', '節', '节', '，', '。', '！', '？', '：', '；', '「', '」', '“', '”', '　',
                -> score += 2
                in '\u4E00'..'\u9FFF' -> score += 1
                '\uFFFD' -> score -= 5
            }
        }
        return score
    }

    private fun decodeWithReplace(sample: ByteArray, charset: Charset): String {
        val len = minOf(sample.size, 8192)
        val decoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
        val out = CharBuffer.allocate(len * 2)
        decoder.decode(ByteBuffer.wrap(sample, 0, len), out, false)
        out.flip()
        return out.toString()
    }

    private fun isValidUtf8(bytes: ByteArray, allowTrailingIncomplete: Boolean): Boolean =
        decodeStrictSuccess(bytes, Charsets.UTF_8, allowTrailingIncomplete)

    private fun decodeStrictSuccess(
        bytes: ByteArray,
        charset: Charset,
        allowTrailingIncomplete: Boolean,
    ): Boolean {
        val decoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val input = ByteBuffer.wrap(bytes)
        val out = CharBuffer.allocate(4096)
        while (true) {
            out.clear()
            val result = decoder.decode(input, out, !allowTrailingIncomplete)
            if (result.isError) return false
            if (result == CoderResult.UNDERFLOW) break
        }
        if (!allowTrailingIncomplete) {
            out.clear()
            val flushResult = decoder.flush(out)
            if (flushResult.isError) return false
        }
        return true
    }
}
