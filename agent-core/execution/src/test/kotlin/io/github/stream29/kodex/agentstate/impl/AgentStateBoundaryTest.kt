package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstate.contract.canResume
import io.github.stream29.kodex.agentstate.contract.canCompact

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.getStateAt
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
    test("checkpoints bound replay but explicit decisions override their default success") {
        val storage = testStateStorage()
        val clock = storage.currentHead().revertClock
        val decision = Completed.Success
        val native = CompactionPoint.Native(encryptedContent = "native")
        val summary = CompactionPoint.Summary("summary")
        for (point in listOf(native, summary)) {
            storage.appendTestCommits(testUserMessage("before ${point.commitType}"))
            val checkpoint = storage.appendTestCommits(point)
            assertEquals(AgentState.Completed.Success, storage.getStateAt(clock, checkpoint))
            val resumed = storage.appendTestCommits(point, Resume())
            val completed = storage.appendTestCommits(point, decision)
            assertEquals(AgentState.Resuming, storage.getStateAt(clock, resumed))
            assertEquals(AgentState.Completed.Success, storage.getStateAt(clock, completed))
            assertEquals(listOf(point), storage.activeMessageWindowAt(resumed))
            assertEquals(listOf(point), storage.activeMessageWindowAt(completed))
        }
    }

    test("child input and answered Ask histories keep the single implicit resume until steer delivery") {
        val ask = StableAskUserEvent(AskId(1), oracleAskQuestions(1), oracleAskResponse(1))
        for (event in listOf(testUserMessage("follow-up"), ask)) {
            val child = testStateStorage()
            val clock = child.currentHead().revertClock
            val failed = child.appendTestCommits(Completed.Failure("prior failure"))
            val resumed = child.appendTestCommits(Resume())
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
            assertEquals(emptyList<Resume>(), child.activeMessageWindowAt(delivered).filterIsInstance<Resume>())
        }
    }

    test("sparse history and failure state are bounded by the requested position") {
        val source = testStateStorage()
        val userAt = source.appendTestCommits(testUserMessage("Question"))
        source.appendTestCommits(StableRetry(1, "retry"), LlmRequestMeta.Usage(42))
        assertEquals(AgentState.UserMessage, source.testState())
        val compactedAt = source.appendTestCommits(CompactionPoint.Native(encryptedContent = "compact"), Resume())
        source.appendTestCommits(StableRetry(2, "observation"))
        assertEquals(AgentState.Resuming, source.testState())
        source.appendTestCommits(Completed.Failure("terminal failure"))
        assertTrue(source.testState() is AgentState.Completed.Failure)
        val clock = source.currentHead().revertClock
        assertEquals(AgentState.UserMessage, source.getStateAt(clock, userAt))
        assertEquals(AgentState.Resuming, source.getStateAt(clock, compactedAt))

        assertTrue(source.testState().canResume && source.testState().canCompact)
        assertFailsWith<RevertClockMismatchException> { source.getStateAt(RevertClock(clock.value + 1L), compactedAt) }
    }

    test("storage batch atomicity, ordinal ties, sparse fork import, and reopened hosted tool phases") {
        val storage = InMemoryKodexAgentStorage.empty()
        assertEquals(0L, storage.currentHead().headIndex)
        storage.initialize(testResponsesSettings())
        val saved = testUserMessage("persisted")
        val at = storage.appendTestCommits(saved)
        val settings = storage.getSettingsAt(at)
        assertFailsWith<IllegalArgumentException> { storage.appendTestCommits(testUserMessage("not persisted"), settings, settings) }
        assertEquals(at, storage.currentHead().headIndex)
        assertEquals(listOf(saved), storage.groupAt(at))

        val tool = testCompletedTool(testFunctionCall("lookup", "call-1"), "done")
        val toolAt = storage.appendTestCommits(IndexEvent.NoSteer.LegacyDeveloperMessage(listOf(ContentItem.InputText("Context"))), tool)
        val compactAt = storage.appendTestCommits(CompactionPoint.Native(encryptedContent = "c1"), StableRetry(1, "obs"), Resume())
        val errorAt = storage.appendTestCommits(CompactionPoint.Native(encryptedContent = "c2"), Completed.Failure("fail"))
        val clock = storage.currentHead().revertClock
        assertEquals(AgentState.ToolCompleted, storage.getStateAt(clock, toolAt))
        assertEquals(AgentState.Resuming, storage.getStateAt(clock, compactAt))
        assertEquals(AgentState.Completed.Failure("fail", false), storage.getStateAt(clock, errorAt))

        val q = testUserMessage("Question")
        val a = testAssistantMessage("Answer")
        val fork = InMemoryKodexAgentStorage.importCommits(
            null,
            testStateStorage().getCommitExact(1L) + listOf(IndexedAgentCommit(2, q, Instant.DISTANT_PAST), IndexedAgentCommit(3, a, Instant.DISTANT_PAST)),
        )
        assertEquals(AgentState.Completed.Success, fork.testState())
        val rows = fork.getCommitsIn(1L..3L, CommitType.IndexCommitTypes)
        assertEquals(listOf(2L, 3L), rows.map { it.commitIndex })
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

    test("pending is independent of the latest state-bearing group") {
        val error = Completed.Failure("failed")
        val failure = AgentState.Completed.Failure(error.message, cancelled = false)
        suspend fun phase(type: CommitType?, stateIndex: Long, pendingIndex: Long, pending: List<PendingRecord>): AgentState {
            val stateCommit = when (type) {
                null -> null
                CommitType.CompletedFailure -> error
                CommitType.WorkCompletedTool -> testCompletedTool(testFunctionCall("lookup", "call-1"), "done")
                CommitType.AssistantMessageCommentary ->
                    AssistantMessage.Commentary(listOf(ContentItem.OutputText("c")))
                else -> error("Unsupported fixture type: $type")
            }
            val rows = listOfNotNull(
                stateCommit?.let { IndexedAgentCommit(stateIndex, it, partIndex = 0) },
                Snapshot.PendingTools(pending).takeIf { pendingIndex >= 0 }
                    ?.let { IndexedAgentCommit(pendingIndex, it, partIndex = 1) },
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
        assertEquals(AgentState.ToolPending(listOf(ordinary)), phase(CommitType.CompletedFailure, 10, 9, listOf(ordinary)))
        assertEquals(AgentState.AwaitPending(listOf(await)), phase(CommitType.CompletedFailure, 10, 10, listOf(await)))
        assertEquals(AgentState.ToolPending(listOf(ordinary)), phase(CommitType.CompletedFailure, 10, 11, listOf(ordinary)))
        assertEquals(AgentState.AwaitPending(listOf(await)), phase(CommitType.CompletedFailure, 10, 11, listOf(await)))
        assertEquals(AgentState.ToolPending(listOf(await, ordinary)), phase(CommitType.CompletedFailure, 10, 11, listOf(await, ordinary)))
        assertEquals(failure, phase(CommitType.CompletedFailure, 10, 12, emptyList()))
        assertEquals(AgentState.ToolPending(listOf(ordinary)), phase(CommitType.WorkCompletedTool, 12, 11, listOf(ordinary)))
        assertEquals(AgentState.AwaitPending(listOf(await)), phase(CommitType.AssistantMessageCommentary, 12, 11, listOf(await)))
    }
}
