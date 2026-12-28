package com.onlinereader.source.rule

import com.jayway.jsonpath.Configuration
import com.jayway.jsonpath.DocumentContext
import com.jayway.jsonpath.JsonPath
import com.jayway.jsonpath.Option
import com.jayway.jsonpath.PathNotFoundException
import com.onlinereader.source.bridge.BridgeBook
import com.onlinereader.source.bridge.BridgeElement
import com.onlinereader.source.bridge.BridgeNodeRegistry
import com.onlinereader.source.bridge.RuleCompilerCache
import com.onlinereader.source.bridge.SourceExecutionContext
import com.onlinereader.source.http.UserSourceContext
import com.onlinereader.source.rhino.RhinoExecutionException
import com.onlinereader.source.rhino.RhinoExecutionState
import com.onlinereader.source.rhino.RhinoTimeoutException
import com.onlinereader.source.url.UrlTemplateBuilder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.select.Elements
import org.seimicrawler.xpath.JXDocument
import org.seimicrawler.xpath.JXNode
import java.util.concurrent.TimeUnit
import java.util.regex.Matcher

/**
 * Evaluates Legado 3.0 rules against HTML, JSON, Elements, or Regex match nodes.
 * Pure CSS/XPath/JSONPath/Regex rules short-circuit completely without instantiating Rhino.
 */
class RuleEvaluator internal constructor(
    private val sourceHash: String,
    private val userCtx: UserSourceContext,
    private val compilerCache: RuleCompilerCache,
    private val jsEvaluator: ((script: String, vars: Map<String, Any?>) -> Any?)?,
    private val baseUrl: String,
    private val book: BridgeBook?,
    private val jsBudgetRunner: ((() -> Any?) -> Any?)?,
) {
    constructor(
        sourceHash: String,
        userCtx: UserSourceContext,
        compilerCache: RuleCompilerCache = RuleCompilerCache(),
        jsEvaluator: ((script: String, vars: Map<String, Any?>) -> Any?)? = null,
        baseUrl: String = "",
        book: BridgeBook? = null,
    ) : this(
        sourceHash = sourceHash,
        userCtx = userCtx,
        compilerCache = compilerCache,
        jsEvaluator = jsEvaluator,
        baseUrl = baseUrl,
        book = book,
        jsBudgetRunner = null,
    )
    /**
     * Wraps a single matched item (Jsoup Element, JSON value, or Regex match groups).
     */
    sealed interface RuleItem {
        data class HtmlElement(val element: Element) : RuleItem {
            override fun asText(): String = element.text()
            override fun asRaw(): Any = element
        }

        data class JsonValue(val value: Any?) : RuleItem {
            override fun asText(): String = stringifyJsonValue(value)
            override fun asRaw(): Any? = value
        }

        data class RegexGroups(val groups: List<String>) : RuleItem {
            override fun asText(): String = groups.getOrNull(1) ?: groups.firstOrNull().orEmpty()
            override fun asRaw(): Any = groups
        }

        data class TextValue(val text: String) : RuleItem {
            override fun asText(): String = text
            override fun asRaw(): Any = text
        }

        fun asText(): String
        fun asRaw(): Any?
    }

    fun getString(
        ruleStr: String?,
        content: Any?,
        baseUrl: String = this.baseUrl,
        isUrl: Boolean = false,
        extraVars: Map<String, Any?> = emptyMap(),
    ): String {
        val raw = ruleStr?.trim().orEmpty()
        if (raw.isEmpty()) return ""
        val parsed = compilerCache.parseRule(sourceHash, raw, allowReversePrefix = false)
        val evaluated = executeStages(parsed, content, baseUrl, StageTarget.STRING, extraVars)
        val result = stringifyResult(evaluated).trim()
        return if (isUrl) UrlTemplateBuilder.resolveUrl(baseUrl, result) else result
    }

    fun getStringList(
        ruleStr: String?,
        content: Any?,
        baseUrl: String = this.baseUrl,
        isUrl: Boolean = false,
        extraVars: Map<String, Any?> = emptyMap(),
    ): List<String> {
        val raw = ruleStr?.trim().orEmpty()
        if (raw.isEmpty()) return emptyList()
        val parsed = compilerCache.parseRule(sourceHash, raw, allowReversePrefix = false)
        val evaluated = executeStages(parsed, content, baseUrl, StageTarget.LIST, extraVars)
        val list = when (evaluated) {
            null -> emptyList()
            is List<*> -> evaluated.mapNotNull { item ->
                val text = stringifyResult(item).trim()
                if (text.isEmpty()) null else text
            }
            else -> {
                val text = stringifyResult(evaluated).trim()
                if (text.isEmpty()) emptyList() else text.lines().map { it.trim() }.filter { it.isNotEmpty() }
            }
        }
        return if (isUrl) {
            list.map { UrlTemplateBuilder.resolveUrl(baseUrl, it) }.filter { it.isNotEmpty() }
        } else {
            list
        }
    }

    fun getElements(
        ruleStr: String?,
        content: Any?,
        baseUrl: String = this.baseUrl,
        allowReversePrefix: Boolean = false,
        extraVars: Map<String, Any?> = emptyMap(),
    ): List<RuleItem> {
        val raw = ruleStr?.trim().orEmpty()
        if (raw.isEmpty()) return emptyList()
        val parsed = compilerCache.parseRule(sourceHash, raw, allowReversePrefix = allowReversePrefix)
        val evaluated = executeStages(parsed, content, baseUrl, StageTarget.ELEMENTS, extraVars)
        val items = toRuleItems(evaluated)
        return if (parsed.reverseList) items.reversed() else items
    }

    fun applyReplaceRegex(text: String, replaceRegexSpec: String?, warnings: MutableList<String>? = null): String {
        val replacements = RuleParser.parseReplaceRegexList(replaceRegexSpec)
        if (replacements.isEmpty()) return text
        var current = text
        for (rep in replacements) {
            current = applyRegexReplacement(current, rep, warnings)
        }
        return current
    }

    private fun applyRegexReplacement(
        text: String,
        rep: RegexReplacement,
        warnings: MutableList<String>? = null,
    ): String {
        if (text.isEmpty() || rep.pattern.isEmpty()) return text
        return try {
            val matcher = compilerCache.matcher(sourceHash, rep.pattern, text)
            if (rep.replaceFirst) {
                matcher.replaceFirst(rep.replacement)
            } else {
                matcher.replaceAll(rep.replacement)
            }
        } catch (e: RegexTimeoutException) {
            throw e
        } catch (e: Exception) {
            warnings?.add("Invalid regex '${rep.pattern}': ${e.message}")
            text
        }
    }

    private enum class StageTarget { STRING, LIST, ELEMENTS }

    private fun executeStages(
        parsed: ParsedRule,
        initialContent: Any?,
        baseUrl: String,
        finalTarget: StageTarget,
        extraVars: Map<String, Any?>,
    ): Any? {
        if (parsed.stages.isEmpty()) return null
        var current: Any? = initialContent
        val lastIdx = parsed.stages.lastIndex

        for ((idx, stage) in parsed.stages.withIndex()) {
            val target = if (idx == lastIdx) finalTarget else {
                // If followed by another Expression stage, keep elements if possible; if followed by Js, pass string/elements.
                val next = parsed.stages.getOrNull(idx + 1)
                if (next is RuleStage.Js) StageTarget.STRING else StageTarget.ELEMENTS
            }
            current = when (stage) {
                is RuleStage.Expression -> {
                    executePutDirectives(stage.putDirectives, current, baseUrl, extraVars)
                    val raw = evalExpr(stage.expr, current, baseUrl, target, extraVars)
                    val rep = stage.regexReplacement
                    if (rep != null) {
                        applyReplacementToResult(raw, rep, target)
                    } else {
                        raw
                    }
                }
                is RuleStage.Js -> {
                    val evaluator = jsEvaluator
                        ?: throw IllegalStateException("JS rule encountered but no Rhino evaluator is configured")
                    val vars = LinkedHashMap<String, Any?>(extraVars.size + 4)
                    vars.putAll(extraVars)
                    vars["result"] = wrapForJs(current)
                    vars["baseUrl"] = baseUrl
                    if (book != null) vars.putIfAbsent("book", book)
                    val spans = if (stage.script.contains("{{")) {
                        RuleParser.findJsInlineTemplates(stage.script)
                    } else {
                        emptyList()
                    }
                    if (spans.isEmpty()) {
                        evaluator(stage.script, vars)
                    } else {
                        val runWithTemplates: () -> Any? = {
                            val expanded = expandJsInlineTemplates(
                                script = stage.script,
                                spans = spans,
                                content = current,
                                baseUrl = baseUrl,
                                extraVars = extraVars,
                                jsVars = vars,
                                evaluator = evaluator,
                            )
                            evaluator(expanded, vars)
                        }
                        if (jsBudgetRunner != null) {
                            jsBudgetRunner.invoke(runWithTemplates)
                        } else {
                            runWithTemplates()
                        }
                    }
                }
            }
        }
        return current
    }

    private fun wrapForJs(value: Any?): Any? = when (value) {
        is RuleItem.HtmlElement -> BridgeNodeRegistry.create(value.element)
        is RuleItem.JsonValue -> value.value
        is RuleItem.RegexGroups -> ArrayList(value.groups)
        is RuleItem.TextValue -> value.text
        is Element -> BridgeNodeRegistry.create(value)
        is BridgeElement -> value
        is List<*> -> value.mapTo(ArrayList()) { wrapForJs(it) }
        else -> value
    }

    private fun applyReplacementToResult(raw: Any?, rep: RegexReplacement, target: StageTarget): Any? =
        when (target) {
            StageTarget.LIST -> {
                val items = when (raw) {
                    is List<*> -> raw.map { stringifyResult(it) }
                    null -> emptyList()
                    else -> listOf(stringifyResult(raw))
                }
                items.map { applyRegexReplacement(it, rep) }.filter { it.isNotEmpty() }
            }
            StageTarget.STRING -> applyRegexReplacement(stringifyResult(raw), rep)
            StageTarget.ELEMENTS -> raw
        }

    private fun executePutDirectives(
        puts: List<PutDirective>,
        content: Any?,
        baseUrl: String,
        extraVars: Map<String, Any?>,
    ) {
        for (put in puts) {
            val value = getString(put.valueRule, content, baseUrl, isUrl = false, extraVars = extraVars)
            userCtx.variableStore.put(put.key, value)
        }
    }

    private fun evalExpr(
        expr: RuleExpr,
        content: Any?,
        baseUrl: String,
        target: StageTarget,
        extraVars: Map<String, Any?>,
    ): Any? = when (expr) {
        is RuleExpr.Leaf -> evalLeaf(expr, content, baseUrl, target, extraVars)
        is RuleExpr.Combined -> evalCombined(expr, content, baseUrl, target, extraVars)
    }

    private fun evalCombined(
        combined: RuleExpr.Combined,
        content: Any?,
        baseUrl: String,
        target: StageTarget,
        extraVars: Map<String, Any?>,
    ): Any? = when (target) {
        StageTarget.STRING -> when (combined.op) {
            CombinatorOp.OR -> {
                combined.operands.firstNotNullOfOrNull { op ->
                    val v = stringifyResult(evalExpr(op, content, baseUrl, StageTarget.STRING, extraVars))
                    v.takeIf { it.isNotEmpty() }
                }.orEmpty()
            }
            CombinatorOp.AND -> {
                combined.operands
                    .map { stringifyResult(evalExpr(it, content, baseUrl, StageTarget.STRING, extraVars)).trim() }
                    .filter { it.isNotEmpty() }
                    .joinToString("\n")
            }
            CombinatorOp.INTERLEAVE -> {
                val lists = combined.operands.map { op ->
                    asStringList(evalExpr(op, content, baseUrl, StageTarget.LIST, extraVars))
                }
                interleave(lists).joinToString("\n")
            }
        }
        StageTarget.LIST -> when (combined.op) {
            CombinatorOp.OR -> {
                combined.operands.firstNotNullOfOrNull { op ->
                    val l = asStringList(evalExpr(op, content, baseUrl, StageTarget.LIST, extraVars))
                    l.takeIf { it.isNotEmpty() }
                }.orEmpty()
            }
            CombinatorOp.AND -> {
                combined.operands.flatMap { op ->
                    asStringList(evalExpr(op, content, baseUrl, StageTarget.LIST, extraVars))
                }
            }
            CombinatorOp.INTERLEAVE -> {
                val lists = combined.operands.map { op ->
                    asStringList(evalExpr(op, content, baseUrl, StageTarget.LIST, extraVars))
                }
                interleave(lists)
            }
        }
        StageTarget.ELEMENTS -> when (combined.op) {
            CombinatorOp.OR -> {
                combined.operands.firstNotNullOfOrNull { op ->
                    val items = toRuleItems(evalExpr(op, content, baseUrl, StageTarget.ELEMENTS, extraVars))
                    items.takeIf { it.isNotEmpty() }
                }.orEmpty()
            }
            CombinatorOp.AND -> {
                combined.operands.flatMap { op ->
                    toRuleItems(evalExpr(op, content, baseUrl, StageTarget.ELEMENTS, extraVars))
                }
            }
            CombinatorOp.INTERLEAVE -> {
                val lists = combined.operands.map { op ->
                    toRuleItems(evalExpr(op, content, baseUrl, StageTarget.ELEMENTS, extraVars))
                }
                interleave(lists)
            }
        }
    }

    private fun evalLeaf(
        leaf: RuleExpr.Leaf,
        content: Any?,
        baseUrl: String,
        target: StageTarget,
        extraVars: Map<String, Any?>,
    ): Any? {
        executePutDirectives(leaf.putDirectives, content, baseUrl, extraVars)
        var pattern = leaf.pattern

        // Substitute $0, $1, $2... when extracting from a RegexGroups node.
        if (content is RuleItem.RegexGroups && REGEX_GROUP_REF.containsMatchIn(pattern) && leaf.mode != RuleMode.REGEX) {
            val replaced = REGEX_GROUP_REF.replace(pattern) { match ->
                val idx = match.groupValues[1].toIntOrNull() ?: return@replace match.value
                content.groups.getOrNull(idx).orEmpty()
            }
            return applyOptionalRegex(replaced, leaf.regexReplacement, target)
        }

        if (leaf.hasInlineTemplate) {
            var rendered = renderInlineTemplates(pattern, content, baseUrl, extraVars)
            // If the entire leaf was inline templates (e.g. `{{$.name}} - {{$.author}}`) and not a selector directive,
            // return the rendered string directly after resolving any remaining `@get:{...}` or `{$.field}` tokens.
            if (shouldReturnTemplateDirectly(pattern, target)) {
                if (rendered.contains("@get:{", ignoreCase = true)) {
                    rendered = replaceGetDirectives(rendered)
                }
                if (rendered.contains("{$.") || rendered.contains("{$[")) {
                    rendered = renderJsonBraceTemplates(rendered, content)
                }
                return applyOptionalRegex(rendered, leaf.regexReplacement, target)
            }
            pattern = rendered
        }

        if (leaf.hasGetDirective && pattern.contains("@get:{", ignoreCase = true)) {
            val returnDirectly = shouldReturnTemplateDirectly(pattern, target)
            pattern = replaceGetDirectives(pattern)
            if (returnDirectly) {
                val rendered = if (pattern.contains("{$.") || pattern.contains("{$[")) {
                    renderJsonBraceTemplates(pattern, content)
                } else {
                    pattern
                }
                return applyOptionalRegex(rendered, leaf.regexReplacement, target)
            }
        }

        // Support Legado JSONPath `{$.a} - {$.b}` and `{$[0]}` template shorthand.
        if ((pattern.contains("{$.") || pattern.contains("{$[")) && target != StageTarget.ELEMENTS) {
            val rendered = renderJsonBraceTemplates(pattern, content)
            return applyOptionalRegex(rendered, leaf.regexReplacement, target)
        }

        if (pattern.isEmpty()) {
            return when (target) {
                StageTarget.STRING -> applyOptionalRegex(stringifyResult(content), leaf.regexReplacement, target)
                StageTarget.LIST -> applyOptionalRegex(asStringList(content), leaf.regexReplacement, target)
                StageTarget.ELEMENTS -> toRuleItems(content)
            }
        }

        val raw = when (leaf.mode) {
            RuleMode.JSON_PATH -> evalJsonPath(pattern, content, target)
            RuleMode.XPATH -> evalXPath(pattern, content, target)
            RuleMode.REGEX -> evalRegex(pattern, content, target)
            RuleMode.CSS -> evalCssSelector(pattern, content, target)
            RuleMode.DEFAULT -> {
                if (shouldEvalBareJsonKey(pattern, content)) {
                    evalJsonPath("$.$pattern", content, target)
                } else {
                    evalDefault(pattern, content, target)
                }
            }
        }

        return applyOptionalRegex(raw, leaf.regexReplacement, target)
    }

    private fun shouldEvalBareJsonKey(pattern: String, content: Any?): Boolean {
        if (!JSON_BARE_KEY_REGEX.matches(pattern)) return false
        if (pattern.startsWith("class.") ||
            pattern.startsWith("id.") ||
            pattern.startsWith("tag.") ||
            pattern.startsWith("text.")
        ) {
            return false
        }
        return when (content) {
            is RuleItem.JsonValue -> content.value is Map<*, *>
            is Map<*, *> -> true
            is String -> content.trimStart().startsWith('{')
            else -> false
        }
    }

    private fun applyOptionalRegex(raw: Any?, rep: RegexReplacement?, target: StageTarget): Any? =
        if (rep == null) raw else applyReplacementToResult(raw, rep, target)

    private fun shouldReturnTemplateDirectly(originalPattern: String, target: StageTarget): Boolean {
        if (target == StageTarget.ELEMENTS) return false
        val trimmed = originalPattern.trim()
        if (trimmed.startsWith("@css:", ignoreCase = true) ||
            trimmed.startsWith("@xpath:", ignoreCase = true) ||
            trimmed.startsWith("@json:", ignoreCase = true) ||
            trimmed.startsWith("class.") ||
            trimmed.startsWith("tag.") ||
            trimmed.startsWith("id.") ||
            trimmed.startsWith("//") ||
            trimmed.startsWith("$.")
        ) {
            return false
        }
        return true
    }

    private fun expandJsInlineTemplates(
        script: String,
        spans: List<RuleParser.TemplateSpan>,
        content: Any?,
        baseUrl: String,
        extraVars: Map<String, Any?>,
        jsVars: Map<String, Any?>,
        evaluator: (String, Map<String, Any?>) -> Any?,
    ): String {
        if (spans.size > MAX_JS_TEMPLATES) {
            throw RhinoExecutionException("JS rule exceeds maximum inline template count ($MAX_JS_TEMPLATES)")
        }
        val prevDepth = jsTemplateDepth.get()
        if (prevDepth >= MAX_JS_TEMPLATE_DEPTH) {
            throw RhinoExecutionException("Maximum nested JS template expansion depth ($MAX_JS_TEMPLATE_DEPTH) exceeded")
        }
        val localDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DEFAULT_JS_TEMPLATE_TIMEOUT_MS)
        val effectiveDeadline = RhinoExecutionState.currentDeadlineNanos()?.let { minOf(it, localDeadline) } ?: localDeadline

        jsTemplateDepth.set(prevDepth + 1)
        try {
            val sb = StringBuilder(script.length + 32)
            var cursor = 0
            for (span in spans) {
                if (Thread.currentThread().isInterrupted) {
                    throw RhinoTimeoutException("JS inline template expansion interrupted")
                }
                if (System.nanoTime() > effectiveDeadline) {
                    throw RhinoTimeoutException("JS inline template expansion timed out")
                }
                sb.append(script, cursor, span.start)
                val value = evalTemplateSpan(
                    inner = span.inner.trim(),
                    content = content,
                    baseUrl = baseUrl,
                    extraVars = extraVars,
                    evaluator = evaluator,
                    prebuiltJsVars = jsVars,
                )
                if (sb.length + value.length + (script.length - span.endExclusive) > MAX_EXPANDED_JS_SCRIPT_LENGTH) {
                    throw RhinoExecutionException("Expanded JS rule exceeds maximum length ($MAX_EXPANDED_JS_SCRIPT_LENGTH)")
                }
                sb.append(value)
                cursor = span.endExclusive
            }
            sb.append(script, cursor, script.length)
            return sb.toString()
        } finally {
            if (prevDepth == 0) {
                jsTemplateDepth.remove()
            } else {
                jsTemplateDepth.set(prevDepth)
            }
        }
    }

    private fun renderInlineTemplates(
        pattern: String,
        content: Any?,
        baseUrl: String,
        extraVars: Map<String, Any?>,
    ): String {
        val spans = RuleParser.findInlineTemplates(pattern)
        if (spans.isEmpty()) return pattern

        val sb = StringBuilder(pattern.length + 16)
        var cursor = 0
        for (span in spans) {
            sb.append(pattern, cursor, span.start)
            val value = evalTemplateSpan(
                inner = span.inner.trim(),
                content = content,
                baseUrl = baseUrl,
                extraVars = extraVars,
                evaluator = jsEvaluator,
                prebuiltJsVars = null,
            )
            sb.append(value)
            cursor = span.endExclusive
        }
        sb.append(pattern, cursor, pattern.length)
        return sb.toString()
    }

    private fun evalTemplateSpan(
        inner: String,
        content: Any?,
        baseUrl: String,
        extraVars: Map<String, Any?>,
        evaluator: ((String, Map<String, Any?>) -> Any?)?,
        prebuiltJsVars: Map<String, Any?>?,
    ): String = when {
        inner.startsWith("@get:{", ignoreCase = true) -> replaceGetDirectives(inner)
        inner == "baseUrl" -> baseUrl
        inner != "result" && extraVars.containsKey(inner) -> extraVars[inner]?.toString().orEmpty()
        !RuleParser.templateExpressionMayUseJs(inner) &&
            (inner.startsWith("@css:", ignoreCase = true) ||
                inner.startsWith("@xpath:", ignoreCase = true) ||
                inner.startsWith("@json:", ignoreCase = true) ||
                inner.startsWith("@regex:", ignoreCase = true) ||
                inner.startsWith("@@") ||
                inner.startsWith("$.") ||
                inner.startsWith("$[") ||
                inner.startsWith("//") ||
                inner.startsWith("./") ||
                inner.contains('@')) -> {
            getString(inner, content, baseUrl, isUrl = false, extraVars = extraVars)
        }
        evaluator != null -> {
            val code = if (inner.startsWith("js:", ignoreCase = true)) inner.substring(3) else inner
            val vars = prebuiltJsVars ?: LinkedHashMap<String, Any?>(extraVars.size + 4).apply {
                putAll(extraVars)
                this["result"] = wrapForJs(content)
                this["baseUrl"] = baseUrl
                if (book != null) putIfAbsent("book", book)
            }
            evaluator(code, vars)?.toString().orEmpty()
        }
        else -> ""
    }

    private fun renderJsonBraceTemplates(pattern: String, content: Any?): String {
        val ctx = toJsonContext(content) ?: return pattern
        return JSON_BRACE_TEMPLATE_REGEX.replace(pattern) { match ->
            val path = match.groupValues[1].trim()
            val compiled = runCatching { compilerCache.compileJsonPath(sourceHash, path) }.getOrNull() ?: return@replace ""
            val value = runCatching { ctx.read<Any?>(compiled) }.getOrNull()
            stringifyJsonValue(value)
        }
    }

    private fun replaceGetDirectives(input: String): String =
        GET_DIRECTIVE_REGEX.replace(input) { match ->
            val key = match.groupValues[1].trim().trim('"', '\'')
            userCtx.variableStore.get(key).orEmpty()
        }

    // -------------------------------------------------------------------------
    // JSONPath Evaluation
    // -------------------------------------------------------------------------
    private fun evalJsonPath(pattern: String, content: Any?, target: StageTarget): Any? {
        val ctx = toJsonContext(content) ?: return emptyForTarget(target)
        val compiled = runCatching { compilerCache.compileJsonPath(sourceHash, pattern) }.getOrNull()
            ?: return emptyForTarget(target)
        val value: Any? = try {
            ctx.read<Any?>(compiled)
        } catch (_: PathNotFoundException) {
            return emptyForTarget(target)
        } catch (_: Exception) {
            return emptyForTarget(target)
        }

        return when (target) {
            StageTarget.STRING -> when (value) {
                is List<*> -> value.map { stringifyJsonValue(it) }.filter { it.isNotEmpty() }.joinToString("\n")
                else -> stringifyJsonValue(value)
            }
            StageTarget.LIST -> when (value) {
                is List<*> -> value.map { stringifyJsonValue(it) }.filter { it.isNotEmpty() }
                null -> emptyList()
                else -> listOf(stringifyJsonValue(value)).filter { it.isNotEmpty() }
            }
            StageTarget.ELEMENTS -> when (value) {
                is List<*> -> value.map { RuleItem.JsonValue(it) }
                null -> emptyList()
                else -> listOf(RuleItem.JsonValue(value))
            }
        }
    }

    private fun toJsonContext(content: Any?): DocumentContext? = when (content) {
        null -> null
        is DocumentContext -> content
        is RuleItem.JsonValue -> {
            val v = content.value ?: return null
            runCatching { JsonPath.using(JSON_PATH_CONFIG).parse(v) }.getOrNull()
        }
        is Map<*, *>, is List<*> -> runCatching { JsonPath.using(JSON_PATH_CONFIG).parse(content) }.getOrNull()
        is String -> {
            val trimmed = content.trim()
            if (trimmed.isEmpty()) null
            else runCatching { JsonPath.using(JSON_PATH_CONFIG).parse(trimmed) }.getOrNull()
        }
        else -> {
            val text = stringifyResult(content).trim()
            if (text.isEmpty()) null
            else runCatching { JsonPath.using(JSON_PATH_CONFIG).parse(text) }.getOrNull()
        }
    }

    // -------------------------------------------------------------------------
    // XPath Evaluation (org.seimicrawler.xpath.JXDocument)
    // -------------------------------------------------------------------------
    private fun evalXPath(pattern: String, content: Any?, target: StageTarget): Any? {
        // JsoupXpath does not always resolve `./@attr` relative to a single wrapped Element.
        val selfAttrMatch = RELATIVE_SELF_ATTR_REGEX.matchEntire(pattern.trim())
        if (selfAttrMatch != null) {
            val attrName = selfAttrMatch.groupValues[1]
            val els = toJsoupElements(content)
            val vals = els.map { it.attr(attrName) }.filter { it.isNotEmpty() }
            return when (target) {
                StageTarget.STRING -> vals.joinToString("\n")
                StageTarget.LIST -> vals
                StageTarget.ELEMENTS -> vals.map { RuleItem.TextValue(it) }
            }
        }
        val jxDoc = toJxDocument(content) ?: return emptyForTarget(target)
        val nodes: List<JXNode> = runCatching { jxDoc.selN(pattern) }.getOrNull() ?: return emptyForTarget(target)

        return when (target) {
            StageTarget.STRING -> nodes.map { jxNodeToString(it) }.filter { it.isNotEmpty() }.joinToString("\n")
            StageTarget.LIST -> nodes.map { jxNodeToString(it) }.filter { it.isNotEmpty() }
            StageTarget.ELEMENTS -> nodes.mapNotNull { node ->
                when {
                    node.isElement -> RuleItem.HtmlElement(node.asElement())
                    node.value() != null -> RuleItem.TextValue(node.asString())
                    else -> null
                }
            }
        }
    }

    private fun toJxDocument(content: Any?): JXDocument? = when (content) {
        null -> null
        is JXDocument -> content
        is Document -> JXDocument.create(content)
        is Element -> JXDocument.create(Elements(content))
        is BridgeElement -> (BridgeNodeRegistry.unwrap(content) as? Element)?.let { JXDocument.create(Elements(it)) }
            ?: JXDocument.create(content.toString())
        is RuleItem.HtmlElement -> JXDocument.create(Elements(content.element))
        is List<*> -> {
            val els = Elements()
            content.forEach { item ->
                when (item) {
                    is Element -> els.add(item)
                    is BridgeElement -> (BridgeNodeRegistry.unwrap(item) as? Element)?.let(els::add)
                    is RuleItem.HtmlElement -> els.add(item.element)
                }
            }
            if (els.isNotEmpty()) JXDocument.create(els)
            else JXDocument.create(content.joinToString("\n") { stringifyResult(it) })
        }
        else -> {
            val html = stringifyResult(content)
            if (html.isEmpty()) null else JXDocument.create(html)
        }
    }

    private fun jxNodeToString(node: JXNode): String = when {
        node.isElement -> node.asElement().text()
        node.isString -> node.asString()
        node.value() != null -> node.value().toString()
        else -> ""
    }

    // -------------------------------------------------------------------------
    // Regex Evaluation (`@regex:` / `:...`)
    // -------------------------------------------------------------------------
    private fun evalRegex(pattern: String, content: Any?, target: StageTarget): Any? {
        val text = when (content) {
            is RuleItem.HtmlElement -> content.element.outerHtml()
            is BridgeElement -> content.outerHtml()
            else -> stringifyResult(content)
        }
        if (text.isEmpty()) return emptyForTarget(target)

        val matcher = try {
            compilerCache.matcher(sourceHash, pattern, text)
        } catch (e: RegexTimeoutException) {
            throw e
        } catch (_: IllegalArgumentException) {
            return emptyForTarget(target)
        } catch (_: java.util.regex.PatternSyntaxException) {
            return emptyForTarget(target)
        }

        return when (target) {
            StageTarget.ELEMENTS -> {
                val results = mutableListOf<RuleItem.RegexGroups>()
                while (matcher.find()) {
                    val groups = (0..matcher.groupCount()).map { g -> matcher.group(g).orEmpty() }
                    results.add(RuleItem.RegexGroups(groups))
                }
                results
            }
            StageTarget.LIST -> {
                val results = mutableListOf<String>()
                while (matcher.find()) {
                    val valStr = extractRegexMatchValue(matcher)
                    if (valStr.isNotEmpty()) results.add(valStr)
                }
                results
            }
            StageTarget.STRING -> {
                if (matcher.find()) extractRegexMatchValue(matcher) else ""
            }
        }
    }

    private fun extractRegexMatchValue(matcher: Matcher): String =
        if (matcher.groupCount() >= 1) {
            matcher.group(1).orEmpty()
        } else {
            matcher.group(0).orEmpty()
        }

    // -------------------------------------------------------------------------
    // Explicit CSS Mode (`@css:...`)
    // -------------------------------------------------------------------------
    private fun evalCssSelector(pattern: String, content: Any?, target: StageTarget): Any? {
        val roots = toJsoupElements(content)
        if (roots.isEmpty()) return emptyForTarget(target)

        // Support optional single trailing `@attr` in `@css:selector@text`.
        val atIdx = findLastTopLevelAt(pattern)
        val selectorPart: String
        val extractor: String?
        if (atIdx >= 0) {
            val maybeAttr = pattern.substring(atIdx + 1).trim()
            if (ATTR_NAME_REGEX.matches(maybeAttr)) {
                selectorPart = pattern.substring(0, atIdx).trim()
                extractor = maybeAttr
            } else {
                selectorPart = pattern.trim()
                extractor = null
            }
        } else {
            selectorPart = pattern.trim()
            extractor = null
        }

        val (query, indexSpec) = splitTrailingIndexSpec(selectorPart, isLegadoShorthand = false)
        val selected = if (query.isEmpty()) {
            roots
        } else {
            val collected = Elements()
            roots.forEach { el ->
                runCatching { el.select(query) }.getOrNull()?.let { collected.addAll(it) }
            }
            collected
        }
        val filtered = applyIndexSpec(selected, indexSpec)
        return extractFromElements(filtered, extractor, target)
    }

    // -------------------------------------------------------------------------
    // Default Mode (Legado Shorthand + CSS + `@` chaining)
    // -------------------------------------------------------------------------
    private fun evalDefault(pattern: String, content: Any?, target: StageTarget): Any? {
        val roots = toJsoupElements(content)
        if (roots.isEmpty()) return emptyForTarget(target)

        val startsWithAt = pattern.trimStart().startsWith('@')
        val segments = splitTopLevelAt(pattern).map { it.trim() }.filter { it.isNotEmpty() }
        if (segments.isEmpty()) return emptyForTarget(target)

        var current: List<Element> = roots
        var extractor: String? = null

        for ((idx, segment) in segments.withIndex()) {
            val isLast = idx == segments.lastIndex
            if (isLast && isExtractorSegment(segment, segments.size, startsWithAt, target, current)) {
                extractor = segment
                break
            }
            current = selectLegadoSegment(current, segment)
            if (current.isEmpty()) return emptyForTarget(target)
        }

        return extractFromElements(current, extractor, target)
    }

    private fun isExtractorSegment(
        segment: String,
        totalSegments: Int,
        startsWithAt: Boolean,
        target: StageTarget,
        roots: List<Element>,
    ): Boolean {
        if (segment.startsWith("class.") ||
            segment.startsWith("id.") ||
            segment.startsWith("tag.") ||
            segment.startsWith("text.") ||
            segment.startsWith("children")
        ) {
            return false
        }
        val lower = segment.lowercase()
        if (target == StageTarget.ELEMENTS) {
            if (lower in PURE_NODE_EXTRACTORS) return true
            return startsWithAt && totalSegments == 1 && ATTR_NAME_REGEX.matches(segment) &&
                (lower in STANDALONE_EXTRACTORS || roots.any { it.hasAttr(segment) })
        }
        if (totalSegments == 1) {
            if (lower in STANDALONE_EXTRACTORS) return true
            return startsWithAt && ATTR_NAME_REGEX.matches(segment) && roots.any { it.hasAttr(segment) }
        }
        return ATTR_NAME_REGEX.matches(segment)
    }

    private fun selectLegadoSegment(roots: List<Element>, rawSegment: String): List<Element> {
        val isShorthand = rawSegment.startsWith("class.") ||
            rawSegment.startsWith("id.") ||
            rawSegment.startsWith("tag.") ||
            rawSegment.startsWith("text.") ||
            rawSegment.startsWith("children")

        val (selector, indexSpec) = splitTrailingIndexSpec(rawSegment, isLegadoShorthand = isShorthand)
        val matched = mutableListOf<Element>()

        when {
            selector == "children" -> roots.forEach { matched.addAll(it.children()) }
            selector.startsWith("class.") -> {
                val classes = selector.substring(6).trim().split(Regex("""\s+""")).filter { it.isNotEmpty() }
                if (classes.isNotEmpty()) {
                    val cssQuery = classes.joinToString("") { ".$it" }
                    roots.forEach { root -> runCatching { root.select(cssQuery) }.getOrNull()?.let(matched::addAll) }
                }
            }
            selector.startsWith("id.") -> {
                val idVal = selector.substring(3).trim()
                if (idVal.isNotEmpty()) {
                    roots.forEach { root -> runCatching { root.select("#$idVal") }.getOrNull()?.let(matched::addAll) }
                }
            }
            selector.startsWith("tag.") -> {
                val tagName = selector.substring(4).trim()
                if (tagName.isNotEmpty()) {
                    roots.forEach { root -> runCatching { root.getElementsByTag(tagName) }.getOrNull()?.let(matched::addAll) }
                }
            }
            selector.startsWith("text.") -> {
                val needle = selector.substring(5)
                if (needle.isNotEmpty()) {
                    roots.forEach { root ->
                        val hits = root.getElementsContainingOwnText(needle)
                        if (hits.isNotEmpty()) {
                            matched.addAll(hits)
                        } else {
                            matched.addAll(root.getElementsContainingText(needle))
                        }
                    }
                }
            }
            else -> {
                if (selector.isNotEmpty()) {
                    roots.forEach { root -> runCatching { root.select(selector) }.getOrNull()?.let(matched::addAll) }
                }
            }
        }

        // Preserve DOM order and avoid duplicates when roots overlap, except keep intentional order.
        return applyIndexSpec(matched, indexSpec)
    }

    private sealed interface IndexSpec {
        data class Single(val index: Int) : IndexSpec
        data class Exclude(val indices: Set<Int>) : IndexSpec
        data class Pick(val indices: List<Int>) : IndexSpec
        data class Slice(val start: Int?, val endInclusive: Int?, val step: Int) : IndexSpec
    }

    private fun splitTrailingIndexSpec(segment: String, isLegadoShorthand: Boolean): Pair<String, IndexSpec?> {
        // 1. Check trailing `[...]` index/slice/exclude expression (skip CSS attribute selectors like `a[href]`).
        if (segment.endsWith(']')) {
            val openBracket = segment.lastIndexOf('[')
            if (openBracket > 0) {
                val inside = segment.substring(openBracket + 1, segment.length - 1).trim()
                val parsed = parseBracketIndexSpec(inside)
                if (parsed != null) {
                    return segment.substring(0, openBracket).trim() to parsed
                }
            }
        }

        // 2. Check trailing Legado `!0:-1` / `!0,1` exclusion syntax.
        val bangIdx = segment.lastIndexOf('!')
        if (bangIdx > 0 && EXCLUDE_LIST_REGEX.matches(segment.substring(bangIdx + 1).trim())) {
            val indices = segment.substring(bangIdx + 1).trim()
                .split(':', ',')
                .mapNotNull { it.trim().toIntOrNull() }
                .toSet()
            return segment.substring(0, bangIdx).trim() to IndexSpec.Exclude(indices)
        }

        // 3. Check trailing `.0` / `.-1` single index selector.
        val dotIndexMatch = TRAILING_DOT_INDEX_REGEX.find(segment)
        if (dotIndexMatch != null) {
            val idxVal = dotIndexMatch.groupValues[1].toIntOrNull()
            val prefix = segment.substring(0, dotIndexMatch.range.first)
            if (idxVal != null && prefix.isNotEmpty() && (isLegadoShorthand || !prefix.endsWith('.'))) {
                return prefix to IndexSpec.Single(idxVal)
            }
        }

        return segment to null
    }

    private fun parseBracketIndexSpec(inside: String): IndexSpec? {
        if (inside.isEmpty()) return null
        if (inside.startsWith('!')) {
            val body = inside.substring(1).trim()
            if (body.isEmpty()) return null
            val parts = body.split(':', ',').map { it.trim() }
            if (parts.all { it.toIntOrNull() != null }) {
                return IndexSpec.Exclude(parts.map { it.toInt() }.toSet())
            }
            return null
        }
        if (inside.contains(',')) {
            val parts = inside.split(',').map { it.trim() }
            if (parts.all { it.toIntOrNull() != null }) {
                return IndexSpec.Pick(parts.map { it.toInt() })
            }
            return null
        }
        if (inside.contains(':')) {
            val parts = inside.split(':').map { it.trim() }
            if (parts.size in 2..3 && parts.all { it.isEmpty() || it.toIntOrNull() != null }) {
                val start = parts[0].toIntOrNull()
                val end = parts[1].toIntOrNull()
                val step = parts.getOrNull(2)?.toIntOrNull()?.takeIf { it != 0 } ?: 1
                return IndexSpec.Slice(start, end, step)
            }
            return null
        }
        val single = inside.toIntOrNull() ?: return null
        return IndexSpec.Single(single)
    }

    private fun applyIndexSpec(elements: List<Element>, spec: IndexSpec?): List<Element> {
        if (spec == null || elements.isEmpty()) return elements
        val size = elements.size
        fun resolveIdx(raw: Int): Int = if (raw < 0) size + raw else raw

        return when (spec) {
            is IndexSpec.Single -> {
                val idx = resolveIdx(spec.index)
                if (idx in 0 until size) listOf(elements[idx]) else emptyList()
            }
            is IndexSpec.Exclude -> {
                val excluded = spec.indices.map { resolveIdx(it) }.toSet()
                elements.filterIndexed { i, _ -> i !in excluded }
            }
            is IndexSpec.Pick -> {
                spec.indices.mapNotNull { raw ->
                    val idx = resolveIdx(raw)
                    if (idx in 0 until size) elements[idx] else null
                }
            }
            is IndexSpec.Slice -> {
                val rawStart = spec.start?.let(::resolveIdx) ?: if (spec.step > 0) 0 else size - 1
                val rawEnd = spec.endInclusive?.let(::resolveIdx) ?: if (spec.step > 0) size - 1 else 0
                val result = mutableListOf<Element>()
                if (spec.step > 0) {
                    val start = rawStart.coerceIn(0, size)
                    val end = rawEnd.coerceIn(-1, size - 1)
                    var i = start
                    while (i <= end) {
                        result.add(elements[i])
                        i += spec.step
                    }
                } else {
                    val start = rawStart.coerceIn(-1, size - 1)
                    val end = rawEnd.coerceIn(0, size)
                    var i = start
                    while (i >= end) {
                        result.add(elements[i])
                        i += spec.step
                    }
                }
                result
            }
        }
    }

    private fun extractFromElements(
        elements: List<Element>,
        extractor: String?,
        target: StageTarget,
    ): Any? {
        if (elements.isEmpty()) return emptyForTarget(target)
        if (target == StageTarget.ELEMENTS && extractor == null) {
            return elements.map { RuleItem.HtmlElement(it) }
        }

        val attr = extractor?.lowercase() ?: "text"
        val values: List<String> = when (attr) {
            "text" -> elements.map { it.text() }.filter { it.isNotEmpty() }
            "owntext" -> elements.map { it.ownText() }.filter { it.isNotEmpty() }
            "textnodes" -> elements.flatMap { el ->
                el.textNodes().map { it.text().trim() }.filter { it.isNotEmpty() }
            }
            "html" -> elements.map { it.html() }.filter { it.isNotEmpty() }
            "outerhtml", "all" -> elements.map { it.outerHtml() }.filter { it.isNotEmpty() }
            "tagname" -> elements.map { it.tagName() }
            else -> elements.map { el -> el.attr(extractor ?: attr) }.filter { it.isNotEmpty() }
        }

        return when (target) {
            StageTarget.LIST -> values
            StageTarget.STRING -> values.joinToString("\n")
            StageTarget.ELEMENTS -> values.map { RuleItem.TextValue(it) }
        }
    }

    private fun toJsoupElements(content: Any?): List<Element> = when (content) {
        null -> emptyList()
        is Element -> listOf(content)
        is BridgeElement -> (BridgeNodeRegistry.unwrap(content) as? Element)?.let(::listOf)
            ?: listOf(Jsoup.parseBodyFragment(content.outerHtml()).body())
        is RuleItem.HtmlElement -> listOf(content.element)
        is List<*> -> content.flatMap(::toJsoupElements)
        is String -> if (content.isBlank()) emptyList() else listOf(Jsoup.parse(content))
        else -> {
            val text = stringifyResult(content)
            if (text.isBlank()) emptyList() else listOf(Jsoup.parse(text))
        }
    }

    private fun toRuleItems(value: Any?): List<RuleItem> = when (value) {
        null -> emptyList()
        is List<*> -> value.flatMap(::toRuleItems)
        is RuleItem -> listOf(value)
        is Element -> listOf(RuleItem.HtmlElement(value))
        is BridgeElement -> when (val raw = BridgeNodeRegistry.unwrap(value)) {
            is Element -> listOf(RuleItem.HtmlElement(raw))
            else -> listOf(RuleItem.TextValue(value.text()))
        }
        is Map<*, *> -> listOf(RuleItem.JsonValue(value))
        is String -> if (value.isEmpty()) emptyList() else listOf(RuleItem.TextValue(value))
        else -> listOf(RuleItem.TextValue(value.toString()))
    }

    private fun asStringList(value: Any?): List<String> = when (value) {
        null -> emptyList()
        is List<*> -> value.map { stringifyResult(it).trim() }.filter { it.isNotEmpty() }
        else -> {
            val text = stringifyResult(value).trim()
            if (text.isEmpty()) emptyList() else text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        }
    }

    private fun stringifyResult(value: Any?): String = when (value) {
        null -> ""
        is String -> value
        is RuleItem -> value.asText()
        is BridgeElement -> value.text()
        is Element -> value.text()
        is List<*> -> value.map { stringifyResult(it) }.filter { it.isNotEmpty() }.joinToString("\n")
        else -> stringifyJsonValue(value)
    }

    private fun emptyForTarget(target: StageTarget): Any = when (target) {
        StageTarget.STRING -> ""
        StageTarget.LIST -> emptyList<String>()
        StageTarget.ELEMENTS -> emptyList<RuleItem>()
    }

    private fun <T> interleave(lists: List<List<T>>): List<T> {
        val maxSize = lists.maxOfOrNull { it.size } ?: return emptyList()
        val result = ArrayList<T>()
        for (i in 0 until maxSize) {
            for (list in lists) {
                if (i < list.size) result.add(list[i])
            }
        }
        return result
    }

    private fun splitTopLevelAt(input: String): List<String> {
        val result = mutableListOf<String>()
        var start = 0
        var idx = 0
        var inSingle = false
        var inDouble = false
        var bracketDepth = 0
        var parenDepth = 0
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
                    '[' -> bracketDepth++
                    ']' -> if (bracketDepth > 0) bracketDepth--
                    '(' -> parenDepth++
                    ')' -> if (parenDepth > 0) parenDepth--
                    '{' -> braceDepth++
                    '}' -> if (braceDepth > 0) braceDepth--
                    '@' -> if (bracketDepth == 0 && parenDepth == 0 && braceDepth == 0) {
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

    private fun findLastTopLevelAt(input: String): Int {
        var last = -1
        var idx = 0
        var inSingle = false
        var inDouble = false
        var bracketDepth = 0
        var parenDepth = 0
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
                    '[' -> bracketDepth++
                    ']' -> if (bracketDepth > 0) bracketDepth--
                    '(' -> parenDepth++
                    ')' -> if (parenDepth > 0) parenDepth--
                    '{' -> braceDepth++
                    '}' -> if (braceDepth > 0) braceDepth--
                    '@' -> if (bracketDepth == 0 && parenDepth == 0 && braceDepth == 0) last = idx
                }
            }
            idx++
        }
        return last
    }

    companion object {
        const val MAX_JS_TEMPLATE_DEPTH: Int = 4
        const val MAX_JS_TEMPLATES: Int = 64
        const val MAX_EXPANDED_JS_SCRIPT_LENGTH: Int = 262_144
        const val DEFAULT_JS_TEMPLATE_TIMEOUT_MS: Long = 2_000L

        private val jsTemplateDepth: ThreadLocal<Int> = ThreadLocal.withInitial { 0 }

        private val JSON_PATH_CONFIG: Configuration = Configuration.defaultConfiguration()
            .addOptions(Option.SUPPRESS_EXCEPTIONS)

        private val ATTR_NAME_REGEX = Regex("""^[A-Za-z][A-Za-z0-9_-]*$""")
        private val JSON_BARE_KEY_REGEX = Regex("""^[A-Za-z_][A-Za-z0-9_]*(?:\.[A-Za-z_][A-Za-z0-9_]*)*$""")
        private val PURE_NODE_EXTRACTORS = setOf(
            "text", "owntext", "textnodes", "html", "outerhtml", "all", "tagname",
        )
        private val STANDALONE_EXTRACTORS = setOf(
            "text", "owntext", "textnodes", "html", "outerhtml", "all",
            "tagname", "href", "src", "data-src", "data-original", "title", "alt", "content", "value", "onclick",
        )
        private val EXCLUDE_LIST_REGEX = Regex("""^-?\d+(?:[:,]-?\d+)*$""")
        private val TRAILING_DOT_INDEX_REGEX = Regex("""\.(-?\d+)$""")
        private val REGEX_GROUP_REF = Regex("""\$(\d+)""")
        private val GET_DIRECTIVE_REGEX = Regex("""@get:\{([^}]+)\}""", RegexOption.IGNORE_CASE)
        private val JSON_BRACE_TEMPLATE_REGEX = Regex("""\{(\$\.[^}]+|\$\[[^}]+)\}""")
        private val RELATIVE_SELF_ATTR_REGEX = Regex("""^\.?/@([A-Za-z][A-Za-z0-9_-]*)$""")

        fun stringifyJsonValue(value: Any?): String = when (value) {
            null, JsonNull -> ""
            is String -> value
            is JsonPrimitive -> value.content
            is JsonObject, is JsonArray -> value.toString()
            is Map<*, *>, is List<*> -> toJsonString(value)
            is Number, is Boolean -> value.toString()
            else -> value.toString()
        }

        private fun toJsonString(value: Any?): String =
            Json.encodeToString(JsonElement.serializer(), toJsonElement(value))

        private fun toJsonElement(value: Any?): JsonElement = when (value) {
            null -> JsonNull
            is JsonElement -> value
            is String -> JsonPrimitive(value)
            is Number -> JsonPrimitive(value)
            is Boolean -> JsonPrimitive(value)
            is Map<*, *> -> JsonObject(value.entries.associate { (k, v) -> k.toString() to toJsonElement(v) })
            is List<*> -> JsonArray(value.map(::toJsonElement))
            else -> JsonPrimitive(value.toString())
        }

        fun buildExecutionContext(
            java: com.onlinereader.source.bridge.JavaBridge,
            source: com.onlinereader.source.bridge.SourceBridge,
            cookie: com.onlinereader.source.bridge.CookieBridge,
            cache: com.onlinereader.source.bridge.CacheBridge,
            vars: Map<String, Any?>,
        ): SourceExecutionContext = SourceExecutionContext(
            java = java,
            source = source,
            cookie = cookie,
            cache = cache,
            variables = vars,
        )
    }
}
