package com.onlinereader.source.rhino

import com.onlinereader.source.bridge.BridgeElement
import com.onlinereader.source.bridge.BridgeSymmetricCrypto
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
        assertFalse(SandboxClassShutter.visibleToScripts("java.net.URL"))
        assertFalse(SandboxClassShutter.visibleToScripts("java.lang.ClassLoader"))
        assertFalse(SandboxClassShutter.visibleToScripts("com.onlinereader.source.bridge.RuleCompilerCache"))
        assertFalse(SandboxClassShutter.visibleToScripts("com.onlinereader.source.bridge.DefaultJavaBridge"))
        assertFalse(SandboxClassShutter.visibleToScripts("com.onlinereader.source.bridge.BridgeNodeRegistry"))
        assertFalse(SandboxClassShutter.visibleToScripts("com.onlinereader.source.bridge.BridgeNodeToken"))
        assertFalse(SandboxClassShutter.visibleToScripts("com.onlinereader.source.bridge.BridgeSymmetricCryptoEngine"))
        assertFalse(SandboxClassShutter.visibleToScripts("com.onlinereader.source.bridge.BridgeCryptoToken"))
        assertFalse(SandboxClassShutter.visibleToScripts("javax.crypto.Cipher"))
        assertFalse(SandboxClassShutter.visibleToScripts("javax.crypto.Mac"))
        assertFalse(SandboxClassShutter.visibleToScripts("javax.crypto.spec.SecretKeySpec"))
        assertFalse(SandboxClassShutter.visibleToScripts("java.util.Collections"))
        assertFalse(SandboxClassShutter.visibleToScripts("java.lang.StringBuilder"))
        assertFalse(SandboxClassShutter.visibleToScripts("java.lang.StringBuffer"))
        assertFalse(SandboxClassShutter.visibleToScripts("java.util.regex.Pattern"))
        assertFalse(SandboxClassShutter.visibleToScripts("java.util.regex.Matcher"))

        assertTrue(SandboxClassShutter.visibleToScripts("java.lang.String"))
        assertTrue(SandboxClassShutter.visibleToScripts("com.onlinereader.source.bridge.JavaBridge"))
        assertTrue(SandboxClassShutter.visibleToScripts("com.onlinereader.source.bridge.BridgeHttpResponse"))
        assertTrue(SandboxClassShutter.visibleToScripts("com.onlinereader.source.bridge.BridgeUrl"))
        assertTrue(SandboxClassShutter.visibleToScripts("com.onlinereader.source.bridge.BridgeElement"))
        assertTrue(SandboxClassShutter.visibleToScripts("com.onlinereader.source.bridge.BridgeSymmetricCrypto"))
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
            "new java.net.URL('http://127.0.0.1:8080').openStream()",
            "new Packages.com.onlinereader.source.bridge.RuleCompilerCache()",
            "java.util.Collections.nCopies(1000000000, 'x').toString()",
            "new java.lang.StringBuilder('abc').append('def')",
            "new java.lang.StringBuffer('abc')",
            "java.util.regex.Pattern.compile('(a+)+$')",
            "Packages.java.util.regex.Matcher",
            "new Packages.com.onlinereader.source.bridge.BridgeElement('raw', Packages.com.onlinereader.source.bridge.BridgeNodeToken)",
            "new Packages.com.onlinereader.source.bridge.BridgeSymmetricCrypto(Packages.com.onlinereader.source.bridge.BridgeCryptoToken)",
            "javax.crypto.Cipher.getInstance('AES/CBC/PKCS5Padding')",
            "Packages.javax.crypto.Cipher.getInstance('DES/ECB/PKCS5Padding')",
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
    fun `caches compiled scripts keyed by sourceHash and script hash and normalizes return types`() {
        SandboxedRhinoEngine().use { engine ->
            val r1 = engine.evaluate(
                script = "helper('a' + 'b')",
                sourceHash = "src-1",
                jsLib = "function helper(s) { return s + '-ok'; }",
            )
            val r2 = engine.evaluate(
                script = "helper('a' + 'b')",
                sourceHash = "src-1",
                jsLib = "function helper(s) { return s + '-ok'; }",
            )
            assertEquals("ab-ok", r1)
            assertEquals("ab-ok", r2)
            assertEquals(2L, engine.compileCount, "Expected jsLib + script compiled only once")
            assertEquals(2L, engine.executionCount)
            assertEquals(2L, engine.compiledScriptCacheSize)

            val arr = engine.evaluate("[1, 'two', {k: 'v'}]")
            assertTrue(arr is List<*>)
            assertEquals(1.0, (arr[0] as Number).toDouble())
            assertEquals("two", arr[1])
            assertEquals("v", (arr[2] as Map<*, *>)["k"])
        }
    }

    @Test
    fun `BridgeElement does not expose rawNode JVM getter or constructor`() {
        val publicMethods = BridgeElement::class.java.methods.map { it.name }
        val declaredMethods = BridgeElement::class.java.declaredMethods.map { it.name }
        assertFalse(
            publicMethods.any { it.contains("rawNode", ignoreCase = true) },
            "Unexpected rawNode public method on BridgeElement: $publicMethods",
        )
        assertFalse(
            declaredMethods.any { it.contains("rawNode", ignoreCase = true) },
            "Unexpected rawNode declared method on BridgeElement: $declaredMethods",
        )
    }

    @Test
    fun `BridgeSymmetricCrypto does not expose raw JCA objects or key getters`() {
        val publicMethods = BridgeSymmetricCrypto::class.java.methods.map { it.name }
        val declaredMethods = BridgeSymmetricCrypto::class.java.declaredMethods.map { it.name }
        val allNames = publicMethods + declaredMethods
        for (forbidden in listOf("key", "iv", "cipher", "secret", "raw", "spec")) {
            assertFalse(
                allNames.any { it.contains(forbidden, ignoreCase = true) },
                "Unexpected '$forbidden' method on BridgeSymmetricCrypto: $allNames",
            )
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

    @Test
    fun `provides sandboxed org jsoup parse shim while keeping real Jsoup and connect blocked`() {
        assertFalse(SandboxClassShutter.visibleToScripts("org.jsoup.Jsoup"))

        val html = """
            <html><body>
                <form>
                    <input type="hidden" name="_token" value="tok_synthetic_123" />
                </form>
                <div class="box">外层<span>内层</span></div>
                <ul class="nav">
                    <li><a href="/a">甲</a></li>
                    <li><a href="/b">乙</a></li>
                    <li><a href="/c">丙</a></li>
                </ul>
            </body></html>
        """.trimIndent()

        SandboxedRhinoEngine().use { engine ->
            val token = engine.evaluate(
                script = """
                    org.jsoup.Jsoup.parse(html).select('input[name=_token]').attr('value');
                """.trimIndent(),
                context = SourceExecutionContext(variables = mapOf("html" to html)),
            )
            assertEquals("tok_synthetic_123", token)

            val summary = engine.evaluate(
                script = """
                    var doc = Jsoup.parse(html);
                    var links = doc.select('ul.nav li a');
                    var inp = doc.selectFirst('input[name=_token]');
                    var box = doc.selectFirst('div.box');
                    var arr = links.toArray();
                    [
                        inp.hasAttr('value'),
                        inp.hasAttr('missing'),
                        links.size(),
                        links.get(1).text(),
                        links.first().attr('href'),
                        links.last().attr('href'),
                        links[0].text(),
                        arr.length,
                        arr[2].text(),
                        box.ownText(),
                        box.html().indexOf('<span>') >= 0,
                        box.outerHtml().indexOf('class="box"') >= 0
                    ].join('|');
                """.trimIndent(),
                context = SourceExecutionContext(variables = mapOf("html" to html)),
            )
            assertEquals("true|false|3|乙|/a|/c|甲|3|丙|外层|true|true", summary)

            val blockedScripts = listOf(
                "org.jsoup.Jsoup.connect('http://127.0.0.1').get()",
                "Jsoup.connect('http://127.0.0.1')",
                "Packages.org.jsoup.Jsoup.parse('<p>x</p>')",
                "Packages.org.jsoup.Jsoup.connect('http://127.0.0.1')",
                "new java.io.File('/etc/passwd').exists()",
                "new JavaImporter(Packages.java.io)",
                "JavaImporter(Packages.javax.crypto.Mac)",
                "javax.crypto.Mac.getInstance('HmacSHA256')",
                "java.lang.reflect.Array.newInstance(java.lang.Byte.TYPE, 10)",
            )
            for (script in blockedScripts) {
                assertFailsWith<RhinoExecutionException>("Expected blocked script: $script") {
                    engine.evaluate(script)
                }
            }

            // Bounded HTML input cap enforced
            assertFailsWith<RhinoExecutionException> {
                engine.evaluate("org.jsoup.Jsoup.parse('a'.repeat(2097153))")
            }
        }
    }

    @Test
    fun `Jsoup shim supports parents contains remove and String conversion for nested dedup loops`() {
        val html = """
            <html><body>
                <article id="main">
                    <div id="content" class="chapter-text">
                        <div class="inner">内层段落一</div>
                        <p>这里是一段较长的合成正文内容用于选择。</p>
                    </div>
                    <div class="sidebar">侧栏</div>
                </article>
            </body></html>
        """.trimIndent()

        SandboxedRhinoEngine().use { engine ->
            val result = engine.evaluate(
                script = """
                    var doc = org.jsoup.Jsoup.parse(html);
                    var lr = doc.select('div');
                    var c, v;
                    for (c = lr.first(), v = 1; v < lr.size(); v++) {
                        if (lr.get(v).parents().contains(c)) {
                            lr.remove(v);
                            v--;
                        } else {
                            c = lr.get(v);
                        }
                    }
                    var remaining = lr.size();
                    var picked = (String(lr.first().text()).length > String(lr.get(1).text()).length) ? lr.first() : lr.get(1);
                    var pickedHtml = String(picked);
                    var tagMatch = pickedHtml.match(/<([a-z]+) ([^>]+)>/);
                    var attrs = tagMatch ? tagMatch[2].match(/(?:id|class|style)=(?:"[^"]+"|'[^']+')|[^= ]+(?=="[^"]+"|'[^']+')/g) : [];
                    var multiParents = doc.select('div.inner, p').parents();
                    var sawContentOnce = 0;
                    for (var k = 0; k < multiParents.size(); k++) {
                        if (multiParents.get(k).attr('id') === 'content') sawContentOnce++;
                    }
                    var invalidChecks = [
                        !lr.get(0).parents().contains(null),
                        !lr.get(0).parents().contains(undefined),
                        !lr.get(0).parents().contains('div'),
                        !lr.get(0).parents().contains(doc.select('.nonexistent')),
                        lr.remove(-1) === null,
                        lr.remove(99) === null,
                        lr.remove(0.5) === null,
                        lr.remove('0') === null
                    ];
                    var removed = lr.remove(0);
                    [
                        remaining,
                        tagMatch[1] + '[' + attrs.join('][') + ']',
                        sawContentOnce,
                        removed.attr('id'),
                        lr.size(),
                        lr.first().attr('class'),
                        lr[0].attr('class'),
                        invalidChecks.every(function(x) { return x; })
                    ].join('|');
                """.trimIndent(),
                context = SourceExecutionContext(variables = mapOf("html" to html)),
            )
            assertEquals("2|div[id=\"content\"][class=\"chapter-text\"]|1|content|1|sidebar|sidebar|true", result)

            // Same security invariants stay enforced after shim additions
            for (script in listOf(
                "new JavaImporter(Packages.java.io)",
                "Packages.java.io.File('/etc/passwd').exists()",
                "new java.io.File('/etc/passwd').exists()",
                "org.jsoup.Jsoup.connect('http://127.0.0.1').get()",
                "javax.crypto.Cipher.getInstance('AES/ECB/PKCS5Padding')",
                "org.jsoup.Jsoup.parse('<p>x</p>').selectFirst('p').getClass()",
                "org.jsoup.Jsoup.parse('<p>x</p>').selectFirst('p').parents().get(0).getClass()",
            )) {
                assertFailsWith<RhinoExecutionException>("Expected blocked script: $script") {
                    engine.evaluate(script)
                }
            }
        }
    }
}
