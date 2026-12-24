package io.github.stream29.kodex.provider.llm.acp

import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.provider.llm.switchCommits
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
        assertTrue("keep" in summary.summary)
        assertFalse(note.message in summary.summary)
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

    @Test
    fun askUserDirectProjectionPreservesBoundariesAndOrder() {
        val askId = AskId(42L)
        val qid = "q1: a"
        val args = RequestUserInputArgs(
            listOf(RequestUserInputQuestion(id = qid, header = "Scope", question = "Pick?", isMultiSelect = true)),
        )
        val responses = listOf(
            RequestUserInputResponse(mapOf(qid to RequestUserInputAnswer(listOf("A, B")))),
            RequestUserInputResponse(mapOf(qid to RequestUserInputAnswer(listOf("A", "B")))),
            RequestUserInputResponse(mapOf(qid to RequestUserInputAnswer(listOf("B", "A")))),
            RequestUserInputResponse(mapOf(qid to RequestUserInputAnswer(emptyList()))),
            RequestUserInputResponse(mapOf(qid to RequestUserInputAnswer(listOf("")))),
            RequestUserInputResponse(emptyMap()),
            RequestUserInputResponse(mapOf(qid to RequestUserInputAnswer(listOf("line1\nline2", "cr\r\nend\u0000tail")))),
        )
        val events = responses.map { StableAskUserEvent(askId, args, it) }
        val rendered = formatSteerAsPromptParts(events).mapIndexed { index, part ->
            val text = assertIs<AcpPromptPart.Text>(part).text
            assertFalse('\u0000' in text)
            val payload = AcpSwitchCodec.askPayload(events[index])
            assertEquals(args, OpenAiJsonCodec.decodeFromString(RequestUserInputArgs.serializer(), payload.questions))
            assertEquals(responses[index], OpenAiJsonCodec.decodeFromString(RequestUserInputResponse.serializer(), payload.answers))
            assertTrue(payload.questions in text && payload.answers in text)
            text
        }
        assertEquals(responses.size, rendered.toSet().size)
        val other = events.first().copy(askId = AskId(43L))
        val pair = formatSteerAsPromptParts(listOf(events.first(), other))
        assertEquals(AcpPromptPart.Text(rendered.first()), pair.first())
        assertEquals(formatSteerAsPromptParts(listOf(other)), pair.drop(1))
        assertTrue(pair.first() != pair.last())
    }

    @Test
    fun askUserSummaryPrioritizesAnswersUnderBudgetAndEviction() {
        val response = RequestUserInputResponse(
            mapOf("q1: a" to RequestUserInputAnswer(listOf("A, B", "line1\nline2\u0000tail"))),
        )
        val hugeAsk = StableAskUserEvent(
            AskId(7L),
            RequestUserInputArgs(
                listOf(RequestUserInputQuestion("q1: a", "Long", "Q".repeat(9_000), isMultiSelect = true)),
            ),
            response,
        )
        val hugeSummary = AcpSwitchCodec.summaryCheckpoint(listOf(hugeAsk))
        assertTrue(hugeSummary.summary.length <= 8_000)
        assertFalse('\u0000' in hugeSummary.summary)
        val payload = AcpSwitchCodec.askPayload(hugeAsk)
        assertTrue(payload.answers in hugeSummary.summary)
        assertFalse(payload.questions in hugeSummary.summary)
        val old = CompactionPoint.Summary(summary = "old", retainedItems = listOf(hugeAsk, hugeAsk))
        val newer = user("N".repeat(4_000))
        val window = listOf(old, newer, hugeAsk)
        val retained = listOf(hugeAsk, hugeAsk)
        assertEquals(listOf<AgentCommit>(hugeAsk, old, newer), AcpSwitchCodec.transcriptItems(window, retained))
        val evicted = AcpSwitchCodec.summaryCheckpoint(window, retained)
        assertEquals(retained, evicted.retainedItems)
        assertEquals(8_000, evicted.summary.length)
        assertFalse('\u0000' in evicted.summary)
        assertTrue(payload.answers in evicted.summary)
        assertTrue("N".repeat(4_000) in evicted.summary)
        val lines = listOf("aaa", "bbbbbb", "cc")
        assertEquals(
            listOf("bbbbbb" to 3, "cc" to 2),
            AcpSwitchCodec.boundedTranscript(lines, budget = 8, separatorLength = 3),
        )
        assertEquals(
            listOf("cc" to 2),
            AcpSwitchCodec.boundedTranscript(lines, budget = 6, separatorLength = 3),
        )
    }
}

private fun acpSettings() = KodexAgentSettings(
    cwd = AgentCwd("env-1", "/repo"),
    runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("acp")),
)
private fun user(text: String) = StableUserMessage(listOf(ContentItem.InputText(text)))

private fun assistant(text: String) = AssistantMessage.Final(listOf(ContentItem.OutputText(text)), phase = MessagePhase.FinalAnswer)
