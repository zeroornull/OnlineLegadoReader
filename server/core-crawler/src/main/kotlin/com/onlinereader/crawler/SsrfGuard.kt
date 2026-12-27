package com.onlinereader.crawler

import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.util.ArrayDeque
import java.util.Collections
import java.util.IdentityHashMap

class SsrfBlockedException(message: String) : SecurityException(message)

/**
 * Validates outbound URLs and resolved IP addresses against SSRF targets:
 * - Only http / https schemes are allowed (on initial request and every redirect hop)
 * - Blocks loopback, RFC1918 private, RFC6598 CGNAT (100.64.0.0/10, incl. Alibaba metadata),
 *   link-local (169.254.0.0/16, fe80::/10), cloud metadata (169.254.169.254, fd00:ec2::254),
 *   ULA IPv6 (fc00::/7), deprecated site-local (fec0::/10), multicast, unspecified (0.0.0.0, ::),
 *   reserved/documentation/benchmark ranges, IPv4-mapped/compatible/translated IPv6,
 *   NAT64 (64:ff9b::/96, 64:ff9b:1::/48), Teredo (2001::/32), and 6to4 (2002::/16).
 */
object SsrfGuard {
    private val allowedSchemes = setOf("http", "https")
    private const val MAX_UNWRAP_DEPTH = 32
    private const val MAX_UNWRAP_VISITED = 64

    /**
     * Walks [throwable]'s cause and suppressed chains (depth-bounded and cycle-safe)
     * to extract an underlying [SsrfBlockedException] wrapped by libraries such as OkHttp
     * (e.g. `IOException("canceled due to ...SsrfBlockedException: ...")`).
     */
    fun unwrapSsrfException(throwable: Throwable?): SsrfBlockedException? {
        if (throwable == null) return null
        if (throwable is SsrfBlockedException) return throwable

        val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        val queue = ArrayDeque<Pair<Throwable, Int>>()
        visited.add(throwable)
        queue.addLast(throwable to 0)

        while (queue.isNotEmpty() && visited.size <= MAX_UNWRAP_VISITED) {
            val (current, depth) = queue.removeFirst()
            if (current is SsrfBlockedException) return current
            if (depth >= MAX_UNWRAP_DEPTH) continue

            val nextDepth = depth + 1
            current.cause?.let { cause ->
                if (visited.size < MAX_UNWRAP_VISITED && visited.add(cause)) {
                    queue.addLast(cause to nextDepth)
                }
            }
            for (suppressed in current.suppressed) {
                if (visited.size >= MAX_UNWRAP_VISITED) break
                if (visited.add(suppressed)) {
                    queue.addLast(suppressed to nextDepth)
                }
            }
        }
        return null
    }

    fun validateUrlSyntax(rawUrl: String): URI {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || trimmed.any { it.code in 0..0x1F || it.code == 0x7F }) {
            throw SsrfBlockedException("Malformed or control-char URL: $rawUrl")
        }
        val uri = try {
            URI(trimmed)
        } catch (e: Exception) {
            throw SsrfBlockedException("Malformed URL: $rawUrl")
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme == null || scheme !in allowedSchemes) {
            throw SsrfBlockedException("Blocked URL scheme: ${uri.scheme}")
        }
        if (uri.rawUserInfo != null) {
            throw SsrfBlockedException("URL userinfo is not allowed: $rawUrl")
        }
        val host = uri.host
        if (host.isNullOrBlank()) {
            throw SsrfBlockedException("Missing host in URL: $rawUrl")
        }
        if (uri.port != -1 && uri.port !in 1..65535) {
            throw SsrfBlockedException("Invalid port ${uri.port} in URL: $rawUrl")
        }
        return uri
    }

    /**
     * Validates URL syntax (scheme, host, port, control chars) and, unless
     * [allowPrivateHosts] is true, canonicalizes via OkHttp [okhttp3.HttpUrl] and
     * immediately rejects non-public IP literals (including hex/octal/short IPv4
     * and bracketed/scoped IPv6) before any connection or interceptor runs.
     *
     * When [allowBenchmarkFakeIp] is true, ONLY the RFC 2544 (`198.18.0.0/15`) and
     * RFC 5180 (`2001:2::/48`) benchmark/Fake-IP ranges are additionally permitted;
     * all real private, loopback, link-local, CGNAT, ULA, metadata, and IPv4-mapped
     * non-public ranges remain blocked.
     */
    fun validateUrl(
        rawUrl: String,
        allowPrivateHosts: Boolean = false,
        allowBenchmarkFakeIp: Boolean = false,
    ): URI {
        val uri = validateUrlSyntax(rawUrl)
        val okUrl = uri.toString().toHttpUrlOrNull()
            ?: throw SsrfBlockedException("Malformed URL: $rawUrl")
        if (okUrl.username.isNotEmpty() || okUrl.password.isNotEmpty()) {
            throw SsrfBlockedException("URL userinfo is not allowed: $rawUrl")
        }
        if (!allowPrivateHosts) {
            validateHostIfIpLiteral(okUrl.host, allowBenchmarkFakeIp)
            validateHostIfIpLiteral(uri.host, allowBenchmarkFakeIp)
        }
        return uri
    }

    private fun validateHostIfIpLiteral(rawHost: String, allowBenchmarkFakeIp: Boolean) {
        val unbracketed = rawHost.removePrefix("[").removeSuffix("]").trimEnd('.')
        if (unbracketed.isEmpty()) return
        val zoneIdx = unbracketed.indexOf('%')
        val candidate = if (zoneIdx >= 0) unbracketed.substring(0, zoneIdx) else unbracketed
        val ipv4Bytes = parsePosixIpv4OrNull(candidate)
        if (ipv4Bytes != null) {
            if (!isPublicRawAddress(ipv4Bytes, allowBenchmarkFakeIp)) {
                throw SsrfBlockedException("Blocked non-public IPv4 literal host $rawHost")
            }
            return
        }
        val literal = try {
            InetAddress.ofLiteral(candidate)
        } catch (_: IllegalArgumentException) {
            null
        } ?: return
        if (zoneIdx >= 0) {
            throw SsrfBlockedException("Blocked scoped IPv6 literal host: $rawHost")
        }
        if (!isPublicAddress(literal, allowBenchmarkFakeIp)) {
            throw SsrfBlockedException("Blocked non-public literal host $rawHost")
        }
    }

    /**
     * Parses POSIX/BSD `inet_aton` IPv4 literal forms (1 to 4 dot-separated parts in
     * decimal, `0`-prefixed octal, or `0x`-prefixed hex) without performing DNS lookups.
     */
    private fun parsePosixIpv4OrNull(host: String): ByteArray? {
        val parts = host.split('.')
        if (parts.isEmpty() || parts.size > 4 || parts.any { it.isEmpty() }) return null
        val values = LongArray(parts.size)
        for (i in parts.indices) {
            val part = parts[i]
            val parsed = when {
                part.startsWith("0x", ignoreCase = true) -> {
                    val digits = part.substring(2)
                    if (digits.isEmpty() || digits.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) {
                        return null
                    }
                    digits.toLongOrNull(16) ?: return null
                }
                part.length > 1 && part[0] == '0' -> {
                    if (part.any { it !in '0'..'7' }) return null
                    part.toLongOrNull(8) ?: return null
                }
                else -> {
                    if (part.any { it !in '0'..'9' }) return null
                    part.toLongOrNull(10) ?: return null
                }
            }
            values[i] = parsed
        }
        val lastIdx = values.lastIndex
        for (i in 0 until lastIdx) {
            if (values[i] !in 0L..255L) return null
        }
        val maxTail = when (values.size) {
            1 -> 0xFFFFFFFFL
            2 -> 0xFFFFFFL
            3 -> 0xFFFFL
            else -> 0xFFL
        }
        if (values[lastIdx] !in 0L..maxTail) return null
        var addr = values[lastIdx]
        for (i in 0 until lastIdx) {
            addr = addr or (values[i] shl (8 * (3 - i)))
        }
        return byteArrayOf(
            ((addr ushr 24) and 0xFF).toByte(),
            ((addr ushr 16) and 0xFF).toByte(),
            ((addr ushr 8) and 0xFF).toByte(),
            (addr and 0xFF).toByte(),
        )
    }

    fun isPublicAddress(address: InetAddress, allowBenchmarkFakeIp: Boolean = false): Boolean {
        if (address.isAnyLocalAddress ||
            address.isLoopbackAddress ||
            address.isLinkLocalAddress ||
            address.isSiteLocalAddress ||
            address.isMulticastAddress
        ) {
            return false
        }

        val raw = address.address
        return when (address) {
            is Inet4Address -> isPublicIpv4(raw, allowBenchmarkFakeIp)
            is Inet6Address -> isPublicIpv6(raw, allowBenchmarkFakeIp)
            else -> false
        }
    }

    /**
     * Validates a raw IPv4 (4-byte) or IPv6 (16-byte) address directly, avoiding JVM
     * canonicalization nuances when inspecting raw IPv4-mapped IPv6 byte arrays.
     */
    fun isPublicRawAddress(rawBytes: ByteArray, allowBenchmarkFakeIp: Boolean = false): Boolean = when (rawBytes.size) {
        4 -> isPublicIpv4(rawBytes, allowBenchmarkFakeIp)
        16 -> isPublicIpv6(rawBytes, allowBenchmarkFakeIp)
        else -> false
    }

    fun validateAddresses(
        host: String,
        addresses: List<InetAddress>,
        allowBenchmarkFakeIp: Boolean = false,
    ) {
        if (addresses.isEmpty()) {
            throw SsrfBlockedException("DNS returned no addresses for host: $host")
        }
        for (addr in addresses) {
            if (!isPublicAddress(addr, allowBenchmarkFakeIp)) {
                throw SsrfBlockedException("Blocked non-public address ${addr.hostAddress} for host $host")
            }
        }
    }

    private fun isPublicIpv4(bytes: ByteArray, allowBenchmarkFakeIp: Boolean = false): Boolean {
        if (bytes.size != 4) return false
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF

        return when {
            b0 == 0 -> false                                   // 0.0.0.0/8 unspecified / "this network"
            b0 == 10 -> false                                  // 10.0.0.0/8 RFC1918
            b0 == 100 && b1 in 64..127 -> false                // 100.64.0.0/10 CGNAT / Alibaba metadata
            b0 == 127 -> false                                 // 127.0.0.0/8 loopback
            b0 == 169 && b1 == 254 -> false                    // 169.254.0.0/16 link-local / AWS+GCP+Azure metadata
            b0 == 172 && b1 in 16..31 -> false                 // 172.16.0.0/12 RFC1918
            b0 == 192 && b1 == 0 && b2 == 0 -> false           // 192.0.0.0/24 IETF protocol assignments
            b0 == 192 && b1 == 0 && b2 == 2 -> false           // 192.0.2.0/24 TEST-NET-1
            b0 == 192 && b1 == 88 && b2 == 99 -> false         // 192.88.99.0/24 deprecated 6to4 relay
            b0 == 192 && b1 == 168 -> false                    // 192.168.0.0/16 RFC1918
            b0 == 198 && b1 in 18..19 -> allowBenchmarkFakeIp  // 198.18.0.0/15 RFC 2544 benchmark / Fake-IP
            b0 == 198 && b1 == 51 && b2 == 100 -> false        // 198.51.100.0/24 TEST-NET-2
            b0 == 203 && b1 == 0 && b2 == 113 -> false         // 203.0.113.0/24 TEST-NET-3
            b0 >= 224 -> false                                 // 224.0.0.0/4 multicast + 240.0.0.0/4 reserved + broadcast
            else -> true
        }
    }

    private fun isPublicIpv6(bytes: ByteArray, allowBenchmarkFakeIp: Boolean = false): Boolean {
        if (bytes.size != 16) return false
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF
        val b3 = bytes[3].toInt() and 0xFF
        val b4 = bytes[4].toInt() and 0xFF
        val b5 = bytes[5].toInt() and 0xFF

        // Unspecified :: and loopback ::1
        val first15Zero = (0 until 15).all { bytes[it].toInt() == 0 }
        if (first15Zero && ((bytes[15].toInt() and 0xFF) == 0 || (bytes[15].toInt() and 0xFF) == 1)) {
            return false
        }

        // Unique Local Addresses fc00::/7 (includes fd00:ec2::254 AWS IPv6 IMDS)
        if ((b0 and 0xFE) == 0xFC) return false
        // Link-local fe80::/10
        if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return false
        // Deprecated site-local fec0::/10
        if (b0 == 0xFE && (b1 and 0xC0) == 0xC0) return false
        // Multicast ff00::/8
        if (b0 == 0xFF) return false
        // Discard-only prefix 100::/64
        if (b0 == 0x01 && b1 == 0x00 && (2 until 8).all { bytes[it].toInt() == 0 }) return false
        // Documentation 2001:db8::/32
        if (b0 == 0x20 && b1 == 0x01 && b2 == 0x0D && b3 == 0xB8) return false
        // Teredo 2001:0000::/32 (can tunnel arbitrary IPv4)
        if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00) return false
        // Benchmarking 2001:2::/48 (RFC 5180 / Fake-IP pool)
        if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x02 && b4 == 0x00 && b5 == 0x00) {
            return allowBenchmarkFakeIp
        }

        // IPv4-mapped IPv6 ::ffff:0:0/96 (keep embedded benchmark IPv4 blocked even with Fake-IP enabled)
        val isIpv4Mapped = (0 until 10).all { bytes[it].toInt() == 0 } &&
            (bytes[10].toInt() and 0xFF) == 0xFF &&
            (bytes[11].toInt() and 0xFF) == 0xFF
        if (isIpv4Mapped) {
            return isPublicIpv4(bytes.copyOfRange(12, 16), allowBenchmarkFakeIp = false)
        }

        // IPv4-translated ::ffff:0:0:0/96
        val isIpv4Translated = (0 until 8).all { bytes[it].toInt() == 0 } &&
            (bytes[8].toInt() and 0xFF) == 0xFF &&
            (bytes[9].toInt() and 0xFF) == 0xFF &&
            bytes[10].toInt() == 0 &&
            bytes[11].toInt() == 0
        if (isIpv4Translated) {
            return isPublicIpv4(bytes.copyOfRange(12, 16), allowBenchmarkFakeIp = false)
        }

        // IPv4-compatible IPv6 ::/96
        val isIpv4Compat = (0 until 12).all { bytes[it].toInt() == 0 }
        if (isIpv4Compat) {
            return isPublicIpv4(bytes.copyOfRange(12, 16), allowBenchmarkFakeIp = false)
        }

        // NAT64 Well-Known Prefix 64:ff9b::/96 -> embeds IPv4 in bytes 12..15
        if (b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B && (4 until 12).all { bytes[it].toInt() == 0 }) {
            return isPublicIpv4(bytes.copyOfRange(12, 16), allowBenchmarkFakeIp = false)
        }

        // NAT64 Local-Use Prefix 64:ff9b:1::/48
        if (b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B && b4 == 0x00 && b5 == 0x01) {
            return false
        }

        // 6to4 2002::/16 embeds IPv4 in bytes 2..5
        if (b0 == 0x20 && b1 == 0x02) {
            return isPublicIpv4(bytes.copyOfRange(2, 6), allowBenchmarkFakeIp = false)
        }

        return true
    }
}

class SafeDns(
    private val delegate: Dns = Dns.SYSTEM,
    val allowPrivateHosts: Boolean = false,
    val allowBenchmarkFakeIp: Boolean = false,
    bypassHosts: Set<String> = emptySet(),
) : Dns {
    private val normalizedBypassHosts: Set<String> = bypassHosts
        .map { it.trim().trimEnd('.').lowercase() }
        .filter { it.isNotEmpty() }
        .toSet()

    override fun lookup(hostname: String): List<InetAddress> {
        val resolved = delegate.lookup(hostname)
        if (resolved.isEmpty()) {
            throw SsrfBlockedException("DNS returned no addresses for host: $hostname")
        }
        val normalized = hostname.trim().trimEnd('.').lowercase()
        if (!allowPrivateHosts && normalized !in normalizedBypassHosts) {
            SsrfGuard.validateAddresses(hostname, resolved, allowBenchmarkFakeIp = allowBenchmarkFakeIp)
        }
        return resolved
    }
}
