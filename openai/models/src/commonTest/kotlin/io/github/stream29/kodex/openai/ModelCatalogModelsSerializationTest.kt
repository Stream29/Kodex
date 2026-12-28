package io.github.stream29.kodex.openai

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals

private val json = OpenAiJsonCodec

val modelCatalogModelsSerializationTest by testSuite {
    test("retains raw alias metadata until the protocol is known") {
        val response = json.decodeFromString<ModelsResponse>(
            """
            {
              "models": [{
                "slug": "gpt-test",
                "display_name": "GPT Test",
                "comp_hash": "test-hash",
                "default_reasoning_level": "ultra",
                "supported_reasoning_levels": [
                  {"effort": "max", "description": "Maximum reasoning"},
                  {"effort": "ultra", "description": "Delegated reasoning"},
                  {"effort": "future", "description": "Future reasoning"}
                ]
              }]
            }
            """.trimIndent(),
        )

        val model = response.models.single()
        assertEquals(ReasoningEffort.Custom("ultra"), model.defaultReasoningLevel)
        assertEquals(
            listOf(
                ReasoningEffort.Max,
                ReasoningEffort.Custom("ultra"),
                ReasoningEffort.Custom("future"),
            ),
            model.supportedReasoningLevels.map(ReasoningEffortPreset::effort),
        )

        val encoded = json.parseToJsonElement(json.encodeToString(model)).jsonObject
        assertEquals(JsonPrimitive("ultra"), encoded["default_reasoning_level"])
        assertEquals(
            listOf(JsonPrimitive("max"), JsonPrimitive("ultra"), JsonPrimitive("future")),
            encoded.getValue("supported_reasoning_levels")
                .jsonArray
                .map { preset -> preset.jsonObject.getValue("effort") },
        )
    }

    test("decodes service tiers and exposes only known selectable tiers") {
        val response = json.decodeFromString<ModelsResponse>(
            """
            {
              "models": [{
                "slug": "gpt-test",
                "display_name": "GPT Test",
                "service_tiers": [
                  {"id": "priority", "name": "Fast", "description": "Priority processing"},
                  {"id": "flex", "name": "Flex", "description": "Flexible processing"},
                  {"id": "future", "name": "Future", "description": "Future processing"}
                ]
              }]
            }
            """.trimIndent(),
        )

        val model = response.models.single()
        assertEquals("future", model.serviceTiers.last().id)
        assertEquals(
            listOf(ServiceTier.Fast, ServiceTier.Flex),
            model.availableServiceTiers(),
        )
    }

    test("ultrafast uses exact advertised metadata and canonical order without duplicates") {
        val model = json.decodeFromString<ModelInfo>(
            """
            {
              "slug": "custom-model",
              "display_name": "Custom Model",
              "service_tiers": [
                {"id": "ultrafast", "name": "Ultrafast", "description": "Higher usage"},
                {"id": "future", "name": "Future", "description": "Unknown tier"},
                {"id": "priority", "name": "Fast", "description": "Fast routing"},
                {"id": "ultrafast", "name": "Duplicate", "description": "Repeated metadata"}
              ]
            }
            """.trimIndent(),
        )
        val advertised = listOf(ServiceTier.Fast, ServiceTier.Ultrafast)
        assertEquals(advertised, model.availableServiceTiers())
        for (protocol in OpenAiResponsesProtocol.entries) {
            val expected = when (protocol) {
                OpenAiResponsesProtocol.ChatGptOAuth, OpenAiResponsesProtocol.CodexApi -> advertised
                OpenAiResponsesProtocol.DeepSeekResponses, OpenAiResponsesProtocol.Unknown -> emptyList()
            }
            assertEquals(expected, model.availableServiceTiers(protocol, ModelCatalogRowSource.Remote))
            assertEquals(emptyList(), model.availableServiceTiers(protocol, ModelCatalogRowSource.Configured))
        }
        assertEquals(4, model.serviceTiers.size)
        assertEquals("future", model.serviceTiers[1].id)
        assertEquals(model, json.decodeFromString<ModelInfo>(json.encodeToString(model)))
    }

    test("model names, standard routing and unknown tier ids grant no special routing") {
        val model = ModelInfo(OpenAiModelId("gpt-6-astra"), "GPT-6 Astra")
        assertEquals(emptyList(), model.availableServiceTiers())
        for (id in listOf("default", "ultra-fast", "fast")) {
            val row = model.copy(serviceTiers = listOf(ModelServiceTier(id, id, id)))
            assertEquals(emptyList(), row.availableServiceTiers())
            assertEquals(row, json.decodeFromString<ModelInfo>(json.encodeToString(row)))
        }
    }

    test("round trips custom reasoning metadata as primitive wire values") {
        val model = ModelInfo(
            slug = OpenAiModelId("gpt-test"),
            displayName = "GPT Test",
            defaultReasoningLevel = ReasoningEffort.Custom("adaptive"),
            supportedReasoningLevels = listOf(
                ReasoningEffortPreset(ReasoningEffort.Medium, "Balanced"),
                ReasoningEffortPreset(ReasoningEffort.Custom("adaptive"), "Adaptive"),
            ),
        )

        val encoded = json.parseToJsonElement(json.encodeToString(model)).jsonObject

        assertEquals(JsonPrimitive("adaptive"), encoded["default_reasoning_level"])
        assertEquals(
            JsonPrimitive("adaptive"),
            encoded.getValue("supported_reasoning_levels")
                .jsonArray[1]
                .jsonObject["effort"],
        )
        assertEquals(model, json.decodeFromString<ModelInfo>(json.encodeToString(model)))
    }

    test("protocol effort fallback depends on absent presets, not an empty list after filtering") {
        val idOnly = ModelInfo(OpenAiModelId("custom-x"), "custom-x")
        val extra = OpenAiModelId("custom-extra")
        val rows = enumerateCatalogModels(listOf(idOnly), listOf(extra), OpenAiResponsesProtocol.CodexApi, emptyMap())
        assertEquals(listOf(idOnly, ModelInfo(extra, extra.value)), rows.map { it.model })

        val future = ReasoningEffort.Custom("future")
        val unknownPresets = idOnly.copy(supportedReasoningLevels = listOf(ReasoningEffortPreset(future, "Future")))
        val cases = listOf(
            idOnly to listOf(ReasoningEffort.Medium),
            idOnly.copy(defaultReasoningLevel = ReasoningEffort.High) to listOf(ReasoningEffort.High),
            idOnly.copy(defaultReasoningLevel = ReasoningEffort.Custom("ultra")) to listOf(ReasoningEffort.Max),
            idOnly.copy(defaultReasoningLevel = ReasoningEffort.Custom("persistent")) to listOf(ReasoningEffort.Auto),
            idOnly.copy(defaultReasoningLevel = future) to emptyList(),
            unknownPresets to emptyList(),
            unknownPresets.copy(defaultReasoningLevel = ReasoningEffort.High) to emptyList(),
        )
        for ((model, fallback) in cases) {
            assertEquals(emptyList(), model.availableReasoningEfforts())
            for (protocol in OpenAiResponsesProtocol.entries) {
                val expected = when (protocol) {
                    OpenAiResponsesProtocol.ChatGptOAuth, OpenAiResponsesProtocol.CodexApi -> fallback
                    OpenAiResponsesProtocol.DeepSeekResponses, OpenAiResponsesProtocol.Unknown -> emptyList()
                }
                assertEquals(expected, model.availableReasoningEfforts(protocol), "$protocol: $model")
                assertEquals(emptyList(), model.availableServiceTiers(protocol))
            }
        }
    }

    test("availableReasoningEfforts normalizes persistent to Auto and excludes unknown custom efforts") {
        val response = json.decodeFromString<ModelsResponse>(
            """
            {
              "models": [{
                "slug": "gpt-6.3-astra",
                "display_name": "GPT-6.3-Astra",
                "supported_reasoning_levels": [
                  {"effort": "low", "description": "Low"},
                  {"effort": "medium", "description": "Medium"},
                  {"effort": "high", "description": "High"},
                  {"effort": "xhigh", "description": "XHigh"},
                  {"effort": "max", "description": "Max"},
                  {"effort": "ultra", "description": "Ultra"},
                  {"effort": "persistent", "description": "Persistent"},
                  {"effort": "future", "description": "Future"}
                ]
              }]
            }
            """.trimIndent(),
        )

        val model = response.models.single()
        assertEquals(ReasoningEffort.Custom("persistent"), model.supportedReasoningLevels[6].effort)
        assertEquals(ReasoningEffort.Custom("future"), model.supportedReasoningLevels.last().effort)
        assertEquals(
            listOf(
                ReasoningEffort.Low,
                ReasoningEffort.Medium,
                ReasoningEffort.High,
                ReasoningEffort.XHigh,
                ReasoningEffort.Max,
                ReasoningEffort.Auto,
            ),
            model.availableReasoningEfforts(OpenAiResponsesProtocol.CodexApi),
        )
        val encodedEfforts = json.parseToJsonElement(json.encodeToString(model))
            .jsonObject.getValue("supported_reasoning_levels")
            .jsonArray.map { it.jsonObject.getValue("effort") }
        assertEquals(JsonPrimitive("persistent"), encodedEfforts[6])
        assertEquals(JsonPrimitive("future"), encodedEfforts.last())
    }
}
