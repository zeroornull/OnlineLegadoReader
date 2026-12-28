package com.onlinereader.source.model

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.nullable
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

@Serializable
enum class SourceScope {
    PUBLIC,
    PRIVATE,
}

/**
 * Legado 3.0 compatible book-source schema.
 */
@Serializable
data class BookSource(
    val bookSourceUrl: String,
    val bookSourceName: String,
    val bookSourceGroup: String? = null,
    val bookSourceType: Int = 0, // 0 = text, 1 = audio, 2 = image, 3 = file
    val enabled: Boolean = true,
    val enabledExplore: Boolean = true,
    val customOrder: Int = 0,
    val weight: Int = 0,
    val header: String? = null,
    val loginUrl: String? = null,
    val loginCheckJs: String? = null,
    val searchUrl: String? = null,
    val exploreUrl: String? = null,
    val ruleSearch: SearchRule? = null,
    val ruleExplore: ExploreRule? = null,
    val ruleBookInfo: BookInfoRule? = null,
    val ruleToc: TocRule? = null,
    val ruleContent: ContentRule? = null,
    val lastUpdateTime: Long = 0L,
    val bookSourceComment: String? = null,
    val jsLib: String? = null,
    val enabledCookieJar: Boolean = true,
    @Serializable(with = ConcurrentRateSerializer::class)
    val concurrentRate: String? = null,
) {
    /**
     * Parsed Legado 3.0 [concurrentRate] policy, or `null` when absent, non-positive, or malformed.
     */
    val concurrentRateSpec: ConcurrentRateSpec?
        get() = parseConcurrentRate(concurrentRate)

    /**
     * Stable SHA-256 hash of the source definition for rule/script compiler cache partitioning.
     */
    fun computeHash(): String {
        val canonical = BookSourceParser.json.encodeToString(serializer(), this)
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(canonical.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}

/**
 * Parsed Legado 3.0 `concurrentRate` policy.
 *
 * - `"1000"` -> `minIntervalMs = 1000L, burstCapacity = 1`
 * - `"2/1000"` -> `minIntervalMs = 500L, burstCapacity = 2` (capped to `1..8`)
 */
data class ConcurrentRateSpec(
    val minIntervalMs: Long,
    val burstCapacity: Int,
) {
    init {
        require(minIntervalMs in 1L..MAX_INTERVAL_MS) {
            "minIntervalMs must be in 1..$MAX_INTERVAL_MS, got $minIntervalMs"
        }
        require(burstCapacity in 1..MAX_BURST_CAPACITY) {
            "burstCapacity must be in 1..$MAX_BURST_CAPACITY, got $burstCapacity"
        }
    }

    companion object {
        const val MAX_INTERVAL_MS: Long = 60_000L
        const val MAX_BURST_CAPACITY: Int = 8
    }
}

/**
 * Parses a Legado 3.0 `concurrentRate` expression into a bounded [ConcurrentRateSpec].
 *
 * Supported forms:
 * - Positive integer string `"1000"` (minimum interval in ms, burst capacity 1).
 * - Rate ratio `"2/1000"` (`count/windowMs`, both positive; interval = `maxOf(1L, windowMs / count)`,
 *   burst capacity = `count.coerceIn(1, 8)`).
 *
 * Extreme intervals are capped at [ConcurrentRateSpec.MAX_INTERVAL_MS] (`60_000L`).
 * Blank, zero, negative, or malformed inputs return `null` without throwing.
 */
fun parseConcurrentRate(raw: String?): ConcurrentRateSpec? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val slashIdx = trimmed.indexOf('/')
    if (slashIdx < 0) {
        if (!trimmed.isAsciiDigits()) return null
        val intervalMs = trimmed.toLongOrNull() ?: return null
        if (intervalMs <= 0L) return null
        return ConcurrentRateSpec(
            minIntervalMs = intervalMs.coerceAtMost(ConcurrentRateSpec.MAX_INTERVAL_MS),
            burstCapacity = 1,
        )
    }

    if (trimmed.indexOf('/', slashIdx + 1) >= 0) return null
    val countStr = trimmed.substring(0, slashIdx).trim()
    val windowStr = trimmed.substring(slashIdx + 1).trim()
    if (!countStr.isAsciiDigits() || !windowStr.isAsciiDigits()) return null
    val count = countStr.toLongOrNull() ?: return null
    val windowMs = windowStr.toLongOrNull() ?: return null
    if (count <= 0L || windowMs <= 0L) return null

    val minIntervalMs = maxOf(1L, windowMs / count)
        .coerceAtMost(ConcurrentRateSpec.MAX_INTERVAL_MS)
    val burstCapacity = count.coerceIn(1L, ConcurrentRateSpec.MAX_BURST_CAPACITY.toLong()).toInt()
    return ConcurrentRateSpec(minIntervalMs = minIntervalMs, burstCapacity = burstCapacity)
}

private fun String.isAsciiDigits(): Boolean =
    isNotEmpty() && all { it in '0'..'9' }

/**
 * Lenient serializer for Legado `concurrentRate`, accepting JSON strings (`"1000"`, `"2/1000"`),
 * JSON numbers (`1000`), and `null`, while gracefully mapping booleans/arrays/objects to `null`
 * so source import never fails.
 */
object ConcurrentRateSerializer : KSerializer<String?> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("ConcurrentRate", PrimitiveKind.STRING).nullable

    @OptIn(ExperimentalSerializationApi::class)
    override fun deserialize(decoder: Decoder): String? {
        if (decoder is JsonDecoder) {
            return when (val element = decoder.decodeJsonElement()) {
                is JsonNull -> null
                is JsonPrimitive -> when {
                    element.isString -> element.content
                    element.booleanOrNull != null -> null
                    else -> element.content
                }
                else -> null
            }
        }
        return if (decoder.decodeNotNullMark()) decoder.decodeString() else decoder.decodeNull()
    }

    @OptIn(ExperimentalSerializationApi::class)
    override fun serialize(encoder: Encoder, value: String?) {
        if (value == null) {
            encoder.encodeNull()
        } else {
            encoder.encodeString(value)
        }
    }
}

@Serializable
data class SearchRule(
    val checkKeyWord: String? = null,
    val bookList: String? = null,
    val name: String? = null,
    val author: String? = null,
    val intro: String? = null,
    val kind: String? = null,
    val lastChapter: String? = null,
    val bookUrl: String? = null,
    val coverUrl: String? = null,
    val wordCount: String? = null,
)

@Serializable
data class ExploreRule(
    val bookList: String? = null,
    val name: String? = null,
    val author: String? = null,
    val intro: String? = null,
    val kind: String? = null,
    val lastChapter: String? = null,
    val bookUrl: String? = null,
    val coverUrl: String? = null,
    val wordCount: String? = null,
)

@Serializable
data class BookInfoRule(
    val init: String? = null,
    val name: String? = null,
    val author: String? = null,
    val intro: String? = null,
    val kind: String? = null,
    val lastChapter: String? = null,
    val coverUrl: String? = null,
    val tocUrl: String? = null,
    val wordCount: String? = null,
)

@Serializable
data class TocRule(
    val preUpdateJs: String? = null,
    val chapterList: String? = null,
    val chapterName: String? = null,
    val chapterUrl: String? = null,
    val nextTocUrl: String? = null,
    val isVolume: String? = null,
    val isVip: String? = null,
    val updateTime: String? = null,
)

@Serializable
data class ContentRule(
    val content: String? = null,
    val nextContentUrl: String? = null,
    val replaceRegex: String? = null,
    val webJs: String? = null,
    val sourceRegex: String? = null,
    val title: String? = null,
)

object BookSourceParser {
    val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    fun parseSingle(rawJson: String): BookSource =
        json.decodeFromString(BookSource.serializer(), rawJson)

    fun parseList(rawJson: String): List<BookSource> {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return emptyList()
        return when (val element = json.parseToJsonElement(trimmed)) {
            is JsonArray -> element.map { json.decodeFromJsonElement(BookSource.serializer(), it) }
            is JsonObject -> listOf(json.decodeFromJsonElement(BookSource.serializer(), element))
            else -> throw IllegalArgumentException("Book source JSON must be an object or array")
        }
    }
}
