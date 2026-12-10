package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.InvalidToolInvocation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SetCwdFailure
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SetCwdWorkspace
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableFallbackJsonTool
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableRetry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSetCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSetCwdResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.toResponseHistoryItems
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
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

val modelHistoryProjectionTest by testSuite {
    test("projects structured, legacy, invalid, retained, and namespaced set_cwd commits safely") {
        val structured = StableSetCwd(
            callId = "call-1",
            target = SetCwdWorkspace("env-b", "/repo/b"),
            result = StableSetCwdResult.Success(
                previous = SetCwdWorkspace("env-a", "/repo/a"),
                updated = SetCwdWorkspace("env-b", "/repo/b"),
            ),
        )
        val structuredMissingPrev = StableSetCwd(
            callId = "call-2",
            target = SetCwdWorkspace("env-b", "/repo/b2"),
            result = StableSetCwdResult.Success(
                previous = SetCwdWorkspace("env-gone", "/gone"),
                updated = SetCwdWorkspace("env-b", "/repo/b2"),
            ),
        )
        val failed = StableSetCwd(
            callId = "call-3",
            target = SetCwdWorkspace("env-b", "/missing"),
            result = StableSetCwdResult.Failure(
                failure = SetCwdFailure.NotDirectory,
                message = "leak env-b",
            ),
        )
        val legacyWithNames = StableSetCwd(
            callId = "call-legacy-1",
            target = SetCwdWorkspace("env-b", "/legacy/b"),
            result = StableSetCwdResult.Success(
                previous = SetCwdWorkspace("env-a", "/legacy/a"),
                updated = SetCwdWorkspace("env-b", "/legacy/b"),
            ),
            legacy = true,
        )
        val legacyMissingName = StableSetCwd(
            callId = "call-legacy-2",
            target = SetCwdWorkspace("env-secret", "/secret"),
            result = StableSetCwdResult.Failure(
                failure = null,
                message = null,
            ),
            legacy = true,
        )
        val interruptedLegacy = StableSetCwd(
            callId = "call-text",
            target = SetCwdWorkspace("env-b", "/pending"),
            result = StableSetCwdResult.Failure(
                message = "Outcome not confirmed.",
            ),
            legacy = true,
        )
        val invalid = StableInvalidToolCall(
            callId = "call-invalid",
            invocation = InvalidToolInvocation.Function("set_cwd", null, """{"path":"/old"}"""),
            message = "bad json env-secret",
        )
        val namespaced = StableFallbackJsonTool(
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
            interruptedLegacy,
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

    test("only state-track commits become model input and their order is preserved") {
        val settings = testResponsesSettings()
        val user = StableUserMessage(listOf(ContentItem.InputText("real input")))
        val checkpoint = StableContextCompaction(
            encryptedContent = "native checkpoint",
            retainedItems = listOf(user),
        )
        val cursor = StableContinuation(
            ContinuationCursor.Responses("test-provider", OpenAiModelId("test-model"), settings.cwd, previousResponseId = "remote"),
            revertClock = 1,
        )
        val projected = ModelHistoryProjection(emptyMap()).project(listOf(
            settings, UnstableSnapshot(emptyList()), cursor, checkpoint, StableRetry(1, "retry"),
            LlmRequestMeta.Usage(42), AskUserSnapshot(emptyList()), StableError("error"),
            StableContinuationInvalid(), user,
        ))
        assertEquals(checkpoint.toResponseHistoryItems() + user.toResponseHistoryItems(), projected)
    }

    test("Responses provider projects set_cwd history for both request and compact inputs") {
        val initialSettings = testResponsesSettings(model = OpenAiModelId("test"))
        val storage = InMemoryKodexAgentStorage(initialSettings, AgentId(9))
        val setCwdCommit = StableSetCwd(
            callId = "call-live",
            target = SetCwdWorkspace("env-live", "/work"),
            result = StableSetCwdResult.Success(
                previous = SetCwdWorkspace("env-old", "/start"),
                updated = SetCwdWorkspace("env-live", "/work"),
            ),
        )
        val host = ProjectionTestHost(storage)
        host.acquire()
        host.commit(host.currentFrontier(), listOf(StableUserMessage(listOf(ContentItem.InputText("hi"))), setCwdCommit))
        val responseRequests = mutableListOf<ResponsesApiRequest>()
        val compactInputs = mutableListOf<List<ResponseItem>>()
        suspend fun turn() = ProviderTurn(emptyList(), host.currentFrontier().mainTrackIndex)
        mockOpenAiClient {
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
        }.use { client ->
            val provider = ResponsesLlmProvider(client, environmentNames = { mapOf("env-old" to "oldbox", "env-live" to "livebox") })
            assertEquals(RequestFinish.Finish, provider.requestLlm(host, turn()) { emptyList() })
            provider.compact(
                host = host,
                turn = turn(),
                trigger = CompactionTrigger.Auto,
                reason = CompactionReason.ContextLimit,
                phase = CompactionPhase.PreTurn,
            )
            host.commit(host.currentFrontier(), listOf(setCwdCommit.copy(callId = "call-after-compaction")))
            assertEquals(RequestFinish.Finish, provider.requestLlm(host, turn()) { emptyList() })
        }

        assertEquals(2, responseRequests.size)
        for (captured in listOf(responseRequests[0].input, responseRequests[1].input, compactInputs.single())) {
            val serialized = captured.toString()
            assertFalse("env-old" in serialized)
            assertFalse("env-live" in serialized)
            assertTrue("livebox:/work" in serialized)
            assertTrue("oldbox:/start" in serialized)
        }
        assertEquals("next-blob", responseRequests[1].input.filterIsInstance<ResponseItem.Compaction>().single().encryptedContent)
    }
}
