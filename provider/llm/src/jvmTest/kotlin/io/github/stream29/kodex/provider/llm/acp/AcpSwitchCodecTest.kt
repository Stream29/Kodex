package io.github.stream29.kodex.provider.llm.acp

import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.provider.llm.switchCommits
import io.github.stream29.kodex.provider.llm.commitRetainedView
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
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.assertNull
import kotlin.test.assertIs
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

class AcpSwitchCodecTest {
    @Test
    fun creationSlotsAreSpentNewestFirstAcrossCheckpointsAndDirectRows() {
        val key = IndexEvent.NoSteer.SubagentCreated(AgentId(3101), "worker-X")
        val first = key.copy(prompt = "private-first")
        val second = key.copy(prompt = "private-second")
        val third = key.copy(prompt = "private-third")
        val otherId = key.copy(childAgentId = AgentId(3102))
        val renamed = key.copy(childName = "worker-Y")
        val left = user("left")
        val right = user("right")
        val prior = CompactionPoint.Native(encryptedContent = "opaque", retainedItems = listOf(first, left, second))
        val window = listOf(prior, right, third, otherId, renamed)
        fun remaining(vararg retained: CompactionRetainedItem) = AcpSwitchCodec.transcriptItems(window, retained.toList())
        assertEquals(listOf(first, left, second, right, third, otherId, renamed), remaining())
        assertEquals(listOf(first, left, right, otherId, renamed), remaining(key, key))
        assertEquals(listOf(left, right, otherId, renamed), remaining(key, key, key))
        assertEquals(listOf(first, right, otherId, renamed), remaining(first, key, left))

        val hidden = CompactionPoint.Summary("hidden-body", listOf(left, second))
        val nested = CompactionPoint.Pruned(listOf(CompactionPoint.Repaired(listOf(first, hidden, right))))
        val history = listOf(nested, right, third)
        assertEquals(listOf(first, second, right, third), AcpSwitchCodec.transcriptItems(history, emptyList()))
        assertEquals(listOf(first, right), AcpSwitchCodec.transcriptItems(history, listOf(key, key)))
        val point = AcpSwitchCodec.summaryCheckpoint(history, listOf(key, key))
        assertEquals(listOf(key, key), point.retainedItems)
        assertEquals(1, Regex("3101").findAll(point.summary).count())
        assertTrue("right" in point.summary)
        assertFalse(listOf(first.prompt, second.prompt, third.prompt, "left", hidden.summary).any { it in point.summary })
    }

    @Test
    fun summaryPartitionsCreationsAtTheLastAcceptedHead() = runTest {
        val a = IndexEvent.NoSteer.SubagentCreated(AgentId(7101), "worker", "task-A")
        val b = IndexEvent.NoSteer.SubagentCreated(AgentId(7102), "worker", "task-B")
        val c = IndexEvent.NoSteer.SubagentCreated(AgentId(7103), "worker", "task-C")
        // Size the input by the token contract, not the wording of notices.
        fun cost(item: CompactionRetainedItem) = estimateHistoryItemsTokens(item.toCompactionRetainedResponseHistoryItems())
        val notes = List(4) { IndexEvent.NoSteer.ProgressNote(it.toString().repeat(53_000)) }
        val inboundBudget = 64_000L - notes.sumOf(::cost) - cost(a)
        // One text message costs 8 + ceil(3 * bytes / 10). Leave exactly one creation slot.
        val inbound = user("u".repeat(((inboundBudget - 8) * 10 / 3).toInt()))
        assertEquals(inboundBudget, cost(inbound))
        for (drift in listOf(emptyList(), listOf(b), listOf(b, c))) {
            val settings = acpSettings()
            val storage = InMemoryKodexAgentStorage(settings)
            val (_, turn) = storage.beginTurn()
            val epoch = turn.revertClock
            val main = storage.commitIfAt(epoch, turn.turnClock, turn.mainTrackIndex, listOf(inbound))
            storage.commitIfAt(epoch, turn.turnClock, main, listOf(a))
            val through = storage.commitIfAt(epoch, turn.turnClock, main, notes)
            val initial = storage.acpSummaryAt(through, epoch)
            assertEquals(listOf(inbound, a.copy(prompt = "")) + notes, initial.retainedItems)
            assertTrue(initial.summary.isEmpty())
            val tail = listOf(settings.copy(windowNumber = 1L), LlmRequestMeta.Usage(123L, 1000L),
                Continuation.Acp("acp", settings.cwd, "session", main), Resume())
            val arrivals = drift.iterator()
            val end = storage.commitAcpSummary(initial, tail, through, epoch) { batch, head ->
                if (arrivals.hasNext()) storage.commitIfAt(epoch, turn.turnClock, main, listOf(arrivals.next()))
                storage.commitIfAt(epoch, turn.turnClock, main, batch, replayThrough = head)
            }
            val saved = storage.getFirstCommitsIn(end..end).map { it.commit }
            val point = assertIs<CompactionPoint.Summary>(saved.first())
            assertEquals(tail, saved.drop(1))
            val expected = when (drift.size) {
                0 -> listOf(inbound, a.copy(prompt = "")) + notes
                1 -> listOf(inbound) + notes + b.copy(prompt = "")
                else -> listOf(inbound) + notes.drop(1) + listOf(b.copy(prompt = ""), c.copy(prompt = ""))
            }
            assertEquals(expected, point.retainedItems)
            assertEquals(if (drift.isEmpty()) 0 else 1, Regex("7101").findAll(point.summary).count())
            assertFalse(listOf("7102", "7103", a.prompt, b.prompt, c.prompt).any { it in point.summary })
            assertEquals(listOf(a) + drift, storage.getFirstCommitsIn(main + 1 until end)
                .map { it.commit }.filterIsInstance<IndexEvent.NoSteer.SubagentCreated>())
        }
    }

    @Test
    fun summaryRejectsDriftOutsideTheCurrentForwardReplayBoundary() = runTest {
        for (case in listOf("conflict", "epoch", "expected", "equal", "backward", "missing")) {
            val storage = InMemoryKodexAgentStorage(acpSettings())
            val (_, turn) = storage.beginTurn()
            val through = storage.currentHead().headIndex
            val initial = storage.acpSummaryAt(through, turn.revertClock)
            val failure = MainTrackFrontierMismatchException(
                turn.turnClock, turn.mainTrackIndex,
                if (case == "epoch") turn.copy(revertClock = RevertClock(turn.revertClock.value + 1)) else turn,
                expectedReplayThrough = if (case == "expected") through - 1 else through,
                actualHeadIndex = when (case) {
                    "equal" -> through
                    "backward" -> through - 1
                    "missing" -> null
                    else -> through + 1
                },
                progressDrift = case != "conflict",
            )
            assertFailsWith<MainTrackFrontierMismatchException>(case) {
                storage.commitRetainedView(listOf(initial), through, turn.revertClock,
                    rebuild = { error("Unexpected rebuild: $case") },
                ) { _, _ -> throw failure }
            }
            assertEquals(through, storage.currentHead().headIndex)
        }
    }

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
