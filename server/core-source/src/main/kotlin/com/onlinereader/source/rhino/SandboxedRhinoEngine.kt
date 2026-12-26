package com.onlinereader.source.rhino

import com.github.benmanes.caffeine.cache.Caffeine
import com.onlinereader.source.bridge.SafeCacheBridge
import com.onlinereader.source.bridge.SafeCookieBridge
import com.onlinereader.source.bridge.SafeJavaBridge
import com.onlinereader.source.bridge.SafeSourceBridge
import com.onlinereader.source.bridge.SourceExecutionContext
import org.mozilla.javascript.Context
import org.mozilla.javascript.ContextFactory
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
import java.util.concurrent.atomic.AtomicLong

class RhinoExecutionException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

class RhinoTimeoutException(message: String) : RuntimeException(message)

/**
 * Thrown from observeInstructionCount as an Error so untrusted JS try/catch blocks cannot swallow it.
 */
private class SandboxAbortError(message: String) : Error(message)

private class SandboxContext(
    factory: ContextFactory,
    val deadlineNanos: Long,
    val maxInstructions: Long,
) : Context(factory) {
    var observedInstructions: Long = 0L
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
        if (scx.observedInstructions > scx.maxInstructions) {
            throw SandboxAbortError("Rhino instruction budget exceeded (${scx.maxInstructions})")
        }
        if (System.nanoTime() > scx.deadlineNanos) {
            throw SandboxAbortError("Rhino script execution timed out after ${timeoutMs}ms")
        }
    }

    override fun hasFeature(cx: Context, featureIndex: Int): Boolean = when (featureIndex) {
        Context.FEATURE_ENABLE_JAVA_MAP_ACCESS -> true
        else -> super.hasFeature(cx, featureIndex)
    }
}

class SandboxedRhinoEngine(
    private val defaultTimeoutMs: Long = 2_000L,
    private val maxInstructions: Long = 500_000L,
    workerThreads: Int = 4,
    maxCompiledScripts: Long = 2_048L,
    private val maxScriptLength: Int = 262_144,
) : Closeable {

    private val executor = Executors.newFixedThreadPool(workerThreads.coerceAtLeast(1)) { runnable ->
        Thread(runnable, "rhino-sandbox-worker").apply { isDaemon = true }
    }

    private val compiledScriptCache = Caffeine.newBuilder()
        .maximumSize(maxCompiledScripts)
        .expireAfterAccess(Duration.ofMinutes(30))
        .build<String, Script>()

    private val executionCounter = AtomicLong(0L)
    private val compileCounter = AtomicLong(0L)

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
        if (script.length > maxScriptLength) {
            throw RhinoExecutionException("Rhino script exceeds maximum length ($maxScriptLength)")
        }
        if (jsLib != null && jsLib.length > maxScriptLength) {
            throw RhinoExecutionException("Book source jsLib exceeds maximum length ($maxScriptLength)")
        }
        executionCounter.incrementAndGet()

        val scriptKey = scriptCacheKey(sourceHash, script)
        val libKey = jsLib?.takeIf { it.isNotBlank() }?.let { scriptCacheKey("$sourceHash:lib", it) }

        val future = executor.submit(
            Callable<Any?> {
                val factory = SandboxContextFactory(timeoutMs = timeoutMs, maxInstructions = maxInstructions)
                val cx = factory.enterContext()
                try {
                    val scope = cx.initSafeStandardObjects()

                    context.java?.let { ScriptableObject.putProperty(scope, "java", Context.javaToJS(SafeJavaBridge(it), scope)) }
                    context.source?.let { ScriptableObject.putProperty(scope, "source", Context.javaToJS(SafeSourceBridge(it), scope)) }
                    context.cookie?.let { ScriptableObject.putProperty(scope, "cookie", Context.javaToJS(SafeCookieBridge(it), scope)) }
                    context.cache?.let { ScriptableObject.putProperty(scope, "cache", Context.javaToJS(SafeCacheBridge(it), scope)) }
                    context.variables.forEach { (k, v) ->
                        ScriptableObject.putProperty(scope, k, Context.javaToJS(v, scope))
                    }

                    if (libKey != null && !jsLib.isNullOrBlank()) {
                        val compiledLib = getOrCompile(cx, libKey, jsLib, "$sourceName#jsLib")
                        compiledLib.exec(cx, scope, scope)
                    }

                    val compiled = getOrCompile(cx, scriptKey, script, sourceName)
                    val raw = compiled.exec(cx, scope, scope)
                    normalizeJsResult(raw)
                } catch (abort: SandboxAbortError) {
                    throw RhinoTimeoutException(abort.message ?: "Rhino execution aborted")
                } catch (e: RhinoTimeoutException) {
                    throw e
                } catch (e: Throwable) {
                    throw RhinoExecutionException("Rhino evaluation failed: ${e.message}", e)
                } finally {
                    Context.exit()
                }
            },
        )

        return try {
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

    private companion object {
        const val HEX_DIGITS = "0123456789abcdef"
    }
}
