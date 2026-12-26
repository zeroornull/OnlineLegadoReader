package com.onlinereader.source.rhino

import org.mozilla.javascript.ClassShutter

/**
 * Defense-in-depth ClassShutter for untrusted Legado book-source JS:
 * 1. Explicit denylist for dangerous JVM / reflection / OS / IO / script / network packages & classes.
 * 2. Strict allowlist of safe value types and explicit bridge contracts.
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
        "sun.",
        "com.sun.",
        "jdk.",
        "org.mozilla.javascript.",
    )

    private val allowedExact = setOf(
        "java.lang.Object",
        "java.lang.String",
        "java.lang.StringBuilder",
        "java.lang.StringBuffer",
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
        "java.util.List",
        "java.util.ArrayList",
        "java.util.LinkedList",
        "java.util.Map",
        "java.util.HashMap",
        "java.util.LinkedHashMap",
        "java.util.Set",
        "java.util.HashSet",
        "java.util.Collections",
        "java.util.regex.Pattern",
        "java.util.regex.Matcher",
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
    )

    override fun visibleToScripts(fullClassName: String): Boolean {
        if (fullClassName in deniedExact) return false
        if (deniedPrefixes.any { fullClassName.startsWith(it) }) return false
        return fullClassName in allowedExact
    }
}
