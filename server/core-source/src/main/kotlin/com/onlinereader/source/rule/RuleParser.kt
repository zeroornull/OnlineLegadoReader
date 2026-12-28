package com.onlinereader.source.rule

/**
 * Parses Legado 3.0 rule expressions into an AST without compiling regexes or touching Rhino.
 *
 * Supported constructs:
 * - JS segments: `<js>...</js>` and `@js:...` (short-circuiting non-JS rules completely)
 * - Mode prefixes: `@css:`, `@XPath:`, `//`, `./`, `@Json:`, `$.`, `$[`, `@regex:`, `:`, `@@`
 * - Combinators: `||` (fallback), `&&` (concat), `%%` (interleave lists), respecting quotes/`{{}}`/`[]`/`()`
 * - Trailing regex cleanup: `##pattern##replacement##first`
 * - Variable directives: `@put:{key:rule,...}` and `@get:{key}`
 * - Leading `-` list reversal flag (for TOC `chapterList`)
 * - Inline template markers: `{{...}}` (and JSONPath `{$. ...}` templates)
 */
object RuleParser {
    private val jsTagOpenRegex = Regex("""<js>""", RegexOption.IGNORE_CASE)
    private val jsTagCloseRegex = Regex("""</js>""", RegexOption.IGNORE_CASE)
    private val jsPrefixRegex = Regex("""@js:""", RegexOption.IGNORE_CASE)
    private val jsCallHintRegex = Regex(
        """\b(?:java|source|cookie|cache|book|result)\s*\.|^\s*js:|\bfunction\s*\(|=>|\b(?:var|let|const|return|if|for|while)\b|[+\-*/%]=?|===|!==|\?[^?]+:""",
    )

    fun parse(rawRule: String?, allowReversePrefix: Boolean = false): ParsedRule {
        val original = rawRule?.trim().orEmpty()
        if (original.isEmpty()) {
            return ParsedRule(raw = "", reverseList = false, stages = emptyList(), usesJs = false)
        }

        var working = original
        var reverse = false
        if (allowReversePrefix && working.startsWith("-") && (working.length > 1 && !working[1].isDigit())) {
            reverse = true
            working = working.substring(1).trim()
        }

        val rawSegments = splitJsSegments(working)
        val stages = mutableListOf<RuleStage>()
        var usesJs = false

        for (seg in rawSegments) {
            when (seg) {
                is RawSegment.Js -> {
                    val script = seg.code.trim()
                    if (script.isNotEmpty()) {
                        usesJs = true
                        stages.add(RuleStage.Js(script))
                    }
                }
                is RawSegment.Rule -> {
                    val trimmed = seg.text.trim()
                    if (trimmed.isEmpty()) continue
                    val stage = parseNonJsStage(trimmed)
                    if (stage != null) {
                        if (exprMayUseJs(stage.expr)) {
                            usesJs = true
                        }
                        stages.add(stage)
                    }
                }
            }
        }

        return ParsedRule(
            raw = original,
            reverseList = reverse,
            stages = stages,
            usesJs = usesJs,
        )
    }

    /**
     * Checks whether a `{{...}}` template inner expression requires Rhino JS evaluation.
     * Simple keys (`key`, `page`, `baseUrl`, `sourceUrl`, `@get:{...}`) and pure selectors
     * (`@css:`, `@XPath:`, `//`, `@Json:`, `$.`, `@@`, etc.) short-circuit without Rhino.
     */
    fun templateExpressionMayUseJs(inner: String): Boolean {
        val trimmed = inner.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.startsWith("js:", ignoreCase = true)) return true
        if (trimmed.startsWith("@get:{", ignoreCase = true)) return false
        if (trimmed in SIMPLE_TEMPLATE_VARS) return false
        if (trimmed.startsWith("@css:", ignoreCase = true) ||
            trimmed.startsWith("@xpath:", ignoreCase = true) ||
            trimmed.startsWith("@json:", ignoreCase = true) ||
            trimmed.startsWith("@regex:", ignoreCase = true) ||
            trimmed.startsWith("@@") ||
            trimmed.startsWith("$.") ||
            trimmed.startsWith("$[") ||
            trimmed.startsWith("//") ||
            trimmed.startsWith("./") ||
            ((trimmed.startsWith("class.") || trimmed.startsWith("tag.") || trimmed.startsWith("id.") || trimmed.startsWith("text.")) && !jsBridgeCallRegex.containsMatchIn(trimmed))
        ) {
            return false
        }
        if (trimmed.contains('@') && !jsBridgeCallRegex.containsMatchIn(trimmed) && !trimmed.contains('(')) {
            return false
        }
        return jsCallHintRegex.containsMatchIn(trimmed)
    }

    private fun exprMayUseJs(expr: RuleExpr): Boolean = when (expr) {
        is RuleExpr.Combined -> expr.operands.any(::exprMayUseJs)
        is RuleExpr.Leaf -> {
            if (!expr.hasInlineTemplate) return false
            findInlineTemplates(expr.pattern).any { templateExpressionMayUseJs(it.inner) }
        }
    }

    private sealed interface RawSegment {
        data class Rule(val text: String) : RawSegment
        data class Js(val code: String) : RawSegment
    }

    private fun splitJsSegments(input: String): List<RawSegment> {
        val result = mutableListOf<RawSegment>()
        var idx = 0
        val len = input.length

        while (idx < len) {
            val tagMatch = findNextOutsideQuotesOrTemplate(input, idx, jsTagOpenRegex)
            val atJsMatch = findNextOutsideQuotesOrTemplate(input, idx, jsPrefixRegex)

            val nextTagStart = tagMatch?.range?.first ?: Int.MAX_VALUE
            val nextAtJsStart = atJsMatch?.range?.first ?: Int.MAX_VALUE

            if (nextTagStart == Int.MAX_VALUE && nextAtJsStart == Int.MAX_VALUE) {
                val tail = input.substring(idx)
                if (tail.isNotBlank()) result.add(RawSegment.Rule(tail))
                break
            }

            if (nextAtJsStart < nextTagStart) {
                val before = input.substring(idx, nextAtJsStart)
                if (before.isNotBlank()) result.add(RawSegment.Rule(before))
                val codeStart = atJsMatch!!.range.last + 1
                result.add(RawSegment.Js(input.substring(codeStart)))
                break
            } else {
                val before = input.substring(idx, nextTagStart)
                if (before.isNotBlank()) result.add(RawSegment.Rule(before))
                val contentStart = tagMatch!!.range.last + 1
                val closeMatch = jsTagCloseRegex.find(input, contentStart)
                if (closeMatch == null) {
                    // Unclosed <js>: treat rest of rule as JS
                    result.add(RawSegment.Js(input.substring(contentStart)))
                    break
                } else {
                    result.add(RawSegment.Js(input.substring(contentStart, closeMatch.range.first)))
                    idx = closeMatch.range.last + 1
                }
            }
        }
        return result
    }

    private fun findNextOutsideQuotesOrTemplate(input: String, startIndex: Int, regex: Regex): MatchResult? {
        var idx = startIndex
        var inSingle = false
        var inDouble = false
        var braceDepth = 0
        var escaped = false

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
            if (!inDouble && ch == '\'') {
                inSingle = !inSingle
                idx++
                continue
            }
            if (!inSingle && ch == '"') {
                inDouble = !inDouble
                idx++
                continue
            }
            if (!inSingle && !inDouble) {
                if (ch == '{' && idx + 1 < input.length && input[idx + 1] == '{') {
                    braceDepth++
                    idx += 2
                    continue
                }
                if (ch == '}' && braceDepth > 0 && idx + 1 < input.length && input[idx + 1] == '}') {
                    braceDepth--
                    idx += 2
                    continue
                }
                if (braceDepth == 0) {
                    val m = regex.matchAt(input, idx)
                    if (m != null) return m
                }
            }
            idx++
        }
        return null
    }

    private fun parseNonJsStage(text: String): RuleStage.Expression? {
        val (withoutPut, puts) = extractPutDirectives(text)
        val trimmed = withoutPut.trim()
        if (trimmed.isEmpty()) {
            return if (puts.isEmpty()) null
            else RuleStage.Expression(
                expr = RuleExpr.Leaf(RuleMode.DEFAULT, ""),
                putDirectives = puts,
            )
        }

        // Determine if there is a stage-level trailing ##pattern##replacement##first
        // vs branch-level ## inside `a##x##y||b`.
        val (exprText, stageRegex) = splitStageTrailingRegex(trimmed)
        val expr = parseOr(exprText.trim())
        return RuleStage.Expression(
            expr = expr,
            putDirectives = puts,
            regexReplacement = stageRegex,
        )
    }

    private fun splitStageTrailingRegex(text: String): Pair<String, RegexReplacement?> {
        // Explicit AllInOne regex rule (:pattern) still allows trailing ## for replacement if present,
        // wait: regex patterns themselves don't use `##` in Legado (Legado uses `##` as delimiter).
        val firstHash = findTopLevelToken(text, "##")
        if (firstHash < 0) return text to null

        val afterFirstHash = text.substring(firstHash + 2)
        // If a combinator appears after `##` outside quotes/brackets, treat `##` as per-branch!
        if (findTopLevelToken(afterFirstHash, "||") >= 0 ||
            findTopLevelToken(afterFirstHash, "&&") >= 0 ||
            findTopLevelToken(afterFirstHash, "%%") >= 0
        ) {
            return text to null
        }

        val rulePart = text.substring(0, firstHash)
        val regexPart = parseRegexReplacement(afterFirstHash)
        return rulePart to regexPart
    }

    fun parseRegexReplacement(specAfterHashes: String): RegexReplacement? {
        if (specAfterHashes.isEmpty()) return null
        val parts = specAfterHashes.split("##", limit = 4)
        val pattern = parts[0]
        if (pattern.isEmpty()) return null
        val replacement = parts.getOrNull(1).orEmpty()
        val replaceFirst = if (parts.size >= 3) {
            val flag = parts[2].trim().lowercase()
            flag != "false" && flag != "all"
        } else {
            false
        }
        return RegexReplacement(pattern = pattern, replacement = replacement, replaceFirst = replaceFirst)
    }

    /**
     * Parses Legado `ContentRule.replaceRegex` multi-line cleanup specs.
     */
    fun parseReplaceRegexList(replaceRegex: String?): List<RegexReplacement> {
        if (replaceRegex.isNullOrBlank()) return emptyList()
        return replaceRegex.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapNotNull { line ->
                when {
                    line.startsWith("##") -> parseRegexReplacement(line.substring(2))
                    line.contains("##") -> parseRegexReplacement(line)
                    else -> RegexReplacement(pattern = line, replacement = "", replaceFirst = false)
                }
            }
    }

    private fun parseOr(text: String): RuleExpr {
        val parts = splitTopLevel(text, "||")
        if (parts.size <= 1) return parseAndOrInterleave(text)
        return RuleExpr.Combined(
            op = CombinatorOp.OR,
            operands = parts.mapNotNull { p -> p.trim().takeIf { it.isNotEmpty() }?.let(::parseAndOrInterleave) },
        ).let { if (it.operands.size == 1) it.operands[0] else it }
    }

    private fun parseAndOrInterleave(text: String): RuleExpr {
        val andPos = findTopLevelToken(text, "&&")
        val interPos = findTopLevelToken(text, "%%")
        if (andPos < 0 && interPos < 0) return parseLeaf(text)

        return if (andPos >= 0 && (interPos < 0 || andPos < interPos)) {
            val parts = splitTopLevel(text, "&&")
            RuleExpr.Combined(
                op = CombinatorOp.AND,
                operands = parts.mapNotNull { p -> p.trim().takeIf { it.isNotEmpty() }?.let(::parseAndOrInterleave) },
            ).let { if (it.operands.size == 1) it.operands[0] else it }
        } else {
            val parts = splitTopLevel(text, "%%")
            RuleExpr.Combined(
                op = CombinatorOp.INTERLEAVE,
                operands = parts.mapNotNull { p -> p.trim().takeIf { it.isNotEmpty() }?.let(::parseAndOrInterleave) },
            ).let { if (it.operands.size == 1) it.operands[0] else it }
        }
    }

    private fun parseLeaf(raw: String): RuleExpr.Leaf {
        val (withoutPut, puts) = extractPutDirectives(raw)
        var text = withoutPut.trim()

        var branchRegex: RegexReplacement? = null
        val hashIdx = findTopLevelToken(text, "##")
        if (hashIdx >= 0) {
            branchRegex = parseRegexReplacement(text.substring(hashIdx + 2))
            text = text.substring(0, hashIdx).trim()
        }

        val (mode, pattern) = detectMode(text)
        val hasInlineTemplate = pattern.contains("{{") && pattern.contains("}}")
        val hasGetDirective = pattern.contains("@get:{", ignoreCase = true)

        return RuleExpr.Leaf(
            mode = mode,
            pattern = pattern,
            hasInlineTemplate = hasInlineTemplate,
            hasGetDirective = hasGetDirective,
            regexReplacement = branchRegex,
            putDirectives = puts,
        )
    }

    fun detectMode(text: String): Pair<RuleMode, String> {
        val trimmed = text.trim()
        return when {
            trimmed.startsWith("@css:", ignoreCase = true) ->
                RuleMode.CSS to trimmed.substring(5).trim()
            trimmed.startsWith("@XPath:", ignoreCase = true) ->
                RuleMode.XPATH to trimmed.substring(7).trim()
            trimmed.startsWith("@Json:", ignoreCase = true) ->
                RuleMode.JSON_PATH to trimmed.substring(6).trim()
            trimmed.startsWith("@regex:", ignoreCase = true) ->
                RuleMode.REGEX to trimmed.substring(7)
            trimmed.startsWith("@@") ->
                RuleMode.DEFAULT to trimmed.substring(2).trim()
            trimmed.startsWith("$.") || trimmed.startsWith("$[") ->
                RuleMode.JSON_PATH to trimmed
            isXPathShorthand(trimmed) ->
                RuleMode.XPATH to trimmed
            trimmed.startsWith(":") ->
                RuleMode.REGEX to trimmed.substring(1)
            else ->
                RuleMode.DEFAULT to trimmed
        }
    }

    private fun isXPathShorthand(trimmed: String): Boolean {
        if (trimmed.startsWith("./")) {
            return trimmed.startsWith(".//") ||
                (trimmed.length > 2 && (trimmed[2].isLetter() || trimmed[2] == '@' || trimmed[2] == '*' || trimmed[2] == '('))
        }
        if (trimmed.startsWith("//")) {
            // Legado treats `//tag...` as XPath.
            return trimmed.length > 2 && (trimmed[2].isLetter() || trimmed[2] == '*' || trimmed[2] == '(')
        }
        return false
    }

    /**
     * Extracts `@put:{key:rule,...}` directives (supports JSON format and unquoted key:rule pairs).
     */
    fun extractPutDirectives(input: String): Pair<String, List<PutDirective>> {
        if (!input.contains("@put:{", ignoreCase = true)) return input to emptyList()
        val directives = mutableListOf<PutDirective>()
        val sb = StringBuilder(input.length)
        var idx = 0

        while (idx < input.length) {
            val matchIdx = indexOfIgnoreCase(input, "@put:{", idx)
            if (matchIdx < 0) {
                sb.append(input, idx, input.length)
                break
            }
            sb.append(input, idx, matchIdx)
            val bodyStart = matchIdx + 6
            val closeIdx = findMatchingBrace(input, bodyStart - 1)
            if (closeIdx < 0) {
                sb.append(input, matchIdx, input.length)
                break
            }
            val body = input.substring(bodyStart, closeIdx)
            directives.addAll(parsePutEntries(body))
            idx = closeIdx + 1
        }
        return sb.toString() to directives
    }

    private fun parsePutEntries(body: String): List<PutDirective> {
        val entries = mutableListOf<PutDirective>()
        val segments = splitRespectingNesting(body, ',')
        for (segment in segments) {
            val trimmed = segment.trim()
            if (trimmed.isEmpty()) continue
            val colonIdx = findTopLevelChar(trimmed, ':')
            if (colonIdx <= 0) continue
            val key = unquotePutToken(trimmed.substring(0, colonIdx).trim()).trim()
            val valueRule = unquotePutToken(trimmed.substring(colonIdx + 1).trim())
            if (key.isNotEmpty()) {
                entries.add(PutDirective(key = key, valueRule = valueRule))
            }
        }
        return entries
    }

    private fun unquotePutToken(raw: String): String {
        if (raw.length < 2) return raw
        val quote = raw[0]
        if ((quote != '"' && quote != '\'') || raw[raw.length - 1] != quote) return raw
        val sb = StringBuilder(raw.length - 2)
        var i = 1
        val end = raw.length - 1
        while (i < end) {
            val ch = raw[i]
            if (ch == '\\' && i + 1 < end) {
                val next = raw[i + 1]
                when (next) {
                    quote, '\\', '/' -> {
                        sb.append(next)
                        i += 2
                        continue
                    }
                }
            }
            sb.append(ch)
            i++
        }
        return sb.toString()
    }

    data class TemplateSpan(val start: Int, val endExclusive: Int, val inner: String)

    /**
     * Finds Legado `{{...}}` inline template spans inside non-JS rule strings (URLs, CSS, JSON, etc.).
     * Respects quotes, nested `{}`/`{{}}`, and JS regex literals (with `[...]` classes and `\` escapes)
     * inside JS-like template bodies without misreading XPath root/wildcard selectors as comments.
     */
    fun findInlineTemplates(input: String): List<TemplateSpan> {
        if (!input.contains("{{")) return emptyList()
        val spans = mutableListOf<TemplateSpan>()
        var idx = 0
        while (idx < input.length - 1) {
            val open = input.indexOf("{{", idx)
            if (open < 0) break
            val close = findTemplateCloseIndex(input, open + 2, jsContext = false) ?: break
            spans.add(TemplateSpan(open, close + 2, input.substring(open + 2, close)))
            idx = close + 2
        }
        return spans
    }

    /**
     * Finds Legado `{{...}}` inline template spans inside `@js:` / `<js>` script source.
     * - Skips `{{` inside JS line/block comments and string/template literals (`'...'`, `"..."`, `` `...` ``).
     * - Tracks outer JS regex literals `/.../` (respecting `\` escapes and `[...]` character classes) so quotes
     *   inside regexes do not hide later templates, while STILL expanding `{{...}}` placed inside regex literals
     *   outside `[...]` character classes (Legado 3.0 pattern).
     * - Leaves plain JS blocks like `catch(e){}}`, `if(a){if(b){x=1}}`, and empty `{{}}` untouched.
     */
    fun findJsInlineTemplates(script: String): List<TemplateSpan> {
        if (!script.contains("{{")) return emptyList()
        val spans = mutableListOf<TemplateSpan>()
        val len = script.length
        var idx = 0

        var inSingle = false
        var inDouble = false
        var inTemplate = false
        var inLineComment = false
        var inBlockComment = false
        var inRegex = false
        var inRegexCharClass = false
        var escaped = false
        var regexCanFollow = true
        var afterDot = false
        var lastControlKeyword = false
        val controlParenStack = ArrayDeque<Boolean>()
        val templateExprBraceDepths = ArrayDeque<Int>()

        while (idx < len) {
            val ch = script[idx]

            if (inLineComment) {
                if (ch == '\n' || ch == '\r') {
                    inLineComment = false
                    regexCanFollow = true
                    afterDot = false
                    lastControlKeyword = false
                }
                idx++
                continue
            }

            if (inBlockComment) {
                if (ch == '*' && idx + 1 < len && script[idx + 1] == '/') {
                    inBlockComment = false
                    idx += 2
                    continue
                }
                idx++
                continue
            }

            if (inSingle) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '\'') {
                    inSingle = false
                    regexCanFollow = false
                    afterDot = false
                    lastControlKeyword = false
                }
                idx++
                continue
            }

            if (inDouble) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inDouble = false
                    regexCanFollow = false
                    afterDot = false
                    lastControlKeyword = false
                }
                idx++
                continue
            }

            if (inTemplate) {
                if (escaped) {
                    escaped = false
                    idx++
                    continue
                }
                if (ch == '\\') {
                    escaped = true
                    idx++
                    continue
                }
                if (ch == '`') {
                    inTemplate = false
                    regexCanFollow = false
                    afterDot = false
                    lastControlKeyword = false
                    idx++
                    continue
                }
                if (ch == '$' && idx + 1 < len && script[idx + 1] == '{') {
                    inTemplate = false
                    templateExprBraceDepths.addLast(1)
                    regexCanFollow = true
                    afterDot = false
                    lastControlKeyword = false
                    idx += 2
                    continue
                }
                idx++
                continue
            }

            if (inRegex) {
                if (escaped) {
                    escaped = false
                    idx++
                    continue
                }
                if (ch == '\\') {
                    escaped = true
                    idx++
                    continue
                }
                if (inRegexCharClass) {
                    if (ch == ']') {
                        inRegexCharClass = false
                    } else if (ch == '\n' || ch == '\r') {
                        inRegex = false
                        inRegexCharClass = false
                        regexCanFollow = true
                        afterDot = false
                        lastControlKeyword = false
                    }
                    idx++
                    continue
                }
                if (ch == '[') {
                    inRegexCharClass = true
                    idx++
                    continue
                }
                if (ch == '{' && idx + 1 < len && script[idx + 1] == '{') {
                    val close = findTemplateCloseIndex(script, idx + 2, jsContext = true)
                    if (close != null) {
                        val inner = script.substring(idx + 2, close)
                        if (inner.isNotBlank()) {
                            spans.add(TemplateSpan(idx, close + 2, inner))
                        }
                        idx = close + 2
                        continue
                    }
                    idx += 2
                    continue
                }
                if (ch == '/') {
                    inRegex = false
                    regexCanFollow = false
                    afterDot = false
                    lastControlKeyword = false
                    idx++
                    continue
                }
                if (ch == '\n' || ch == '\r') {
                    inRegex = false
                    regexCanFollow = true
                    afterDot = false
                    lastControlKeyword = false
                    idx++
                    continue
                }
                idx++
                continue
            }

            // Normal JS token position (outside strings, comments, regexes)
            if (ch.isWhitespace()) {
                idx++
                continue
            }

            if (ch == '/' && idx + 1 < len) {
                val next = script[idx + 1]
                if (next == '/') {
                    inLineComment = true
                    idx += 2
                    continue
                }
                if (next == '*') {
                    inBlockComment = true
                    idx += 2
                    continue
                }
            }

            if (ch == '\'') {
                inSingle = true
                idx++
                continue
            }
            if (ch == '"') {
                inDouble = true
                idx++
                continue
            }
            if (ch == '`') {
                inTemplate = true
                idx++
                continue
            }

            if (ch == '{' && idx + 1 < len && script[idx + 1] == '{' && templateExprBraceDepths.isEmpty()) {
                val close = findTemplateCloseIndex(script, idx + 2, jsContext = true)
                if (close != null) {
                    val inner = script.substring(idx + 2, close)
                    if (inner.isNotBlank()) {
                        spans.add(TemplateSpan(idx, close + 2, inner))
                    }
                    idx = close + 2
                    regexCanFollow = true
                    afterDot = false
                    lastControlKeyword = false
                    continue
                }
                idx += 2
                continue
            }

            if (ch == '/' && regexCanFollow) {
                inRegex = true
                inRegexCharClass = false
                escaped = false
                afterDot = false
                lastControlKeyword = false
                idx++
                continue
            }

            if (ch == '{') {
                if (templateExprBraceDepths.isNotEmpty()) {
                    templateExprBraceDepths.addLast(templateExprBraceDepths.removeLast() + 1)
                }
                regexCanFollow = true
                afterDot = false
                lastControlKeyword = false
                idx++
                continue
            }

            if (ch == '}') {
                if (templateExprBraceDepths.isNotEmpty()) {
                    val remaining = templateExprBraceDepths.removeLast() - 1
                    if (remaining == 0) {
                        inTemplate = true
                        idx++
                        continue
                    }
                    templateExprBraceDepths.addLast(remaining)
                }
                regexCanFollow = true
                afterDot = false
                lastControlKeyword = false
                idx++
                continue
            }

            if (ch == '(') {
                controlParenStack.addLast(lastControlKeyword)
                regexCanFollow = true
                afterDot = false
                lastControlKeyword = false
                idx++
                continue
            }

            if (ch == ')') {
                val wasControl = if (controlParenStack.isNotEmpty()) controlParenStack.removeLast() else false
                regexCanFollow = wasControl
                afterDot = false
                lastControlKeyword = false
                idx++
                continue
            }

            if (ch == ']') {
                regexCanFollow = false
                afterDot = false
                lastControlKeyword = false
                idx++
                continue
            }

            if (ch == '.') {
                if (idx + 2 < len && script[idx + 1] == '.' && script[idx + 2] == '.') {
                    regexCanFollow = true
                    afterDot = false
                    lastControlKeyword = false
                    idx += 3
                    continue
                }
                afterDot = true
                regexCanFollow = false
                lastControlKeyword = false
                idx++
                continue
            }

            if (ch.isDigit()) {
                while (idx < len && (script[idx].isDigit() || script[idx] == '.' || script[idx] == '_' ||
                        script[idx] == 'x' || script[idx] == 'X' ||
                        (script[idx] in 'a'..'f') || (script[idx] in 'A'..'F'))
                ) {
                    idx++
                }
                regexCanFollow = false
                afterDot = false
                lastControlKeyword = false
                continue
            }

            if (isJsIdentifierStart(ch)) {
                val start = idx
                idx++
                while (idx < len && isJsIdentifierPart(script[idx])) idx++
                val word = script.substring(start, idx)
                if (afterDot) {
                    regexCanFollow = false
                    lastControlKeyword = false
                } else {
                    regexCanFollow = word in REGEX_PREFIX_KEYWORDS
                    lastControlKeyword = word in CONTROL_PAREN_KEYWORDS
                }
                afterDot = false
                continue
            }

            if ((ch == '+' || ch == '-') && idx + 1 < len && script[idx + 1] == ch) {
                // Postfix ++ / -- preserves non-regex position; prefix is always followed by operand anyway.
                afterDot = false
                lastControlKeyword = false
                idx += 2
                continue
            }

            // Punctuation/operators (including `/`, `,`, `;`, `:`, `=`, `?`, `!`, `&`, `|`, `[`, `+`, `-`, `*`, `%`, `^`, `~`, `<`, `>`)
            regexCanFollow = ch in REGEX_PREFIX_CHARS
            afterDot = false
            lastControlKeyword = false
            idx++
        }

        return spans
    }

    private fun findTemplateCloseIndex(input: String, bodyStart: Int, jsContext: Boolean): Int? {
        val len = input.length
        var cursor = bodyStart
        var depth = 1
        var singleBraceDepth = 0
        var inSingle = false
        var inDouble = false
        var inTemplate = false
        var inLineComment = false
        var inBlockComment = false
        var inRegex = false
        var inRegexCharClass = false
        var escaped = false

        val trackRegexAndComments = jsContext || !looksLikeNonJsSelectorTemplate(input, bodyStart)
        var regexCanFollow = true
        var afterDot = false
        var lastControlKeyword = false
        val controlParenStack = ArrayDeque<Boolean>()
        val templateExprBraceDepths = ArrayDeque<Int>()

        while (cursor < len && depth > 0) {
            val ch = input[cursor]

            if (inLineComment) {
                if (ch == '\n' || ch == '\r') {
                    inLineComment = false
                    regexCanFollow = true
                    afterDot = false
                    lastControlKeyword = false
                }
                cursor++
                continue
            }

            if (inBlockComment) {
                if (ch == '*' && cursor + 1 < len && input[cursor + 1] == '/') {
                    inBlockComment = false
                    cursor += 2
                    continue
                }
                cursor++
                continue
            }

            if (inSingle) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '\'') {
                    inSingle = false
                    regexCanFollow = false
                    afterDot = false
                    lastControlKeyword = false
                }
                cursor++
                continue
            }

            if (inDouble) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inDouble = false
                    regexCanFollow = false
                    afterDot = false
                    lastControlKeyword = false
                }
                cursor++
                continue
            }

            if (inTemplate) {
                if (escaped) {
                    escaped = false
                    cursor++
                    continue
                }
                if (ch == '\\') {
                    escaped = true
                    cursor++
                    continue
                }
                if (ch == '`') {
                    inTemplate = false
                    regexCanFollow = false
                    afterDot = false
                    lastControlKeyword = false
                    cursor++
                    continue
                }
                if (ch == '$' && cursor + 1 < len && input[cursor + 1] == '{') {
                    inTemplate = false
                    templateExprBraceDepths.addLast(1)
                    regexCanFollow = true
                    afterDot = false
                    lastControlKeyword = false
                    cursor += 2
                    continue
                }
                cursor++
                continue
            }

            if (inRegex) {
                if (escaped) {
                    escaped = false
                    cursor++
                    continue
                }
                if (ch == '\\') {
                    escaped = true
                    cursor++
                    continue
                }
                if (inRegexCharClass) {
                    if (ch == ']') {
                        inRegexCharClass = false
                    } else if (ch == '\n' || ch == '\r') {
                        inRegex = false
                        inRegexCharClass = false
                        regexCanFollow = true
                        afterDot = false
                        lastControlKeyword = false
                    }
                    cursor++
                    continue
                }
                if (ch == '[') {
                    inRegexCharClass = true
                    cursor++
                    continue
                }
                if (ch == '/') {
                    inRegex = false
                    regexCanFollow = false
                    afterDot = false
                    lastControlKeyword = false
                    cursor++
                    continue
                }
                if (ch == '\n' || ch == '\r') {
                    inRegex = false
                    regexCanFollow = true
                    afterDot = false
                    lastControlKeyword = false
                    cursor++
                    continue
                }
                cursor++
                continue
            }

            if (ch.isWhitespace()) {
                cursor++
                continue
            }

            if (jsContext && ch == '/' && cursor + 1 < len) {
                val next = input[cursor + 1]
                if (next == '/') {
                    inLineComment = true
                    cursor += 2
                    continue
                }
                if (next == '*') {
                    inBlockComment = true
                    cursor += 2
                    continue
                }
            }

            if (ch == '\'') {
                inSingle = true
                cursor++
                continue
            }
            if (ch == '"') {
                inDouble = true
                cursor++
                continue
            }
            if (ch == '`' && trackRegexAndComments) {
                inTemplate = true
                cursor++
                continue
            }

            if (trackRegexAndComments && ch == '/' && regexCanFollow) {
                inRegex = true
                inRegexCharClass = false
                escaped = false
                afterDot = false
                lastControlKeyword = false
                cursor++
                continue
            }

            if (ch == '{' && cursor + 1 < len && input[cursor + 1] == '{' && templateExprBraceDepths.isEmpty()) {
                depth++
                cursor += 2
                regexCanFollow = true
                afterDot = false
                lastControlKeyword = false
                continue
            }
            if (ch == '{') {
                if (templateExprBraceDepths.isNotEmpty()) {
                    templateExprBraceDepths.addLast(templateExprBraceDepths.removeLast() + 1)
                } else {
                    singleBraceDepth++
                }
                regexCanFollow = true
                afterDot = false
                lastControlKeyword = false
                cursor++
                continue
            }
            if (ch == '}') {
                if (templateExprBraceDepths.isNotEmpty()) {
                    val remaining = templateExprBraceDepths.removeLast() - 1
                    if (remaining == 0) {
                        inTemplate = true
                        cursor++
                        continue
                    }
                    templateExprBraceDepths.addLast(remaining)
                    regexCanFollow = true
                    afterDot = false
                    lastControlKeyword = false
                    cursor++
                    continue
                }
                if (singleBraceDepth > 0) {
                    singleBraceDepth--
                    regexCanFollow = true
                    afterDot = false
                    lastControlKeyword = false
                    cursor++
                    continue
                }
                if (cursor + 1 < len && input[cursor + 1] == '}') {
                    depth--
                    if (depth == 0) {
                        return cursor
                    }
                    cursor += 2
                    regexCanFollow = true
                    afterDot = false
                    lastControlKeyword = false
                    continue
                }
                regexCanFollow = true
                afterDot = false
                lastControlKeyword = false
                cursor++
                continue
            }

            if (trackRegexAndComments) {
                if (ch == '(') {
                    controlParenStack.addLast(lastControlKeyword)
                    regexCanFollow = true
                    afterDot = false
                    lastControlKeyword = false
                    cursor++
                    continue
                }
                if (ch == ')') {
                    val wasControl = if (controlParenStack.isNotEmpty()) controlParenStack.removeLast() else false
                    regexCanFollow = wasControl
                    afterDot = false
                    lastControlKeyword = false
                    cursor++
                    continue
                }
                if (ch == ']') {
                    regexCanFollow = false
                    afterDot = false
                    lastControlKeyword = false
                    cursor++
                    continue
                }
                if (ch == '.') {
                    if (cursor + 2 < len && input[cursor + 1] == '.' && input[cursor + 2] == '.') {
                        regexCanFollow = true
                        afterDot = false
                        lastControlKeyword = false
                        cursor += 3
                        continue
                    }
                    afterDot = true
                    regexCanFollow = false
                    lastControlKeyword = false
                    cursor++
                    continue
                }
                if (ch.isDigit()) {
                    while (cursor < len && (input[cursor].isDigit() || input[cursor] == '.' || input[cursor] == '_' ||
                            input[cursor] == 'x' || input[cursor] == 'X' ||
                            (input[cursor] in 'a'..'f') || (input[cursor] in 'A'..'F'))
                    ) {
                        cursor++
                    }
                    regexCanFollow = false
                    afterDot = false
                    lastControlKeyword = false
                    continue
                }
                if (isJsIdentifierStart(ch)) {
                    val start = cursor
                    cursor++
                    while (cursor < len && isJsIdentifierPart(input[cursor])) cursor++
                    val word = input.substring(start, cursor)
                    if (afterDot) {
                        regexCanFollow = false
                        lastControlKeyword = false
                    } else {
                        regexCanFollow = word in REGEX_PREFIX_KEYWORDS
                        lastControlKeyword = word in CONTROL_PAREN_KEYWORDS
                    }
                    afterDot = false
                    continue
                }
                if ((ch == '+' || ch == '-') && cursor + 1 < len && input[cursor + 1] == ch) {
                    afterDot = false
                    lastControlKeyword = false
                    cursor += 2
                    continue
                }
                regexCanFollow = ch in REGEX_PREFIX_CHARS
                afterDot = false
                lastControlKeyword = false
            }

            cursor++
        }
        return null
    }

    private fun looksLikeNonJsSelectorTemplate(input: String, bodyStart: Int): Boolean {
        var i = bodyStart
        while (i < input.length && input[i].isWhitespace()) i++
        if (i >= input.length) return false
        return input.startsWith("@css:", i, ignoreCase = true) ||
            input.startsWith("@xpath:", i, ignoreCase = true) ||
            input.startsWith("@json:", i, ignoreCase = true) ||
            input.startsWith("@regex:", i, ignoreCase = true) ||
            input.startsWith("@get:{", i, ignoreCase = true) ||
            input.startsWith("@@", i) ||
            input.startsWith("$.", i) ||
            input.startsWith("$[", i) ||
            input.startsWith("//", i) ||
            input.startsWith("./", i) ||
            input.startsWith("/*", i)
    }

    private fun isJsIdentifierStart(ch: Char): Boolean =
        ch == '_' || ch == '$' || ch.isLetter()

    private fun isJsIdentifierPart(ch: Char): Boolean =
        ch == '_' || ch == '$' || ch.isLetterOrDigit()

    fun splitTopLevel(input: String, token: String): List<String> {
        val result = mutableListOf<String>()
        var start = 0
        while (start <= input.length) {
            val pos = findTopLevelToken(input, token, start)
            if (pos < 0) {
                result.add(input.substring(start))
                break
            }
            result.add(input.substring(start, pos))
            start = pos + token.length
        }
        return result
    }

    fun findTopLevelToken(input: String, token: String, startIndex: Int = 0): Int {
        var idx = startIndex
        var inSingle = false
        var inDouble = false
        var parenDepth = 0
        var bracketDepth = 0
        var braceDepth = 0
        var escaped = false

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
            if (!inDouble && ch == '\'') {
                inSingle = !inSingle
                idx++
                continue
            }
            if (!inSingle && ch == '"') {
                inDouble = !inDouble
                idx++
                continue
            }
            if (!inSingle && !inDouble) {
                if (parenDepth == 0 && bracketDepth == 0 && braceDepth == 0 && input.startsWith(token, idx)) {
                    return idx
                }
                when (ch) {
                    '(' -> parenDepth++
                    ')' -> if (parenDepth > 0) parenDepth--
                    '[' -> bracketDepth++
                    ']' -> if (bracketDepth > 0) bracketDepth--
                    '{' -> braceDepth++
                    '}' -> if (braceDepth > 0) braceDepth--
                }
            }
            idx++
        }
        return -1
    }

    fun splitRespectingNesting(input: String, delimiter: Char): List<String> {
        val result = mutableListOf<String>()
        var start = 0
        var idx = 0
        var inSingle = false
        var inDouble = false
        var parenDepth = 0
        var bracketDepth = 0
        var braceDepth = 0
        var escaped = false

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
            if (!inDouble && ch == '\'') {
                inSingle = !inSingle
            } else if (!inSingle && ch == '"') {
                inDouble = !inDouble
            } else if (!inSingle && !inDouble) {
                when (ch) {
                    '(' -> parenDepth++
                    ')' -> if (parenDepth > 0) parenDepth--
                    '[' -> bracketDepth++
                    ']' -> if (bracketDepth > 0) bracketDepth--
                    '{' -> braceDepth++
                    '}' -> if (braceDepth > 0) braceDepth--
                    delimiter -> if (parenDepth == 0 && bracketDepth == 0 && braceDepth == 0) {
                        result.add(input.substring(start, idx))
                        start = idx + 1
                    }
                }
            }
            idx++
        }
        result.add(input.substring(start))
        return result
    }

    private fun findTopLevelChar(input: String, target: Char): Int {
        var idx = 0
        var inSingle = false
        var inDouble = false
        var parenDepth = 0
        var bracketDepth = 0
        var braceDepth = 0
        var escaped = false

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
                when (ch) {
                    '(' -> parenDepth++
                    ')' -> if (parenDepth > 0) parenDepth--
                    '[' -> bracketDepth++
                    ']' -> if (bracketDepth > 0) bracketDepth--
                    '{' -> braceDepth++
                    '}' -> if (braceDepth > 0) braceDepth--
                    target -> if (parenDepth == 0 && bracketDepth == 0 && braceDepth == 0) return idx
                }
            }
            idx++
        }
        return -1
    }

    private fun findMatchingBrace(input: String, openBraceIndex: Int): Int {
        var idx = openBraceIndex
        var depth = 0
        var inSingle = false
        var inDouble = false
        var escaped = false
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
                if (ch == '{') depth++
                else if (ch == '}') {
                    depth--
                    if (depth == 0) return idx
                }
            }
            idx++
        }
        return -1
    }

    private fun indexOfIgnoreCase(input: String, needle: String, startIndex: Int): Int {
        val limit = input.length - needle.length
        for (i in startIndex..limit) {
            if (input.regionMatches(i, needle, 0, needle.length, ignoreCase = true)) {
                return i
            }
        }
        return -1
    }

    private val SIMPLE_TEMPLATE_VARS = setOf("key", "page", "baseUrl", "sourceUrl", "title")
    private val REGEX_PREFIX_KEYWORDS = setOf(
        "await", "case", "delete", "do", "else", "in", "instanceof", "new", "of", "return", "throw", "typeof", "void", "yield",
    )
    private val CONTROL_PAREN_KEYWORDS = setOf("for", "if", "while", "with")
    private val REGEX_PREFIX_CHARS = setOf(
        '(', '[', '{', '}', ',', ';', ':', '=', '!', '&', '|', '?', '+', '-', '*', '/', '%', '^', '~', '<', '>',
    )
    private val jsBridgeCallRegex = Regex("""\b(?:java|source|cookie|cache|book|result)\s*\.""")
}
