package com.onlinereader.source.url

import com.onlinereader.source.model.BookSource
import com.onlinereader.source.rule.RuleParser
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@Serializable
data class ExploreCategoryStyle(
    val layout_flexGrow: Double? = null,
    val layout_flexShrink: Double? = null,
    val layout_flexBasisPercent: Double? = null,
    val layout_alignSelf: String? = null,
    val layout_wrapBefore: Boolean? = null,
)

@Serializable
data class ExploreCategory(
    val title: String,
    val url: String = "",
    val style: ExploreCategoryStyle? = null,
    val isHeader: Boolean = url.isBlank(),
)

/**
 * Parses Legado 3.0 `exploreUrl` definitions into structured [ExploreCategory] entries.
 *
 * Supported formats:
 * - JSON array: `[{"title":"玄幻","url":"...","style":{...}}, ...]`
 * - Delimited text: `玄幻::https://...\n都市::https://...` and `&&`-separated entries
 *
 * Blank/invalid entries and `javascript:` URLs are ignored cleanly.
 * Entries with a non-blank title and blank URL are preserved as section headers (`isHeader = true`).
 */
object ExploreUrlParser {
    private val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    fun parseSource(source: BookSource): List<ExploreCategory> = parse(source.exploreUrl)

    fun parse(rawExploreUrl: String?): List<ExploreCategory> {
        val trimmed = rawExploreUrl?.trim().orEmpty()
        if (trimmed.isEmpty()) return emptyList()

        if (trimmed.startsWith("@js:", ignoreCase = true) || trimmed.startsWith("<js>", ignoreCase = true)) {
            return emptyList()
        }

        if (trimmed.startsWith("[")) {
            val parsedJson = parseJsonArray(trimmed)
            if (parsedJson != null) return parsedJson
            // If it looks like a malformed JSON array without `::`, return empty instead of emitting bogus entries.
            if (!trimmed.contains("::")) return emptyList()
        }

        return parseDelimitedText(trimmed)
    }

    private fun parseJsonArray(trimmed: String): List<ExploreCategory>? {
        val element = runCatching { json.parseToJsonElement(trimmed) }.getOrNull() ?: return null
        val array = element as? JsonArray ?: return null
        val result = ArrayList<ExploreCategory>(array.size)

        for (item in array) {
            val obj = item as? JsonObject ?: continue
            val title = obj.stringOrEmpty("title").trim()
            if (title.isEmpty()) continue

            val rawUrl = obj.stringOrEmpty("url").trim()
            if (isDisallowedUrl(rawUrl)) continue

            val style = (obj["style"] as? JsonObject)?.let { styleObj ->
                runCatching { json.decodeFromJsonElement(ExploreCategoryStyle.serializer(), styleObj) }.getOrNull()
            }

            result.add(
                ExploreCategory(
                    title = title,
                    url = rawUrl,
                    style = style,
                    isHeader = rawUrl.isEmpty(),
                ),
            )
        }
        return result
    }

    private fun parseDelimitedText(trimmed: String): List<ExploreCategory> {
        val result = mutableListOf<ExploreCategory>()
        val lines = trimmed.replace("\r\n", "\n").replace('\r', '\n').split('\n')

        for (line in lines) {
            val cleanLine = line.trim()
            if (cleanLine.isEmpty()) continue

            val segments = RuleParser.splitTopLevel(cleanLine, "&&")
            for (segment in segments) {
                val entry = segment.trim()
                if (entry.isEmpty()) continue

                val sepIdx = entry.indexOf("::")
                if (sepIdx <= 0) continue

                val title = entry.substring(0, sepIdx).trim()
                if (title.isEmpty()) continue

                val url = entry.substring(sepIdx + 2).trim()
                if (isDisallowedUrl(url)) continue

                result.add(
                    ExploreCategory(
                        title = title,
                        url = url,
                        style = null,
                        isHeader = url.isEmpty(),
                    ),
                )
            }
        }
        return result
    }

    private fun isDisallowedUrl(url: String): Boolean =
        url.startsWith("javascript:", ignoreCase = true)

    private fun JsonObject.stringOrEmpty(key: String): String {
        val element = this[key] ?: return ""
        return when (element) {
            is JsonNull -> ""
            is JsonPrimitive -> if (element.isString || element.content != "null") element.content else ""
            else -> ""
        }
    }
}
