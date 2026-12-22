package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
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
        val rendered = responses.map { response ->
            val part = formatSteerAsPromptParts(listOf(StableAskUserEvent(askId, args, response))).single()
            val text = assertIs<AcpPromptPart.Text>(part).text
            assertFalse('\u0000' in text)
            val lines = text.split('\n')
            assertEquals(3, lines.size)
            assertEquals("ask_user #42 answered.", lines[0])
            assertTrue(lines[1].startsWith("questions: "))
            assertTrue(lines[2].startsWith("answers: "))
            assertEquals(args, OpenAiJsonCodec.decodeFromString(RequestUserInputArgs.serializer(), lines[1].removePrefix("questions: ")))
            assertEquals(response, OpenAiJsonCodec.decodeFromString(RequestUserInputResponse.serializer(), lines[2].removePrefix("answers: ")))
            text
        }
        assertEquals(responses.size, rendered.toSet().size)

        val pair = formatSteerAsPromptParts(
            listOf(
                StableAskUserEvent(AskId(42L), args, responses[0]),
                StableAskUserEvent(AskId(43L), args, responses[1]),
            ),
        )
        assertEquals(2, pair.size)
        assertTrue(assertIs<AcpPromptPart.Text>(pair[0]).text.startsWith("ask_user #42 answered.\n"))
        assertTrue(assertIs<AcpPromptPart.Text>(pair[1]).text.startsWith("ask_user #43 answered.\n"))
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
        assertTrue(hugeSummary.summary.endsWith("…"))
        val hugeLines = hugeSummary.summary.split('\n')
        assertEquals("ask_user #7 answered.", hugeLines[0])
        assertTrue(hugeLines[1].startsWith("answers: "))
        assertEquals(
            response,
            OpenAiJsonCodec.decodeFromString(RequestUserInputResponse.serializer(), hugeLines[1].removePrefix("answers: ")),
        )

        val mediumAsk = StableAskUserEvent(
            AskId(8L),
            RequestUserInputArgs(
                listOf(RequestUserInputQuestion("q1: a", "Mid", "M".repeat(2_000), isMultiSelect = true)),
            ),
            response,
        )
        val header = "ask_user #8 answered.\n"
        val answersLine = "answers: ${OpenAiJsonCodec.encodeToString(RequestUserInputResponse.serializer(), response)}\n"
        val questionsLine = "questions: ${OpenAiJsonCodec.encodeToString(RequestUserInputArgs.serializer(), mediumAsk.arguments)}"
        val oldSummary = "old summary"
        val targetAvailable = header.length + answersLine.length + 1
        assertTrue(targetAvailable < header.length + answersLine.length + questionsLine.length)
        // AcpSwitchCodec.summaryCheckpoint places commit.summary after evicted retainedItems in forward order.
        val newerLineLength = 8_000 - 2 - (oldSummary.length + 2) - targetAvailable
        val newer = user("N".repeat(newerLineLength - "User: ".length))
        val evictedSummary = AcpSwitchCodec.summaryCheckpoint(
            listOf(
                CompactionPoint.Summary(summary = oldSummary, retainedItems = listOf(mediumAsk)),
                newer,
            ),
        )
        assertEquals(8_000, evictedSummary.summary.length)
        assertTrue(evictedSummary.retainedItems.isEmpty())
        assertFalse('\u0000' in evictedSummary.summary)
        val blocks = evictedSummary.summary.split("\n\n")
        assertEquals(3, blocks.size)
        assertEquals(oldSummary, blocks[1])
        val evictedLines = blocks[0].split('\n')
        assertEquals(listOf("ask_user #8 answered.", answersLine.trimEnd('\n'), "…"), evictedLines)
        assertEquals(
            response,
            OpenAiJsonCodec.decodeFromString(RequestUserInputResponse.serializer(), evictedLines[1].removePrefix("answers: ")),
        )
    }
}

private fun acpSettings() = KodexAgentSettings(
    cwd = AgentCwd("env-1", "/repo"),
    runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("acp")),
)
private fun user(text: String) = StableUserMessage(listOf(ContentItem.InputText(text)))

private fun assistant(text: String) = AssistantMessage.Final(listOf(ContentItem.OutputText(text)), phase = MessagePhase.FinalAnswer)
