package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstate.contract.switchCommits
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.openai.MessagePhase
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertNull
import kotlin.test.assertIs
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

class AcpSwitchCodecTest {
    private fun frame(json: String) = Json.parseToJsonElement(json).jsonObject

    @Test
    fun planToolFramesProjectAsOrdinaryAcpToolCallsWithoutTerminalOrPatchCoercion() {
        for (name in listOf("update_plan", "update_steps")) {
            val call = frame(
                """{"name":"$name","title":"Update steps","rawInput":{"explanation":"Step 1","steps":[{"step":"Verify","status":"in_progress"}]},
                    "rawOutput":{"ok":true}}""",
            )
            val tool = AcpToolProjection("call-$name", call)
            val pending = assertIs<PendingAcpToolCall>(tool.pending("in_progress"))
            assertEquals("call-$name", pending.toolCallId)
            assertEquals("Update steps", pending.title)
            val completed = assertIs<StableAcpToolCall>(tool.completed("completed"))
            assertEquals("completed", completed.status)
            assertEquals(call["rawInput"], completed.rawInput)
            val failed = assertIs<StableAcpToolCall>(tool.completed("failed"))
            assertEquals("failed", failed.status)
        }
    }

    @Test
    fun summaryKeepsRetainedProgressNoteSeparateFromTranscript() {
        val note = IndexEvent.NoSteer.ProgressNote("checkpoint note")
        val summary = AcpSwitchCodec.summaryCheckpoint(listOf(
            CompactionPoint.Native(encryptedContent = "native", retainedItems = listOf(note)), note, user("keep"),
        ), listOf(note))
        assertEquals("User: keep", summary.summary)
        assertEquals(listOf(note), summary.retainedItems)
    }

    @Test
    fun switchCodecOnlyReusesAnAcpCursorMatchingTheTargetBinding() {
        val source = acpSettings()
        val id = (source.runner as AgentRunnerSettings.Acp).providerConfig.clientConfigId
        val cursor = Continuation.Acp(id, source.cwd, "external", 8L)
        assertTrue(AcpSwitchCodec.canReuseContinuation(source, cursor, source))
        val target = source.copy(cwd = source.cwd.copy(path = "/elsewhere"))
        assertFalse(AcpSwitchCodec.canReuseContinuation(source, cursor, target))
        val plan = AcpSwitchCodec.switchCommits(source, target, emptyList(), HistoryPosition(10L, 1), cursor, true)
        assertFalse(plan.continuationReused)
        assertEquals(listOf(target, Continuation.Invalid("switch_llm", 8L), Resume()), plan.commits)
    }

    @Test
    fun coldStartIsBoundedAndIncludesAllWorkEvents() = runTest {
        val storage = InMemoryKodexAgentStorage(acpSettings())
        val (_, start) = storage.beginTurn()
        val index = storage.commitIfAt(start.revertClock, start.turnClock, start.mainTrackIndex,
            listOf(assistant("answer"), Continuation.Invalid("switch_llm", 1L)))
        val inbound = listOf(Work.Event.DynamicEventObserved("signal", "observed"), Work.Event.AwaitTimedOut())
        storage.commitIfAt(start.revertClock, start.turnClock, index, inbound)
        assertEquals(index, storage.acpHistoryUpperBound(storage.currentMainTrackFrontier()))
        assertEquals(2, formatSteerAsPromptParts(inbound).size)
    }
}

private fun acpSettings() = KodexAgentSettings(
    cwd = AgentCwd("env-1", "/repo"),
    runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("acp")),
)
private fun user(text: String) = StableUserMessage(listOf(ContentItem.InputText(text)))

private fun assistant(text: String) = AssistantMessage.Final(listOf(ContentItem.OutputText(text)), phase = MessagePhase.FinalAnswer)
