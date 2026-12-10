package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals

val kodexRequestProjectionTest by testSuite {
    test("default cache key follows thread only and overrides remain untouched") {
        for (override in listOf(null, "", " ", "explicit")) {
            val settings = testResponsesSettings(
                runner = AgentRunnerSettings.Responses(
                    providerConfig = AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test")),
                    promptCacheKey = override,
                ),
            )
            for (thread in listOf("thread-a", "thread-b")) {
                for (window in listOf("0", "1")) {
                    for (kind in listOf("turn", "compaction")) {
                        val metadata = CodexResponsesClientMetadata(
                            threadId = thread, turnId = "turn-$window",
                            windowId = "$thread:$window", turnMetadata = kind,
                        )
                        val request = settings.toResponsesApiRequest(emptyList(), metadata, emptyList(), previousResponseId = null)
                        val encoded = OpenAiJsonCodec.encodeToJsonElement(ResponsesApiRequest.serializer(), request).jsonObject
                        assertEquals(override ?: thread, request.promptCacheKey)
                        assertEquals(JsonPrimitive(override ?: thread), encoded["prompt_cache_key"])
                        assertEquals(override, settings.responsesRunner.promptCacheKey)
                    }
                }
            }
        }
    }
}
