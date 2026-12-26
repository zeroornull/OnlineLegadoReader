package com.onlinereader.crawler

import okhttp3.Dns
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI

class SsrfBlockedException(message: String) : SecurityException(message)

/**
 * Validates outbound URLs and resolved IP addresses against SSRF targets:
 * - Only http / https schemes are allowed
 * - Blocks loopback, RFC1918 private, RFC6598 CGNAT (incl. 100.100.100.200 cloud metadata),
 *   link-local (incl. 169.254.169.254 cloud metadata), ULA IPv6, multicast, unspecified,
 *   reserved/documentation ranges, and IPv4-mapped IPv6 equivalents.
 */
object SsrfGuard {
    private val allowedSchemes = setOf("http", "https")

    fun validateUrlSyntax(rawUrl: String): URI {
        val uri = try {
            URI(rawUrl.trim())
        } catch (e: Exception) {
            throw SsrfBlockedException("Malformed URL: $rawUrl")
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme == null || scheme !in allowedSchemes) {
            throw SsrfBlockedException("Blocked URL scheme: ${uri.scheme}")
        }
        val host = uri.host
        if (host.isNullOrBlank()) {
            throw SsrfBlockedException("Missing host in URL: $rawUrl")
        }
        return uri
    }

    fun isPublicAddress(address: InetAddress): Boolean {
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
            is Inet4Address -> isPublicIpv4(raw)
            is Inet6Address -> isPublicIpv6(raw)
            else -> false
        }
    }

    fun validateAddresses(host: String, addresses: List<InetAddress>) {
        if (addresses.isEmpty()) {
            throw SsrfBlockedException("DNS returned no addresses for host: $host")
        }
        for (addr in addresses) {
            if (!isPublicAddress(addr)) {
                throw SsrfBlockedException("Blocked non-public address ${addr.hostAddress} for host $host")
            }
        }
    }

    private fun isPublicIpv4(bytes: ByteArray): Boolean {
        if (bytes.size != 4) return false
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF

        return when {
            b0 == 0 -> false                                   // 0.0.0.0/8 "this network"
            b0 == 10 -> false                                  // 10.0.0.0/8 RFC1918
            b0 == 100 && b1 in 64..127 -> false                // 100.64.0.0/10 CGNAT / Alibaba metadata
            b0 == 127 -> false                                 // 127.0.0.0/8 loopback
            b0 == 169 && b1 == 254 -> false                    // 169.254.0.0/16 link-local / AWS+GCP+Azure metadata
            b0 == 172 && b1 in 16..31 -> false                 // 172.16.0.0/12 RFC1918
            b0 == 192 && b1 == 0 && b2 == 0 -> false           // 192.0.0.0/24 IETF protocol assignments
            b0 == 192 && b1 == 0 && b2 == 2 -> false           // 192.0.2.0/24 TEST-NET-1
            b0 == 192 && b1 == 168 -> false                    // 192.168.0.0/16 RFC1918
            b0 == 198 && b1 in 18..19 -> false                 // 198.18.0.0/15 benchmark
            b0 == 198 && b1 == 51 && b2 == 100 -> false        // 198.51.100.0/24 TEST-NET-2
            b0 == 203 && b1 == 0 && b2 == 113 -> false         // 203.0.113.0/24 TEST-NET-3
            b0 >= 224 -> false                                 // 224.0.0.0/4 multicast + 240.0.0.0/4 reserved + broadcast
            else -> true
        }
    }

    private fun isPublicIpv6(bytes: ByteArray): Boolean {
        if (bytes.size != 16) return false
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF

        // Unique Local Addresses fc00::/7
        if ((b0 and 0xFE) == 0xFC) return false
        // Link-local fe80::/10
        if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return false
        // Multicast ff00::/8
        if (b0 == 0xFF) return false
        // Documentation 2001:db8::/32
        if (b0 == 0x20 && b1 == 0x01 && (bytes[2].toInt() and 0xFF) == 0x0D && (bytes[3].toInt() and 0xFF) == 0xB8) {
            return false
        }

        // IPv4-mapped IPv6 ::ffff:0:0/96
        val isIpv4Mapped = (0 until 10).all { bytes[it].toInt() == 0 } &&
            (bytes[10].toInt() and 0xFF) == 0xFF &&
            (bytes[11].toInt() and 0xFF) == 0xFF
        if (isIpv4Mapped) {
            return isPublicIpv4(bytes.copyOfRange(12, 16))
        }

        // IPv4-compatible IPv6 ::/96 (excluding :: and ::1 already caught above)
        val isIpv4Compat = (0 until 12).all { bytes[it].toInt() == 0 }
        if (isIpv4Compat) {
            return isPublicIpv4(bytes.copyOfRange(12, 16))
        }

        // 6to4 2002::/16 embeds IPv4 in bytes 2..5
        if (b0 == 0x20 && b1 == 0x02) {
            return isPublicIpv4(bytes.copyOfRange(2, 6))
        }

        return true
    }
}

class SafeDns(
    private val delegate: Dns = Dns.SYSTEM,
) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val resolved = delegate.lookup(hostname)
        SsrfGuard.validateAddresses(hostname, resolved)
        return resolved
    }
}
