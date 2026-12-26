package com.onlinereader.source.subscription

import com.onlinereader.source.model.BookSource
import com.onlinereader.source.model.BookSourceParser
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.net.URI
import java.nio.charset.StandardCharsets

class SubscriptionPayloadTooLargeException(message: String) : IllegalArgumentException(message)

@Serializable
data class SubscriptionParseConfig(
    val maxBytes: Int = DEFAULT_MAX_BYTES,
    val maxSources: Int = DEFAULT_MAX_SOURCES,
    val allowHttpUrls: Boolean = true,
    val maxErrors: Int = DEFAULT_MAX_ERRORS,
) {
    init {
        require(maxBytes > 0) { "maxBytes must be > 0" }
        require(maxSources > 0) { "maxSources must be > 0" }
        require(maxErrors >= 0) { "maxErrors must be >= 0" }
    }

    companion object {
        const val DEFAULT_MAX_BYTES: Int = 5 * 1024 * 1024
        const val DEFAULT_MAX_SOURCES: Int = 2_000
        const val DEFAULT_MAX_ERRORS: Int = 200
    }
}

@Serializable
data class SubscriptionParseError(
    val index: Int,
    val bookSourceUrl: String? = null,
    val message: String,
)

@Serializable
data class SubscriptionParseResult(
    val sources: List<BookSource>,
    val invalidCount: Int,
    val errors: List<SubscriptionParseError>,
)

@Serializable
data class UpdatedSourceEntry(
    val bookSourceUrl: String,
    val previousHash: String,
    val newHash: String,
    val changedFields: List<String>,
    val previous: BookSource,
    val updated: BookSource,
)

@Serializable
data class SubscriptionDiffPolicy(
    val autoDeleteRemoved: Boolean = false,
)

@Serializable
data class SourceSubscriptionDiff(
    val added: List<BookSource>,
    val updated: List<UpdatedSourceEntry>,
    val unchanged: List<BookSource>,
    val removed: List<BookSource>,
    val invalidCount: Int,
    val errors: List<SubscriptionParseError>,
    val autoDeleteRemoved: Boolean = false,
) {
    /**
     * Removal candidates that policy explicitly permits deleting.
     * Always empty unless [autoDeleteRemoved] is `true`.
     */
    val deletable: List<BookSource>
        get() = if (autoDeleteRemoved) removed else emptyList()
}

/**
 * Parses Legado 3.0 book-source subscription payloads (JSON array or single object)
 * with payload byte/count limits, per-item validation, deterministic deduplication,
 * and structured diff calculation keyed by `bookSourceUrl`.
 */
object SourceSubscriptionParser {
    private const val MAX_ERROR_MESSAGE_LENGTH = 300

    /**
     * Parses and validates a subscription JSON payload into deduplicated, URL-sorted [BookSource]s.
     *
     * Throws [SubscriptionPayloadTooLargeException] when the payload exceeds [SubscriptionParseConfig.maxBytes]
     * or contains more than [SubscriptionParseConfig.maxSources] entries.
     */
    fun parse(
        rawJson: String,
        config: SubscriptionParseConfig = SubscriptionParseConfig(),
    ): SubscriptionParseResult {
        if (rawJson.length > config.maxBytes) {
            throw SubscriptionPayloadTooLargeException(
                "Subscription payload exceeds maximum size of ${config.maxBytes} bytes",
            )
        }
        val byteSize = rawJson.toByteArray(StandardCharsets.UTF_8).size
        if (byteSize > config.maxBytes) {
            throw SubscriptionPayloadTooLargeException(
                "Subscription payload ($byteSize bytes) exceeds maximum size of ${config.maxBytes} bytes",
            )
        }

        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) {
            return SubscriptionParseResult(
                sources = emptyList(),
                invalidCount = 0,
                errors = emptyList(),
            )
        }

        val root: JsonElement = try {
            BookSourceParser.json.parseToJsonElement(trimmed)
        } catch (e: Exception) {
            return SubscriptionParseResult(
                sources = emptyList(),
                invalidCount = 1,
                errors = listOf(
                    SubscriptionParseError(
                        index = -1,
                        message = truncateError("Malformed subscription JSON: ${e.message ?: e::class.simpleName}"),
                    ),
                ),
            )
        }

        val elements: List<JsonElement> = when (root) {
            is JsonArray -> {
                if (root.size > config.maxSources) {
                    throw SubscriptionPayloadTooLargeException(
                        "Subscription contains ${root.size} entries, exceeding maximum of ${config.maxSources}",
                    )
                }
                root
            }
            is JsonObject -> listOf(root)
            else -> {
                return SubscriptionParseResult(
                    sources = emptyList(),
                    invalidCount = 1,
                    errors = listOf(
                        SubscriptionParseError(
                            index = -1,
                            message = "Subscription JSON must be an array or object",
                        ),
                    ),
                )
            }
        }

        val deduped = LinkedHashMap<String, BookSource>()
        val errors = mutableListOf<SubscriptionParseError>()
        var invalidCount = 0

        fun recordError(index: Int, url: String?, message: String) {
            invalidCount++
            if (errors.size < config.maxErrors) {
                errors.add(
                    SubscriptionParseError(
                        index = index,
                        bookSourceUrl = url?.take(MAX_ERROR_MESSAGE_LENGTH),
                        message = truncateError(message),
                    ),
                )
            }
        }

        for ((index, element) in elements.withIndex()) {
            val obj = element as? JsonObject
            if (obj == null) {
                recordError(index, null, "Entry must be a JSON object")
                continue
            }

            val rawUrlHint = (obj["bookSourceUrl"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
            val decoded = try {
                BookSourceParser.json.decodeFromJsonElement(BookSource.serializer(), obj)
            } catch (e: Exception) {
                recordError(index, rawUrlHint, "Invalid book source entry: ${e.message ?: e::class.simpleName}")
                continue
            }

            val normalizedUrl = decoded.bookSourceUrl.trim()
            val normalizedName = decoded.bookSourceName.trim()
            val validationError = validateSource(normalizedUrl, normalizedName, config.allowHttpUrls)
            if (validationError != null) {
                recordError(index, normalizedUrl.ifEmpty { rawUrlHint }, validationError)
                continue
            }

            val normalized = if (normalizedUrl != decoded.bookSourceUrl || normalizedName != decoded.bookSourceName) {
                decoded.copy(bookSourceUrl = normalizedUrl, bookSourceName = normalizedName)
            } else {
                decoded
            }
            // Deterministic last-entry-wins deduplication keyed by trimmed bookSourceUrl.
            deduped[normalizedUrl] = normalized
        }

        return SubscriptionParseResult(
            sources = deduped.values.sortedBy { it.bookSourceUrl },
            invalidCount = invalidCount,
            errors = errors,
        )
    }

    /**
     * Parses [rawJson] and computes a deterministic diff against [existing].
     */
    fun diff(
        existing: List<BookSource>,
        rawJson: String,
        config: SubscriptionParseConfig = SubscriptionParseConfig(),
        policy: SubscriptionDiffPolicy = SubscriptionDiffPolicy(),
    ): SourceSubscriptionDiff {
        val parsed = parse(rawJson, config)
        return diffSources(
            existing = existing,
            incoming = parsed.sources,
            invalidCount = parsed.invalidCount,
            errors = parsed.errors,
            policy = policy,
        )
    }

    /**
     * Computes a deterministic diff between [existing] and already-parsed [incoming] sources,
     * keyed by trimmed `bookSourceUrl`.
     *
     * Entries present in [existing] but missing from [incoming] are returned under
     * [SourceSubscriptionDiff.removed] as candidates only; [SourceSubscriptionDiff.deletable]
     * stays empty unless [policy] sets `autoDeleteRemoved = true`.
     */
    fun diffSources(
        existing: List<BookSource>,
        incoming: List<BookSource>,
        invalidCount: Int = 0,
        errors: List<SubscriptionParseError> = emptyList(),
        policy: SubscriptionDiffPolicy = SubscriptionDiffPolicy(),
    ): SourceSubscriptionDiff {
        val existingMap = LinkedHashMap<String, BookSource>()
        for (source in existing) {
            val key = source.bookSourceUrl.trim()
            if (key.isNotEmpty()) {
                existingMap[key] = source
            }
        }

        val incomingMap = LinkedHashMap<String, BookSource>()
        for (source in incoming) {
            val key = source.bookSourceUrl.trim()
            if (key.isNotEmpty()) {
                incomingMap[key] = source
            }
        }

        val added = mutableListOf<BookSource>()
        val updated = mutableListOf<UpdatedSourceEntry>()
        val unchanged = mutableListOf<BookSource>()
        val removed = mutableListOf<BookSource>()

        val sortedIncomingKeys = incomingMap.keys.sorted()
        for (key in sortedIncomingKeys) {
            val next = incomingMap.getValue(key)
            val prev = existingMap[key]
            if (prev == null) {
                added.add(next)
            } else {
                val prevHash = prev.computeHash()
                val nextHash = next.computeHash()
                if (prevHash == nextHash) {
                    unchanged.add(next)
                } else {
                    updated.add(
                        UpdatedSourceEntry(
                            bookSourceUrl = key,
                            previousHash = prevHash,
                            newHash = nextHash,
                            changedFields = computeChangedFields(prev, next),
                            previous = prev,
                            updated = next,
                        ),
                    )
                }
            }
        }

        for (key in existingMap.keys.sorted()) {
            if (key !in incomingMap) {
                removed.add(existingMap.getValue(key))
            }
        }

        return SourceSubscriptionDiff(
            added = added,
            updated = updated,
            unchanged = unchanged,
            removed = removed,
            invalidCount = invalidCount,
            errors = errors,
            autoDeleteRemoved = policy.autoDeleteRemoved,
        )
    }

    private fun validateSource(
        bookSourceUrl: String,
        bookSourceName: String,
        allowHttpUrls: Boolean,
    ): String? {
        if (bookSourceUrl.isEmpty()) return "Missing bookSourceUrl"
        if (bookSourceName.isEmpty()) return "Missing bookSourceName"

        val uri = runCatching { URI(bookSourceUrl) }.getOrNull()
            ?: return "Invalid bookSourceUrl URI syntax"
        val scheme = uri.scheme?.lowercase()
        val validScheme = when (scheme) {
            "https" -> true
            "http" -> allowHttpUrls
            else -> false
        }
        if (!validScheme) {
            return if (scheme == "http") {
                "HTTP bookSourceUrl is disallowed by policy"
            } else {
                "Unsupported bookSourceUrl scheme: ${scheme ?: "none"}"
            }
        }
        if (uri.host.isNullOrBlank()) {
            return "bookSourceUrl is missing host"
        }
        return null
    }

    private fun computeChangedFields(prev: BookSource, next: BookSource): List<String> {
        val changed = mutableListOf<String>()
        if (prev.bookSourceUrl != next.bookSourceUrl) changed.add("bookSourceUrl")
        if (prev.bookSourceName != next.bookSourceName) changed.add("bookSourceName")
        if (prev.bookSourceGroup != next.bookSourceGroup) changed.add("bookSourceGroup")
        if (prev.bookSourceType != next.bookSourceType) changed.add("bookSourceType")
        if (prev.enabled != next.enabled) changed.add("enabled")
        if (prev.enabledExplore != next.enabledExplore) changed.add("enabledExplore")
        if (prev.customOrder != next.customOrder) changed.add("customOrder")
        if (prev.weight != next.weight) changed.add("weight")
        if (prev.header != next.header) changed.add("header")
        if (prev.loginUrl != next.loginUrl) changed.add("loginUrl")
        if (prev.loginCheckJs != next.loginCheckJs) changed.add("loginCheckJs")
        if (prev.searchUrl != next.searchUrl) changed.add("searchUrl")
        if (prev.exploreUrl != next.exploreUrl) changed.add("exploreUrl")
        if (prev.ruleSearch != next.ruleSearch) changed.add("ruleSearch")
        if (prev.ruleExplore != next.ruleExplore) changed.add("ruleExplore")
        if (prev.ruleBookInfo != next.ruleBookInfo) changed.add("ruleBookInfo")
        if (prev.ruleToc != next.ruleToc) changed.add("ruleToc")
        if (prev.ruleContent != next.ruleContent) changed.add("ruleContent")
        if (prev.lastUpdateTime != next.lastUpdateTime) changed.add("lastUpdateTime")
        if (prev.bookSourceComment != next.bookSourceComment) changed.add("bookSourceComment")
        if (prev.jsLib != next.jsLib) changed.add("jsLib")
        if (prev.enabledCookieJar != next.enabledCookieJar) changed.add("enabledCookieJar")
        if (prev.concurrentRate != next.concurrentRate) changed.add("concurrentRate")
        return changed
    }

    private fun truncateError(message: String): String =
        if (message.length <= MAX_ERROR_MESSAGE_LENGTH) message else message.substring(0, MAX_ERROR_MESSAGE_LENGTH)
}
