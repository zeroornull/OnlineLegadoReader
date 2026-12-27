package com.onlinereader.crawler

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeout
import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs

/**
 * Deterministic, linear-time (no backtracking regexes) chapter title normalizer,
 * numeral parser, and catalog matcher for silent cross-source chapter fallback.
 */
object ChapterTitleMatcher {
    const val MIN_TITLE_SIMILARITY: Double = 0.72
    const val CLOSE_INDEX_WINDOW: Int = 15

    private val smallUnitMap = mapOf(
        '十' to 10L,
        '百' to 100L,
        '千' to 1_000L,
    )

    private val largeUnitMap = mapOf(
        '万' to 10_000L,
        '萬' to 10_000L,
        '亿' to 100_000_000L,
        '億' to 100_000_000L,
    )

    private val digitMap = mapOf(
        '一' to 1L,
        '壹' to 1L,
        '二' to 2L,
        '贰' to 2L,
        '貳' to 2L,
        '三' to 3L,
        '叁' to 3L,
        '參' to 3L,
        '四' to 4L,
        '肆' to 4L,
        '五' to 5L,
        '伍' to 5L,
        '六' to 6L,
        '陆' to 6L,
        '陸' to 6L,
        '七' to 7L,
        '柒' to 7L,
        '八' to 8L,
        '捌' to 8L,
        '九' to 9L,
        '玖' to 9L,
    )

    private val liangAllowedNextUnits = setOf('百', '千', '万', '萬', '亿', '億')

    private val openToCloseBracket = mapOf(
        '(' to ')',
        '[' to ']',
        '{' to '}',
        '【' to '】',
        '〔' to '〕',
        '〖' to '〗',
    )

    private val closeBrackets = openToCloseBracket.values.toSet()

    private const val CHINESE_NUMERAL_CLASS = "零〇一二两兩三四五六七八九十百千万萬亿億壹贰貳叁參肆伍陆陸柒捌玖"
    private const val CHAPTER_UNIT_CLASS = "章回节節集部篇话話折"
    private val dateUnitChars = setOf('年', '月', '日', '岁', '号')

    // Disjoint character classes guarantee linear-time matching without backtracking.
    private val chineseHeadingRegex = Regex(
        """第\s*([0-9]+|[$CHINESE_NUMERAL_CLASS]+)\s*[$CHAPTER_UNIT_CLASS]""",
    )
    private val englishHeadingRegex = Regex(
        """\b(?:chapter|ch\.?)\s*([0-9]+)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val bareChinesePrefixRegex = Regex(
        """^第\s*([0-9]+|[$CHINESE_NUMERAL_CLASS]+)(?:\s+|[.、:：\-]|$)""",
    )
    private val arabicWithChapterUnitRegex = Regex(
        """^([0-9]{1,8})\s*[$CHAPTER_UNIT_CLASS]""",
    )
    private val leadingArabicHeadingRegex = Regex(
        """^([0-9]{1,8})([.、:：]|\s+)""",
    )

    private val diVolumeRegex = Regex(
        """第\s*([0-9]+|[$CHINESE_NUMERAL_CLASS]+)\s*[卷册]""",
    )
    private val prefixVolumeRegex = Regex(
        """卷\s*([0-9]+|[$CHINESE_NUMERAL_CLASS]+)""",
    )
    private val englishVolumeRegex = Regex(
        """\b(?:volume|vol\.?)\s*([0-9]+)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val stripVolumePrefixRegex = Regex(
        """^(?:第\s*(?:[0-9]+|[$CHINESE_NUMERAL_CLASS]+)\s*[卷册]|卷\s*(?:[0-9]+|[$CHINESE_NUMERAL_CLASS]+)|(?:volume|vol\.?)\s*[0-9]+)\s*""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Parses positive Arabic or Chinese chapter numbers from chapter headings such as
     * `第12章`, `第十二章`, `第一百零五回`, `第两千零二十四节`, `Chapter 42`, or `Ch. 7`.
     * Returns `null` when no valid positive chapter number is present (including standalone
     * `零`, `两`, `第零章`, `第两章`, or non-numbered headings like `序章` / `番外`).
     */
    fun parseChapterNumber(rawTitle: String): Long? {
        if (rawTitle.isBlank()) return null
        val nfkc = Normalizer.normalize(rawTitle, Normalizer.Form.NFKC).trim()
        if (nfkc.isEmpty()) return null

        chineseHeadingRegex.find(nfkc)?.groupValues?.get(1)?.let { token ->
            return parsePositiveNumeral(token)
        }
        englishHeadingRegex.find(nfkc)?.groupValues?.get(1)?.let { token ->
            return parsePositiveArabic(token)
        }

        val cleaned = stripBracketedNoise(nfkc).trim()
        val withoutVolume = stripLeadingVolumePrefix(cleaned)
        bareChinesePrefixRegex.find(withoutVolume)?.groupValues?.get(1)?.let { token ->
            return parsePositiveNumeral(token)
        }
        arabicWithChapterUnitRegex.find(withoutVolume)?.groupValues?.get(1)?.let { token ->
            return parsePositiveArabic(token)
        }
        leadingArabicHeadingRegex.find(withoutVolume)?.let { match ->
            val sep = match.groupValues[2]
            val rest = withoutVolume.substring(match.range.last + 1)
            val isDate = sep.isBlank() && rest.firstOrNull() in dateUnitChars
            if (!isDate) {
                return parsePositiveArabic(match.groupValues[1])
            }
        }
        return null
    }

    /**
     * Normalizes a chapter title by applying NFKC fullwidth->halfwidth conversion,
     * stripping bracketed noise (`(1/2)`, `（求月票）`, `【加更】`, `[精校]`),
     * collapsing punctuation and whitespace runs to single spaces, and case-folding.
     */
    fun normalizeChapterTitle(rawTitle: String): String {
        if (rawTitle.isBlank()) return ""
        val nfkc = Normalizer.normalize(rawTitle, Normalizer.Form.NFKC).trim()
        if (nfkc.isEmpty()) return ""
        val stripped = stripBracketedNoise(nfkc)
        val source = if (stripped.any { it.isLetterOrDigit() }) stripped else nfkc
        return collapseToWords(source.lowercase(Locale.ROOT))
    }

    /**
     * Finds the best matching chapter index inside [candidateTitles] for [targetTitle]
     * originally positioned at [targetIndex].
     *
     * Matching order:
     * 1. Exact normalized title match (preferring closest index to [targetIndex]).
     * 2. Same parsed chapter number without volume conflict, preferring matching suffix
     *    over close index within [CLOSE_INDEX_WINDOW].
     * 3. Character-bigram Dice similarity >= [MIN_TITLE_SIMILARITY] when neither chapter
     *    number nor volume number conflicts.
     *
     * Never falls back to index-only matching for unrelated chapters.
     */
    fun findBestMatchingChapterIndex(
        targetTitle: String,
        targetIndex: Int,
        candidateTitles: List<String>,
    ): Int? {
        if (candidateTitles.isEmpty()) return null

        val targetNormalized = normalizeChapterTitle(targetTitle)
        val targetCompact = stripSpaces(targetNormalized)
        if (targetCompact.isEmpty()) return null

        val targetNumber = parseChapterNumber(targetTitle)
        val targetVolume = parseVolumeNumber(targetTitle)
        val targetSuffixCompact = stripSpaces(extractTitleSuffix(targetTitle))

        var exactIdx: Int? = null
        var exactDist = Int.MAX_VALUE

        var numSuffixIdx: Int? = null
        var numSuffixDist = Int.MAX_VALUE

        var numCloseIdx: Int? = null
        var numCloseSim = -1.0
        var numCloseDist = Int.MAX_VALUE

        var simIdx: Int? = null
        var simScore = -1.0
        var simDist = Int.MAX_VALUE

        for (i in candidateTitles.indices) {
            val rawCandidate = candidateTitles[i]
            val candNormalized = normalizeChapterTitle(rawCandidate)
            val candCompact = stripSpaces(candNormalized)
            if (candCompact.isEmpty()) continue

            val dist = abs(i - targetIndex)

            // 1. Exact normalized match
            if (candCompact == targetCompact) {
                if (exactIdx == null || dist < exactDist) {
                    exactIdx = i
                    exactDist = dist
                }
                continue
            }

            val candVolume = parseVolumeNumber(rawCandidate)
            if (targetVolume != null && candVolume != null && targetVolume != candVolume) {
                continue
            }

            val candNumber = parseChapterNumber(rawCandidate)

            // 2. Same parsed chapter number (with matching suffix or close index)
            if (targetNumber != null && candNumber != null && targetNumber == candNumber) {
                val candSuffixCompact = stripSpaces(extractTitleSuffix(rawCandidate))
                val bothHaveSuffix = targetSuffixCompact.isNotEmpty() && candSuffixCompact.isNotEmpty()
                val suffixMatches = bothHaveSuffix && (
                    targetSuffixCompact == candSuffixCompact ||
                        bigramDiceSimilarity(targetSuffixCompact, candSuffixCompact) >= MIN_TITLE_SIMILARITY
                    )
                if (suffixMatches) {
                    if (numSuffixIdx == null || dist < numSuffixDist) {
                        numSuffixIdx = i
                        numSuffixDist = dist
                    }
                    continue
                }
                if (dist <= CLOSE_INDEX_WINDOW) {
                    val suffixSim = if (bothHaveSuffix) {
                        bigramDiceSimilarity(targetSuffixCompact, candSuffixCompact)
                    } else {
                        0.0
                    }
                    val isBetter = numCloseIdx == null ||
                        suffixSim > numCloseSim ||
                        (suffixSim == numCloseSim && dist < numCloseDist)
                    if (isBetter) {
                        numCloseIdx = i
                        numCloseSim = suffixSim
                        numCloseDist = dist
                    }
                    continue
                }
                continue
            }

            // 3. High normalized title similarity when chapter numbers do not conflict
            val numbersConflict = targetNumber != null && candNumber != null && targetNumber != candNumber
            if (!numbersConflict) {
                val similarity = bigramDiceSimilarity(targetCompact, candCompact)
                if (similarity >= MIN_TITLE_SIMILARITY) {
                    val isBetter = simIdx == null ||
                        similarity > simScore ||
                        (similarity == simScore && dist < simDist)
                    if (isBetter) {
                        simIdx = i
                        simScore = similarity
                        simDist = dist
                    }
                }
            }
        }

        return exactIdx ?: numSuffixIdx ?: numCloseIdx ?: simIdx
    }

    internal fun parseVolumeNumber(rawTitle: String): Long? {
        if (rawTitle.isBlank()) return null
        val nfkc = Normalizer.normalize(rawTitle, Normalizer.Form.NFKC).trim()
        diVolumeRegex.find(nfkc)?.groupValues?.get(1)?.let { return parsePositiveNumeral(it) }
        prefixVolumeRegex.find(nfkc)?.groupValues?.get(1)?.let { return parsePositiveNumeral(it) }
        englishVolumeRegex.find(nfkc)?.groupValues?.get(1)?.let { return parsePositiveArabic(it) }
        return null
    }

    private fun extractTitleSuffix(rawTitle: String): String {
        val nfkc = Normalizer.normalize(rawTitle, Normalizer.Form.NFKC).trim()
        if (nfkc.isEmpty()) return ""
        val cleaned = stripBracketedNoise(nfkc).trim()
        val base = if (cleaned.any { it.isLetterOrDigit() }) cleaned else nfkc
        val withoutVolume = stripLeadingVolumePrefix(base)
        val afterHeading = removeLeadingChapterHeading(withoutVolume)
        return collapseToWords(afterHeading.lowercase(Locale.ROOT))
    }

    private fun stripLeadingVolumePrefix(text: String): String {
        var current = text.trimStart()
        val match = stripVolumePrefixRegex.find(current) ?: return current
        if (match.range.first == 0) {
            current = current.substring(match.range.last + 1).trimStart()
        }
        return current
    }

    private fun removeLeadingChapterHeading(text: String): String {
        val trimmed = text.trimStart()
        chineseHeadingRegex.find(trimmed)?.takeIf { it.range.first == 0 }?.let {
            return trimmed.substring(it.range.last + 1)
        }
        englishHeadingRegex.find(trimmed)?.takeIf { it.range.first == 0 }?.let {
            return trimmed.substring(it.range.last + 1)
        }
        bareChinesePrefixRegex.find(trimmed)?.takeIf { it.range.first == 0 }?.let {
            return trimmed.substring(it.range.last + 1)
        }
        arabicWithChapterUnitRegex.find(trimmed)?.takeIf { it.range.first == 0 }?.let {
            return trimmed.substring(it.range.last + 1)
        }
        leadingArabicHeadingRegex.find(trimmed)?.takeIf { it.range.first == 0 }?.let { match ->
            val sep = match.groupValues[2]
            val rest = trimmed.substring(match.range.last + 1)
            val isDate = sep.isBlank() && rest.firstOrNull() in dateUnitChars
            if (!isDate) {
                return rest
            }
        }
        return trimmed
    }

    private fun stripBracketedNoise(input: String): String {
        val out = StringBuilder(input.length)
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            val expectedClose = openToCloseBracket[ch]
            if (expectedClose != null) {
                val closeIdx = findMatchingClose(input, i, expectedClose)
                if (closeIdx >= 0) {
                    out.append(' ')
                    i = closeIdx + 1
                    continue
                }
            }
            out.append(ch)
            i++
        }
        return out.toString()
    }

    private fun findMatchingClose(input: String, openIdx: Int, expectedClose: Char): Int {
        val stack = ArrayDeque<Char>()
        stack.addLast(expectedClose)
        for (j in (openIdx + 1) until input.length) {
            val ch = input[j]
            val nestedClose = openToCloseBracket[ch]
            if (nestedClose != null) {
                stack.addLast(nestedClose)
            } else if (ch in closeBrackets && stack.isNotEmpty() && stack.last() == ch) {
                stack.removeLast()
                if (stack.isEmpty()) {
                    return j
                }
            }
        }
        return -1
    }

    private fun collapseToWords(input: String): String {
        val out = StringBuilder(input.length)
        var pendingSpace = false
        for (ch in input) {
            if (ch.isLetterOrDigit()) {
                if (pendingSpace && out.isNotEmpty()) {
                    out.append(' ')
                }
                out.append(ch)
                pendingSpace = false
            } else {
                pendingSpace = true
            }
        }
        return out.toString()
    }

    private fun stripSpaces(input: String): String {
        if (input.none { it == ' ' }) return input
        val out = StringBuilder(input.length)
        for (ch in input) {
            if (ch != ' ') out.append(ch)
        }
        return out.toString()
    }

    private fun parsePositiveNumeral(token: String): Long? {
        if (token.isEmpty()) return null
        return if (token.all { it in '0'..'9' }) {
            parsePositiveArabic(token)
        } else {
            parsePositiveChinese(token)
        }
    }

    private fun parsePositiveArabic(token: String): Long? {
        val parsed = token.toLongOrNull() ?: return null
        return if (parsed > 0L) parsed else null
    }

    private fun parsePositiveChinese(token: String): Long? {
        if (token.isEmpty()) return null
        val hasUnits = token.any { it in smallUnitMap || it in largeUnitMap }
        if (!hasUnits) {
            var value = 0L
            for (ch in token) {
                val digit = when {
                    ch == '零' || ch == '〇' -> 0L
                    ch in digitMap -> digitMap.getValue(ch)
                    else -> return null
                }
                value = safeMultiply(value, 10L) ?: return null
                value = safeAdd(value, digit) ?: return null
            }
            return if (value > 0L) value else null
        }

        var total = 0L
        var section = 0L
        var currentDigit: Long? = null
        var sawNonZero = false

        for (i in token.indices) {
            val ch = token[i]
            when {
                ch == '零' || ch == '〇' -> {
                    currentDigit = 0L
                }
                ch == '两' || ch == '兩' -> {
                    val next = token.getOrNull(i + 1)
                    if (next !in liangAllowedNextUnits) return null
                    if (currentDigit != null && currentDigit != 0L) return null
                    currentDigit = 2L
                    sawNonZero = true
                }
                ch in digitMap -> {
                    if (currentDigit != null && currentDigit != 0L) return null
                    currentDigit = digitMap.getValue(ch)
                    sawNonZero = true
                }
                ch in smallUnitMap -> {
                    val unit = smallUnitMap.getValue(ch)
                    val factor = currentDigit ?: 1L
                    if (factor == 0L) return null
                    val scaled = safeMultiply(factor, unit) ?: return null
                    section = safeAdd(section, scaled) ?: return null
                    currentDigit = null
                    sawNonZero = true
                }
                ch in largeUnitMap -> {
                    val unit = largeUnitMap.getValue(ch)
                    if (currentDigit != null) {
                        section = safeAdd(section, currentDigit) ?: return null
                        currentDigit = null
                    }
                    if (section == 0L) {
                        section = 1L
                    }
                    val scaled = safeMultiply(section, unit) ?: return null
                    total = safeAdd(total, scaled) ?: return null
                    section = 0L
                    sawNonZero = true
                }
                else -> return null
            }
        }

        if (currentDigit != null) {
            section = safeAdd(section, currentDigit) ?: return null
        }
        val result = safeAdd(total, section) ?: return null
        return if (sawNonZero && result > 0L) result else null
    }

    private fun safeAdd(a: Long, b: Long): Long? = try {
        Math.addExact(a, b)
    } catch (_: ArithmeticException) {
        null
    }

    private fun safeMultiply(a: Long, b: Long): Long? = try {
        Math.multiplyExact(a, b)
    } catch (_: ArithmeticException) {
        null
    }

    internal fun bigramDiceSimilarity(a: String, b: String): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        if (a == b) return 1.0
        if (a.length < 2 || b.length < 2) return 0.0

        val totalA = a.length - 1
        val totalB = b.length - 1
        val countsA = HashMap<Int, Int>(totalA * 2)
        for (i in 0 until totalA) {
            val key = (a[i].code shl 16) or a[i + 1].code
            countsA[key] = (countsA[key] ?: 0) + 1
        }
        var intersection = 0
        for (i in 0 until totalB) {
            val key = (b[i].code shl 16) or b[i + 1].code
            val count = countsA[key] ?: 0
            if (count > 0) {
                intersection++
                countsA[key] = count - 1
            }
        }
        return (2.0 * intersection.toDouble()) / (totalA + totalB).toDouble()
    }
}

data class SuspiciousContentAssessment(
    val isSuspicious: Boolean,
    val reason: String?,
)

/**
 * Conservative heuristic detector that flags blank, placeholder/paywall-preview,
 * and very short chapter bodies so callers can silently attempt fallback sources
 * without falsely discarding real chapters that merely mention anti-piracy terms.
 */
object SuspiciousChapterDetector {
    const val DEFAULT_MIN_CONTENT_CHARS: Int = 50
    const val PLACEHOLDER_MAX_CHARS: Int = 400

    const val REASON_EMPTY_CONTENT: String = "EMPTY_CONTENT"
    const val REASON_PLACEHOLDER_TEXT: String = "PLACEHOLDER_TEXT"
    const val REASON_TOO_SHORT: String = "TOO_SHORT"

    private val placeholderPhrases = listOf(
        "正在加载",
        "内容加载失败",
        "手打中",
        "请稍后刷新",
        "本章为vip",
        "请登录后阅读",
        "订阅后阅读",
        "防盗章节",
        "转码失败",
        "内容正在转码",
        "章节内容缺失",
        "请稍后重试",
        "请购买后阅读",
    )

    fun assess(
        content: String,
        minContentChars: Int = DEFAULT_MIN_CONTENT_CHARS,
    ): SuspiciousContentAssessment {
        require(minContentChars >= 0) { "minContentChars must be >= 0" }
        val trimmed = content.trim()
        if (trimmed.isEmpty()) {
            return SuspiciousContentAssessment(isSuspicious = true, reason = REASON_EMPTY_CONTENT)
        }

        val normalized = collapseWhitespace(trimmed)
        if (normalized.length < PLACEHOLDER_MAX_CHARS) {
            val folded = Normalizer.normalize(normalized, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
            if (placeholderPhrases.any { folded.contains(it) }) {
                return SuspiciousContentAssessment(isSuspicious = true, reason = REASON_PLACEHOLDER_TEXT)
            }
        }

        if (normalized.length < minContentChars) {
            return SuspiciousContentAssessment(isSuspicious = true, reason = REASON_TOO_SHORT)
        }

        return SuspiciousContentAssessment(isSuspicious = false, reason = null)
    }

    private fun collapseWhitespace(input: String): String {
        val out = StringBuilder(input.length)
        var pendingSpace = false
        for (ch in input) {
            if (ch.isWhitespace()) {
                pendingSpace = true
            } else {
                if (pendingSpace && out.isNotEmpty()) {
                    out.append(' ')
                }
                out.append(ch)
                pendingSpace = false
            }
        }
        return out.toString()
    }
}

sealed interface PrimaryChapterOutcome {
    data class Success(val content: String, val title: String) : PrimaryChapterOutcome
    data class Failure(val error: String, val errorCode: String? = null) : PrimaryChapterOutcome
}

data class FallbackCandidateSource<S>(
    val sourceId: String,
    val sourceName: String,
    val host: String? = null,
    val healthScore: Double = 50.0,
    val payload: S,
)

data class FallbackChapterHit(
    val title: String,
    val chapterUrl: String,
    val content: String,
)

data class FallbackAttempt(
    val sourceId: String,
    val sourceName: String,
    val ok: Boolean,
    val latencyMs: Long,
    val reason: String?,
)

data class FallbackResolutionResult(
    val content: String,
    val title: String,
    val resolvedSourceId: String,
    val resolvedSourceName: String,
    val resolvedChapterUrl: String?,
    val fallbackUsed: Boolean,
    val reason: String?,
    val attempts: List<FallbackAttempt>,
)

/**
 * Resolves chapter content with bounded, sequential silent fallback across healthy
 * alternate sources when the primary source fails or returns suspicious content.
 *
 * - Valid primary content returns immediately without acquiring or querying candidates.
 * - Reuses [SourceHealthTracker] to skip open-circuit sources, order candidates by
 *   health, record attempt outcomes, and release `HALF_OPEN` probes on cancellation.
 * - Never swallows outer [CancellationException]s.
 */
class ChapterFallbackResolver(
    private val healthTracker: SourceHealthTracker = SourceHealthTracker(),
    private val maxFallbackSources: Int = DEFAULT_MAX_FALLBACK_SOURCES,
    private val perSourceTimeoutMs: Long = DEFAULT_PER_SOURCE_TIMEOUT_MS,
    private val totalTimeoutMs: Long = DEFAULT_TOTAL_TIMEOUT_MS,
    private val minContentChars: Int = SuspiciousChapterDetector.DEFAULT_MIN_CONTENT_CHARS,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    init {
        require(maxFallbackSources >= 0) { "maxFallbackSources must be >= 0" }
        require(perSourceTimeoutMs >= 1L) { "perSourceTimeoutMs must be >= 1" }
        require(totalTimeoutMs >= 1L) { "totalTimeoutMs must be >= 1" }
        require(minContentChars >= 0) { "minContentChars must be >= 0" }
    }

    private data class ScoredCandidate<S>(
        val candidate: FallbackCandidateSource<S>,
        val circuitRank: Int,
        val effectiveScore: Double,
        val avgLatencyMs: Double,
        val inputIndex: Int,
    )

    private data class BestShortFallback<S>(
        val candidate: FallbackCandidateSource<S>,
        val hit: FallbackChapterHit,
        val trimmedLength: Int,
    )

    suspend fun <S> resolve(
        primarySourceId: String,
        primarySourceName: String,
        primaryChapterUrl: String?,
        primaryOutcome: PrimaryChapterOutcome,
        candidates: List<FallbackCandidateSource<S>>,
        candidateFetcher: suspend (FallbackCandidateSource<S>) -> FallbackChapterHit?,
    ): FallbackResolutionResult? {
        val triggerReason = when (primaryOutcome) {
            is PrimaryChapterOutcome.Failure -> REASON_PRIMARY_FAILED
            is PrimaryChapterOutcome.Success -> {
                val assessment = SuspiciousChapterDetector.assess(primaryOutcome.content, minContentChars)
                if (!assessment.isSuspicious) {
                    return FallbackResolutionResult(
                        content = primaryOutcome.content,
                        title = primaryOutcome.title,
                        resolvedSourceId = primarySourceId,
                        resolvedSourceName = primarySourceName,
                        resolvedChapterUrl = primaryChapterUrl,
                        fallbackUsed = false,
                        reason = null,
                        attempts = emptyList(),
                    )
                }
                assessment.reason ?: SuspiciousChapterDetector.REASON_EMPTY_CONTENT
            }
        }

        val ordered = rankCandidates(primarySourceId, candidates)
        val attempts = ArrayList<FallbackAttempt>()
        val startedAt = clockMs()
        var executedCount = 0
        var bestShortFallback: BestShortFallback<S>? = null

        for (candidate in ordered) {
            if (executedCount >= maxFallbackSources) break
            val remainingMs = totalTimeoutMs - (clockMs() - startedAt).coerceAtLeast(0L)
            if (remainingMs <= 0L) break

            if (!healthTracker.tryAcquire(candidate.sourceId)) {
                attempts.add(
                    FallbackAttempt(
                        sourceId = candidate.sourceId,
                        sourceName = candidate.sourceName,
                        ok = false,
                        latencyMs = 0L,
                        reason = REASON_CIRCUIT_OPEN,
                    ),
                )
                continue
            }

            executedCount++
            val attemptTimeoutMs = minOf(perSourceTimeoutMs, remainingMs)
            val attemptStart = clockMs()
            var outcomeRecorded = false

            try {
                val hit = withTimeout(attemptTimeoutMs) {
                    candidateFetcher(candidate)
                }
                val latency = (clockMs() - attemptStart).coerceAtLeast(0L)

                if (hit == null) {
                    attempts.add(
                        FallbackAttempt(
                            sourceId = candidate.sourceId,
                            sourceName = candidate.sourceName,
                            ok = false,
                            latencyMs = latency,
                            reason = REASON_NOT_FOUND,
                        ),
                    )
                    continue
                }

                val hitAssessment = SuspiciousChapterDetector.assess(hit.content, minContentChars)
                if (!hitAssessment.isSuspicious) {
                    healthTracker.recordSuccess(candidate.sourceId, latency)
                    outcomeRecorded = true
                    attempts.add(
                        FallbackAttempt(
                            sourceId = candidate.sourceId,
                            sourceName = candidate.sourceName,
                            ok = true,
                            latencyMs = latency,
                            reason = null,
                        ),
                    )
                    return FallbackResolutionResult(
                        content = hit.content,
                        title = hit.title,
                        resolvedSourceId = candidate.sourceId,
                        resolvedSourceName = candidate.sourceName,
                        resolvedChapterUrl = hit.chapterUrl,
                        fallbackUsed = true,
                        reason = triggerReason,
                        attempts = attempts,
                    )
                }

                when (hitAssessment.reason) {
                    SuspiciousChapterDetector.REASON_EMPTY_CONTENT,
                    SuspiciousChapterDetector.REASON_PLACEHOLDER_TEXT,
                    -> {
                        healthTracker.recordFailure(candidate.sourceId, latency, isTimeout = false)
                        outcomeRecorded = true
                    }
                    SuspiciousChapterDetector.REASON_TOO_SHORT -> {
                        val trimmedLen = hit.content.trim().length
                        if (trimmedLen > 0 && (bestShortFallback == null || trimmedLen > bestShortFallback.trimmedLength)) {
                            bestShortFallback = BestShortFallback(candidate, hit, trimmedLen)
                        }
                    }
                }

                attempts.add(
                    FallbackAttempt(
                        sourceId = candidate.sourceId,
                        sourceName = candidate.sourceName,
                        ok = false,
                        latencyMs = latency,
                        reason = hitAssessment.reason,
                    ),
                )
            } catch (te: TimeoutCancellationException) {
                if (!currentCoroutineContext().isActive) {
                    throw te
                }
                val latency = (clockMs() - attemptStart).coerceAtLeast(0L)
                healthTracker.recordFailure(candidate.sourceId, latency, isTimeout = true)
                outcomeRecorded = true
                attempts.add(
                    FallbackAttempt(
                        sourceId = candidate.sourceId,
                        sourceName = candidate.sourceName,
                        ok = false,
                        latencyMs = latency,
                        reason = REASON_TIMEOUT,
                    ),
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                val latency = (clockMs() - attemptStart).coerceAtLeast(0L)
                healthTracker.recordFailure(candidate.sourceId, latency, isTimeout = false)
                outcomeRecorded = true
                attempts.add(
                    FallbackAttempt(
                        sourceId = candidate.sourceId,
                        sourceName = candidate.sourceName,
                        ok = false,
                        latencyMs = latency,
                        reason = formatError(e),
                    ),
                )
            } finally {
                if (!outcomeRecorded) {
                    healthTracker.releaseProbeOnCancel(candidate.sourceId)
                }
            }
        }

        val primaryIsBlankOrFailed = primaryOutcome is PrimaryChapterOutcome.Failure ||
            (primaryOutcome is PrimaryChapterOutcome.Success && primaryOutcome.content.isBlank())
        val primaryTrimmedLength = if (primaryOutcome is PrimaryChapterOutcome.Success) {
            primaryOutcome.content.trim().length
        } else {
            0
        }

        val chosenShort = bestShortFallback
        if (chosenShort != null && (
                primaryIsBlankOrFailed ||
                    (
                        triggerReason == SuspiciousChapterDetector.REASON_PLACEHOLDER_TEXT &&
                            chosenShort.trimmedLength > primaryTrimmedLength
                        )
                )
        ) {
            return FallbackResolutionResult(
                content = chosenShort.hit.content,
                title = chosenShort.hit.title,
                resolvedSourceId = chosenShort.candidate.sourceId,
                resolvedSourceName = chosenShort.candidate.sourceName,
                resolvedChapterUrl = chosenShort.hit.chapterUrl,
                fallbackUsed = true,
                reason = triggerReason,
                attempts = attempts,
            )
        }

        return when (primaryOutcome) {
            is PrimaryChapterOutcome.Success -> FallbackResolutionResult(
                content = primaryOutcome.content,
                title = primaryOutcome.title,
                resolvedSourceId = primarySourceId,
                resolvedSourceName = primarySourceName,
                resolvedChapterUrl = primaryChapterUrl,
                fallbackUsed = false,
                reason = null,
                attempts = attempts,
            )
            is PrimaryChapterOutcome.Failure -> null
        }
    }

    private fun <S> rankCandidates(
        primarySourceId: String,
        candidates: List<FallbackCandidateSource<S>>,
    ): List<FallbackCandidateSource<S>> {
        if (candidates.isEmpty() || maxFallbackSources == 0) return emptyList()

        val deduped = LinkedHashMap<String, FallbackCandidateSource<S>>()
        for (candidate in candidates) {
            if (candidate.sourceId.isBlank() || candidate.sourceId == primarySourceId) continue
            val existing = deduped[candidate.sourceId]
            if (existing == null || candidate.healthScore > existing.healthScore) {
                deduped[candidate.sourceId] = candidate
            }
        }

        return deduped.values
            .withIndex()
            .map { (idx, candidate) ->
                val snapshot = healthTracker.snapshot(candidate.sourceId)
                val circuitRank = when (snapshot.circuitState) {
                    CircuitState.CLOSED -> 0
                    CircuitState.HALF_OPEN -> 1
                    CircuitState.OPEN -> 2
                }
                val hasSamples = snapshot.successCount + snapshot.failureCount > 0L
                val effectiveScore = if (hasSamples) snapshot.healthScore else candidate.healthScore
                val avgLatency = if (hasSamples) snapshot.avgLatencyMs else Double.POSITIVE_INFINITY
                ScoredCandidate(
                    candidate = candidate,
                    circuitRank = circuitRank,
                    effectiveScore = effectiveScore,
                    avgLatencyMs = avgLatency,
                    inputIndex = idx,
                )
            }
            .sortedWith(
                compareBy<ScoredCandidate<S>> { it.circuitRank }
                    .thenByDescending { it.effectiveScore }
                    .thenBy { it.avgLatencyMs }
                    .thenBy { it.inputIndex },
            )
            .map { it.candidate }
    }

    private fun formatError(error: Exception): String {
        val raw = SsrfGuard.unwrapSsrfException(error)?.message?.takeIf { it.isNotBlank() }
            ?: error.message?.takeIf { it.isNotBlank() }
            ?: error::class.simpleName.orEmpty()
        val trimmed = raw.trim()
        return if (trimmed.length <= MAX_ERROR_LENGTH) trimmed else trimmed.substring(0, MAX_ERROR_LENGTH)
    }

    companion object {
        const val DEFAULT_MAX_FALLBACK_SOURCES: Int = 3
        const val DEFAULT_PER_SOURCE_TIMEOUT_MS: Long = 3_500L
        const val DEFAULT_TOTAL_TIMEOUT_MS: Long = 8_000L
        const val MAX_ERROR_LENGTH: Int = 200

        const val REASON_PRIMARY_FAILED: String = "primary_failed"
        const val REASON_CIRCUIT_OPEN: String = "circuit_open"
        const val REASON_NOT_FOUND: String = "not_found"
        const val REASON_TIMEOUT: String = "timeout"
    }
}
