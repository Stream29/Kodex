package io.github.stream29.kodex.openai.client

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.ProviderTarget
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

private const val SyntheticCompressionToken = "sk-proj-synthetic-compression-token-123456"

val openAiHttpCompressionTest by testSuite {
    test("endpoint normalization canonicalizes host case, default port, and trailing slash while rejecting invalid forms") {
        assertTrue(OpenAiClientConfig().requestCompressionOverrides.isEmpty())

        val canonical = OpenAiCompressionEndpoint.parse("https://chatgpt.com/backend-api/codex")
        assertEquals("https", canonical.scheme)
        assertEquals("chatgpt.com", canonical.host)
        assertEquals(443, canonical.effectivePort)
        assertEquals("/backend-api/codex", canonical.basePath)

        assertEquals(canonical, OpenAiCompressionEndpoint.parse("HTTPS://CHATGPT.COM:443/backend-api/codex/"))
        assertEquals(
            OpenAiCompressionEndpoint.parse("https://example.test"),
            OpenAiCompressionEndpoint.parse("https://EXAMPLE.TEST:443/"),
        )
        assertNotEquals(canonical, OpenAiCompressionEndpoint.parse("https://chatgpt.com:8443/backend-api/codex"))
        assertNotEquals(canonical, OpenAiCompressionEndpoint.parse("https://chatgpt.com/Backend-Api/codex"))
        assertNotEquals(canonical, OpenAiCompressionEndpoint.parse("https://chatgpt.com/v1"))

        val loopbackDefaultPort = OpenAiCompressionEndpoint.parseLoopbackHttp("http://127.0.0.1/v1/")
        assertEquals(
            loopbackDefaultPort,
            OpenAiCompressionEndpoint.parseLoopbackHttp("http://127.0.0.1:80/v1"),
        )
        assertEquals(
            8080,
            OpenAiCompressionEndpoint.parseLoopbackHttp("http://[::1]:8080/v1/").effectivePort,
        )

        val rejectedPublicUrls = listOf(
            "",
            "   ",
            " https://chatgpt.com/backend-api/codex",
            "http://chatgpt.com/backend-api/codex",
            "http://127.0.0.1:8080/v1",
            "ftp://chatgpt.com/backend-api/codex",
            "https://user@chatgpt.com/backend-api/codex",
            "https://user:pass@chatgpt.com/backend-api/codex",
            "https://@chatgpt.com/backend-api/codex",
            "https://chatgpt.com/backend-api/codex?a=1",
            "https://chatgpt.com/backend-api/codex?",
            "https://chatgpt.com/backend-api/codex#frag",
            "https://chatgpt.com/backend-api/codex#",
            "https://*.chatgpt.com/backend-api/codex",
            "https://chatgpt.com/backend-api/*",
            "https://chatgpt.com/backend-api/./codex",
            "https://chatgpt.com/backend-api/../backend-api/codex",
            "https://chatgpt.com/backend-api//codex",
            "https://chatgpt.com/backend-api/codex//",
            "https://chatgpt.com/backend-api/%2e%2e/codex",
            "https://chatgpt.com/backend-api\\codex",
            "https://chatgpt.com./backend-api/codex",
            "https://chatgpt.com:/backend-api/codex",
            "https://chatgpt.com:0/backend-api/codex",
            "https://chatgpt.com:70000/backend-api/codex",
        )
        for (invalid in rejectedPublicUrls) {
            assertFailsWith<IllegalArgumentException>("Expected rejection for: $invalid") {
                OpenAiCompressionEndpoint.parse(invalid)
            }
        }
        assertFailsWith<IllegalArgumentException> {
            OpenAiCompressionEndpoint.parseLoopbackHttp("http://example.com/v1")
        }
    }

    test("routing truth table enforces exact Codex match, rejects spoofed suffixes and non-default ports/paths, and honors precedence") {
        val availableZstd = ProbedOpenAiZstdSupport(probeNative = {})
        val unavailableZstd = ProbedOpenAiZstdSupport(probeNative = { throw UnsatisfiedLinkError() }, onUnavailable = {})

        fun decide(
            rawBaseUrl: String,
            target: ProviderTarget = ProviderTarget(rawBaseUrl, SyntheticCompressionToken, "acct_1"),
            overrides: Map<OpenAiCompressionEndpoint, OpenAiRequestCompression> = emptyMap(),
            rejected: Set<OpenAiCompressionEndpoint> = emptySet(),
            zstd: OpenAiZstdSupport = availableZstd,
        ): CompressionPolicyDecision = selectResponsesRequestCompression(
            target = target,
            overrides = overrides,
            rejectedEndpoints = rejected,
            zstdSupport = zstd,
        )

        // Built-in default: exact Codex endpoint with a non-blank chatGptAccountId
        assertEquals(
            CompressionPolicyDecision(OpenAiRequestCompression.Zstd, null),
            decide("https://CHATGPT.COM:443/backend-api/codex/"),
        )
        assertEquals(
            CompressionPolicyDecision(OpenAiRequestCompression.Zstd, null),
            decide(
                "https://chatgpt.com/backend-api/codex",
                target = ProviderTarget("https://chatgpt.com/backend-api/codex", SyntheticCompressionToken, chatGptAccountId = "acct_1"),
            ),
        )

        // Missing subscription evidence -> identity
        assertEquals(
            CompressionPolicyDecision(OpenAiRequestCompression.Identity, null),
            decide("https://chatgpt.com/backend-api/codex", target = ProviderTarget("https://chatgpt.com/backend-api/codex", SyntheticCompressionToken)),
        )
        for (missingAccount in listOf(null, "", "   ")) {
            assertEquals(
                CompressionPolicyDecision(OpenAiRequestCompression.Identity, null),
                decide(
                    "https://chatgpt.com/backend-api/codex",
                    target = ProviderTarget("https://chatgpt.com/backend-api/codex", SyntheticCompressionToken, chatGptAccountId = missingAccount),
                ),
            )
        }

        // Spoofed suffix domains, non-default ports/paths/schemes, standard /v1, code4ai -> identity
        val nonMatchingUrls = listOf(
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
            "https://chatgpt.com/backend-api/codex?query=1",
        )
        for (url in nonMatchingUrls) {
            assertEquals(
                CompressionPolicyDecision(OpenAiRequestCompression.Identity, null),
                decide(
                    url,
                    target = ProviderTarget(url, SyntheticCompressionToken, chatGptAccountId = "acct_1"),
                ),
                "Expected identity for $url",
            )
        }

        // Explicit overrides take precedence over built-in default
        val relayEndpoint = OpenAiCompressionEndpoint.parse("https://code4ai.top/v1")
        assertEquals(
            CompressionPolicyDecision(OpenAiRequestCompression.Gzip, null),
            decide("https://CODE4AI.TOP:443/v1/", overrides = mapOf(relayEndpoint to OpenAiRequestCompression.Gzip)),
        )
        assertEquals(
            CompressionPolicyDecision(OpenAiRequestCompression.Identity, null),
            decide(
                "https://chatgpt.com/backend-api/codex",
                overrides = mapOf(DefaultCodexResponsesEndpoint to OpenAiRequestCompression.Identity),
            ),
        )

        // Unavailable zstd downgrades both override and built-in default to identity with reason
        assertEquals(
            CompressionPolicyDecision(OpenAiRequestCompression.Identity, OpenAiCompressionDowngradeReason.ZstdUnavailable),
            decide("https://chatgpt.com/backend-api/codex", zstd = unavailableZstd),
        )
        assertEquals(
            CompressionPolicyDecision(OpenAiRequestCompression.Identity, OpenAiCompressionDowngradeReason.ZstdUnavailable),
            decide(
                "https://code4ai.top/v1",
                overrides = mapOf(relayEndpoint to OpenAiRequestCompression.Zstd),
                zstd = unavailableZstd,
            ),
        )
        assertEquals(
            CompressionPolicyDecision(OpenAiRequestCompression.Gzip, null),
            decide(
                "https://code4ai.top/v1",
                overrides = mapOf(relayEndpoint to OpenAiRequestCompression.Gzip),
                zstd = unavailableZstd,
            ),
        )

        // Rejection record takes highest precedence over explicit override and built-in default
        assertEquals(
            CompressionPolicyDecision(OpenAiRequestCompression.Identity, OpenAiCompressionDowngradeReason.EndpointRejected),
            decide(
                "https://code4ai.top/v1",
                overrides = mapOf(relayEndpoint to OpenAiRequestCompression.Gzip),
                rejected = setOf(relayEndpoint),
            ),
        )
        assertEquals(
            CompressionPolicyDecision(OpenAiRequestCompression.Identity, OpenAiCompressionDowngradeReason.EndpointRejected),
            decide(
                "https://chatgpt.com/backend-api/codex",
                rejected = setOf(DefaultCodexResponsesEndpoint),
            ),
        )
    }
}
