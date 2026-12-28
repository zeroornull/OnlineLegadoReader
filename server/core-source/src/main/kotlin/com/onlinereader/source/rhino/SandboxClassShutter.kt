package com.onlinereader.source.rhino

import org.mozilla.javascript.ClassShutter

/**
 * Defense-in-depth ClassShutter for untrusted Legado book-source JS:
 * 1. Explicit denylist for dangerous JVM / reflection / OS / IO / script / network packages & classes.
 * 2. Strict allowlist of safe value types and explicit bridge contracts.
 *
 * Security notes:
 * - `java.util.Collections`, `java.lang.StringBuilder`, and `java.lang.StringBuffer` are excluded
 *   to block trivial heap-exhaustion primitives (e.g. `Collections.nCopies(1e9, "x").toString()`).
 * - `java.util.regex.Pattern` and `java.util.regex.Matcher` are excluded so scripts cannot invoke
 *   unbounded Java backtracking directly. Note that Rhino's built-in JS `RegExp` engine
 *   (`org.mozilla.javascript.regexp.NativeRegExp`) runs its own Java backtracking NFA without
 *   invoking `observeInstructionCount` or checking thread interrupts; caller-side `future.get`
 *   still bounds wall-clock wait time for JS `RegExp`, while rule regexes use
 *   `InterruptibleCharSequence` with explicit deadlines and length caps.
 */
object SandboxClassShutter : ClassShutter {
    private val deniedExact = setOf(
        "java.lang.Runtime",
        "java.lang.Process",
        "java.lang.ProcessBuilder",
        "java.lang.System",
        "java.lang.Class",
        "java.lang.ClassLoader",
        "java.lang.Thread",
        "java.lang.ThreadGroup",
        "java.lang.SecurityManager",
        "java.lang.Compiler",
    )

    private val deniedPrefixes = listOf(
        "java.io.",
        "java.nio.",
        "java.net.",
        "java.lang.reflect.",
        "java.lang.invoke.",
        "java.lang.instrument.",
        "java.lang.management.",
        "java.security.",
        "javax.script.",
        "javax.naming.",
        "javax.net.",
        "javax.crypto.",
        "sun.",
        "com.sun.",
        "jdk.",
        "org.mozilla.javascript.",
    )

    private val allowedExact = setOf(
        "java.lang.Object",
        "java.lang.String",
        "java.lang.CharSequence",
        "java.lang.Number",
        "java.lang.Byte",
        "java.lang.Short",
        "java.lang.Integer",
        "java.lang.Long",
        "java.lang.Float",
        "java.lang.Double",
        "java.lang.Boolean",
        "java.lang.Character",
        "java.lang.Math",
        "[B",
        "java.util.List",
        "java.util.ArrayList",
        "java.util.LinkedList",
        "java.util.Map",
        "java.util.HashMap",
        "java.util.LinkedHashMap",
        "java.util.Set",
        "java.util.HashSet",
        "com.onlinereader.source.bridge.JavaBridge",
        "com.onlinereader.source.bridge.SafeJavaBridge",
        "com.onlinereader.source.bridge.SourceBridge",
        "com.onlinereader.source.bridge.SafeSourceBridge",
        "com.onlinereader.source.bridge.CookieBridge",
        "com.onlinereader.source.bridge.SafeCookieBridge",
        "com.onlinereader.source.bridge.CacheBridge",
        "com.onlinereader.source.bridge.SafeCacheBridge",
        "com.onlinereader.source.bridge.BridgeHttpResponse",
        "com.onlinereader.source.bridge.BridgeUrl",
        "com.onlinereader.source.bridge.BridgeElement",
        "com.onlinereader.source.bridge.BridgeBook",
        "com.onlinereader.source.bridge.BridgeSymmetricCrypto",
    )

    override fun visibleToScripts(fullClassName: String): Boolean {
        if (fullClassName in deniedExact) return false
        if (deniedPrefixes.any { fullClassName.startsWith(it) }) return false
        return fullClassName in allowedExact
    }
}
