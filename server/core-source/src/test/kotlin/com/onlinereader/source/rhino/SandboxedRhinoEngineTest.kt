package com.onlinereader.source.rhino

import com.onlinereader.source.bridge.CacheBridge
import com.onlinereader.source.bridge.SourceExecutionContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SandboxedRhinoEngineTest {
    @Test
    fun `class shutter denies dangerous JVM classes and allows safe types and bridges`() {
        assertFalse(SandboxClassShutter.visibleToScripts("java.io.File"))
        assertFalse(SandboxClassShutter.visibleToScripts("java.lang.Runtime"))
        assertFalse(SandboxClassShutter.visibleToScripts("java.lang.ProcessBuilder"))
        assertFalse(SandboxClassShutter.visibleToScripts("java.lang.Class"))
        assertFalse(SandboxClassShutter.visibleToScripts("java.lang.reflect.Method"))
        assertFalse(SandboxClassShutter.visibleToScripts("javax.script.ScriptEngineManager"))
        assertFalse(SandboxClassShutter.visibleToScripts("java.net.Socket"))

        assertTrue(SandboxClassShutter.visibleToScripts("java.lang.String"))
        assertTrue(SandboxClassShutter.visibleToScripts("com.onlinereader.source.bridge.JavaBridge"))
    }

    @Test
    fun `evaluates pure JS and allowed bridge calls`() {
        val store = mutableMapOf<String, String>()
        val cacheBridge = object : CacheBridge {
            override fun get(key: String): String? = store[key]
            override fun put(key: String, value: String, ttlSeconds: Long) {
                store[key] = value
            }

            override fun delete(key: String) {
                store.remove(key)
            }
        }

        SandboxedRhinoEngine().use { engine ->
            val result = engine.evaluate(
                script = """
                    cache.put("k1", "chapter-" + (20 + 22));
                    cache.get("k1");
                """.trimIndent(),
                context = SourceExecutionContext(cache = cacheBridge),
            )
            assertEquals("chapter-42", result)
        }
    }

    @Test
    fun `blocks dangerous JVM access via Packages and reflection`() {
        val dangerousScripts = listOf(
            "new java.io.File('/etc/passwd').exists()",
            "java.lang.Runtime.getRuntime().exec('whoami')",
            "new java.lang.ProcessBuilder('echo', 'pwn').start()",
            "Packages.java.lang.Class.forName('java.lang.Runtime')",
            "new javax.script.ScriptEngineManager()",
            "''.getClass().forName('java.lang.Runtime')",
        )

        SandboxedRhinoEngine().use { engine ->
            for (script in dangerousScripts) {
                assertFailsWith<RhinoExecutionException>("Expected script to be blocked: $script") {
                    engine.evaluate(script)
                }
            }
        }
    }

    @Test
    fun `aborts infinite loops even when wrapped in try catch`() {
        SandboxedRhinoEngine(defaultTimeoutMs = 300L, maxInstructions = 50_000L).use { engine ->
            assertFailsWith<RhinoTimeoutException> {
                engine.evaluate(
                    """
                    try {
                        while (true) {}
                    } catch (e) {
                        while (true) {}
                    }
                    """.trimIndent(),
                    timeoutMs = 300L,
                )
            }
        }
    }
}
