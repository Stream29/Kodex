package io.github.stream29.kodex.rpc.browser

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.backend.BackendBusinessProtocol
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal val cloudBrowserValidationTest by testSuite {
    test("parseCloudSessionStatus decodes authenticated and unauthenticated JSON payloads") {
        val authenticated = parseCloudSessionStatus(
            """
            {
              "authenticated": true,
              "business_protocol": "$BackendBusinessProtocol",
              "backend_url": "https://ignored.example.com",
              "token_label": "my-laptop"
            }
            """.trimIndent(),
        )
        assertTrue(authenticated.authenticated)
        assertEquals(BackendBusinessProtocol, authenticated.businessProtocol)
        assertNull(authenticated.backendUrl)
        assertEquals("my-laptop", authenticated.tokenLabel)
        assertFalse(authenticated.hostManagedAuth)

        val desktopHostManaged = parseCloudSessionStatus(
            """
            {
              "authenticated": true,
              "business_protocol": "$BackendBusinessProtocol",
              "backend_url": "https://kodex.example.com:8443/base",
              "token_label": "kodex.example.com:8443",
              "hostManagedAuth": true
            }
            """.trimIndent(),
        )
        assertTrue(desktopHostManaged.authenticated)
        assertEquals(BackendBusinessProtocol, desktopHostManaged.businessProtocol)
        assertEquals("https://kodex.example.com:8443/base", desktopHostManaged.backendUrl)
        assertEquals("kodex.example.com:8443", desktopHostManaged.tokenLabel)
        assertTrue(desktopHostManaged.hostManagedAuth)

        val hostManagedNull = parseCloudSessionStatus(
            """{"authenticated":true,"business_protocol":"$BackendBusinessProtocol","hostManagedAuth":null}""",
        )
        assertFalse(hostManagedNull.hostManagedAuth)

        val unauthenticatedOmitted = parseCloudSessionStatus(
            """{"authenticated":false,"business_protocol":"$BackendBusinessProtocol"}""",
        )
        assertFalse(unauthenticatedOmitted.authenticated)
        assertEquals(BackendBusinessProtocol, unauthenticatedOmitted.businessProtocol)
        assertNull(unauthenticatedOmitted.tokenLabel)

        val unauthenticatedExplicitNulls = parseCloudSessionStatus(
            """{"authenticated":false,"business_protocol":"$BackendBusinessProtocol","token_label":null,"extra_field":123}""",
        )
        assertFalse(unauthenticatedExplicitNulls.authenticated)
        assertNull(unauthenticatedExplicitNulls.tokenLabel)
    }

    test("parseCloudSessionStatus rejects malformed JSON and invalid field types") {
        for (invalid in listOf(
            "",
            "not json",
            "[]",
            """{"business_protocol":"$BackendBusinessProtocol"}""",
            """{"authenticated":"true","business_protocol":"$BackendBusinessProtocol"}""",
            """{"authenticated":true}""",
            """{"authenticated":true,"business_protocol":""}""",
            """{"authenticated":true,"business_protocol":8}""",
            """{"authenticated":true,"business_protocol":"$BackendBusinessProtocol","token_label":true}""",
            """{"authenticated":true,"business_protocol":"$BackendBusinessProtocol","hostManagedAuth":"true"}""",
            """{"authenticated":true,"business_protocol":"$BackendBusinessProtocol","hostManagedAuth":1}""",
        )) {
            assertFailsWith<IllegalStateException> { parseCloudSessionStatus(invalid) }
        }
    }

    test("cloudWebSocketUrl converts https to wss and http to ws with protocol query") {
        assertEquals(
            "wss://kodex.example.com/rpc/v1?protocol=$BackendBusinessProtocol",
            cloudWebSocketUrl("https://kodex.example.com", BackendBusinessProtocol),
        )
        assertEquals(
            "wss://kodex.example.com:8443/rpc/v1?protocol=$BackendBusinessProtocol",
            cloudWebSocketUrl("https://kodex.example.com:8443", BackendBusinessProtocol),
        )
        assertEquals(
            "ws://127.0.0.1:8080/rpc/v1?protocol=$BackendBusinessProtocol",
            cloudWebSocketUrl("http://127.0.0.1:8080", BackendBusinessProtocol),
        )
        assertEquals(
            "ws://[::1]:8080/rpc/v1?protocol=$BackendBusinessProtocol",
            cloudWebSocketUrl("http://[::1]:8080", BackendBusinessProtocol),
        )
    }

    test("cloudWebSocketUrl rejects invalid schemes, malformed origins, and protocol mismatch") {
        for (invalidOrigin in listOf(
            "",
            "null",
            "ws://kodex.example.com",
            "wss://kodex.example.com",
            "ftp://kodex.example.com",
            "file:///tmp",
            "https://",
            "https://kodex.example.com/",
            "https://kodex.example.com/path",
            "https://kodex.example.com?x=1",
            "https://kodex.example.com#frag",
            "https://user:pass@kodex.example.com",
            "https://kodex.example.com:0",
            "https://kodex.example.com:65536",
            "https://kodex.example.com:080",
            "https://kodex.example.com:abc",
        )) {
            assertFailsWith<IllegalArgumentException> {
                cloudWebSocketUrl(invalidOrigin, BackendBusinessProtocol)
            }
        }

        for (wrongProtocol in listOf("", "0.7.9", "0.10.0", "1.0.0")) {
            assertFailsWith<IllegalArgumentException> {
                cloudWebSocketUrl("https://kodex.example.com", wrongProtocol)
            }
        }
    }

    test("onboarding uses the direct origin or the public upstream base, never a desktop relay origin") {
        val relayOrigin = "http://127.0.0.1:8049"
        val directOrigin = "https://direct.example.com"
        val session = CloudSessionStatus(authenticated = true, businessProtocol = BackendBusinessProtocol)
        assertEquals(directOrigin, cloudBackendUrlForOnboarding(directOrigin, session))
        val upstreamBase = "https://upstream.example.com:8443/base"
        val relay = session.copy(hostManagedAuth = true, backendUrl = upstreamBase)
        assertEquals(upstreamBase, cloudBackendUrlForOnboarding(relayOrigin, relay))
        assertNull(cloudBackendUrlForOnboarding(relayOrigin, relay.copy(backendUrl = null)))

        for (metadata in listOf(
            "123", "null", "\"file:///tmp\"", "\"https://user:pass@upstream.example.com\"",
            "\"https://upstream.example.com/base?ticket=secret\"", "\"https://upstream.example.com/#secret\"",
        )) {
            val parsed = parseCloudSessionStatus(
                """{"authenticated":true,"business_protocol":"$BackendBusinessProtocol","hostManagedAuth":true,"backend_url":$metadata}""",
            )
            assertTrue(parsed.authenticated)
            assertTrue(parsed.hostManagedAuth)
            assertNull(cloudBackendUrlForOnboarding(relayOrigin, parsed))
        }
    }

    test("parseCloudErrorMessage extracts error string when present") {
        assertEquals("Invalid token", parseCloudErrorMessage("""{"error":"Invalid token"}"""))
        assertNull(parseCloudErrorMessage("""{"error":""}"""))
        assertNull(parseCloudErrorMessage("""{"detail":"other"}"""))
        assertNull(parseCloudErrorMessage("plain text"))
        assertNull(parseCloudErrorMessage(""))
    }

    test("encodeCloudLoginRequest serializes token JSON object") {
        assertEquals("""{"token":"secret-token"}""", encodeCloudLoginRequest("secret-token"))
    }
}
