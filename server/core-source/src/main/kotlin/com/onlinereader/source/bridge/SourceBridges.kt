package com.onlinereader.source.bridge

import com.github.benmanes.caffeine.cache.Caffeine
import com.jayway.jsonpath.JsonPath
import com.onlinereader.source.rhino.RhinoExecutionState
import com.onlinereader.source.rhino.SandboxAbortError
import com.onlinereader.source.rule.InterruptibleCharSequence
import com.onlinereader.source.rule.ParsedRule
import com.onlinereader.source.rule.RegexTimeoutException
import com.onlinereader.source.rule.RuleParser
import com.onlinereader.source.url.UrlTemplateBuilder
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.select.Elements
import java.net.URI
import java.time.Duration
import java.util.WeakHashMap
import java.util.concurrent.TimeUnit
import java.util.regex.Matcher
import java.util.regex.Pattern

/**
 * Safe HTTP response wrapper exposed to Rhino scripts from `java.connect` / `java.get` / `java.post`.
 * Lives inside `com.onlinereader.source.bridge` so SandboxClassShutter allows script calls.
 */
class BridgeHttpResponse(
    val finalUrl: String,
    val statusCode: Int,
    private val bodyText: String,
    private val headerMap: Map<String, List<String>> = emptyMap(),
) {
    fun url(): String = finalUrl
    fun code(): Int = statusCode
    fun body(): String = bodyText
    fun raw(): String = bodyText
    fun headers(): Map<String, List<String>> = LinkedHashMap(headerMap)
    fun header(name: String): String? =
        headerMap.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()
    override fun toString(): String = bodyText
}

/**
 * Safe read-only URL wrapper exposed to Rhino scripts from `java.toURL(...)`.
 * Never exposes `java.net.URL.openStream()` / socket access.
 */
class BridgeUrl(val fullUrl: String) {
    private val parsed: URI? = runCatching { URI(fullUrl) }.getOrNull()

    fun getProtocol(): String = parsed?.scheme.orEmpty()
    fun getHost(): String = parsed?.host.orEmpty()
    fun getPort(): Int = parsed?.port ?: -1
    fun getPath(): String = parsed?.rawPath.orEmpty()
    fun getQuery(): String? = parsed?.rawQuery
    fun getRef(): String? = parsed?.rawFragment
    fun getFile(): String {
        val p = getPath()
        val q = getQuery()
        return if (q.isNullOrEmpty()) p else "$p?$q"
    }
    fun toExternalForm(): String = fullUrl
    override fun toString(): String = fullUrl
}

/**
 * Non-allowlisted constructor token preventing untrusted Rhino scripts from directly
 * instantiating [BridgeElement] wrappers.
 */
internal object BridgeNodeToken

/**
 * Non-allowlisted identity registry holding raw Jsoup nodes off [BridgeElement]'s JVM
 * surface so no `getRawNode*` getter is ever exposed to Rhino reflection (L-2).
 */
internal object BridgeNodeRegistry {
    private val lock = Any()
    private val nodes = WeakHashMap<BridgeElement, Any>()

    fun create(rawNode: Any?): BridgeElement {
        val wrapper = BridgeElement(rawNode, BridgeNodeToken)
        if (rawNode != null) {
            synchronized(lock) {
                nodes[wrapper] = rawNode
            }
        }
        return wrapper
    }

    fun unwrap(element: BridgeElement): Any? = synchronized(lock) {
        nodes[element]
    }

    /**
     * Parses untrusted HTML into a sandboxed [BridgeElement] without exposing real
     * `org.jsoup.Jsoup` to Rhino or performing any network/file I/O.
     */
    fun parseHtml(html: String, baseUri: String, maxHtmlLength: Int): BridgeElement {
        require(html.length <= maxHtmlLength) {
            "Jsoup.parse HTML input exceeds maximum length ($maxHtmlLength)"
        }
        require(baseUri.length <= MAX_BASE_URI_LENGTH) {
            "Jsoup.parse baseUri exceeds maximum length ($MAX_BASE_URI_LENGTH)"
        }
        val doc = Jsoup.parse(html, baseUri)
        return create(doc)
    }

    private const val MAX_BASE_URI_LENGTH = 8_192
}

/**
 * Safe DOM element wrapper exposed to Rhino scripts from `java.getElements(...)`.
 * Prevents untrusted scripts from accessing arbitrary Jsoup internals directly.
 */
class BridgeElement internal constructor(
    private val rawNode: Any?,
    @Suppress("UNUSED_PARAMETER") token: BridgeNodeToken,
) {
    private val element: Element? = rawNode as? Element

    fun text(): String = when {
        element != null -> element.text()
        rawNode == null -> ""
        else -> rawNode.toString()
    }

    fun ownText(): String = element?.ownText() ?: text()

    fun html(): String = element?.html() ?: text()

    fun outerHtml(): String = element?.outerHtml() ?: text()

    fun attr(name: String): String = when {
        element == null -> ""
        name.equals("text", ignoreCase = true) -> element.text()
        name.equals("ownText", ignoreCase = true) -> element.ownText()
        name.equals("html", ignoreCase = true) -> element.html()
        name.equals("outerHtml", ignoreCase = true) || name.equals("all", ignoreCase = true) -> element.outerHtml()
        else -> element.attr(name)
    }

    fun hasAttr(name: String): Boolean = when {
        element == null -> false
        else -> element.hasAttr(name)
    }

    fun tagName(): String = element?.tagName().orEmpty()

    fun select(cssQuery: String): ArrayList<BridgeElement> {
        val el = element ?: return ArrayList()
        return el.select(cssQuery).mapTo(ArrayList()) { BridgeNodeRegistry.create(it) }
    }

    fun selectFirst(cssQuery: String): BridgeElement? =
        element?.selectFirst(cssQuery)?.let { BridgeNodeRegistry.create(it) }

    fun children(): ArrayList<BridgeElement> {
        val el = element ?: return ArrayList()
        return el.children().mapTo(ArrayList()) { BridgeNodeRegistry.create(it) }
    }

    fun parent(): BridgeElement? = element?.parent()?.let { BridgeNodeRegistry.create(it) }

    override fun toString(): String = when {
        element != null -> element.outerHtml()
        rawNode is Elements -> rawNode.outerHtml()
        rawNode == null -> ""
        else -> rawNode.toString()
    }
}

/**
 * Safe book object exposed to Rhino scripts as `book`, storing variables strictly per-user.
 */
class BridgeBook(
    var name: String = "",
    var author: String = "",
    var bookUrl: String = "",
    var tocUrl: String = "",
    var origin: String = "",
    var originName: String = "",
    private val variableGetter: (String) -> String = { "" },
    private val variablePutter: (String, String) -> Unit = { _, _ -> },
) {
    fun getVariable(key: String): String = variableGetter(key)
    fun putVariable(key: String, value: Any?): String {
        val str = value?.toString().orEmpty()
        variablePutter(key, str)
        return str
    }
}

/**
 * Legado-compatible JS bridge contracts injected into sandboxed Rhino executions.
 * Concrete implementations bind per-user isolated cookies/variables and SSRF-checked HTTP calls.
 *
 * Original 6 abstract methods are preserved for backwards compatibility; rich Legado helpers
 * are provided as default methods and overridden by [DefaultJavaBridge].
 */
interface JavaBridge {
    fun ajax(url: String): String
    fun base64Encode(value: String): String
    fun base64Decode(value: String): String
    fun md5Encode(value: String): String
    fun put(key: String, value: String): String
    fun get(key: String): String

    fun connect(url: String): BridgeHttpResponse =
        BridgeHttpResponse(finalUrl = url, statusCode = 200, bodyText = ajax(url))

    fun connect(url: String, headerStr: String?): BridgeHttpResponse = connect(url)

    fun get(url: String, headers: Map<*, *>?): BridgeHttpResponse = connect(url)

    fun post(url: String, body: String?, headers: Map<*, *>?): BridgeHttpResponse =
        throw UnsupportedOperationException("POST is not implemented by this JavaBridge")

    fun head(url: String, headers: Map<*, *>?): BridgeHttpResponse =
        throw UnsupportedOperationException("HEAD is not implemented by this JavaBridge")

    fun base64Encode(value: String, flags: Int): String = base64Encode(value)
    fun base64Decode(value: String, flags: Int): String = base64Decode(value)
    fun base64Decode(value: String, charset: String): String = base64Decode(value)
    fun base64DecodeToByteArray(str: String?): ByteArray = ByteArray(0)
    fun base64DecodeToByteArray(str: String?, flags: Int): ByteArray = base64DecodeToByteArray(str)

    fun md5Encode16(value: String): String {
        val full = md5Encode(value)
        return if (full.length >= 24) full.substring(8, 24) else full
    }

    fun HMacHex(data: String, algorithm: String, key: String): String =
        throw UnsupportedOperationException("HMacHex is not implemented by this JavaBridge")

    fun HMacBase64(data: String, algorithm: String, key: String): String =
        throw UnsupportedOperationException("HMacBase64 is not implemented by this JavaBridge")

    fun randomUUID(): String = java.util.UUID.randomUUID().toString()

    fun getWebViewUA(): String = UrlTemplateBuilder.DEFAULT_USER_AGENT

    fun toast(msg: Any?): Unit = Unit
    fun longToast(msg: Any?): Unit = Unit

    fun hexEncodeToString(value: String): String =
        throw UnsupportedOperationException("hexEncodeToString is not implemented by this JavaBridge")

    fun hexDecodeToString(value: String): String =
        throw UnsupportedOperationException("hexDecodeToString is not implemented by this JavaBridge")

    fun encodeURI(str: String): String = str
    fun encodeURI(str: String, enc: String): String = encodeURI(str)
    fun decodeURI(str: String): String = str
    fun decodeURI(str: String, enc: String): String = decodeURI(str)

    fun toURL(urlStr: String): BridgeUrl = BridgeUrl(urlStr)
    fun toURL(urlStr: String, baseUrl: String?): BridgeUrl = BridgeUrl(urlStr)

    fun timeFormat(time: Long): String = time.toString()
    fun timeFormatUTC(time: Long, format: String, sh: Int): String = time.toString()

    fun setContent(content: Any?): Unit = Unit
    fun setContent(content: Any?, baseUrl: String?): Unit = setContent(content)

    fun getString(ruleStr: String): String = ""
    fun getString(ruleStr: String, isUrl: Boolean): String = getString(ruleStr)
    fun getString(ruleStr: String, mContent: Any?): String = ""
    fun getString(ruleStr: String, mContent: Any?, isUrl: Boolean): String = getString(ruleStr, mContent)

    fun getStringList(ruleStr: String): ArrayList<String> = ArrayList()
    fun getStringList(ruleStr: String, mContent: Any?): ArrayList<String> = ArrayList()
    fun getStringList(ruleStr: String, mContent: Any?, isUrl: Boolean): ArrayList<String> = getStringList(ruleStr, mContent)

    fun getElements(ruleStr: String): ArrayList<BridgeElement> = ArrayList()
    fun getElements(ruleStr: String, mContent: Any?): ArrayList<BridgeElement> = ArrayList()

    fun t2s(text: String): String = text
    fun s2t(text: String): String = text

    fun log(msg: Any?): String = msg?.toString().orEmpty()
    fun getLogs(): ArrayList<String> = ArrayList()

    fun webView(html: String?, url: String?, js: String?): String? = null
    fun webViewGetSource(html: String?, url: String?, js: String?, sourceRegex: String?): String? = null
}

interface SourceBridge {
    fun getKey(): String
    fun getBookSourceUrl(): String = getKey()
    fun getVariable(): String
    fun setVariable(variable: String?)
    fun getLoginHeader(): String?
    fun getLoginHeaderMap(): Map<String, String> = emptyMap()
    fun getHeader(): String? = null
}

interface CookieBridge {
    fun getCookie(url: String): String
    fun setCookie(url: String, cookie: String)
    fun removeCookie(url: String)
}

interface CacheBridge {
    fun get(key: String): String?
    fun put(key: String, value: String, ttlSeconds: Long = 300)
    fun delete(key: String)
}

/**
 * Delegating wrappers living inside `com.onlinereader.source.bridge` so Rhino's
 * ClassShutter sees only these safe bridge classes and never exposes arbitrary implementation types.
 */
class SafeJavaBridge(private val delegate: JavaBridge) : JavaBridge by delegate
class SafeSourceBridge(private val delegate: SourceBridge) : SourceBridge by delegate
class SafeCookieBridge(private val delegate: CookieBridge) : CookieBridge by delegate
class SafeCacheBridge(private val delegate: CacheBridge) : CacheBridge by delegate {
    fun put(key: String, value: String) = delegate.put(key, value, 300)
}

data class SourceExecutionContext(
    val java: JavaBridge? = null,
    val source: SourceBridge? = null,
    val cookie: CookieBridge? = null,
    val cache: CacheBridge? = null,
    val variables: Map<String, Any?> = emptyMap(),
)

/**
 * Pre-compiled regex / parsed rule / JSONPath metadata cache keyed by sourceHash + expression.
 * Enforces pattern length, input length, and deadline-aware [InterruptibleCharSequence] wrapping
 * for rule regex execution (H-2).
 */
class RuleCompilerCache(
    maxEntries: Long = 4_096,
    expireAfterAccess: Duration = Duration.ofMinutes(30),
    val maxPatternLength: Int = DEFAULT_MAX_PATTERN_LENGTH,
    val maxInputLength: Int = DEFAULT_MAX_INPUT_LENGTH,
    val defaultRegexTimeoutMs: Long = DEFAULT_REGEX_TIMEOUT_MS,
) {
    init {
        require(maxPatternLength >= 1) { "maxPatternLength must be >= 1" }
        require(maxInputLength >= 1) { "maxInputLength must be >= 1" }
        require(defaultRegexTimeoutMs >= 1L) { "defaultRegexTimeoutMs must be >= 1" }
    }

    private val regexCache = Caffeine.newBuilder()
        .maximumSize(maxEntries)
        .expireAfterAccess(expireAfterAccess)
        .build<String, Pattern>()

    private val parsedRuleCache = Caffeine.newBuilder()
        .maximumSize(maxEntries)
        .expireAfterAccess(expireAfterAccess)
        .build<String, ParsedRule>()

    private val jsonPathCache = Caffeine.newBuilder()
        .maximumSize(maxEntries)
        .expireAfterAccess(expireAfterAccess)
        .build<String, JsonPath>()

    fun compileRegex(sourceHash: String, pattern: String, flags: Int = 0): Pattern {
        require(pattern.length <= maxPatternLength) {
            "Regex pattern exceeds maximum length ($maxPatternLength)"
        }
        val key = "$sourceHash:$flags:$pattern"
        return regexCache.get(key) { Pattern.compile(pattern, flags) }
    }

    /**
     * Returns a [Matcher] over an [InterruptibleCharSequence] bounded by both [timeoutMs]
     * and any enclosing Rhino execution deadline, rejecting oversized patterns or inputs.
     */
    fun matcher(
        sourceHash: String,
        pattern: String,
        input: CharSequence,
        flags: Int = 0,
        timeoutMs: Long = defaultRegexTimeoutMs,
    ): Matcher {
        require(timeoutMs >= 1L) { "timeoutMs must be >= 1" }
        require(input.length <= maxInputLength) {
            "Regex input exceeds maximum length ($maxInputLength)"
        }
        val compiled = compileRegex(sourceHash, pattern, flags)
        val now = System.nanoTime()
        val localDeadline = now + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        val active = RhinoExecutionState.current()
        val rhinoDeadline = active?.deadlineNanos
        val effectiveDeadline = if (rhinoDeadline != null) minOf(localDeadline, rhinoDeadline) else localDeadline
        if (active != null && (now > rhinoDeadline!! || Thread.currentThread().isInterrupted)) {
            throw SandboxAbortError("Rhino script execution timed out before regex evaluation")
        }
        if (now > effectiveDeadline || Thread.currentThread().isInterrupted) {
            throw RegexTimeoutException("Regex execution exceeded deadline")
        }
        val onAbort: (() -> Throwable?)? = if (active != null) {
            {
                if (active.isDeadlineExceeded() || Thread.currentThread().isInterrupted) {
                    SandboxAbortError("Rhino script execution timed out during regex evaluation")
                } else {
                    null
                }
            }
        } else {
            null
        }
        return compiled.matcher(InterruptibleCharSequence(input, effectiveDeadline, onAbort))
    }

    fun parseRule(sourceHash: String, rawRule: String, allowReversePrefix: Boolean = false): ParsedRule {
        val key = "$sourceHash:$allowReversePrefix:$rawRule"
        return parsedRuleCache.get(key) { RuleParser.parse(rawRule, allowReversePrefix) }
    }

    fun compileJsonPath(sourceHash: String, expression: String): JsonPath {
        val key = "$sourceHash:$expression"
        return jsonPathCache.get(key) { JsonPath.compile(expression) }
    }

    fun invalidateAll() {
        regexCache.invalidateAll()
        parsedRuleCache.invalidateAll()
        jsonPathCache.invalidateAll()
    }

    companion object {
        const val DEFAULT_MAX_PATTERN_LENGTH: Int = 2_048
        const val DEFAULT_MAX_INPUT_LENGTH: Int = 4 * 1024 * 1024
        const val DEFAULT_REGEX_TIMEOUT_MS: Long = 250L
    }
}
