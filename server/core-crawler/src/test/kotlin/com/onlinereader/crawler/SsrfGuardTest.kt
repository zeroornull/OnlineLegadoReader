package com.onlinereader.crawler

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SsrfGuardTest {
    @Test
    fun `blocks loopback, private, link-local, metadata, multicast, and mapped IPv6 addresses`() {
        val blocked = listOf(
            "127.0.0.1",
            "127.255.255.254",
            "10.0.0.1",
            "172.16.0.1",
            "172.31.255.255",
            "192.168.1.10",
            "169.254.169.254", // AWS/GCP/Azure metadata
            "100.100.100.200", // Alibaba Cloud metadata / CGNAT
            "0.0.0.0",
            "224.0.0.1",
            "255.255.255.255",
            "::1",
            "::",
            "fe80::1",
            "fc00::1",
            "fd12:3456:789a::1",
            "ff02::1",
            "::ffff:127.0.0.1",
            "::ffff:169.254.169.254",
            "::ffff:10.0.0.5",
        )

        for (ip in blocked) {
            val addr = InetAddress.getByName(ip)
            assertFalse(SsrfGuard.isPublicAddress(addr), "Expected $ip to be blocked")
            assertFailsWith<SsrfBlockedException>("Expected validateAddresses to throw for $ip") {
                SsrfGuard.validateAddresses(ip, listOf(addr))
            }
        }
    }

    @Test
    fun `allows public IPv4 and IPv6 addresses`() {
        val allowed = listOf(
            "93.184.216.34",
            "1.1.1.1",
            "8.8.8.8",
            "2606:2800:220:1:248:1893:25c8:1946",
        )
        for (ip in allowed) {
            val addr = InetAddress.getByName(ip)
            assertTrue(SsrfGuard.isPublicAddress(addr), "Expected $ip to be allowed")
        }
    }

    @Test
    fun `blocks non-http schemes and missing hosts`() {
        val badUrls = listOf(
            "file:///etc/passwd",
            "gopher://127.0.0.1:6379/_INFO",
            "ftp://example.com/book.txt",
            "dict://127.0.0.1:11211/stat",
            "javascript:alert(1)",
            "http:///no-host",
        )
        for (u in badUrls) {
            assertFailsWith<SsrfBlockedException>("Expected URL to be blocked: $u") {
                SsrfGuard.validateUrlSyntax(u)
            }
        }

        val ok = SsrfGuard.validateUrlSyntax("https://example.com/chapter/1")
        assertEquals("example.com", ok.host)
    }

    @Test
    fun `single flight deduplicates concurrent identical requests`() = runBlocking {
        val sf = SingleFlight<String, String>()
        val executions = AtomicInteger(0)

        val results = (1..8).map {
            async {
                sf.execute("source1:book1:ch1") {
                    executions.incrementAndGet()
                    delay(80)
                    "chapter-content"
                }
            }
        }.awaitAll()

        assertEquals(1, executions.get())
        assertTrue(results.all { it == "chapter-content" })
    }
}
