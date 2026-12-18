package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.canCompactFromErrorPredecessor
import io.github.stream29.kodex.agentstate.contract.canResumeFromErrorPredecessor
import io.github.stream29.kodex.agentstate.contract.errorPredecessorAt
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import kotlin.test.*
import kotlin.time.Instant

val agentStateBoundaryTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("checkpoints bound replay but only explicit decisions change the execution position") {
        val storage = testStateStorage()
        val clock = storage.currentHead().revertClock
        val decision = StableAgentCompleted(AgentCompletionOutcome.Success)
        val native = StableContextCompaction(encryptedContent = "native")
        val summary = StableSummaryCompaction("summary")
        for (point in listOf(native, summary)) {
            storage.appendTestCommits(testUserMessage("before ${point.commitType}"))
            val before = storage.currentHead()
            assertFailsWith<IllegalArgumentException> { storage.appendTestCommits(point) }
            assertEquals(before, storage.currentHead())
            val resumed = storage.appendTestCommits(point, StableResume())
            val completed = storage.appendTestCommits(point, decision)
            assertEquals(AgentState.Resuming, storage.getStateAt(clock, resumed))
            assertEquals(AgentState.Completed.Success, storage.getStateAt(clock, completed))
            assertEquals(listOf(point, StableResume()), storage.activeMessageWindowAt(resumed))
            assertEquals(listOf(point, decision), storage.activeMessageWindowAt(completed))
        }
        for (boundary in listOf(native.copy(handoff = SwitchBoundary()), summary.copy(handoff = SwitchBoundary()))) {
            assertEquals(AgentCommitType.SwitchBoundary, boundary.commitType)
            val completed = storage.appendTestCommits(boundary)
            assertEquals(AgentState.Completed.Success, storage.getStateAt(clock, completed))
            storage.appendTestCommits(testUserMessage("new turn"))
            val switched = storage.appendTestCommits(boundary)
            assertEquals(AgentState.UserMessage, storage.getStateAt(clock, switched))
            assertEquals(listOf(boundary), storage.activeMessageWindowAt(switched))
            val resumed = storage.appendTestCommits(boundary, StableResume())
            assertEquals(AgentState.Resuming, storage.getStateAt(clock, resumed))
            storage.appendTestCommits(boundary, decision)
            assertEquals(AgentState.Completed.Success, storage.testState())
        }
    }

    test("child input and answered Ask histories keep the single implicit resume until steer delivery") {
        val ask = StableAskUserEvent(AskId(1), oracleAskQuestions(1), oracleAskResponse(1))
        for (event in listOf(testUserMessage("follow-up"), ask)) {
            val child = testStateStorage()
            val clock = child.currentHead().revertClock
            val failed = child.appendTestCommits(StableAgentCompleted(AgentCompletionOutcome.Failure, "prior failure"))
            val resumed = child.appendTestCommits(StableResume())
            if (event is StableAskUserEvent) {
                val answered = AskUserEntry(
                    event.askId, event.arguments, AskUserAnswer(event.response, OracleTimestamp, clock), OracleTimestamp,
                )
                child.appendTestCommits(AskUserSnapshot(listOf(answered)))
                assertEquals(resumed, child.currentMainTrackFrontier().mainTrackIndex)
            }
            val beforeDelivery = child.latestIndex()
            val delivered = child.appendTestCommits(event)
            assertEquals(AgentState.Completed.Failure("prior failure", false), child.getStateAt(clock, failed))
            assertEquals(AgentState.Resuming, child.getStateAt(clock, beforeDelivery))
            assertEquals(AgentState.UserMessage, child.getStateAt(clock, delivered))
            assertEquals(listOf(StableResume()), child.activeMessageWindowAt(delivered).filterIsInstance<StableResume>())
        }
    }

    test("sparse history and failure predecessor are bounded by the requested position") {
        val source = testStateStorage()
        val userAt = source.appendTestCommits(testUserMessage("Question"))
        source.appendTestCommits(StableRetry(1, "retry"), LlmRequestMeta.Usage(42))
        assertEquals(AgentState.UserMessage, source.testState())
        val compactedAt = source.appendTestCommits(StableContextCompaction(encryptedContent = "compact"), StableResume())
        source.appendTestCommits(StableRetry(2, "observation"))
        assertEquals(AgentState.Resuming, source.testState())
        source.appendTestCommits(StableError("terminal failure"))
        assertTrue(source.testState() is AgentState.Completed.Failure)
        val clock = source.currentHead().revertClock
        assertEquals(AgentState.UserMessage, source.getStateAt(clock, userAt))
        assertEquals(AgentState.Resuming, source.getStateAt(clock, compactedAt))

        val emptyError = testStateStorage()
        val emptyClock = emptyError.currentHead().revertClock
        assertEquals(AgentState.Empty, emptyError.errorPredecessorAt(emptyClock, -1))
        val emptyErrorAt = emptyError.appendTestCommits(StableError("empty error"))
        emptyError.appendTestCommits(StableSubagentCreatedEvent(AgentId(77), "child", "work"))
        val emptyPred = emptyError.errorPredecessorAt(emptyClock, emptyErrorAt)
        assertEquals(AgentState.Empty, emptyPred)
        assertFalse(emptyPred.canResumeFromErrorPredecessor)
        assertFalse(emptyPred.canCompactFromErrorPredecessor)

        val timeline = testStateStorage()
        suspend fun failNextTurn(message: String): Int {
            timeline.beginTurn()
            return timeline.appendTestCommits(StableError(message))
        }
        val tClock = timeline.currentHead().revertClock
        timeline.appendTestCommits(testUserMessage("q1"))
        val finalAt = timeline.appendTestCommits(testAssistantMessage("final"))
        val finalErr1 = failNextTurn("after final 1")
        val finalErr2 = failNextTurn("after final 2")
        val positions = listOf(
            timeline.appendTestCommits(testUserMessage("q2")) to AgentState.UserMessage,
            failNextTurn("after q2") to AgentState.UserMessage,
            timeline.appendTestCommits(StableAssistantMessage(listOf(ContentItem.OutputText("c")), phase = MessagePhase.Commentary)) to AgentState.AssistantCommentary,
            failNextTurn("after commentary") to AgentState.AssistantCommentary,
            timeline.appendTestCommits(StablePlanUpdate("plan-err", arguments = UpdatePlanArgs(plan = emptyList()))) to AgentState.ToolCompleted,
            failNextTurn("after tool") to AgentState.ToolCompleted,
            timeline.appendTestCommits(StableSummaryCompaction("summary"), StableResume()) to AgentState.Resuming,
            failNextTurn("after summary") to AgentState.Resuming,
            timeline.appendTestCommits(StableContextCompaction(encryptedContent = "opaque"), StableResume()) to AgentState.Resuming,
            failNextTurn("after native") to AgentState.Resuming,
        )
        timeline.appendTestCommits(StableRetry(1, "obs"))

        for (pos in listOf(finalAt, finalErr1, finalErr2)) {
            val pred = timeline.errorPredecessorAt(tClock, pos)
            assertEquals(AgentState.Completed.Success, pred)
            assertFalse(pred.canResumeFromErrorPredecessor)
            assertTrue(pred.canCompactFromErrorPredecessor)
        }
        for ((pos, expected) in positions) {
            val pred = timeline.errorPredecessorAt(tClock, pos)
            assertEquals(expected, pred, "at pos=$pos")
            assertTrue(pred.canResumeFromErrorPredecessor && pred.canCompactFromErrorPredecessor)
        }
        assertFailsWith<RevertClockMismatchException> { timeline.errorPredecessorAt(RevertClock(tClock.value + 1L), finalErr2) }
    }

    test("storage batch atomicity, ordinal ties, sparse fork import, and reopened hosted tool phases") {
        val storage = InMemoryKodexAgentStorage.empty()
        assertEquals(-1, storage.currentHead().headIndex)
        storage.initialize(testResponsesSettings())
        val saved = testUserMessage("persisted")
        val at = storage.appendTestCommits(saved)
        val settings = storage.getSettingsAt(at)
        assertFailsWith<IllegalArgumentException> { storage.appendTestCommits(testUserMessage("not persisted"), settings, settings) }
        assertEquals(at, storage.currentHead().headIndex)
        assertEquals(listOf(saved), storage.groupAt(at))

        val tool = testCompletedTool(testFunctionCall("lookup", "call-1"), "done")
        val toolAt = storage.appendTestCommits(StableDeveloperMessage(listOf(ContentItem.InputText("Context"))), tool)
        val compactAt = storage.appendTestCommits(StableContextCompaction(encryptedContent = "c1"), StableRetry(1, "obs"), StableResume())
        val errorAt = storage.appendTestCommits(StableContextCompaction(encryptedContent = "c2"), StableError("fail"))
        val clock = storage.currentHead().revertClock
        assertEquals(AgentState.ToolCompleted, storage.getStateAt(clock, toolAt))
        assertEquals(AgentState.Resuming, storage.getStateAt(clock, compactAt))
        assertEquals(AgentState.Completed.Failure("fail", false), storage.getStateAt(clock, errorAt))

        val q = testUserMessage("Question")
        val a = testAssistantMessage("Answer")
        val fork = InMemoryKodexAgentStorage.importCommits(
            null,
            testStateStorage().getCommitExact(0) + listOf(IndexedAgentCommit(2, q, Instant.DISTANT_PAST), IndexedAgentCommit(3, a, Instant.DISTANT_PAST)),
        )
        assertEquals(AgentState.Completed.Success, fork.testState())
        val rows = fork.getCommitsIn(0..3, AgentCommitType.IndexTypes)
        assertEquals(listOf(2, 3), rows.map { it.index })
        assertEquals(listOf(q, a), rows.map { it.commit })

        for (event in listOf<AgentCommit>(
            StableServerToolSearch(testSearchCall().copy(id = ResponseItemId("search_call"), status = "completed"), testSearchOutput()),
            StableWebSearchCall(ResponseItem.WebSearchCall(status = "completed")),
            StableImageGenerationCall(ResponseItem.ImageGenerationCall(id = ResponseItemId("img_1"), status = "completed", result = "b64")),
        )) {
            val s = testStateStorage()
            s.appendTestCommits(testUserMessage("Hosted"), event)
            assertEquals(AgentState.ToolCompleted, s.reopen().testState())
        }
    }

    test("pending overlays a sealed error only at a later history index") {
        val error = StableError("failed")
        val failure = AgentState.Completed.Failure(error.message, cancelled = false)
        suspend fun phase(type: AgentCommitType?, stateIndex: Int, pendingIndex: Int, pending: List<PendingRecord>): AgentState {
            val stateCommit = when (type) {
                null -> null
                AgentCommitType.Error -> error
                AgentCommitType.ToolPatch -> testCompletedTool(testFunctionCall("lookup", "call-1"), "done")
                AgentCommitType.AssistantMessageCommentary ->
                    StableAssistantMessage(listOf(ContentItem.OutputText("c")), phase = MessagePhase.Commentary)
                else -> error("Unsupported fixture type: $type")
            }
            val rows = listOfNotNull(
                stateCommit?.let { IndexedAgentCommit(stateIndex, it, ordinal = 0) },
                UnstableSnapshot(pending).takeIf { pendingIndex >= 0 }
                    ?.let { IndexedAgentCommit(pendingIndex, it, ordinal = 1) },
            )
            val storage = InMemoryKodexAgentStorage.importCommits(null, rows)
            val head = storage.currentHead()
            return storage.getStateAt(head.revertClock, head.headIndex)
        }

        val ordinary = PendingReadMedia("call-1", arguments = ReadMediaToolArguments("a.png"))
        val await = PendingAwait(
            callId = "await-1",
            arguments = AwaitEventArguments("wait", 5),
            timeoutAt = Instant.parse("2026-12-13T10:05:00Z"),
        )

        assertEquals(AgentState.Empty, phase(null, -1, -1, emptyList()))
        assertEquals(failure, phase(AgentCommitType.Error, 10, 9, listOf(ordinary)))
        assertEquals(failure, phase(AgentCommitType.Error, 10, 10, listOf(await)))
        assertEquals(AgentState.ToolPending(listOf(ordinary)), phase(AgentCommitType.Error, 10, 11, listOf(ordinary)))
        assertEquals(AgentState.AwaitPending(listOf(await)), phase(AgentCommitType.Error, 10, 11, listOf(await)))
        assertEquals(AgentState.ToolPending(listOf(await, ordinary)), phase(AgentCommitType.Error, 10, 11, listOf(await, ordinary)))
        assertEquals(failure, phase(AgentCommitType.Error, 10, 12, emptyList()))
        assertEquals(AgentState.ToolPending(listOf(ordinary)), phase(AgentCommitType.ToolPatch, 12, 11, listOf(ordinary)))
        assertEquals(AgentState.AwaitPending(listOf(await)), phase(AgentCommitType.AssistantMessageCommentary, 12, 11, listOf(await)))
    }
}
