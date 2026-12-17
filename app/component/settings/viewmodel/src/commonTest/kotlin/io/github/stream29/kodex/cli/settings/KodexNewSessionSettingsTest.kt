package io.github.stream29.kodex.cli.settings

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ServiceTier
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

@OptIn(ExperimentalSerializationApi::class)
val kodexNewSessionSettingsTest by testSuite {
    val json = Json { encodeDefaults = true }

    test("defaults use the canonical Responses provider and optional environment") {
        val serializer = KodexNewSessionSettings.serializer()
        val defaults = KodexNewSessionSettings()
        assertNull(defaults.defaultEnvironmentId)
        val provider = defaults.providerConfig as AgentProviderSelection.Responses
        assertNull(provider.providerId)
        assertEquals(OpenAiModelId("gpt-6.2-sol"), provider.model)
        assertEquals(ReasoningEffort.Medium, provider.reasoningEffort)
        assertEquals(ServiceTier.Default, provider.serviceTier)
        assertEquals("io.github.stream29.kodex.cli.settings.KodexNewSessionSettings", serializer.descriptor.serialName)
        val golden = """{"defaultEnvironmentId":null,"providerConfig":{"type":"responses","providerId":null,"model":"gpt-6.2-sol","reasoningEffort":"medium","serviceTier":"default"}}"""
        assertEquals(golden, json.encodeToString(serializer, defaults))
        assertEquals(defaults, json.decodeFromString(serializer, golden))
        assertEquals(defaults, json.decodeFromString(serializer, "{}"))
    }

    test("ultrafast defaults and explicit providerId round trip") {
        val serializer = KodexNewSessionSettings.serializer()
        val configured = KodexNewSessionSettings(
            providerConfig = AgentProviderSelection.Responses(
                providerId = "prov-relay",
                model = OpenAiModelId("gpt-6-astra"),
                serviceTier = ServiceTier.Ultrafast,
            ),
        )
        val golden = """{"defaultEnvironmentId":null,"providerConfig":{"type":"responses","providerId":"prov-relay","model":"gpt-6-astra","reasoningEffort":"medium","serviceTier":"ultrafast"}}"""
        assertEquals(golden, json.encodeToString(serializer, configured))
        assertEquals(configured, json.decodeFromString(serializer, golden))
        assertEquals(
            ServiceTier.Default,
            (json.decodeFromString(serializer, """{"providerConfig":{"type":"responses","model":"gpt-6-astra"}}""").providerConfig as AgentProviderSelection.Responses).serviceTier,
        )
    }

    test("legacy question mode does not change defaults or survive encoding") {
        val serializer = KodexNewSessionSettings.serializer()
        val configured = KodexNewSessionSettings(
            providerConfig = AgentProviderSelection.Responses(
                model = OpenAiModelId("selected"),
                reasoningEffort = ReasoningEffort.High,
                serviceTier = ServiceTier.Fast,
            ),
        )
        val golden = """{"defaultEnvironmentId":null,"providerConfig":{"type":"responses","providerId":null,"model":"selected","reasoningEffort":"high","serviceTier":"priority"}}"""
        assertEquals(golden, json.encodeToString(serializer, configured))
        assertEquals(configured, json.decodeFromString(serializer, golden))
        assertEquals(
            configured,
            json.decodeFromString(serializer, """{"providerConfig":{"type":"responses","model":"selected","reasoningEffort":"high","serviceTier":"priority"},"requestUserInputMode":"no_question"}"""),
        )
        assertFailsWith<IllegalArgumentException> { OpenAiModelId(" ") }
    }

    test("ACP defaults round trip with their own environment and overrides") {
        val serializer = KodexNewSessionSettings.serializer()
        val configured = KodexNewSessionSettings(
            defaultEnvironmentId = "remote",
            providerConfig = AgentProviderConfig.Acp("client", mapOf("mode" to "review")),
        )
        val golden = """{"defaultEnvironmentId":"remote","providerConfig":{"type":"acp","clientConfigId":"client","configOverrides":{"mode":"review"}}}"""
        assertEquals(golden, json.encodeToString(serializer, configured))
        assertEquals(configured, json.decodeFromString(serializer, golden))
    }
}
