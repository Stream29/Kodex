package io.github.stream29.kodex.auth

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val trustedProxyTest by testSuite {
    test("TrustedProxyAllowlist matches IPv4/IPv6 CIDRs, IPv4-mapped IPv6, and rejects invalid entries") {
        val allowlist = TrustedProxyAllowlist(listOf("127.0.0.1/32", "10.20.0.0/16", "::1/128", "fc00::/7"))
        assertTrue(allowlist.isTrusted("127.0.0.1"))
        assertTrue(allowlist.isTrusted("::ffff:127.0.0.1"))
        assertTrue(allowlist.isTrusted("10.20.30.40"))
        assertFalse(allowlist.isTrusted("10.21.0.1"))
        assertTrue(allowlist.isTrusted("::1"))
        assertTrue(allowlist.isTrusted("[::1]"))
        assertTrue(allowlist.isTrusted("fd12:3456:789a::1"))
        assertFalse(allowlist.isTrusted("2001:db8::1"))
        assertFalse(allowlist.isTrusted("evil.example"))
        assertFalse(allowlist.isTrusted(null))

        assertFailsWith<IllegalArgumentException> {
            TrustedProxyAllowlist(listOf("not-an-ip/24"))
        }
        assertFailsWith<IllegalArgumentException> {
            TrustedProxyAllowlist(listOf("10.0.0.0/33"))
        }
    }

    test("originsMatch normalizes default ports and rejects mismatched or malformed origins") {
        assertTrue(originsMatch("https://kodex.example.com", "https://kodex.example.com:443"))
        assertTrue(originsMatch("HTTPS://KODEX.EXAMPLE.COM:443", "https://kodex.example.com"))
        assertTrue(originsMatch("http://127.0.0.1:80", "http://127.0.0.1"))
        assertTrue(originsMatch("https://127.0.0.1:8443", "https://127.0.0.1:8443"))
        assertFalse(originsMatch("http://kodex.example.com", "https://kodex.example.com"))
        assertFalse(originsMatch("https://evil.example", "https://kodex.example.com"))
        assertFalse(originsMatch("https://kodex.example.com:8443", "https://kodex.example.com:8444"))
        assertFalse(originsMatch("https://kodex.example.com/path", "https://kodex.example.com"))
        assertFalse(originsMatch("null", "https://kodex.example.com"))
    }

    test("isLoopbackHost accepts IPv4, IPv6, and localhost loopbacks and rejects non-loopback hosts") {
        for (host in listOf("localhost", "LOCALHOST", "127.0.0.1", "127.255.0.1", "::1", "[::1]", "0:0:0:0:0:0:0:1", "[::ffff:127.0.0.1]")) {
            assertTrue(isLoopbackHost(host), "Expected loopback for '$host'")
        }
        for (host in listOf("", "   ", "0.0.0.0", "192.168.1.1", "::", "2001:db8::1", "localhost.evil.com", "example.com")) {
            assertFalse(isLoopbackHost(host), "Expected non-loopback for '$host'")
        }
    }
}
