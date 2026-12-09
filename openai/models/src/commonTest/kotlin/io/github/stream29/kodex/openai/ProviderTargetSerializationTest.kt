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

    test("CustomModelSpec round-trips JSON and validates fields") {
        val full = CustomModelSpec(
            id = "custom/gpt-6.2-sol",
            contextWindowTokens = 1_000_000L,
            effectiveContextWindowPercent = 90L,
        )
        val encoded = OpenAiJsonCodec.encodeToString(CustomModelSpec.serializer(), full)
        val decoded = OpenAiJsonCodec.decodeFromString(CustomModelSpec.serializer(), encoded)
        assertEquals(full, decoded)

        val minimal = OpenAiJsonCodec.decodeFromString(
            CustomModelSpec.serializer(),
            """{"id":"my-model"}""",
        )
        assertEquals(CustomModelSpec(id = "my-model"), minimal)

        assertFailsWith<IllegalArgumentException> { CustomModelSpec(id = " ") }
        assertFailsWith<IllegalArgumentException> { CustomModelSpec(id = "m", contextWindowTokens = 0L) }
        assertFailsWith<IllegalArgumentException> { CustomModelSpec(id = "m", effectiveContextWindowPercent = 0L) }
        assertFailsWith<IllegalArgumentException> { CustomModelSpec(id = "m", effectiveContextWindowPercent = 101L) }
    }
}
