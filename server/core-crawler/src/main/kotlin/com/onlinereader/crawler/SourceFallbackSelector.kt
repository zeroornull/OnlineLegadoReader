package com.onlinereader.crawler

import java.text.Normalizer
import java.util.Locale

data class FallbackQuery(
    val title: String,
    val author: String? = null,
    val excludeSourceId: String? = null,
    val excludeBookUrl: String? = null,
)

data class FallbackCandidate(
    val sourceId: String,
    val sourceName: String = sourceId,
    val bookUrl: String,
    val title: String,
    val author: String? = null,
    val latestChapter: String? = null,
    val coverUrl: String? = null,
    val latencyMs: Long? = null,
)

enum class FallbackMatchKind {
    EXACT_TITLE_AND_AUTHOR,
    EXACT_TITLE,
    SIMILAR_TITLE_AND_AUTHOR,
    SIMILAR_TITLE,
}

data class RankedFallbackCandidate(
    val candidate: FallbackCandidate,
    val normalizedTitle: String,
    val normalizedAuthor: String,
    val titleSimilarity: Double,
    val authorMatched: Boolean,
    val matchKind: FallbackMatchKind,
    val matchTier: Int,
    val healthScore: Double,
    val circuitState: CircuitState,
    val effectiveLatencyMs: Double,
    val rankScore: Double,
)

/**
 * Pure, deterministic ranker for one-click source switching and missing-chapter fallback.
 *
 * Ranking order:
 * 1. Healthy/non-open-circuit sources before OPEN-circuit sources (or filtered out when
 *    `includeOpenCircuit = false`).
 * 2. Match tier: exact title + author > exact title > high title similarity + author > similar title.
 * 3. [SourceHealthTracker] healthScore descending (penalizing low health and open circuits).
 * 4. Latency ascending (candidate latency if provided, otherwise source EMA latency; unknown last).
 * 5. Title similarity descending, then `(sourceId, bookUrl)` ascending for deterministic ties.
 *
 * Deduplicates candidates by `(sourceId, bookUrl)` and caps the returned list size.
 */
class SourceFallbackSelector(
    private val healthTracker: SourceHealthTracker = SourceHealthTracker(),
    private val minTitleSimilarity: Double = DEFAULT_MIN_TITLE_SIMILARITY,
    private val highTitleSimilarityThreshold: Double = DEFAULT_HIGH_TITLE_SIMILARITY,
    private val defaultMaxResults: Int = DEFAULT_MAX_RESULTS,
) {
    init {
        require(minTitleSimilarity in 0.0..1.0) { "minTitleSimilarity must be in [0, 1]" }
        require(highTitleSimilarityThreshold in minTitleSimilarity..1.0) {
            "highTitleSimilarityThreshold must be in [minTitleSimilarity, 1]"
        }
        require(defaultMaxResults >= 0) { "defaultMaxResults must be >= 0" }
    }

    fun select(
        query: FallbackQuery,
        candidates: Collection<FallbackCandidate>,
        maxResults: Int = defaultMaxResults,
        includeOpenCircuit: Boolean = true,
    ): List<RankedFallbackCandidate> {
        require(maxResults >= 0) { "maxResults must be >= 0" }
        if (maxResults == 0 || candidates.isEmpty()) return emptyList()

        val normQueryTitle = normalizeTitle(query.title)
        if (normQueryTitle.isEmpty()) return emptyList()
        val normQueryAuthor = normalizeAuthor(query.author)
        val excludedSource = query.excludeSourceId?.takeIf { it.isNotBlank() }
        val excludedUrl = query.excludeBookUrl?.trim()?.takeIf { it.isNotEmpty() }

        val deduped = LinkedHashMap<Pair<String, String>, FallbackCandidate>()
        for (candidate in candidates) {
            if (candidate.sourceId.isBlank() || candidate.bookUrl.isBlank()) continue
            val normalizedUrl = candidate.bookUrl.trim()
            if (isExcluded(candidate.sourceId, normalizedUrl, excludedSource, excludedUrl)) {
                continue
            }
            val key = candidate.sourceId to normalizedUrl
            val existing = deduped[key]
            if (existing == null || isBetterDuplicate(candidate, existing, normQueryTitle, normQueryAuthor)) {
                deduped[key] = candidate
            }
        }

        val snapshotCache = HashMap<String, SourceHealthSnapshot>()
        val ranked = ArrayList<RankedFallbackCandidate>(deduped.size)
        for (candidate in deduped.values) {
            val normTitle = normalizeTitle(candidate.title)
            if (normTitle.isEmpty()) continue

            val snapshot = snapshotCache.getOrPut(candidate.sourceId) {
                healthTracker.snapshot(candidate.sourceId)
            }
            if (!includeOpenCircuit && snapshot.circuitState == CircuitState.OPEN) {
                continue
            }

            val normAuthor = normalizeAuthor(candidate.author)
            val similarity = titleSimilarity(normQueryTitle, normTitle)
            if (similarity < minTitleSimilarity) continue

            val exactTitle = normTitle == normQueryTitle
            val authorMatched = normQueryAuthor.isNotEmpty() && normAuthor == normQueryAuthor

            val (matchKind, matchTier) = when {
                exactTitle && authorMatched -> FallbackMatchKind.EXACT_TITLE_AND_AUTHOR to TIER_EXACT_TITLE_AND_AUTHOR
                exactTitle -> FallbackMatchKind.EXACT_TITLE to TIER_EXACT_TITLE
                similarity >= highTitleSimilarityThreshold && authorMatched ->
                    FallbackMatchKind.SIMILAR_TITLE_AND_AUTHOR to TIER_SIMILAR_TITLE_AND_AUTHOR
                else -> FallbackMatchKind.SIMILAR_TITLE to TIER_SIMILAR_TITLE
            }

            val effectiveLatency = resolveEffectiveLatencyMs(candidate, snapshot)
            val circuitBase = if (snapshot.circuitState == CircuitState.OPEN) 0.0 else 1_000.0
            val latencyPenalty = if (effectiveLatency.isFinite()) {
                (effectiveLatency / 1_000.0).coerceAtMost(10.0)
            } else {
                10.0
            }
            val rankScore = circuitBase +
                (matchTier * 200.0) +
                snapshot.healthScore +
                (similarity * 20.0) -
                latencyPenalty

            ranked.add(
                RankedFallbackCandidate(
                    candidate = candidate,
                    normalizedTitle = normTitle,
                    normalizedAuthor = normAuthor,
                    titleSimilarity = similarity,
                    authorMatched = authorMatched,
                    matchKind = matchKind,
                    matchTier = matchTier,
                    healthScore = snapshot.healthScore,
                    circuitState = snapshot.circuitState,
                    effectiveLatencyMs = effectiveLatency,
                    rankScore = rankScore,
                ),
            )
        }

        return ranked
            .sortedWith(
                compareBy<RankedFallbackCandidate> { if (it.circuitState == CircuitState.OPEN) 1 else 0 }
                    .thenByDescending { it.matchTier }
                    .thenByDescending { it.healthScore }
                    .thenBy { it.effectiveLatencyMs }
                    .thenByDescending { it.titleSimilarity }
                    .thenBy { it.candidate.sourceId }
                    .thenBy { it.candidate.bookUrl.trim() },
            )
            .take(maxResults)
    }

    private fun isExcluded(
        sourceId: String,
        normalizedUrl: String,
        excludedSource: String?,
        excludedUrl: String?,
    ): Boolean = when {
        excludedSource != null && excludedUrl != null -> sourceId == excludedSource && normalizedUrl == excludedUrl
        excludedSource != null -> sourceId == excludedSource
        excludedUrl != null -> normalizedUrl == excludedUrl
        else -> false
    }

    private fun isBetterDuplicate(
        incoming: FallbackCandidate,
        existing: FallbackCandidate,
        normQueryTitle: String,
        normQueryAuthor: String,
    ): Boolean {
        val incTitleSim = titleSimilarity(normQueryTitle, normalizeTitle(incoming.title))
        val exTitleSim = titleSimilarity(normQueryTitle, normalizeTitle(existing.title))
        val incAuthorMatch = normQueryAuthor.isNotEmpty() && normalizeAuthor(incoming.author) == normQueryAuthor
        val exAuthorMatch = normQueryAuthor.isNotEmpty() && normalizeAuthor(existing.author) == normQueryAuthor
        if (incAuthorMatch != exAuthorMatch) return incAuthorMatch
        if (incTitleSim != exTitleSim) return incTitleSim > exTitleSim
        val incHasAuthor = !incoming.author.isNullOrBlank()
        val exHasAuthor = !existing.author.isNullOrBlank()
        if (incHasAuthor != exHasAuthor) return incHasAuthor
        val incLat = incoming.latencyMs?.takeIf { it >= 0L }
        val exLat = existing.latencyMs?.takeIf { it >= 0L }
        return when {
            incLat != null && exLat != null -> incLat < exLat
            incLat != null -> true
            else -> false
        }
    }

    private fun resolveEffectiveLatencyMs(
        candidate: FallbackCandidate,
        snapshot: SourceHealthSnapshot,
    ): Double {
        val candidateLatency = candidate.latencyMs
        if (candidateLatency != null && candidateLatency >= 0L) {
            return candidateLatency.toDouble()
        }
        val trackedSamples = snapshot.successCount + snapshot.failureCount
        if (trackedSamples > 0L && snapshot.avgLatencyMs >= 0.0) {
            return snapshot.avgLatencyMs
        }
        return Double.POSITIVE_INFINITY
    }

    companion object {
        const val DEFAULT_MIN_TITLE_SIMILARITY: Double = 0.5
        const val DEFAULT_HIGH_TITLE_SIMILARITY: Double = 0.65
        const val DEFAULT_MAX_RESULTS: Int = 20

        private const val TIER_EXACT_TITLE_AND_AUTHOR = 4
        private const val TIER_EXACT_TITLE = 3
        private const val TIER_SIMILAR_TITLE_AND_AUTHOR = 2
        private const val TIER_SIMILAR_TITLE = 1

        private val bracketedEditionRegex = Regex(
            """\([^()]*\)|\[[^\[\]]*\]|【[^【】]*】|〔[^〔〕]*〕|〖[^〖〗]*〗|\{[^{}]*\}""",
        )

        /**
         * Normalizes a book title by converting fullwidth ASCII/punctuation to halfwidth (NFKC),
         * stripping bracketed edition/status tags when non-empty content remains, stripping
         * remaining punctuation/whitespace, and case-folding.
         */
        fun normalizeTitle(raw: String?): String = normalizeText(raw)

        /**
         * Normalizes an author name with the same fullwidth->halfwidth, bracketed-tag stripping,
         * punctuation stripping, and case-folding rules as [normalizeTitle].
         */
        fun normalizeAuthor(raw: String?): String = normalizeText(raw)

        private fun normalizeText(raw: String?): String {
            if (raw.isNullOrBlank()) return ""
            var normalized = Normalizer.normalize(raw, Normalizer.Form.NFKC)
                .trim()
                .lowercase(Locale.ROOT)

            repeat(4) {
                val stripped = bracketedEditionRegex.replace(normalized, "").trim()
                if (stripped == normalized) return@repeat
                if (stripped.any { it.isLetterOrDigit() }) {
                    normalized = stripped
                } else {
                    return@repeat
                }
            }

            return buildString(normalized.length) {
                for (ch in normalized) {
                    if (ch.isLetterOrDigit()) {
                        append(ch)
                    }
                }
            }
        }

        /**
         * Computes a similarity score in `[0.0, 1.0]` combining normalized Levenshtein similarity
         * and multiset character-bigram Dice similarity for already-normalized strings.
         */
        fun titleSimilarity(normalizedA: String, normalizedB: String): Double {
            if (normalizedA.isEmpty() || normalizedB.isEmpty()) return 0.0
            if (normalizedA == normalizedB) return 1.0
            val maxLen = maxOf(normalizedA.length, normalizedB.length)
            val levSim = 1.0 - levenshteinDistance(normalizedA, normalizedB).toDouble() / maxLen.toDouble()
            if (normalizedA.length < 2 || normalizedB.length < 2) {
                return levSim.coerceIn(0.0, 1.0)
            }
            val diceSim = bigramDiceSimilarity(normalizedA, normalizedB)
            return (0.6 * levSim + 0.4 * diceSim).coerceIn(0.0, 1.0)
        }

        private fun levenshteinDistance(a: String, b: String): Int {
            if (a.length < b.length) return levenshteinDistance(b, a)
            var prev = IntArray(b.length + 1) { it }
            var curr = IntArray(b.length + 1)
            for (i in 1..a.length) {
                curr[0] = i
                val ca = a[i - 1]
                for (j in 1..b.length) {
                    val cost = if (ca == b[j - 1]) 0 else 1
                    curr[j] = minOf(
                        curr[j - 1] + 1,
                        prev[j] + 1,
                        prev[j - 1] + cost,
                    )
                }
                val tmp = prev
                prev = curr
                curr = tmp
            }
            return prev[b.length]
        }

        private fun bigramDiceSimilarity(a: String, b: String): Double {
            val countsA = HashMap<Int, Int>(a.length)
            val totalA = a.length - 1
            for (i in 0 until totalA) {
                val key = (a[i].code shl 16) or a[i + 1].code
                countsA[key] = (countsA[key] ?: 0) + 1
            }
            val totalB = b.length - 1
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
}
