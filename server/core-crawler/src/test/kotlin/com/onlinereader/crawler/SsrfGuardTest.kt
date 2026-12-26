package com.onlinereader.crawler

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SsrfGuardTest {
    @Test
    fun `blocks loopback, private, CGNAT, link-local, metadata, ULA, multicast, reserved, and mapped IPv6 addresses`() {
        val blocked = listOf(
            "127.0.0.1",
            "127.255.255.254",
            "10.0.0.1",
            "172.16.0.1",
            "172.31.255.255",
            "192.168.1.10",
            "100.64.0.1", // CGNAT lower edge
            "100.127.255.254", // CGNAT upper edge
            "100.100.100.200", // Alibaba Cloud metadata / CGNAT
            "169.254.169.254", // AWS/GCP/Azure metadata
            "169.254.0.1",
            "0.0.0.0",
            "0.1.2.3",
            "192.0.2.1",
            "198.18.0.1",
            "198.51.100.1",
            "203.0.113.1",
            "224.0.0.1",
            "240.0.0.1",
            "255.255.255.255",
            "::1",
            "::",
            "fe80::1",
            "fec0::1",
            "fc00::1",
            "fd00:ec2::254", // AWS IPv6 IMDS
            "fd12:3456:789a::1",
            "ff02::1",
            "2001:db8::1",
            "2001::1", // Teredo
            "2002:7f00:0001::1", // 6to4 embedding 127.0.0.1
            "64:ff9b::127.0.0.1", // NAT64 embedding 127.0.0.1
            "64:ff9b:1::1", // NAT64 local-use
            "::ffff:127.0.0.1",
            "::ffff:169.254.169.254",
            "::ffff:10.0.0.5",
            "::ffff:100.64.0.1",
            "::127.0.0.1", // IPv4-compatible IPv6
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
    fun `blocks raw 16-byte IPv4-mapped and translated IPv6 private arrays directly`() {
        // ::ffff:127.0.0.1
        val mappedLoopback = byteArrayOf(
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 127, 0, 0, 1,
        )
        // ::ffff:100.64.0.1
        val mappedCgnat = byteArrayOf(
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 100, 64, 0, 1,
        )
        // ::ffff:0:127.0.0.1 (IPv4-translated)
        val translatedLoopback = byteArrayOf(
            0, 0, 0, 0, 0, 0, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 0, 0, 127, 0, 0, 1,
        )
        // ::ffff:93.184.216.34 (public IPv4 mapped into IPv6)
        val mappedPublic = byteArrayOf(
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 93, 184.toByte(), 216.toByte(), 34,
        )

        assertFalse(SsrfGuard.isPublicRawAddress(mappedLoopback))
        assertFalse(SsrfGuard.isPublicRawAddress(mappedCgnat))
        assertFalse(SsrfGuard.isPublicRawAddress(translatedLoopback))
        assertTrue(SsrfGuard.isPublicRawAddress(mappedPublic))
    }

    @Test
    fun `allows public IPv4 and IPv6 addresses`() {
        val allowed = listOf(
            "93.184.216.34",
            "1.1.1.1",
            "8.8.8.8",
            "100.63.255.255",
            "100.128.0.1",
            "2606:2800:220:1:248:1893:25c8:1946",
        )
        for (ip in allowed) {
            val addr = InetAddress.getByName(ip)
            assertTrue(SsrfGuard.isPublicAddress(addr), "Expected $ip to be allowed")
        }
    }

    @Test
    fun `blocks non-http schemes, control chars, missing hosts, and obfuscated IP literals`() {
        val badSyntaxUrls = listOf(
            "file:///etc/passwd",
            "gopher://127.0.0.1:6379/_INFO",
            "ftp://example.com/book.txt",
            "dict://127.0.0.1:11211/stat",
            "javascript:alert(1)",
            "http:///no-host",
            "http://example.com/\r\nX-Injected: 1",
            "http://example.com/\u0000evil",
            "http://user:pass@example.com/book",
            "http://evil.example@127.0.0.1/secret",
            "http://@example.com/book",
        )
        for (u in badSyntaxUrls) {
            assertFailsWith<SsrfBlockedException>("Expected URL syntax to be blocked: $u") {
                SsrfGuard.validateUrlSyntax(u)
            }
        }

        val badLiteralUrls = listOf(
            "http://127.0.0.1/secret",
            "http://127.1/secret",
            "http://0x7f000001/secret",
            "http://2130706433/secret",
            "http://0177.0.0.1/secret",
            "http://0177.1/secret",
            "http://0x7f.0.0.1/secret",
            "http://100.64.0.1/meta",
            "http://169.254.169.254/latest/meta-data/",
            "http://[::1]/secret",
            "http://[fd00:ec2::254]/latest/meta-data/",
            "http://[::ffff:127.0.0.1]/secret",
            "http://[fe80::1%25eth0]/secret",
        )
        for (u in badLiteralUrls) {
            assertFailsWith<SsrfBlockedException>("Expected literal URL to be blocked: $u") {
                SsrfGuard.validateUrl(u, allowPrivateHosts = false)
            }
        }

        val ok = SsrfGuard.validateUrl("https://example.com/chapter/1", allowPrivateHosts = false)
        assertEquals("example.com", ok.host)
        val localAllowed = SsrfGuard.validateUrl("http://127.0.0.1:8080/test", allowPrivateHosts = true)
        assertEquals("127.0.0.1", localAllowed.host)
    }

    @Test
    fun `SafeDns rejects mixed public and private results and allows only when explicitly enabled`() {
        val mixedDns = Dns {
            listOf(
                InetAddress.getByName("93.184.216.34"),
                InetAddress.getByName("100.64.0.1"),
            )
        }
        val strict = SafeDns(delegate = mixedDns, allowPrivateHosts = false)
        assertFailsWith<SsrfBlockedException> { strict.lookup("rebind.example") }

        val permissive = SafeDns(delegate = mixedDns, allowPrivateHosts = true)
        assertEquals(2, permissive.lookup("rebind.example").size)

        val emptyDns = SafeDns(delegate = Dns { emptyList() }, allowPrivateHosts = true)
        assertFailsWith<SsrfBlockedException> { emptyDns.lookup("missing.example") }
    }

    @Test
    fun `SingleFlight deduplicates concurrent calls, propagates errors, and cleans up keys`() = runBlocking {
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
        assertEquals(0, sf.inFlightCount())
        assertTrue(results.all { it == "chapter-content" })

        // Error propagation + cleanup so subsequent retry runs fresh
        val errRuns = AtomicInteger(0)
        val errResults = (1..3).map {
            async {
                runCatching {
                    sf.execute("err-key") {
                        errRuns.incrementAndGet()
                        delay(40)
                        throw IllegalStateException("upstream-500")
                    }
                }
            }
        }.awaitAll()
        assertEquals(1, errRuns.get())
        assertEquals(0, sf.inFlightCount())
        assertTrue(errResults.all { it.exceptionOrNull() is IllegalStateException })

        val retry = sf.execute("err-key") { "recovered" }
        assertEquals("recovered", retry)
        assertEquals(0, sf.inFlightCount())
    }

    @Test
    fun `SingleFlight cancelling one waiter does not cancel leader and leader cancel cleans up`() = runBlocking {
        val sf = SingleFlight<String, String>()
        val leaderStarted = CompletableDeferred<Unit>()
        val releaseLeader = CompletableDeferred<Unit>()

        val leader = async {
            sf.execute("shared-key") {
                leaderStarted.complete(Unit)
                releaseLeader.await()
                "ok"
            }
        }
        leaderStarted.await()

        val cancelledWaiter = async {
            sf.execute("shared-key") { "should-not-run" }
        }
        val patientWaiter = async {
            sf.execute("shared-key") { "should-not-run" }
        }
        delay(20)
        cancelledWaiter.cancel()
        assertFailsWith<CancellationException> { cancelledWaiter.await() }

        releaseLeader.complete(Unit)
        assertEquals("ok", leader.await())
        assertEquals("ok", patientWaiter.await())
        assertEquals(0, sf.inFlightCount())

        // Leader cancellation propagates and removes key
        val cancelLeaderStarted = CompletableDeferred<Unit>()
        val neverEnding = async {
            sf.execute("cancel-key") {
                cancelLeaderStarted.complete(Unit)
                delay(10_000)
                "never"
            }
        }
        cancelLeaderStarted.await()
        val follower = async {
            runCatching { sf.execute("cancel-key") { "should-not-run" } }
        }
        delay(20)
        neverEnding.cancel()
        assertTrue(follower.await().exceptionOrNull() is CancellationException)
        assertEquals(0, sf.inFlightCount())
        assertFalse(sf.isInFlight("cancel-key"))
    }
}
