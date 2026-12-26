package com.onlinereader.source.rhino

import com.onlinereader.source.bridge.SafeCacheBridge
import com.onlinereader.source.bridge.SafeCookieBridge
import com.onlinereader.source.bridge.SafeJavaBridge
import com.onlinereader.source.bridge.SafeSourceBridge
import com.onlinereader.source.bridge.SourceExecutionContext
import org.mozilla.javascript.Context
import org.mozilla.javascript.ContextFactory
import org.mozilla.javascript.ScriptableObject
import java.io.Closeable
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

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
) : Closeable {

    private val executor = Executors.newFixedThreadPool(workerThreads.coerceAtLeast(1)) { runnable ->
        Thread(runnable, "rhino-sandbox-worker").apply { isDaemon = true }
    }

    fun evaluate(
        script: String,
        context: SourceExecutionContext = SourceExecutionContext(),
        timeoutMs: Long = defaultTimeoutMs,
        sourceName: String = "book-source.js",
    ): Any? {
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

                    val raw = cx.evaluateString(scope, script, sourceName, 1, null)
                    when (raw) {
                        null, Context.getUndefinedValue() -> null
                        else -> Context.jsToJava(raw, Any::class.java)
                    }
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

    override fun close() {
        executor.shutdownNow()
    }
}
