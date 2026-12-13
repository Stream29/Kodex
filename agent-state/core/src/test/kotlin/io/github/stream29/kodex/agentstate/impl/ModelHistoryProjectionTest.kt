package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchLlmResult
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import kotlinx.coroutines.flow.flowOf
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull

val modelHistoryProjectionTest by testSuite {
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
        val note = StableMessageCommit("operator note, not a model message")
        assertEquals(AgentCommitTrack.Observation, note.commitType.track)
        val projected = ModelHistoryProjection().project(listOf(
            settings, UnstableSnapshot(emptyList()), cursor, checkpoint, StableRetry(1, "retry"),
            LlmRequestMeta.Usage(42), AskUserSnapshot(emptyList()), StableError("error"), note,
            StableContinuationInvalid(), user,
        ))
        assertEquals(checkpoint.toResponseHistoryItems() + user.toResponseHistoryItems(), projected)
    }

    test("replays persisted spawn_terminal records cleanly") {
        val historical = StableSpawnTerminal(
            callId = "spawn-call",
            arguments = SpawnTerminalArguments(cmd = "pwd", name = "Inspect cwd", timeout = 1),
            result = StableSpawnTerminalResult.Failure("interrupted"),
        )
        val decoded = assertIs<StableSpawnTerminal>(
            historical.commitType.decodePayloadJson(historical.encodePayloadJson()),
        )
        assertEquals(historical, decoded)
        val projected = ModelHistoryProjection().project(listOf(decoded))
        assertEquals("spawn_terminal", assertIs<ResponseItem.FunctionCall>(projected[0]).name)
        assertEquals(historical.callId, assertIs<ResponseItem.FunctionCallOutput>(projected[1]).callId)
    }

    test("ACP silent final remains terminal when switching to Responses, without a replay item") {
        val target = AgentProviderConfig.Responses("test-provider", OpenAiModelId("switched-model"))
        val source = testResponsesSettings().copy(runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("test-acp")))
        val storage = InMemoryKodexAgentStorage(source)
        val host = ProjectionTestHost(storage)
        host.acquire()
        val prompt = StableUserMessage(listOf(ContentItem.InputText("Work")))
        val commentary = StableAssistantMessage(listOf(ContentItem.OutputText("Working")), phase = MessagePhase.Commentary)
        val silentFinal = StableAssistantMessage(emptyList(), phase = MessagePhase.FinalAnswer)
        host.append(listOf(prompt))
        host.append(listOf(commentary))
        host.append(listOf(
            silentFinal,
            StableContinuation(ContinuationCursor.Acp("test-acp", source.cwd, "external"), host.currentFrontier().revertClock.value),
        ))
        val before = host.currentFrontier()
        assertEquals(AgentState.AssistantFinal, storage.getStateAt(before.revertClock, before.mainTrackIndex))

        var requests = 0
        mockOpenAiClient {
            createResponse { request ->
                requests++
                assertEquals(target.model, request.model)
                assertNull(request.previousResponseId)
                assertEquals(
                    listOf(
                        ResponseItem.Message(role = MessageRole.User, content = prompt.content),
                        ResponseItem.Message(role = MessageRole.Assistant, content = commentary.content, phase = MessagePhase.Commentary),
                    ),
                    request.input,
                )
                flowOf(ResponsesStreamEvent.Completed(Response(id = "after-switch")))
            }
        }.use { client ->
            val provider = ResponsesLlmProvider(client)
            val state = KodexAgentState(storage, { _, _ -> error("Unexpected AskUser answer") }, AgentStateExecution(provider, host))
            val switched = assertIs<SwitchLlmResult.Applied>(
                state.switchLlm(SwitchLlmRequest(source.cwd, target), provider.switchCodec),
            )
            assertFalse(switched.continuationReused)
            val after = host.currentFrontier()
            assertEquals(AgentState.AssistantFinal, storage.getStateAt(after.revertClock, after.mainTrackIndex))
            assertEquals(RequestFinish.Finish, provider.requestLlm(host, ProviderTurn(emptyList(), after.mainTrackIndex)) { emptyList() })
        }
        assertEquals(1, requests)
    }
}
