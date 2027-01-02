package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentstate.contract.allowsCompactionPhase
import io.github.stream29.kodex.agentstate.contract.canManuallyCompact
import io.github.stream29.kodex.agentstate.contract.canResume
import io.github.stream29.kodex.agentstate.contract.getStateAndPendingAt
import io.github.stream29.kodex.agentstate.contract.ManualCompactionHandling
import io.github.stream29.kodex.agentstate.contract.manualCompactionHandling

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
    test("checkpoints bound replay and remain transparent unless paired with an explicit lifecycle decision") {
        val storage = testStateStorage()
        val clock = storage.currentHead().revertClock
        val decision = Completed.Success
        val native = testCompactionPoint(CompactionPoint.Native(encryptedContent = "native"))
        val summary = testCompactionPoint(CompactionPoint.Summary("summary"))
        val handoff = testCompactionPoint(CompactionPoint.Handoff(1L, 0))
        for (point in listOf(native, summary, handoff)) {
            storage.appendTestCommits(testUserMessage("before ${point.artifact}"))
            val checkpoint = storage.appendTestCommits(point)
            assertEquals(AgentState.UserMessage, storage.getStateAt(clock, checkpoint))
            val resumed = storage.appendTestCommits(point, Resume())
            val completed = storage.appendTestCommits(point, decision)
            assertEquals(AgentState.Resuming, storage.getStateAt(clock, resumed))
            assertEquals(AgentState.Completed.Success, storage.getStateAt(clock, completed))
            assertEquals(listOf<AgentCommit>(point), storage.activeMessageWindowAt(resumed))
            assertEquals(listOf<AgentCommit>(point), storage.activeMessageWindowAt(completed))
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
        val compactedAt = source.appendTestCommits(testCompactionPoint(CompactionPoint.Native(encryptedContent = "compact")), Resume())
        source.appendTestCommits(StableRetry(2, "observation"))
        assertEquals(AgentState.Resuming, source.testState())
        source.appendTestCommits(Completed.Failure("terminal failure"))
        assertTrue(source.testState() is AgentState.Completed.Failure)
        val clock = source.currentHead().revertClock
        assertEquals(AgentState.UserMessage, source.getStateAt(clock, userAt))
        assertEquals(AgentState.Resuming, source.getStateAt(clock, compactedAt))

        assertTrue(source.testState().canResume && source.testState().allowsCompactionPhase)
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
        val compactAt = storage.appendTestCommits(testCompactionPoint(CompactionPoint.Native(encryptedContent = "c1")), StableRetry(1, "obs"), Resume())
        val errorAt = storage.appendTestCommits(testCompactionPoint(CompactionPoint.Native(encryptedContent = "c2")), Completed.Failure("fail"))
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

    test("all unified CompactionPoint variants are transparent to execution state") {
        val activeOnly = testCompactionPoint(active = listOf(testUserMessage("active")))
        val handoff = testCompactionPoint(CompactionPoint.Handoff(throughCommitIndex = 1L, throughPartIndex = 0))
        val native = testCompactionPoint(CompactionPoint.Native(encryptedContent = "n"))
        val summary = testCompactionPoint(CompactionPoint.Summary("s"))
        val transparentPoints = listOf(activeOnly, handoff, native, summary)
        val switchSettings = testResponsesSettings(model = OpenAiModelId("switched"))

        // Unified checkpoints on an empty timeline stay Empty.
        for (point in transparentPoints) {
            val s = testStateStorage()
            val idx = s.appendTestCommits(switchSettings, point, Continuation.Invalid("switch_llm"))
            assertEquals(AgentState.Empty, s.getStateAt(s.currentHead().revertClock, idx))
        }

        // Transparent checkpoints preserve every preceding durable phase, even across consecutive switches.
        val baselines: List<Pair<AgentCommit, AgentState>> = listOf(
            Completed.Failure("boom") to AgentState.Completed.Failure("boom", cancelled = false),
            Completed.Success to AgentState.Completed.Success,
            testUserMessage("hello") to AgentState.UserMessage,
            testCompletedTool(testFunctionCall("lookup", "call-t1"), "ok") to AgentState.ToolCompleted,
            Resume() to AgentState.Resuming,
        )
        for ((baselineCommit, expectedState) in baselines) {
            val s = testStateStorage()
            s.appendTestCommits(baselineCommit)
            val clock = s.currentHead().revertClock
            for (point in transparentPoints) {
                val at = s.appendTestCommits(switchSettings, point, Continuation.Invalid("switch_llm"))
                assertEquals(expectedState, s.getStateAt(clock, at))
            }
        }

        // Same-group settled tool + transparent switch checkpoint (resume = false) projects to ToolCompleted.
        val settledTool = testCompletedTool(testFunctionCall("lookup", "call-same"), "ok")
        for (point in transparentPoints) {
            val s = testStateStorage()
            val clock = s.currentHead().revertClock
            val withoutResume = s.appendTestCommits(
                Snapshot.PendingTools(emptyList()),
                settledTool,
                switchSettings,
                point,
                Continuation.Invalid("switch_llm"),
            )
            assertEquals(AgentState.ToolCompleted, s.getStateAt(clock, withoutResume))

            val withResume = s.appendTestCommits(
                switchSettings,
                point,
                Continuation.Invalid("switch_llm"),
                Resume(),
            )
            assertEquals(AgentState.Resuming, s.getStateAt(clock, withResume))
        }

        // Reverting to a transparent switch checkpoint after UserMessage still sees UserMessage as retainedState.
        val revertStorage = testStateStorage()
        val (_, f) = revertStorage.beginTurn()
        revertStorage.appendTestCommits(testUserMessage("unfinished"))
        val cut = revertStorage.appendTestCommits(switchSettings, handoff, Continuation.Invalid("switch_llm"))
        revertStorage.appendTestCommits(testUserMessage("tail"))
        val rewound = revertStorage.revertTo(f.revertClock, f.turnClock, cut, resume = false)
        assertEquals(AgentState.Completed.Success, revertStorage.getStateAt(rewound.revertClock, rewound.headIndex))
    }

    test("manual compaction prefix truth table covers negative markers and positive history bases") {
        val storage = testStateStorage()
        val emptyClock = storage.currentHead().revertClock
        assertFalse(storage.canManuallyCompact(storage.getStateAndPendingAt(emptyClock, 0L), emptyClock))
        assertFalse(storage.manualCompactionEligibleAt(1L))
        val prefixTable: List<Pair<List<AgentCommit>, Boolean>> = listOf(
            listOf<AgentCommit>(
                IndexEvent.NoSteer.ProgressNote("note"),
                IndexEvent.NoSteer.LegacyDeveloperMessage(listOf(ContentItem.InputText("developer"))),
            ) to false,
            listOf(StableRetry(1, "retry"), LlmRequestMeta.Usage(42)) to false,
            listOf(Continuation.Invalid("cursor_only")) to false,
            listOf(Completed.Failure("first")) to false,
            listOf(Completed.Failure("second")) to false,
            listOf(testResponsesSettings(name = "settings-only")) to false,
            listOf(Completed.Success) to false,
            listOf(Resume()) to false,
            listOf(testUserMessage("steer")) to true,
            listOf(Completed.Failure("after steer")) to true,
        )
        for ((batch, expected) in prefixTable) {
            val at = storage.appendTestCommits(*batch.toTypedArray())
            assertEquals(expected, storage.manualCompactionEligibleAt(at))
        }

        val tool = testCompletedTool(testFunctionCall("lookup", "call-tool"), "done")
        val positiveBatches: List<List<AgentCommit>> = listOf(
            listOf(testUserMessage("hello")),
            listOf(IndexEvent.Steer.TurnAborted(TurnAbortReason.Failed), Completed.Failure("aborted")),
            listOf(AssistantMessage.Commentary(listOf(ContentItem.OutputText("commentary")))),
            listOf(testAssistantMessage("answer")),
            listOf(testAssistantMessage("answer"), Completed.Failure("after answer")),
            listOf(Work.Event.AwaitTimedOut()),
            listOf(tool, Completed.Failure("after tool")),
        )
        for (batch in positiveBatches) {
            val s = testStateStorage()
            assertFalse(s.manualCompactionEligibleAt(s.appendTestCommits(Completed.Failure("failed"))))
            assertTrue(s.manualCompactionEligibleAt(s.appendTestCommits(*batch.toTypedArray())))
        }

        val transparentPoints = listOf<CompactionPoint>(
            testCompactionPoint(active = listOf(testUserMessage("active"))),
            testCompactionPoint(CompactionPoint.Handoff(throughCommitIndex = 1L, throughPartIndex = 0)),
            testCompactionPoint(CompactionPoint.Native(encryptedContent = "native")),
            testCompactionPoint(CompactionPoint.Summary("summary")),
        )
        for (point in transparentPoints) {
            val rejected = testStateStorage()
            val rejectedAt = rejected.appendTestCommits(point, Completed.Failure("after transparent"))
            assertFalse(rejected.manualCompactionEligibleAt(rejectedAt))
            val retained = testStateStorage()
            retained.appendTestCommits(testUserMessage("steer"))
            val retainedAt = retained.appendTestCommits(point, Completed.Failure("after transparent"))
            assertTrue(retained.manualCompactionEligibleAt(retainedAt))
        }
    }

    test("manual compaction checkpoint fallback crosses reverse batches") {
        val transparent = listOf<CompactionPoint>(
            testCompactionPoint(),
            testCompactionPoint(CompactionPoint.Handoff(throughCommitIndex = 1L, throughPartIndex = 0)),
            testCompactionPoint(CompactionPoint.Native(encryptedContent = "native")),
            testCompactionPoint(CompactionPoint.Summary("summary")),
        )
        val cases: List<Pair<AgentCommit?, Boolean>> = listOf(
            null to false,
            testUserMessage("prior steer") to true,
            testAssistantMessage("prior answer") to true,
        )
        for ((prefixCommit, expected) in cases) {
            val storage = testStateStorage()
            if (prefixCommit != null) storage.appendTestCommits(prefixCommit)
            repeat(18) { index -> storage.appendTestCommits(transparent[index % transparent.size]) }
            val at = storage.appendTestCommits(Completed.Failure("failed"))
            assertEquals(expected, storage.manualCompactionEligibleAt(at))
        }
    }

    test("manual compaction keeps upper bound, pending, generation and fork boundaries") {
        val oldStorage = testStateStorage()
        val oldClock = oldStorage.currentHead().revertClock
        val failureAt = oldStorage.appendTestCommits(Completed.Failure("failed"))
        val oldPosition = oldStorage.getStateAndPendingAt(oldClock, failureAt)
        assertFalse(oldStorage.canManuallyCompact(oldPosition, oldClock))
        oldStorage.appendTestCommits(testUserMessage("future input"))
        assertFalse(oldStorage.canManuallyCompact(oldPosition, oldClock))
        assertFalse(oldStorage.canManuallyCompact(oldStorage.getStateAndPendingAt(oldClock, failureAt), oldClock))
        assertTrue(oldStorage.manualCompactionEligibleAt(oldStorage.currentHead().headIndex))

        val pendingStorage = testStateStorage()
        val ordinary = PendingReadMedia("call-1", arguments = ReadMediaToolArguments("a.png"))
        val await = PendingAwait(
            callId = "await-1",
            arguments = AwaitEventArguments("wait", 5),
            timeoutAt = Instant.parse("2026-12-13T10:05:00Z"),
        )
        suspend fun pendingStep(vararg commits: AgentCommit): Boolean =
            pendingStorage.manualCompactionEligibleAt(pendingStorage.appendTestCommits(*commits))
        assertFalse(pendingStep(Completed.Failure("failed")))
        assertFalse(pendingStep(Snapshot.PendingTools(listOf(ordinary))))
        assertFalse(pendingStep(Snapshot.PendingTools(emptyList())))
        assertTrue(pendingStep(testUserMessage("hello")))
        assertFalse(pendingStep(Snapshot.PendingTools(listOf(await))))
        assertTrue(pendingStep(Snapshot.PendingTools(emptyList())))
        assertFalse(pendingStep(Snapshot.PendingTools(listOf(await, ordinary))))
        assertTrue(pendingStep(Snapshot.PendingTools(emptyList())))

        val revertStorage = testStateStorage()
        val preRewindClock = revertStorage.currentHead().revertClock
        revertStorage.appendTestCommits(Completed.Failure("failed"))
        revertStorage.appendTestCommits(testUserMessage("steer"))
        val (_, f) = revertStorage.beginTurn()
        revertStorage.appendTestCommits(Completed.Failure("after steer"))
        val beforeRewind = revertStorage.getStateAndPendingAt(f.revertClock, revertStorage.currentHead().headIndex)
        assertTrue(revertStorage.canManuallyCompact(beforeRewind, f.revertClock))
        val rewoundToSteer = revertStorage.revertTo(f.revertClock, f.turnClock, 3L, resume = false)
        assertFailsWith<RevertClockMismatchException> {
            revertStorage.canManuallyCompact(beforeRewind, preRewindClock)
        }
        assertTrue(revertStorage.manualCompactionEligibleAt(rewoundToSteer.headIndex))
        val (_, f2) = revertStorage.beginTurn()
        val rewoundToFailure = revertStorage.revertTo(f2.revertClock, f2.turnClock, 2L, resume = false)
        assertTrue(rewoundToFailure.revertClock != rewoundToSteer.revertClock)
        assertFalse(revertStorage.manualCompactionEligibleAt(rewoundToFailure.headIndex))

        val settings: List<AgentCommit> = listOf(testResponsesSettings())
        val forkCases: List<Pair<List<List<AgentCommit>>, Boolean>> = listOf(
            listOf(settings, listOf(Completed.Failure("failed"))) to false,
            listOf(settings, listOf(Completed.Failure("failed")), listOf(testUserMessage("steer"))) to true,
            listOf(
                settings,
                listOf(testCompactionPoint(CompactionPoint.Native(encryptedContent = "native"))),
                listOf(Completed.Failure("failed")),
            ) to false,
            listOf(
                settings,
                listOf(testUserMessage("steer")),
                listOf(testCompactionPoint(CompactionPoint.Native(encryptedContent = "native"))),
                listOf(Completed.Failure("failed")),
            ) to true,
        )
        for ((groups, expected) in forkCases) {
            val rows = groups.flatMapIndexed { groupIndex, group ->
                group.map { commit -> IndexedAgentCommit(groupIndex + 1L, commit, Instant.DISTANT_PAST) }
            }
            val fork = InMemoryKodexAgentStorage.importCommits(null, rows)
            val head = fork.currentHead()
            val position = fork.getStateAndPendingAt(head.revertClock, head.headIndex)
            assertEquals(expected, fork.canManuallyCompact(position, head.revertClock))
            assertTrue(fork.canManuallyCompact(position, head.revertClock, allowInterruptAndUnchanged = true))
        }
        assertEquals(ManualCompactionHandling.UnchangedEmpty, AgentState.Empty.manualCompactionHandling())
        assertEquals(ManualCompactionHandling.InterruptPendingAndCompact, AgentState.ToolPending(listOf(ordinary)).manualCompactionHandling())
        assertEquals(ManualCompactionHandling.InterruptPendingAndCompact, AgentState.AwaitPending(listOf(await)).manualCompactionHandling())
        assertEquals(ManualCompactionHandling.Direct, AgentState.UserMessage.manualCompactionHandling())
    }
}

private suspend fun InMemoryKodexAgentStorage.manualCompactionEligibleAt(index: Long): Boolean {
    val clock = currentHead().revertClock
    val position = getStateAndPendingAt(clock, index)
    return canManuallyCompact(position, clock)
}
