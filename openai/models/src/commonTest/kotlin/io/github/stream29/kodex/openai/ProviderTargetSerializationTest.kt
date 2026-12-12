package io.github.stream29.kodex.openai

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

val providerTargetSerializationTest by testSuite {
    test("ProviderTarget validates non-blank baseUrl and bearerToken") {
        val target = ProviderTarget(
            baseUrl = "https://relay.example.com/v1",
            bearerToken = "sk-test-token",
        )
        assertEquals("https://relay.example.com/v1", target.baseUrl)
        assertEquals("sk-test-token", target.bearerToken)
        assertNull(target.chatGptAccountId)
        assertNull(target.accountBaseUrl)

        assertFailsWith<IllegalArgumentException> {
            ProviderTarget(baseUrl = "   ", bearerToken = "sk-test")
        }
        assertFailsWith<IllegalArgumentException> {
            ProviderTarget(baseUrl = "https://relay.example.com/v1", bearerToken = "")
        }
    }

    test("ProviderModelOverrideRule round-trips JSON and validates fields") {
        val full = ProviderModelOverrideRule(
            pattern = "custom/*",
            contextWindow = 1_000_000L,
            effectiveContextWindowPercent = 90L,
            autoCompactionTokenLimit = 800_000L,
        )
        val encoded = OpenAiJsonCodec.encodeToString(ProviderModelOverrideRule.serializer(), full)
        val decoded = OpenAiJsonCodec.decodeFromString(ProviderModelOverrideRule.serializer(), encoded)
        assertEquals(full, decoded)

        val minimal = OpenAiJsonCodec.decodeFromString(
            ProviderModelOverrideRule.serializer(),
            """{"pattern":"my-model","contextWindow":256000}""",
        )
        assertEquals(ProviderModelOverrideRule(pattern = "my-model", contextWindow = 256_000L), minimal)

        assertFailsWith<IllegalArgumentException> { ProviderModelOverrideRule(pattern = " ", contextWindow = 100L) }
        assertFailsWith<IllegalArgumentException> { ProviderModelOverrideRule(pattern = " m ", contextWindow = 100L) }
        assertFailsWith<IllegalArgumentException> { ProviderModelOverrideRule(pattern = "m") }
        assertFailsWith<IllegalArgumentException> { ProviderModelOverrideRule(pattern = "m", contextWindow = 0L) }
        assertFailsWith<IllegalArgumentException> { ProviderModelOverrideRule(pattern = "m", effectiveContextWindowPercent = 0L) }
        assertFailsWith<IllegalArgumentException> { ProviderModelOverrideRule(pattern = "m", effectiveContextWindowPercent = 101L) }
        assertFailsWith<IllegalArgumentException> { ProviderModelOverrideRule(pattern = "m", autoCompactionTokenLimit = 0L) }
    }
}
