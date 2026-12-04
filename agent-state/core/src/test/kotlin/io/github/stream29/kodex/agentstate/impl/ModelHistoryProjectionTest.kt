package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.InvalidToolInvocation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SetCwdFailure
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableJsonTool
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTextTool
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.ext.appendCompaction
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.FunctionCallOutputBody
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.RemoteCompactionV2Response
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant

val modelHistoryProjectionTest by testSuite {
    test("projects structured, legacy, text, invalid, retained, and namespaced set_cwd commits safely") {
        val structured = StableJsonTool(
            callId = "call-1",
            name = "set_cwd",
            arguments = buildJsonObject {
                put("target", workspace("env-b", "/repo/b"))
            },
            result = buildJsonObject {
                put("previous_workspace", workspace("env-a", "/repo/a"))
                put("workspace", workspace("env-b", "/repo/b"))
            },
            success = true,
        )
        val structuredMissingPrev = StableJsonTool(
            callId = "call-2",
            name = "set_cwd",
            arguments = buildJsonObject {
                put("target", workspace("env-b", "/repo/b2"))
            },
            result = buildJsonObject {
                put("previous_workspace", workspace("env-gone", "/gone"))
                put("workspace", workspace("env-b", "/repo/b2"))
            },
            success = true,
        )
        val failed = StableJsonTool(
            callId = "call-3",
            name = "set_cwd",
            arguments = buildJsonObject {
                put("target", workspace("env-b", "/missing"))
            },
            result = buildJsonObject {
                put("error_code", SetCwdFailure.NotDirectory.name)
                put("error", "leak env-b")
            },
            success = false,
        )
        val legacyWithNames = StableJsonTool(
            callId = "call-legacy-1",
            name = "set_cwd",
            arguments = buildJsonObject {
                put("environment_id", "env-b")
                put("path", "/legacy/b")
            },
            result = buildJsonObject {
                put("previous_environment_id", "env-a")
                put("previous_cwd", "/legacy/a")
                put("previous_environment_name", "SpoofedA")
                put("environment_id", "env-b")
                put("cwd", "/legacy/b")
                put("environment_name", "SpoofedB")
            },
            success = true,
        )
        val legacyMissingName = StableJsonTool(
            callId = "call-legacy-2",
            name = "set_cwd",
            arguments = buildJsonObject {
                put("environment_id", "env-secret")
                put("path", "/secret")
            },
            result = buildJsonObject {
                put("error", "Environment 'env-secret' is offline.")
            },
            success = false,
        )
        val interruptedText = StableTextTool(
            callId = "call-text",
            name = "set_cwd",
            arguments = workspace("env-b", "/pending"),
            result = "Interrupted",
            success = false,
        )
        val invalid = StableInvalidToolCall(
            callId = "call-invalid",
            invocation = InvalidToolInvocation.Function("set_cwd", null, """{"path":"/old"}"""),
            message = "bad json env-secret",
        )
        val namespaced = StableJsonTool(
            callId = "call-mcp",
            name = "set_cwd",
            namespace = "fs",
            arguments = buildJsonObject { put("path", "/mcp/raw") },
            result = buildJsonObject { put("ok", true) },
            success = true,
        )
        val retainedUser = StableUserMessage(listOf(ContentItem.InputText("retained-hi")))
        val compacted = StableContextCompaction(
            id = ResponseItemId("cmp-1"),
            encryptedContent = "opaque-blob",
            retainedItems = listOf(retainedUser),
        )

        val commits: List<AgentCommit> = listOf(
            structured,
            structuredMissingPrev,
            failed,
            legacyWithNames,
            legacyMissingName,
            interruptedText,
            invalid,
            namespaced,
            compacted,
        )
        val projected = ModelHistoryProjection(mapOf("env-a" to "alpha", "env-b" to "beta")).project(commits)
        val serialized = projected.toString()
        for (secret in listOf("env-a", "env-b", "env-gone", "env-secret", "SpoofedA", "SpoofedB", "/secret")) {
            assertFalse(secret in serialized, "Leaked $secret in $serialized")
        }

        val call1 = projected.filterIsInstance<ResponseItem.FunctionCall>().first { it.callId == "call-1" }
        assertEquals("beta:/repo/b", Json.parseToJsonElement(call1.arguments).jsonObject.getValue("cwd").jsonPrimitive.content)
        val out1 = projected.filterIsInstance<ResponseItem.FunctionCallOutput>().first { it.callId == "call-1" }
        val text1 = assertIs<FunctionCallOutputBody.Text>(out1.output.body).text
        assertEquals(
            buildJsonObject {
                put("cwd", "beta:/repo/b")
                put("previous_cwd", "alpha:/repo/a")
            },
            Json.parseToJsonElement(text1).jsonObject,
        )

        val out2 = projected.filterIsInstance<ResponseItem.FunctionCallOutput>().first { it.callId == "call-2" }
        val json2 = Json.parseToJsonElement(assertIs<FunctionCallOutputBody.Text>(out2.output.body).text).jsonObject
        assertEquals("beta:/repo/b2", json2.getValue("cwd").jsonPrimitive.content)
        assertEquals("Previous cwd is unavailable.", json2.getValue("notice").jsonPrimitive.content)
        assertFalse("previous_cwd" in json2)

        val out3 = projected.filterIsInstance<ResponseItem.FunctionCallOutput>().first { it.callId == "call-3" }
        assertEquals(
            buildJsonObject { put("error", SetCwdFailure.NotDirectory.description) },
            Json.parseToJsonElement(assertIs<FunctionCallOutputBody.Text>(out3.output.body).text).jsonObject,
        )

        val summaries = projected.filterIsInstance<ResponseItem.Message>()
            .flatMap { it.content.filterIsInstance<ContentItem.OutputText>() }
            .map { it.text }
        assertTrue(summaries.any { "Changed working directory to beta:/legacy/b." in it && "Previous cwd: alpha:/legacy/a." in it })
        assertTrue(summaries.any { "Working directory change failed." in it })
        assertTrue(summaries.any { "Outcome not confirmed" in it && "Requested cwd: beta:/pending." in it })
        assertTrue(summaries.any { SetCwdFailure.InvalidSyntax.description in it })

        val mcpCall = projected.filterIsInstance<ResponseItem.FunctionCall>().single { it.callId == "call-mcp" }
        assertEquals("""{"path":"/mcp/raw"}""", mcpCall.arguments)

        // Legal retained compaction item is projected and Compaction encrypted blob is preserved.
        assertEquals(1, projected.filterIsInstance<ResponseItem.FunctionCall>().count { it.callId == "call-1" })
        assertTrue(projected.filterIsInstance<ResponseItem.Message>().any { msg ->
            msg.role == MessageRole.User && ContentItem.InputText("retained-hi") in msg.content
        })
        assertEquals("opaque-blob", projected.filterIsInstance<ResponseItem.Compaction>().single().encryptedContent)
    }

    testFixture {
        testSuiteCoroutineScope.supervisorChildScope()
    } closeWith {
        cancelAndJoin()
    } asContextForEach {
        test("KodexAgentStateImpl projects set_cwd history for both requestResponseApi and compact inputs") {
            val initialSettings = KodexAgentSettings(OpenAiModelId("test"))
            val storage = InMemoryKodexAgentStorage(initialSettings, AgentId(9))
            val setCwdCommit = StableJsonTool(
                callId = "call-live",
                name = "set_cwd",
                arguments = buildJsonObject { put("target", workspace("env-live", "/work")) },
                result = buildJsonObject {
                    put("previous_workspace", workspace("env-old", "/start"))
                    put("workspace", workspace("env-live", "/work"))
                },
                success = true,
            )
            storage.commit(listOf(StableUserMessage(listOf(ContentItem.InputText("hi"))), setCwdCommit))

            val responseRequests = mutableListOf<ResponsesApiRequest>()
            val compactInputs = mutableListOf<List<ResponseItem>>()
            val turnStore = InMemoryTurnStore()
            val state = KodexAgentState(
                client = mockOpenAiClient {
                    createResponse { req ->
                        responseRequests.add(req)
                        flowOf(ResponsesStreamEvent.Completed(Response(id = "resp-1", endTurn = true)))
                    }
                    createRemoteCompactionV2Response { req ->
                        compactInputs.add(req.input)
                        RemoteCompactionV2Response(
                            compactionOutput = ResponseItem.Compaction(encryptedContent = "next-blob"),
                            completedResponse = null,
                        )
                    }
                },
                storage = storage,
                contextSettings = TestAgentContextSettings,
                turnStore = turnStore,
                registeredEnvironmentNames = { mapOf("env-old" to "oldbox", "env-live" to "livebox") },
            )
            try {
                state.requestResponseApi()
                state.compact(
                    trigger = CompactionTrigger.Auto,
                    reason = CompactionReason.ContextLimit,
                    phase = CompactionPhase.PreTurn,
                )
                storage.appendCompaction(
                    output = StableContextCompaction(encryptedContent = "blob", retainedItems = listOf(StableUserMessage(listOf(ContentItem.InputText("retained-after"))))),
                    timestamp = Instant.fromEpochSeconds(1),
                    nextWindowId = "w2",
                    previousSettings = initialSettings,
                )
                storage.commit(listOf(setCwdCommit))
                state.requestResponseApi()

                assertEquals(2, responseRequests.size)
                for (captured in listOf(responseRequests[0].input, responseRequests[1].input, compactInputs.single())) {
                    val serialized = captured.toString()
                    assertFalse("env-old" in serialized)
                    assertFalse("env-live" in serialized)
                    assertTrue("livebox:/work" in serialized)
                    assertTrue("oldbox:/start" in serialized)
                }
            } finally {
                turnStore.close()
            }
        }
    }
}

private fun workspace(environmentId: String, path: String): JsonObject = buildJsonObject {
    put("environment_id", environmentId)
    put("path", path)
}
