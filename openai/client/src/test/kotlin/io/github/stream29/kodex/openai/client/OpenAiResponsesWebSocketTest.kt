package io.github.stream29.kodex.openai.client

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import kotlin.test.assertEquals
import kotlin.test.assertIs

val openAiResponsesWebSocketTest by testSuite {
    test("WS routing truth table enforces ChatGptOAuth exact match, L0 locks, master switch, and canonical WS URLs") {
        val loopback = OpenAiCompressionEndpoint.parseLoopbackHttp("http://127.0.0.1:18080/backend-api/codex")
        val loopbackWithResponses = OpenAiCompressionEndpoint.parseLoopbackHttp("http://127.0.0.1:18080/responses")
        val ipv6Loopback = OpenAiCompressionEndpoint.parseLoopbackHttp("http://[::1]:18080/v1")

        val defaultEnabled = assertIs<WebSocketPolicyDecision.Enabled>(
            selectResponsesWebSocketPolicy(
                configEnabled = true,
                overrides = emptyMap(),
                protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                rawBaseUrl = "HTTPS://CHATGPT.COM:443/backend-api/codex/",
                store = false,
                turnDisabled = false,
            ),
        )
        assertEquals("wss://chatgpt.com/backend-api/codex/responses", defaultEnabled.wsUrl)

        assertEquals(
            "ws://127.0.0.1:18080/backend-api/codex/responses",
            buildResponsesWebSocketUrl(loopback),
        )
        assertEquals(
            "ws://127.0.0.1:18080/responses",
            buildResponsesWebSocketUrl(loopbackWithResponses),
        )
        assertEquals(
            "ws://[::1]:18080/v1/responses",
            buildResponsesWebSocketUrl(ipv6Loopback),
        )

        // Master switch disabled always wins, even over explicit loopback override.
        assertEquals(
            WebSocketPolicyDecision.Disabled,
            selectResponsesWebSocketPolicy(
                configEnabled = false,
                overrides = mapOf(loopback to true, DefaultCodexResponsesEndpoint to true),
                protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                rawBaseUrl = "https://chatgpt.com/backend-api/codex",
                store = false,
                turnDisabled = false,
            ),
        )

        // Explicit endpoint false disables default Codex endpoint.
        assertEquals(
            WebSocketPolicyDecision.Disabled,
            selectResponsesWebSocketPolicy(
                configEnabled = true,
                overrides = mapOf(DefaultCodexResponsesEndpoint to false),
                protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                rawBaseUrl = "https://chatgpt.com/backend-api/codex",
                store = false,
                turnDisabled = false,
            ),
        )

        // CodexApi and Unknown are locked to L0 even on DefaultCodexResponsesEndpoint or loopback override.
        for (protocol in OpenAiResponsesProtocol.entries - OpenAiResponsesProtocol.ChatGptOAuth) {
            assertEquals(
                WebSocketPolicyDecision.Disabled,
                selectResponsesWebSocketPolicy(
                    configEnabled = true,
                    overrides = mapOf(DefaultCodexResponsesEndpoint to true, loopback to true),
                    protocol = protocol,
                    rawBaseUrl = "https://chatgpt.com/backend-api/codex",
                    store = false,
                    turnDisabled = false,
                ),
            )
            assertEquals(
                WebSocketPolicyDecision.Disabled,
                selectResponsesWebSocketPolicy(
                    configEnabled = true,
                    overrides = mapOf(loopback to true),
                    protocol = protocol,
                    rawBaseUrl = "http://127.0.0.1:18080/backend-api/codex",
                    store = false,
                    turnDisabled = false,
                ),
            )
        }

        // store=true and turnDisabled=true stay on HTTP SSE.
        assertEquals(
            WebSocketPolicyDecision.Disabled,
            selectResponsesWebSocketPolicy(
                configEnabled = true,
                overrides = emptyMap(),
                protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                rawBaseUrl = "https://chatgpt.com/backend-api/codex",
                store = true,
                turnDisabled = false,
            ),
        )
        assertEquals(
            WebSocketPolicyDecision.Disabled,
            selectResponsesWebSocketPolicy(
                configEnabled = true,
                overrides = emptyMap(),
                protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                rawBaseUrl = "https://chatgpt.com/backend-api/codex",
                store = false,
                turnDisabled = true,
            ),
        )

        // Spoofed domains, non-default ports/paths, relay hosts, and non-canonical URLs stay disabled.
        val rejectedUrls = listOf(
            "https://evil-chatgpt.com/backend-api/codex",
            "https://sub.chatgpt.com/backend-api/codex",
            "https://chatgpt.com.evil.test/backend-api/codex",
            "https://chatgpt.com:8443/backend-api/codex",
            "https://chatgpt.com/v1",
            "https://chatgpt.com/backend-api/codex/extra",
            "https://chatgpt.com/Backend-Api/codex",
            "http://chatgpt.com/backend-api/codex",
            "https://api.openai.com/v1",
            "https://code4ai.top/v1",
            "https://user:pass@chatgpt.com/backend-api/codex",
            "https://chatgpt.com/backend-api/codex?q=1",
            "https://chatgpt.com/backend-api/codex#frag",
            "https://*.chatgpt.com/backend-api/codex",
            "http://127.0.0.1:18080/backend-api/codex",
        )
        for (url in rejectedUrls) {
            assertEquals(
                WebSocketPolicyDecision.Disabled,
                selectResponsesWebSocketPolicy(
                    configEnabled = true,
                    overrides = emptyMap(),
                    protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                    rawBaseUrl = url,
                    store = false,
                    turnDisabled = false,
                ),
                "Expected WS disabled for $url",
            )
        }
    }
}
