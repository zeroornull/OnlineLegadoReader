package com.onlinereader.source.rhino

import com.github.benmanes.caffeine.cache.Caffeine
import com.onlinereader.source.bridge.BridgeNodeRegistry
import com.onlinereader.source.bridge.SafeCacheBridge
import com.onlinereader.source.bridge.SafeCookieBridge
import com.onlinereader.source.bridge.SafeJavaBridge
import com.onlinereader.source.bridge.SafeSourceBridge
import com.onlinereader.source.bridge.SourceExecutionContext
import com.onlinereader.source.rule.RegexTimeoutException
import org.mozilla.javascript.BaseFunction
import org.mozilla.javascript.Context
import org.mozilla.javascript.ContextFactory
import org.mozilla.javascript.Function
import org.mozilla.javascript.Script
import org.mozilla.javascript.Scriptable
import org.mozilla.javascript.ScriptableObject
import org.mozilla.javascript.Wrapper
import java.io.Closeable
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class RhinoExecutionException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

class RhinoTimeoutException(message: String) : RuntimeException(message)

/**
 * Thrown from observeInstructionCount and deadline guards as an Error so untrusted JS
 * try/catch blocks cannot swallow timeouts or instruction-budget aborts.
 */
internal class SandboxAbortError(message: String) : Error(message)

internal class SandboxContext(
    factory: ContextFactory,
    var deadlineNanos: Long,
    val maxInstructions: Long,
) : Context(factory) {
    var observedInstructions: Long = 0L
}

/**
 * Tracks the active Rhino execution state on the current worker thread so:
 * - Nested evaluations run inline instead of re-submitting to the bounded executor pool (H-3).
 * - Remaining deadline, instruction budget, nesting depth, and HTTP call budget are shared (H-2/H-3/H-4).
 */
internal object RhinoExecutionState {
    class ActiveExecution(
        val engine: SandboxedRhinoEngine,
        val cx: SandboxContext,
        val deadlineNanos: Long,
        val maxInstructions: Long,
        val nestingDepth: Int,
        val maxNestingDepth: Int,
        val httpCallsUsed: AtomicInteger,
        val maxHttpCalls: Int,
    ) {
        fun isDeadlineExceeded(): Boolean = System.nanoTime() > deadlineNanos
    }

    private val currentExecution = ThreadLocal<ActiveExecution?>()

    fun current(): ActiveExecution? = currentExecution.get()

    fun set(execution: ActiveExecution?) {
        if (execution == null) {
            currentExecution.remove()
        } else {
            currentExecution.set(execution)
        }
    }

    fun currentDeadlineNanos(): Long? = currentExecution.get()?.deadlineNanos
}

private class SandboxContextFactory(
    private val timeoutMs: Long,
    private val maxInstructions: Long,
    private val instructionStep: Int = 5_000,
) : ContextFactory() {

    override fun makeContext(): Context {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        return SandboxContext(this, deadline, maxInstructions).apply {
            isInterpretedMode = true
            languageVersion = Context.VERSION_ES6
            maximumInterpreterStackDepth = 128
            instructionObserverThreshold = instructionStep
            wrapFactory.isJavaPrimitiveWrap = false
            setClassShutter(SandboxClassShutter)
        }
    }

    override fun observeInstructionCount(cx: Context, instructionCount: Int) {
        val scx = cx as? SandboxContext ?: return
        scx.observedInstructions += instructionCount
        if (Thread.currentThread().isInterrupted) {
            throw SandboxAbortError("Rhino script execution interrupted")
        }
        if (scx.observedInstructions > scx.maxInstructions) {
            throw SandboxAbortError("Rhino instruction budget exceeded (${scx.maxInstructions})")
        }
        if (System.nanoTime() > scx.deadlineNanos) {
            throw SandboxAbortError("Rhino script execution timed out")
        }
    }

    override fun hasFeature(cx: Context, featureIndex: Int): Boolean = when (featureIndex) {
        Context.FEATURE_ENABLE_JAVA_MAP_ACCESS -> true
        else -> super.hasFeature(cx, featureIndex)
    }
}

/**
 * Executes untrusted Legado book-source JS inside a constrained Rhino worker pool.
 *
 * Nested evaluations triggered from inside an active worker thread execute inline against
 * the current [SandboxContext], sharing the remaining deadline, instruction budget, and
 * per-script HTTP call counter while enforcing [maxNestingDepth].
 *
 * Note on JS `RegExp`: Rhino's built-in `NativeRegExp` runs its own backtracking NFA in Java
 * without invoking `observeInstructionCount` or checking interrupts; caller-side `future.get`
 * bounds caller wait time, while direct `java.util.regex.Pattern`/`Matcher` access is blocked.
 */
class SandboxedRhinoEngine(
    private val defaultTimeoutMs: Long = 2_000L,
    private val maxInstructions: Long = 500_000L,
    workerThreads: Int = 4,
    maxCompiledScripts: Long = 2_048L,
    private val maxScriptLength: Int = 262_144,
    val maxNestingDepth: Int = DEFAULT_MAX_NESTING_DEPTH,
    val maxHttpCallsPerScript: Int = DEFAULT_MAX_HTTP_CALLS,
) : Closeable {

    init {
        require(defaultTimeoutMs >= 1L) { "defaultTimeoutMs must be >= 1" }
        require(maxInstructions >= 1L) { "maxInstructions must be >= 1" }
        require(maxScriptLength >= 1) { "maxScriptLength must be >= 1" }
        require(maxNestingDepth >= 0) { "maxNestingDepth must be >= 0" }
        require(maxHttpCallsPerScript >= 0) { "maxHttpCallsPerScript must be >= 0" }
    }

    private val executor = Executors.newFixedThreadPool(workerThreads.coerceAtLeast(1)) { runnable ->
        Thread(runnable, "rhino-sandbox-worker").apply { isDaemon = true }
    }

    private val compiledScriptCache = Caffeine.newBuilder()
        .maximumSize(maxCompiledScripts)
        .expireAfterAccess(Duration.ofMinutes(30))
        .build<String, Script>()

    private val executionCounter = AtomicLong(0L)
    private val compileCounter = AtomicLong(0L)

    @Volatile
    private var compiledJsoupShimFactory: Script? = null

    val executionCount: Long
        get() = executionCounter.get()

    val compileCount: Long
        get() = compileCounter.get()

    val compiledScriptCacheSize: Long
        get() = compiledScriptCache.estimatedSize()

    fun evaluate(
        script: String,
        context: SourceExecutionContext = SourceExecutionContext(),
        timeoutMs: Long = defaultTimeoutMs,
        sourceName: String = "book-source.js",
        sourceHash: String = "default",
        jsLib: String? = null,
    ): Any? {
        require(timeoutMs >= 1L) { "timeoutMs must be >= 1" }
        if (script.length > maxScriptLength) {
            throw RhinoExecutionException("Rhino script exceeds maximum length ($maxScriptLength)")
        }
        if (jsLib != null && jsLib.length > maxScriptLength) {
            throw RhinoExecutionException("Book source jsLib exceeds maximum length ($maxScriptLength)")
        }
        executionCounter.incrementAndGet()

        val scriptKey = scriptCacheKey(sourceHash, script)
        val libKey = jsLib?.takeIf { it.isNotBlank() }?.let { scriptCacheKey("$sourceHash:lib", it) }

        val active = RhinoExecutionState.current()
        if (active != null && active.engine === this) {
            return evaluateInline(
                parent = active,
                script = script,
                context = context,
                timeoutMs = timeoutMs,
                sourceName = sourceName,
                scriptKey = scriptKey,
                jsLib = jsLib,
                libKey = libKey,
            )
        }

        val future = executor.submit(
            Callable<Any?> {
                executeWithNewContext(timeoutMs) {
                    val cx = RhinoExecutionState.current()!!.cx
                    executeInContext(cx, script, context, sourceName, scriptKey, jsLib, libKey)
                }
            },
        )

        return awaitFuture(future, timeoutMs)
    }

    /**
     * Runs [block] inside a single active Rhino budget (deadline, instruction counter,
     * HTTP call counter, and nesting depth) so Legado `{{...}}` interpolation followed by
     * outer `@js:` execution shares one bounded worker context instead of stacking timeouts.
     */
    internal fun <T> runWithSharedBudget(
        timeoutMs: Long = defaultTimeoutMs,
        block: () -> T,
    ): T {
        require(timeoutMs >= 1L) { "timeoutMs must be >= 1" }
        val active = RhinoExecutionState.current()
        if (active != null && active.engine === this) {
            return block()
        }
        val future = executor.submit(
            Callable<T> {
                executeWithNewContext(timeoutMs, block)
            },
        )
        return awaitFuture(future, timeoutMs)
    }

    private fun <T> executeWithNewContext(timeoutMs: Long, block: () -> T): T {
        val factory = SandboxContextFactory(timeoutMs = timeoutMs, maxInstructions = maxInstructions)
        val cx = factory.enterContext() as SandboxContext
        val rootState = RhinoExecutionState.ActiveExecution(
            engine = this,
            cx = cx,
            deadlineNanos = cx.deadlineNanos,
            maxInstructions = maxInstructions,
            nestingDepth = 0,
            maxNestingDepth = maxNestingDepth,
            httpCallsUsed = AtomicInteger(0),
            maxHttpCalls = maxHttpCallsPerScript,
        )
        RhinoExecutionState.set(rootState)
        return try {
            block()
        } catch (abort: SandboxAbortError) {
            throw RhinoTimeoutException(abort.message ?: "Rhino execution aborted")
        } catch (e: RegexTimeoutException) {
            throw RhinoTimeoutException(e.message ?: "Regex execution timed out")
        } catch (e: RhinoTimeoutException) {
            throw e
        } catch (e: RhinoExecutionException) {
            throw e
        } catch (e: Throwable) {
            throw RhinoExecutionException("Rhino evaluation failed: ${e.message}", e)
        } finally {
            RhinoExecutionState.set(null)
            Context.exit()
        }
    }

    private fun <T> awaitFuture(future: java.util.concurrent.Future<T>, timeoutMs: Long): T =
        try {
            future.get(timeoutMs + 500L, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            future.cancel(true)
            throw RhinoTimeoutException("Rhino worker timed out after ${timeoutMs}ms")
        } catch (e: ExecutionException) {
            when (val cause = e.cause) {
                is RhinoTimeoutException -> throw cause
                is RhinoExecutionException -> throw cause
                else -> throw RhinoExecutionException("Rhino worker failed", cause)
            }
        }

    private fun evaluateInline(
        parent: RhinoExecutionState.ActiveExecution,
        script: String,
        context: SourceExecutionContext,
        timeoutMs: Long,
        sourceName: String,
        scriptKey: String,
        jsLib: String?,
        libKey: String?,
    ): Any? {
        val nextDepth = parent.nestingDepth + 1
        if (nextDepth > parent.maxNestingDepth) {
            throw RhinoExecutionException("Maximum nested Rhino evaluation depth (${parent.maxNestingDepth}) exceeded")
        }
        val cx = parent.cx
        if (Thread.currentThread().isInterrupted) {
            throw SandboxAbortError("Rhino script execution interrupted")
        }
        if (cx.observedInstructions > cx.maxInstructions) {
            throw SandboxAbortError("Rhino instruction budget exceeded (${cx.maxInstructions})")
        }
        val requestedDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        val effectiveDeadline = minOf(parent.deadlineNanos, requestedDeadline)
        if (System.nanoTime() > effectiveDeadline) {
            throw SandboxAbortError("Rhino script execution timed out")
        }

        val previousDeadline = cx.deadlineNanos
        val childState = RhinoExecutionState.ActiveExecution(
            engine = this,
            cx = cx,
            deadlineNanos = effectiveDeadline,
            maxInstructions = parent.maxInstructions,
            nestingDepth = nextDepth,
            maxNestingDepth = parent.maxNestingDepth,
            httpCallsUsed = parent.httpCallsUsed,
            maxHttpCalls = parent.maxHttpCalls,
        )
        cx.deadlineNanos = effectiveDeadline
        RhinoExecutionState.set(childState)
        return try {
            executeInContext(cx, script, context, sourceName, scriptKey, jsLib, libKey)
        } catch (abort: SandboxAbortError) {
            // Propagate uncatchably to the outermost evaluate() call.
            throw abort
        } catch (e: RegexTimeoutException) {
            if (System.nanoTime() > parent.deadlineNanos || Thread.currentThread().isInterrupted) {
                throw SandboxAbortError(e.message ?: "Rhino script execution timed out during regex")
            }
            throw RhinoTimeoutException(e.message ?: "Regex execution timed out")
        } catch (e: RhinoTimeoutException) {
            throw e
        } catch (e: RhinoExecutionException) {
            throw e
        } catch (e: Throwable) {
            throw RhinoExecutionException("Nested Rhino evaluation failed: ${e.message}", e)
        } finally {
            cx.deadlineNanos = previousDeadline
            RhinoExecutionState.set(parent)
        }
    }

    private fun executeInContext(
        cx: SandboxContext,
        script: String,
        context: SourceExecutionContext,
        sourceName: String,
        scriptKey: String,
        jsLib: String?,
        libKey: String?,
    ): Any? {
        val scope = cx.initSafeStandardObjects()

        context.java?.let { ScriptableObject.putProperty(scope, "java", Context.javaToJS(SafeJavaBridge(it), scope)) }
        context.source?.let { ScriptableObject.putProperty(scope, "source", Context.javaToJS(SafeSourceBridge(it), scope)) }
        context.cookie?.let { ScriptableObject.putProperty(scope, "cookie", Context.javaToJS(SafeCookieBridge(it), scope)) }
        context.cache?.let { ScriptableObject.putProperty(scope, "cache", Context.javaToJS(SafeCacheBridge(it), scope)) }
        context.variables.forEach { (k, v) ->
            ScriptableObject.putProperty(scope, k, Context.javaToJS(v, scope))
        }

        if (needsJsoupShim(script, jsLib)) {
            installJsoupShim(cx, scope)
        }

        if (libKey != null && !jsLib.isNullOrBlank()) {
            val compiledLib = getOrCompile(cx, libKey, jsLib, "$sourceName#jsLib")
            compiledLib.exec(cx, scope, scope)
        }

        val compiled = getOrCompile(cx, scriptKey, script, sourceName)
        val raw = compiled.exec(cx, scope, scope)
        return normalizeJsResult(raw)
    }

    private fun needsJsoupShim(script: String, jsLib: String?): Boolean =
        script.contains("Jsoup") || (jsLib != null && jsLib.contains("Jsoup"))

    private fun installJsoupShim(cx: SandboxContext, scope: Scriptable) {
        val factoryScript = compiledJsoupShimFactory ?: synchronized(this) {
            compiledJsoupShimFactory ?: cx.compileString(JSOUP_SHIM_FACTORY_JS, "sandbox-jsoup-shim.js", 1, null)
                .also { compiledJsoupShimFactory = it }
        }
        val factoryFn = factoryScript.exec(cx, scope, scope) as Function
        val parseHtmlFn = object : BaseFunction() {
            override fun call(
                callCx: Context,
                callScope: Scriptable,
                thisObj: Scriptable?,
                args: Array<out Any?>,
            ): Any {
                if (Thread.currentThread().isInterrupted || System.nanoTime() > cx.deadlineNanos) {
                    throw SandboxAbortError("Rhino script execution timed out before Jsoup.parse")
                }
                val html = args.getOrNull(0)?.let { Context.toString(it) }.orEmpty()
                val baseUri = args.getOrNull(1)?.let { Context.toString(it) }.orEmpty()
                val parsed = try {
                    BridgeNodeRegistry.parseHtml(html, baseUri, MAX_JSOUP_HTML_LENGTH)
                } catch (e: IllegalArgumentException) {
                    throw RhinoExecutionException(e.message ?: "Jsoup.parse rejected input", e)
                }
                return Context.javaToJS(parsed, callScope)
            }
        }
        factoryFn.call(cx, scope, scope, arrayOf(parseHtmlFn))
    }

    fun invalidateCompiledScripts() {
        compiledScriptCache.invalidateAll()
    }

    private fun getOrCompile(cx: Context, key: String, script: String, sourceName: String): Script =
        compiledScriptCache.get(key) {
            compileCounter.incrementAndGet()
            cx.compileString(script, sourceName, 1, null)
        }

    private fun normalizeJsResult(raw: Any?): Any? = when (raw) {
        null, Context.getUndefinedValue() -> null
        is Wrapper -> normalizeJsResult(raw.unwrap())
        is String -> raw
        is CharSequence -> raw.toString()
        is Boolean, is Number -> raw
        is List<*> -> raw.mapTo(ArrayList(raw.size)) { normalizeJsResult(it) }
        is Map<*, *> -> {
            val out = LinkedHashMap<String, Any?>(raw.size)
            raw.forEach { (k, v) -> out[k.toString()] = normalizeJsResult(v) }
            out
        }
        is Scriptable -> {
            val javaVal = Context.jsToJava(raw, Any::class.java)
            if (javaVal === raw) raw.toString() else normalizeJsResult(javaVal)
        }
        else -> raw
    }

    private fun scriptCacheKey(sourceHash: String, script: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(script.toByteArray(StandardCharsets.UTF_8))
        val hex = buildString(digest.size * 2) {
            for (b in digest) {
                append(HEX_DIGITS[(b.toInt() ushr 4) and 0x0F])
                append(HEX_DIGITS[b.toInt() and 0x0F])
            }
        }
        return "$sourceHash:$hex"
    }

    override fun close() {
        executor.shutdownNow()
    }

    companion object {
        const val DEFAULT_MAX_NESTING_DEPTH: Int = 4
        const val DEFAULT_MAX_HTTP_CALLS: Int = 6
        const val MAX_JSOUP_HTML_LENGTH: Int = 2 * 1024 * 1024
        private const val HEX_DIGITS = "0123456789abcdef"

        // Safe minimal org.jsoup.Jsoup.parse shim backed by BridgeElement with zero network/file I/O.
        private val JSOUP_SHIM_FACTORY_JS = """
            (function(__parseHtml) {
                var MAX_ELEMENTS = 10000;
                function wrapSingle(el) {
                    var obj = Object.create(proto);
                    obj._els = [el];
                    obj.length = 1;
                    obj[0] = obj;
                    return obj;
                }
                function wrapRaw(raw) {
                    var obj = Object.create(proto);
                    obj._els = raw;
                    obj.length = raw.length;
                    for (var i = 0; i < raw.length; i++) {
                        obj[i] = wrapSingle(raw[i]);
                    }
                    return obj;
                }
                var proto = {
                    select: function(css) {
                        var query = String(css);
                        var out = [];
                        for (var i = 0; i < this._els.length; i++) {
                            var found = this._els[i].select(query);
                            var n = found ? found.size() : 0;
                            for (var j = 0; j < n && out.length < MAX_ELEMENTS; j++) {
                                out.push(found.get(j));
                            }
                            if (out.length >= MAX_ELEMENTS) break;
                        }
                        return wrapRaw(out);
                    },
                    selectFirst: function(css) {
                        var query = String(css);
                        for (var i = 0; i < this._els.length; i++) {
                            var hit = this._els[i].selectFirst(query);
                            if (hit !== null && hit !== undefined) return wrapSingle(hit);
                        }
                        return null;
                    },
                    text: function() {
                        var parts = [];
                        for (var i = 0; i < this._els.length; i++) {
                            var t = this._els[i].text();
                            if (t) parts.push(t);
                        }
                        return parts.join(' ');
                    },
                    ownText: function() {
                        var parts = [];
                        for (var i = 0; i < this._els.length; i++) {
                            var t = this._els[i].ownText();
                            if (t) parts.push(t);
                        }
                        return parts.join(' ');
                    },
                    html: function() {
                        var parts = [];
                        for (var i = 0; i < this._els.length; i++) {
                            parts.push(this._els[i].html());
                        }
                        return parts.join('\n');
                    },
                    outerHtml: function() {
                        var parts = [];
                        for (var i = 0; i < this._els.length; i++) {
                            parts.push(this._els[i].outerHtml());
                        }
                        return parts.join('\n');
                    },
                    attr: function(name) {
                        if (this._els.length === 0) return '';
                        return this._els[0].attr(String(name));
                    },
                    hasAttr: function(name) {
                        var key = String(name);
                        for (var i = 0; i < this._els.length; i++) {
                            if (this._els[i].hasAttr(key)) return true;
                        }
                        return false;
                    },
                    tagName: function() {
                        return this._els.length > 0 ? this._els[0].tagName() : '';
                    },
                    children: function() {
                        var out = [];
                        for (var i = 0; i < this._els.length; i++) {
                            var kids = this._els[i].children();
                            var n = kids ? kids.size() : 0;
                            for (var j = 0; j < n && out.length < MAX_ELEMENTS; j++) {
                                out.push(kids.get(j));
                            }
                            if (out.length >= MAX_ELEMENTS) break;
                        }
                        return wrapRaw(out);
                    },
                    parent: function() {
                        if (this._els.length === 0) return null;
                        var p = this._els[0].parent();
                        return (p !== null && p !== undefined) ? wrapSingle(p) : null;
                    },
                    parents: function() {
                        var out = [];
                        var dedup = this._els.length > 1;
                        for (var i = 0; i < this._els.length; i++) {
                            var ps = this._els[i].parents();
                            var n = ps ? ps.size() : 0;
                            for (var j = 0; j < n && out.length < MAX_ELEMENTS; j++) {
                                var cand = ps.get(j);
                                if (dedup) {
                                    var seen = false;
                                    for (var k = 0; k < out.length; k++) {
                                        if (out[k] === cand || (out[k] && typeof out[k].sameNode === 'function' && out[k].sameNode(cand))) {
                                            seen = true;
                                            break;
                                        }
                                    }
                                    if (!seen) out.push(cand);
                                } else {
                                    out.push(cand);
                                }
                            }
                            if (out.length >= MAX_ELEMENTS) break;
                        }
                        return wrapRaw(out);
                    },
                    contains: function(target) {
                        if (target === null || target === undefined) return false;
                        var targetEl = target._els ? (target._els.length > 0 ? target._els[0] : null) : target;
                        if (targetEl === null || targetEl === undefined) return false;
                        for (var i = 0; i < this._els.length; i++) {
                            if (this._els[i] === targetEl) return true;
                            if (this._els[i] && typeof this._els[i].sameNode === 'function' && this._els[i].sameNode(targetEl)) {
                                return true;
                            }
                        }
                        return false;
                    },
                    remove: function(index) {
                        if (typeof index !== 'number' || !isFinite(index)) return null;
                        var idx = Math.floor(index);
                        if (idx !== index || idx < 0 || idx >= this._els.length) return null;
                        var removed = this._els.splice(idx, 1)[0];
                        for (var i = idx; i < this._els.length; i++) {
                            this[i] = this[i + 1];
                        }
                        delete this[this._els.length];
                        this.length = this._els.length;
                        return wrapSingle(removed);
                    },
                    size: function() {
                        return this._els.length;
                    },
                    isEmpty: function() {
                        return this._els.length === 0;
                    },
                    get: function(i) {
                        var idx = Number(i);
                        if (idx >= 0 && idx < this._els.length) return wrapSingle(this._els[idx]);
                        return null;
                    },
                    first: function() {
                        return this._els.length > 0 ? wrapSingle(this._els[0]) : null;
                    },
                    last: function() {
                        return this._els.length > 0 ? wrapSingle(this._els[this._els.length - 1]) : null;
                    },
                    toArray: function() {
                        var arr = [];
                        for (var i = 0; i < this._els.length; i++) {
                            arr.push(wrapSingle(this._els[i]));
                        }
                        return arr;
                    },
                    toString: function() {
                        return this.outerHtml();
                    }
                };
                var shim = {
                    parse: function(html, baseUri) {
                        var s = (html === null || html === undefined) ? '' : String(html);
                        var b = (baseUri === null || baseUri === undefined) ? '' : String(baseUri);
                        return wrapSingle(__parseHtml(s, b));
                    },
                    parseBodyFragment: function(html, baseUri) {
                        var s = (html === null || html === undefined) ? '' : String(html);
                        var b = (baseUri === null || baseUri === undefined) ? '' : String(baseUri);
                        return wrapSingle(__parseHtml(s, b));
                    },
                    connect: function() {
                        throw new Error('Jsoup.connect is blocked in sandbox');
                    }
                };
                this.Jsoup = shim;
                this.org = { jsoup: { Jsoup: shim } };
            });
        """.trimIndent()
    }
}
