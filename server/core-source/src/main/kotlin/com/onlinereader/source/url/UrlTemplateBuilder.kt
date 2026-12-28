package com.onlinereader.source.url

import com.onlinereader.source.http.HttpRequestSpec
import com.onlinereader.source.http.UserSourceContext
import com.onlinereader.source.model.BookSource
import com.onlinereader.source.rule.RuleParser
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

/**
 * Parsed Legado 3.0 URL expression (`url,{method,body,headers,charset,retry,webView,type}`).
 */
data class ParsedUrlSpec(
    val urlTemplate: String,
    val method: String = "GET",
    val bodyTemplate: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val charset: String? = null,
    val retry: Int = 0,
    val webView: Boolean = false,
    val mediaType: String? = null,
)

/**
 * Builds concrete [HttpRequestSpec] instances from Legado URL templates without touching Rhino
 * when templates contain only pure placeholders (`{{key}}`, `{{page}}`, `{{@get:{var}}}`, `<p1,p2>`).
 */
object UrlTemplateBuilder {
    const val DEFAULT_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val pageOptionsRegex = Regex("""<([^<>]+)>""")

    /**
     * Parses `url,{optionsJson}` into a [ParsedUrlSpec].
     */
    fun parse(rawUrl: String): ParsedUrlSpec {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return ParsedUrlSpec(urlTemplate = "")

        val splitIndex = findOptionsJsonSplit(trimmed)
        if (splitIndex < 0) {
            return ParsedUrlSpec(urlTemplate = trimmed)
        }

        val urlPart = trimmed.substring(0, splitIndex).trim()
        val optionsPart = trimmed.substring(splitIndex + 1).trim()
        val (sanitizedOptions, unquotedPlaceholders) = maskUnquotedTemplates(optionsPart)
        val optionsObj = parseLenientJsonObject(sanitizedOptions)
            ?: return ParsedUrlSpec(urlTemplate = trimmed)

        val method = optionsObj.stringOrNull("method")?.trim()?.uppercase()?.takeIf { it.isNotEmpty() } ?: "GET"
        val body = optionsObj["body"]?.let { el ->
            val raw = when (el) {
                is JsonPrimitive -> el.content
                else -> el.toString()
            }
            unmaskTemplates(raw, unquotedPlaceholders)
        }
        val headers = parseHeadersElement(optionsObj["headers"])
        val charset = cleanCharsetName(optionsObj.stringOrNull("charset"))
        val retry = optionsObj.intOrNull("retry") ?: 0
        val webView = optionsObj.booleanOrNull("webView") ?: false
        val mediaType = optionsObj.stringOrNull("type")?.trim()?.takeIf { it.isNotEmpty() }

        return ParsedUrlSpec(
            urlTemplate = urlPart,
            method = method,
            bodyTemplate = body,
            headers = headers,
            charset = charset,
            retry = retry.coerceIn(0, 5),
            webView = webView,
            mediaType = mediaType,
        )
    }

    /**
     * Expands a Legado URL template (handling `@js:`/`<js>`, `<p1,p2,...>`, `{{key}}`, `{{page}}`,
     * `{{@get:{...}}}`, inline JS expressions, option JSON, header/cookie merging, and relative URL resolution).
     */
    fun buildRequest(
        rawTemplate: String,
        source: BookSource,
        userCtx: UserSourceContext,
        baseUrl: String = source.bookSourceUrl,
        keyword: String = "",
        page: Int = 1,
        jsEvaluator: ((script: String, vars: Map<String, Any?>) -> Any?)? = null,
    ): HttpRequestSpec {
        val expandedTemplate = expandJsSegmentsIfPresent(
            raw = rawTemplate.trim(),
            baseUrl = baseUrl,
            keyword = keyword,
            page = page,
            jsEvaluator = jsEvaluator,
        )

        val parsed = parse(expandedTemplate)
        val charsetName = cleanCharsetName(parsed.charset)
        val charset = resolveEncodingCharset(charsetName)

        // Expand Legado `<page1,page2,...>` syntax inside URL template.
        val pageExpandedUrl = expandPageOptions(parsed.urlTemplate, page)
        val urlExpanded = expandPlaceholders(
            template = pageExpandedUrl,
            source = source,
            baseUrl = baseUrl,
            keyword = keyword,
            page = page,
            charset = charset,
            encodeKey = true,
            userCtx = userCtx,
            jsEvaluator = jsEvaluator,
        )

        val resolvedUrl = resolveUrl(baseUrl, urlExpanded)

        val isJsonBody = parsed.mediaType?.contains("json", ignoreCase = true) == true ||
            parsed.headers.entries.any {
                it.key.equals("Content-Type", ignoreCase = true) && it.value.contains("json", ignoreCase = true)
            } ||
            (parsed.bodyTemplate?.trim()?.startsWith("{") == true)

        val bodyExpanded = parsed.bodyTemplate?.let { bodyTpl ->
            expandPlaceholders(
                template = bodyTpl,
                source = source,
                baseUrl = baseUrl,
                keyword = keyword,
                page = page,
                charset = charset,
                encodeKey = !isJsonBody,
                jsonEscapeKey = isJsonBody,
                userCtx = userCtx,
                jsEvaluator = jsEvaluator,
            )
        }

        val expandedOptionHeaders = parsed.headers.mapValues { (_, value) ->
            expandPlaceholders(
                template = value,
                source = source,
                baseUrl = baseUrl,
                keyword = keyword,
                page = page,
                charset = charset,
                encodeKey = false,
                userCtx = userCtx,
                jsEvaluator = jsEvaluator,
            )
        }

        val mergedHeaders = mergeHeaders(
            sourceHeaderRaw = source.header,
            loginHeaderRaw = userCtx.loginHeader,
            requestHeaders = expandedOptionHeaders,
            baseUrl = baseUrl,
            keyword = keyword,
            page = page,
            jsEvaluator = jsEvaluator,
        )

        if (source.enabledCookieJar) {
            val existingCookieKey = mergedHeaders.keys.firstOrNull { it.equals("Cookie", ignoreCase = true) }
            val jarCookie = userCtx.cookieStore.getCookie(resolvedUrl)
            if (jarCookie.isNotEmpty() && existingCookieKey == null) {
                mergedHeaders["Cookie"] = jarCookie
            }
        }

        return HttpRequestSpec(
            url = resolvedUrl,
            method = parsed.method,
            headers = mergedHeaders,
            body = bodyExpanded,
            charset = charsetName,
            retry = parsed.retry,
            webView = parsed.webView,
            mediaType = parsed.mediaType,
        )
    }

    /**
     * Merges source headers, per-user login headers, and per-request headers (case-insensitive override).
     */
    fun parseHeaderString(
        raw: String?,
        baseUrl: String = "",
        keyword: String = "",
        page: Int = 1,
        jsEvaluator: ((script: String, vars: Map<String, Any?>) -> Any?)? = null,
    ): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        val expanded = expandJsSegmentsIfPresent(
            raw = raw.trim(),
            baseUrl = baseUrl,
            keyword = keyword,
            page = page,
            jsEvaluator = jsEvaluator,
        ).trim()
        if (expanded.isEmpty()) return emptyMap()

        if (expanded.startsWith("{")) {
            val obj = parseLenientJsonObject(expanded)
            if (obj != null) return parseHeadersElement(obj)
        }

        val map = LinkedHashMap<String, String>()
        expanded.lines().forEach { line ->
            val colon = line.indexOf(':')
            if (colon > 0) {
                val key = line.substring(0, colon).trim()
                val value = line.substring(colon + 1).trim()
                if (key.isNotEmpty()) map[key] = value
            }
        }
        return map
    }

    /**
     * Resolves a relative URL against [baseUrl], rejecting `javascript:` pseudo-URLs.
     * Strips any `#fragment` comment from [baseUrl] before resolving and preserves valid
     * trailing Legado `, {options}` suffixes on relative candidates.
     */
    fun resolveUrl(baseUrl: String, candidate: String): String {
        val raw = candidate.trim()
        if (raw.isEmpty()) return ""
        if (raw.startsWith("javascript:", ignoreCase = true)) return ""
        if (raw.startsWith("http://", ignoreCase = true) ||
            raw.startsWith("https://", ignoreCase = true) ||
            raw.startsWith("data:", ignoreCase = true)
        ) {
            return raw
        }
        val cleanBase = baseUrl.trim().substringBefore('#')
        val optionsSplit = findOptionsJsonSplit(raw)
        if (optionsSplit > 0) {
            val urlPart = raw.substring(0, optionsSplit).trim()
            val optionsPart = raw.substring(optionsSplit + 1).trim()
            val (sanitized, _) = maskUnquotedTemplates(optionsPart)
            if (parseLenientJsonObject(sanitized) != null) {
                val resolvedPart = resolveSingleUrl(cleanBase, urlPart)
                return if (resolvedPart.isEmpty()) "" else resolvedPart + raw.substring(optionsSplit)
            }
        }
        return resolveSingleUrl(cleanBase, raw)
    }

    private fun resolveSingleUrl(cleanBase: String, raw: String): String {
        if (raw.isEmpty()) return ""
        if (raw.startsWith("javascript:", ignoreCase = true)) return ""
        if (raw.startsWith("http://", ignoreCase = true) ||
            raw.startsWith("https://", ignoreCase = true) ||
            raw.startsWith("data:", ignoreCase = true)
        ) {
            return raw
        }
        if (raw.startsWith("//")) {
            val scheme = runCatching { URI(cleanBase).scheme }.getOrNull()?.takeIf { it.isNotEmpty() } ?: "https"
            return "$scheme:$raw"
        }
        if (cleanBase.isEmpty()) return raw

        return runCatching {
            URI(cleanBase).resolve(raw).toString()
        }.getOrElse {
            // Fallback for URLs containing unescaped spaces or non-ASCII chars.
            runCatching {
                val encoded = raw.replace(" ", "%20")
                URI(cleanBase).resolve(encoded).toString()
            }.getOrElse {
                when {
                    raw.startsWith("/") -> {
                        val origin = runCatching {
                            val u = URI(cleanBase)
                            val portPart = if (u.port > 0) ":${u.port}" else ""
                            "${u.scheme}://${u.host}$portPart"
                        }.getOrNull().orEmpty()
                        origin + raw
                    }
                    cleanBase.endsWith("/") -> cleanBase + raw
                    else -> cleanBase.substringBeforeLast('/') + "/" + raw
                }
            }
        }
    }

    private fun mergeHeaders(
        sourceHeaderRaw: String?,
        loginHeaderRaw: String?,
        requestHeaders: Map<String, String>,
        baseUrl: String,
        keyword: String,
        page: Int,
        jsEvaluator: ((script: String, vars: Map<String, Any?>) -> Any?)?,
    ): LinkedHashMap<String, String> {
        val merged = LinkedHashMap<String, String>()
        merged["User-Agent"] = DEFAULT_USER_AGENT

        fun putCaseInsensitive(entries: Map<String, String>) {
            for ((k, v) in entries) {
                val existing = merged.keys.firstOrNull { it.equals(k, ignoreCase = true) }
                if (existing != null && existing != k) {
                    merged.remove(existing)
                }
                merged[k] = v
            }
        }

        putCaseInsensitive(parseHeaderString(sourceHeaderRaw, baseUrl, keyword, page, jsEvaluator))
        putCaseInsensitive(parseHeaderString(loginHeaderRaw, baseUrl, keyword, page, jsEvaluator))
        putCaseInsensitive(requestHeaders)
        return merged
    }

    private fun expandJsSegmentsIfPresent(
        raw: String,
        baseUrl: String,
        keyword: String,
        page: Int,
        jsEvaluator: ((script: String, vars: Map<String, Any?>) -> Any?)?,
    ): String {
        if (!raw.contains("@js:", ignoreCase = true) && !raw.contains("<js>", ignoreCase = true)) {
            return raw
        }
        val parsed = RuleParser.parse(raw)
        if (!parsed.usesJs || jsEvaluator == null) return raw

        var current: Any? = ""
        for (stage in parsed.stages) {
            when (stage) {
                is com.onlinereader.source.rule.RuleStage.Expression -> {
                    current = if (current == null || current.toString().isEmpty()) {
                        stage.expr.let { expr ->
                            if (expr is com.onlinereader.source.rule.RuleExpr.Leaf) expr.pattern else raw
                        }
                    } else {
                        current
                    }
                }
                is com.onlinereader.source.rule.RuleStage.Js -> {
                    current = jsEvaluator(
                        stage.script,
                        mapOf(
                            "result" to current,
                            "baseUrl" to baseUrl,
                            "key" to keyword,
                            "page" to page,
                        ),
                    )
                }
            }
        }
        return current?.toString().orEmpty()
    }

    private fun expandPageOptions(urlTemplate: String, page: Int): String {
        // Ignore `<js>` blocks (already handled) and replace Legado `<p1,p2,p3>` page selectors.
        return pageOptionsRegex.replace(urlTemplate) { match ->
            val inner = match.groupValues[1]
            if (!inner.contains(',')) return@replace match.value
            val options = inner.split(',')
            val idx = (page - 1).coerceIn(0, options.lastIndex)
            options[idx].trim()
        }
    }

    private fun expandPlaceholders(
        template: String,
        source: BookSource,
        baseUrl: String,
        keyword: String,
        page: Int,
        charset: Charset,
        encodeKey: Boolean,
        jsonEscapeKey: Boolean = false,
        userCtx: UserSourceContext,
        jsEvaluator: ((script: String, vars: Map<String, Any?>) -> Any?)?,
    ): String {
        var result = template

        val spans = RuleParser.findInlineTemplates(result)
        if (spans.isNotEmpty()) {
            val sb = StringBuilder(result.length + 32)
            var cursor = 0
            for (span in spans) {
                sb.append(result, cursor, span.start)
                val expr = span.inner.trim()
                val replacement = when {
                    expr == "key" || expr == "searchKey" -> when {
                        jsonEscapeKey -> escapeJsonString(keyword)
                        encodeKey -> URLEncoder.encode(keyword, charset)
                        else -> keyword
                    }
                    expr == "page" || expr == "searchPage" -> page.toString()
                    expr == "baseUrl" -> baseUrl
                    expr == "sourceUrl" || expr == "source.bookSourceUrl" -> source.bookSourceUrl
                    expr.startsWith("@get:{", ignoreCase = true) -> replaceGetDirectives(expr, userCtx)
                    else -> {
                        val evalSimple = tryEvaluateSimplePageArithmetic(expr, page)
                        if (evalSimple != null) {
                            evalSimple
                        } else if (jsEvaluator != null) {
                            val jsCode = if (expr.startsWith("js:", ignoreCase = true)) expr.substring(3) else expr
                            val evaluated = jsEvaluator(
                                jsCode,
                                mapOf(
                                    "key" to keyword,
                                    "searchKey" to keyword,
                                    "page" to page,
                                    "searchPage" to page,
                                    "baseUrl" to baseUrl,
                                ),
                            )
                            evaluated?.toString().orEmpty()
                        } else {
                            span.inner
                        }
                    }
                }
                sb.append(replacement)
                cursor = span.endExclusive
            }
            sb.append(result, cursor, result.length)
            result = sb.toString()
        }

        // Expand any remaining bare `@get:{var}` outside `{{...}}`.
        if (result.contains("@get:{", ignoreCase = true)) {
            result = replaceGetDirectives(result, userCtx)
        }
        return result
    }

    private fun tryEvaluateSimplePageArithmetic(expr: String, page: Int): String? {
        val cleaned = expr.replace(" ", "")
        val match = SIMPLE_PAGE_ARITHMETIC.matchEntire(cleaned) ?: return null
        val op = match.groupValues[1]
        val operand = match.groupValues[2].toIntOrNull() ?: return null
        return when (op) {
            "+" -> (page + operand).toString()
            "-" -> (page - operand).toString()
            "*" -> (page * operand).toString()
            else -> null
        }
    }

    private fun replaceGetDirectives(input: String, userCtx: UserSourceContext): String =
        GET_DIRECTIVE_REGEX.replace(input) { match ->
            val key = match.groupValues[1].trim().trim('"', '\'')
            userCtx.variableStore.get(key).orEmpty()
        }

    private fun findOptionsJsonSplit(input: String): Int {
        // Find the last top-level `,` followed by `{` whose matching `}` closes at the end of the string.
        var idx = 0
        var inSingle = false
        var inDouble = false
        var escaped = false
        var braceDepth = 0
        var lastCandidate = -1

        while (idx < input.length) {
            val ch = input[idx]
            if (escaped) {
                escaped = false
                idx++
                continue
            }
            if (ch == '\\' && (inSingle || inDouble)) {
                escaped = true
                idx++
                continue
            }
            if (!inDouble && ch == '\'') inSingle = !inSingle
            else if (!inSingle && ch == '"') inDouble = !inDouble
            else if (!inSingle && !inDouble) {
                if (braceDepth == 0 && ch == ',') {
                    var next = idx + 1
                    while (next < input.length && input[next].isWhitespace()) next++
                    if (next < input.length && input[next] == '{') {
                        lastCandidate = idx
                    }
                }
                if (ch == '{') braceDepth++
                else if (ch == '}' && braceDepth > 0) braceDepth--
            }
            idx++
        }

        if (lastCandidate < 0) return -1
        val trailing = input.substring(lastCandidate + 1).trim()
        return if (trailing.startsWith("{") && trailing.endsWith("}")) lastCandidate else -1
    }

    private fun parseHeadersElement(element: JsonElement?): Map<String, String> {
        if (element == null) return emptyMap()
        return when (element) {
            is JsonObject -> element.entries.mapNotNull { (k, v) ->
                val value = (v as? JsonPrimitive)?.content ?: v.toString()
                if (k.isNotBlank()) k to value else null
            }.toMap(LinkedHashMap())
            is JsonPrimitive -> parseHeaderString(element.content)
            else -> emptyMap()
        }
    }

    private fun cleanCharsetName(raw: String?): String? =
        raw?.trim()?.trim('"', '\'')?.trim()?.takeIf { it.isNotEmpty() }

    private fun resolveEncodingCharset(name: String?): Charset {
        val cleaned = cleanCharsetName(name) ?: return StandardCharsets.UTF_8
        val normalized = when (cleaned.uppercase()) {
            "GB2312", "GBK" -> "GB18030"
            else -> cleaned
        }
        return runCatching { Charset.forName(normalized) }.getOrDefault(StandardCharsets.UTF_8)
    }

    private fun maskUnquotedTemplates(optionsJson: String): Pair<String, Map<String, String>> {
        if (!optionsJson.contains("{{")) return optionsJson to emptyMap()
        val placeholders = LinkedHashMap<String, String>()
        val sb = StringBuilder(optionsJson.length + 16)
        var idx = 0
        var inSingle = false
        var inDouble = false
        var escaped = false

        while (idx < optionsJson.length) {
            val ch = optionsJson[idx]
            if (escaped) {
                sb.append(ch)
                escaped = false
                idx++
                continue
            }
            if (ch == '\\' && (inSingle || inDouble)) {
                sb.append(ch)
                escaped = true
                idx++
                continue
            }
            if (!inDouble && ch == '\'') {
                inSingle = !inSingle
                sb.append(ch)
                idx++
                continue
            }
            if (!inSingle && ch == '"') {
                inDouble = !inDouble
                sb.append(ch)
                idx++
                continue
            }
            if (!inSingle && !inDouble && ch == '{' && idx + 1 < optionsJson.length && optionsJson[idx + 1] == '{') {
                val close = optionsJson.indexOf("}}", idx + 2)
                if (close >= 0) {
                    val expr = optionsJson.substring(idx, close + 2)
                    val token = "__OR_UNQUOTED_TPL_${placeholders.size}__"
                    placeholders[token] = expr
                    sb.append('"').append(token).append('"')
                    idx = close + 2
                    continue
                }
            }
            sb.append(ch)
            idx++
        }
        return sb.toString() to placeholders
    }

    /**
     * Parses a Legado-style lenient JSON object supporting single-quoted keys/values,
     * unquoted keys/tokens, trailing commas, multiline quoted strings, nested quotes,
     * and escaped `\/` slashes.
     */
    internal fun parseLenientJsonObject(raw: String): JsonObject? {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return null
        return LenientJsonParser(trimmed).parseRootObject()
    }

    private class LenientJsonParser(private val input: String) {
        private var pos = 0

        fun parseRootObject(): JsonObject? {
            skipWhitespace()
            val obj = parseObject() ?: return null
            skipWhitespace()
            return if (pos == input.length) obj else null
        }

        private fun parseObject(): JsonObject? {
            if (pos >= input.length || input[pos] != '{') return null
            pos++
            val map = LinkedHashMap<String, JsonElement>()
            while (true) {
                skipWhitespace()
                if (pos >= input.length) return null
                if (input[pos] == '}') {
                    pos++
                    return JsonObject(map)
                }
                val key = when (val ch = input[pos]) {
                    '"', '\'' -> parseQuotedString(ch)
                    else -> parseUnquotedKey()
                } ?: return null

                skipWhitespace()
                if (pos >= input.length || input[pos] != ':') return null
                pos++
                skipWhitespace()

                val value = parseValue() ?: return null
                map[key] = value

                skipWhitespace()
                if (pos >= input.length) return null
                when (input[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return JsonObject(map)
                    }
                    else -> return null
                }
            }
        }

        private fun parseArray(): kotlinx.serialization.json.JsonArray? {
            if (pos >= input.length || input[pos] != '[') return null
            pos++
            val items = mutableListOf<JsonElement>()
            while (true) {
                skipWhitespace()
                if (pos >= input.length) return null
                if (input[pos] == ']') {
                    pos++
                    return kotlinx.serialization.json.JsonArray(items)
                }
                val value = parseValue() ?: return null
                items.add(value)
                skipWhitespace()
                if (pos >= input.length) return null
                when (input[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return kotlinx.serialization.json.JsonArray(items)
                    }
                    else -> return null
                }
            }
        }

        private fun parseValue(): JsonElement? {
            skipWhitespace()
            if (pos >= input.length) return null
            return when (val ch = input[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"', '\'' -> parseQuotedString(ch)?.let(::JsonPrimitive)
                else -> parseBareValue()
            }
        }

        private fun parseQuotedString(quote: Char): String? {
            if (pos >= input.length || input[pos] != quote) return null
            pos++
            val sb = StringBuilder()
            while (pos < input.length) {
                val ch = input[pos++]
                if (ch == quote) return sb.toString()
                if (ch == '\\') {
                    if (pos >= input.length) return null
                    when (val esc = input[pos++]) {
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        '"' -> sb.append('"')
                        '\'' -> sb.append('\'')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'u' -> {
                            if (pos + 4 <= input.length) {
                                val hex = input.substring(pos, pos + 4)
                                val code = hex.toIntOrNull(16)
                                if (code != null) {
                                    sb.append(code.toChar())
                                    pos += 4
                                } else {
                                    sb.append("\\u")
                                }
                            } else {
                                sb.append("\\u")
                            }
                        }
                        else -> {
                            sb.append('\\').append(esc)
                        }
                    }
                } else {
                    sb.append(ch)
                }
            }
            return null
        }

        private fun parseUnquotedKey(): String? {
            val start = pos
            while (pos < input.length) {
                val ch = input[pos]
                if (ch.isWhitespace() || ch == ':' || ch == ',' || ch == '}' || ch == '{' || ch == '[' || ch == ']') {
                    break
                }
                if (ch == '"' || ch == '\'') return null
                pos++
            }
            return if (pos > start) input.substring(start, pos) else null
        }

        private fun parseBareValue(): JsonElement? {
            val start = pos
            while (pos < input.length) {
                val ch = input[pos]
                if (ch == ',' || ch == '}' || ch == ']') break
                if (ch == '{' || ch == '[' || ch == '\n' || ch == '\r') return null
                pos++
            }
            val raw = input.substring(start, pos).trim()
            if (raw.isEmpty()) return null
            return when {
                raw == "true" -> JsonPrimitive(true)
                raw == "false" -> JsonPrimitive(false)
                raw == "null" -> kotlinx.serialization.json.JsonNull
                INT_LITERAL_REGEX.matches(raw) -> raw.toLongOrNull()?.let(::JsonPrimitive) ?: JsonPrimitive(raw)
                FLOAT_LITERAL_REGEX.matches(raw) -> raw.toDoubleOrNull()?.let(::JsonPrimitive) ?: JsonPrimitive(raw)
                else -> JsonPrimitive(raw)
            }
        }

        private fun skipWhitespace() {
            while (pos < input.length && (input[pos].isWhitespace() || input[pos] == '\uFEFF')) {
                pos++
            }
        }
    }

    private fun unmaskTemplates(raw: String, placeholders: Map<String, String>): String {
        if (placeholders.isEmpty()) return raw
        var result = raw
        for ((token, expr) in placeholders) {
            result = result.replace("\"$token\"", expr)
        }
        return result
    }

    private fun escapeJsonString(value: String): String = buildString(value.length) {
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
    }

    private fun JsonObject.stringOrNull(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString || it.content != "null" }?.content

    private fun JsonObject.intOrNull(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.booleanOrNull(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull

    private val GET_DIRECTIVE_REGEX = Regex("""@get:\{([^}]+)\}""", RegexOption.IGNORE_CASE)
    private val SIMPLE_PAGE_ARITHMETIC = Regex("""^page([+\-*])(\d+)$""")
    private val INT_LITERAL_REGEX = Regex("""^-?\d+$""")
    private val FLOAT_LITERAL_REGEX = Regex("""^-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?$""")
}
