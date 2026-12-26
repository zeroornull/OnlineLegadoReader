package com.onlinereader.source.http

import com.github.benmanes.caffeine.cache.Caffeine
import com.onlinereader.source.bridge.CacheBridge
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

interface UserCookieStore {
    fun getCookie(url: String): String
    fun setCookie(url: String, cookie: String)
    fun removeCookie(url: String)
    fun mergeSetCookies(url: String, setCookieHeaders: List<String>)
}

interface UserVariableStore {
    fun get(key: String): String?
    fun put(key: String, value: String)
    fun remove(key: String)
    fun snapshot(): Map<String, String>
}

interface ChineseConverter {
    fun t2s(text: String): String = text
    fun s2t(text: String): String = text

    object Identity : ChineseConverter
}

/**
 * Thread-safe per-user cookie store keyed by normalized host.
 * Never share an instance across distinct users.
 */
class InMemoryUserCookieStore : UserCookieStore {
    private val hostCookies = ConcurrentHashMap<String, ConcurrentHashMap<String, String>>()

    override fun getCookie(url: String): String {
        val host = extractHost(url) ?: return ""
        val map = hostCookies[host] ?: return ""
        if (map.isEmpty()) return ""
        return map.entries.joinToString("; ") { (k, v) -> "$k=$v" }
    }

    override fun setCookie(url: String, cookie: String) {
        val host = extractHost(url) ?: return
        val target = hostCookies.computeIfAbsent(host) { ConcurrentHashMap() }
        parseCookiePairs(cookie).forEach { (k, v) ->
            if (v.isEmpty()) target.remove(k) else target[k] = v
        }
    }

    override fun removeCookie(url: String) {
        val host = extractHost(url) ?: return
        hostCookies.remove(host)
    }

    override fun mergeSetCookies(url: String, setCookieHeaders: List<String>) {
        if (setCookieHeaders.isEmpty()) return
        val host = extractHost(url) ?: return
        val target = hostCookies.computeIfAbsent(host) { ConcurrentHashMap() }
        for (rawHeader in setCookieHeaders) {
            val firstSegment = rawHeader.substringBefore(';').trim()
            val eq = firstSegment.indexOf('=')
            if (eq <= 0) continue
            val name = firstSegment.substring(0, eq).trim()
            val value = firstSegment.substring(eq + 1).trim()
            if (name.isEmpty()) continue
            val lower = rawHeader.lowercase()
            if (value.isEmpty() || value.equals("deleted", ignoreCase = true) || MAX_AGE_ZERO_REGEX.containsMatchIn(lower)) {
                target.remove(name)
            } else {
                target[name] = value
            }
        }
    }

    private fun extractHost(url: String): String? {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return null
        val normalized = if ("://" in trimmed) trimmed else "https://$trimmed"
        return runCatching { URI(normalized).host?.lowercase() }.getOrNull()
    }

    private fun parseCookiePairs(cookie: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        cookie.split(';').forEach { segment ->
            val trimmed = segment.trim()
            val eq = trimmed.indexOf('=')
            if (eq > 0) {
                val k = trimmed.substring(0, eq).trim()
                val v = trimmed.substring(eq + 1).trim()
                if (k.isNotEmpty() && !k.lowercase().let { it in COOKIE_ATTRIBUTES }) {
                    result[k] = v
                }
            }
        }
        return result
    }

    private companion object {
        val COOKIE_ATTRIBUTES = setOf("path", "domain", "expires", "max-age", "secure", "httponly", "samesite")
        val MAX_AGE_ZERO_REGEX = Regex("""max-age\s*=\s*0(?:;|$)""")
    }
}

class InMemoryUserVariableStore(
    initial: Map<String, String> = emptyMap(),
) : UserVariableStore {
    private val vars = ConcurrentHashMap<String, String>().apply { putAll(initial) }

    override fun get(key: String): String? = vars[key]

    override fun put(key: String, value: String) {
        vars[key] = value
    }

    override fun remove(key: String) {
        vars.remove(key)
    }

    override fun snapshot(): Map<String, String> = HashMap(vars)
}

/**
 * Bounded per-context in-memory CacheBridge for Rhino `cache.get/put/delete`.
 */
class InMemoryCacheBridge(
    maxEntries: Long = 1_024,
) : CacheBridge {
    private data class Entry(val value: String, val expiresAtMillis: Long)

    private val cache = Caffeine.newBuilder()
        .maximumSize(maxEntries)
        .expireAfterWrite(1, TimeUnit.HOURS)
        .build<String, Entry>()

    override fun get(key: String): String? {
        val entry = cache.getIfPresent(key) ?: return null
        if (entry.expiresAtMillis > 0 && System.currentTimeMillis() > entry.expiresAtMillis) {
            cache.invalidate(key)
            return null
        }
        return entry.value
    }

    override fun put(key: String, value: String, ttlSeconds: Long) {
        val expiresAt = if (ttlSeconds <= 0) 0L else System.currentTimeMillis() + ttlSeconds * 1000L
        cache.put(key, Entry(value, expiresAt))
    }

    override fun delete(key: String) {
        cache.invalidate(key)
    }
}

/**
 * Per-user isolated execution context passed into every BookSourceRunner call.
 * Cookies, variables, login headers, and source variables are strictly isolated per user.
 */
class UserSourceContext(
    val userId: Long,
    val cookieStore: UserCookieStore = InMemoryUserCookieStore(),
    val variableStore: UserVariableStore = InMemoryUserVariableStore(),
    @Volatile var loginHeader: String? = null,
    @Volatile var sourceVariable: String? = null,
    val cacheBridge: CacheBridge = InMemoryCacheBridge(),
    val webViewFetcher: WebViewFetcher? = null,
    val chineseConverter: ChineseConverter = ChineseConverter.Identity,
)
