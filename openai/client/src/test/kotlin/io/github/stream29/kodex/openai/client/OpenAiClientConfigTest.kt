package io.github.stream29.kodex.openai.client

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val openAiClientConfigTest by testSuite {
    test("uses the Kodex-maintained compatible API client version") {
        val config = OpenAiClientConfig()

        assertEquals("0.177.4", KodexCompatibleApiClientVersion)
        assertEquals(KodexCompatibleApiClientVersion, config.clientVersion)
        assertEquals(
            "codex_cli_rs/$KodexCompatibleApiClientVersion (Kodex)",
            config.userAgent,
        )
        assertEquals(90_000, config.requestTimeoutMillis)
        assertEquals(600_000, config.imageRequestTimeoutMillis)
        assertEquals(600_000, config.sseSocketTimeoutMillis)
        assertEquals(75_000, config.sseIdleTimeoutMillis)
        assertEquals(20, config.remoteCompactionMaxRetries)
        assertTrue(config.responsesWebSocketEnabled)
        assertTrue(config.responsesWebSocketEndpointOverrides.isEmpty())
    }

    test("validates responses WebSocket endpoint overrides and rejects non-loopback production enables") {
        val defaultCodex = OpenAiCompressionEndpoint.parse("https://chatgpt.com/backend-api/codex")
        val relay = OpenAiCompressionEndpoint.parse("https://code4ai.top/v1")
        val loopback = OpenAiCompressionEndpoint.parseLoopbackHttp("http://127.0.0.1:18080/backend-api/codex")

        val disabledDefault = OpenAiClientConfig(
            responsesWebSocketEndpointOverrides = mapOf(defaultCodex to false, relay to false),
        )
        assertFalse(disabledDefault.responsesWebSocketEndpointOverrides.getValue(defaultCodex))
        assertFalse(disabledDefault.responsesWebSocketEndpointOverrides.getValue(relay))

        val enabledLoopback = OpenAiClientConfig(
            responsesWebSocketEndpointOverrides = mapOf(loopback to true),
        )
        assertTrue(enabledLoopback.responsesWebSocketEndpointOverrides.getValue(loopback))

        for (disallowedEnable in listOf(
            OpenAiCompressionEndpoint.parse("https://code4ai.top/v1"),
            OpenAiCompressionEndpoint.parse("https://api.openai.com/v1"),
            OpenAiCompressionEndpoint.parse("https://evil-chatgpt.com/backend-api/codex"),
        )) {
            assertFailsWith<IllegalArgumentException>("Expected rejection for enabling $disallowedEnable") {
                OpenAiClientConfig(responsesWebSocketEndpointOverrides = mapOf(disallowedEnable to true))
            }
        }

        for (invalidLoopback in listOf(
            "http://example.com/v1",
            "http://user:pass@127.0.0.1:8080/v1",
            "http://127.0.0.1:8080/v1?x=1",
            "http://127.0.0.1:8080/v1#frag",
            "http://127.0.0.1:8080/*",
        )) {
            assertFailsWith<IllegalArgumentException>("Expected rejection for $invalidLoopback") {
                OpenAiCompressionEndpoint.parseLoopbackHttp(invalidLoopback)
            }
        }
    }

    test("rejects invalid streaming timeout configuration") {
        assertFailsWith<IllegalArgumentException> {
            OpenAiClientConfig(sseSocketTimeoutMillis = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            OpenAiClientConfig(sseIdleTimeoutMillis = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            OpenAiClientConfig(remoteCompactionMaxRetries = -1)
        }
    }

    test("image timeout is independent of ordinary and streaming timeouts") {
        val config = OpenAiClientConfig(imageRequestTimeoutMillis = 120_000)
        assertEquals(120_000, config.imageRequestTimeoutMillis)
        assertEquals(90_000, config.requestTimeoutMillis)
        assertEquals(600_000, config.sseSocketTimeoutMillis)
        assertEquals(75_000, config.sseIdleTimeoutMillis)
        assertEquals(OpenAiClientRetryConfig(), config.retry)
    }

    test("rejects non-positive image timeout configuration") {
        for (timeout in listOf(0L, -1L)) {
            assertFailsWith<IllegalArgumentException> {
                OpenAiClientConfig(imageRequestTimeoutMillis = timeout)
            }
        }
    }
}
