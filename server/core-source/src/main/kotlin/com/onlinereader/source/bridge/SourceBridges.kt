package com.onlinereader.source.bridge

import com.github.benmanes.caffeine.cache.Caffeine
import java.time.Duration
import java.util.regex.Pattern

/**
 * Legado-compatible JS bridge contracts injected into sandboxed Rhino executions.
 * Concrete implementations bind per-user isolated cookies/variables and SSRF-checked HTTP calls.
 */
interface JavaBridge {
    fun ajax(url: String): String
    fun base64Encode(value: String): String
    fun base64Decode(value: String): String
    fun md5Encode(value: String): String
    fun put(key: String, value: String): String
    fun get(key: String): String
}

interface SourceBridge {
    fun getKey(): String
    fun getVariable(): String
    fun setVariable(variable: String?)
    fun getLoginHeader(): String?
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
 * Final delegating wrappers living inside `com.onlinereader.source.bridge` so Rhino's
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
 * Pre-compiled regex / selector / script metadata cache keyed by sourceHash + rule expression.
 */
class RuleCompilerCache(
    maxEntries: Long = 4_096,
    expireAfterAccess: Duration = Duration.ofMinutes(30),
) {
    private val regexCache = Caffeine.newBuilder()
        .maximumSize(maxEntries)
        .expireAfterAccess(expireAfterAccess)
        .build<String, Pattern>()

    fun compileRegex(sourceHash: String, pattern: String, flags: Int = 0): Pattern {
        val key = "$sourceHash:$flags:$pattern"
        return regexCache.get(key) { Pattern.compile(pattern, flags) }
    }

    fun invalidateAll() {
        regexCache.invalidateAll()
    }
}
