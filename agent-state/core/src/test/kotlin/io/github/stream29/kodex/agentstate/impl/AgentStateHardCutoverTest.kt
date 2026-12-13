package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.KodexAgentState
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderStreamSink
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.SwitchCodec
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchLlmResult
import io.github.stream29.kodex.agentstate.contract.SwitchReplayFailure
import io.github.stream29.kodex.agentstate.contract.SwitchReplayRejection
import io.github.stream29.kodex.agentstate.contract.canCompactFromErrorPredecessor
import io.github.stream29.kodex.agentstate.contract.canResumeFromErrorPredecessor
import io.github.stream29.kodex.agentstate.contract.errorPredecessorAt
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableRetry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.toFailedCommitOrNull
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingServerToolSearch
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.UpdatePlanArgs
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.json.JsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

val agentStateHardCutoverTest by testSuite {
    test("projects all eight phases at a bounded index; A and O never change the phase") {
        val storage = InMemoryKodexAgentStorage(settings)
        val initial = storage.currentHead()
        val clock = initial.revertClock
        val ask = storage.createAskUser(questions, deliveryMode = AskUserDeliveryMode.SynchronousCli)
        val answer = storage.answerAskUser(ask.askId, response)
        val wake = StableAskUserEvent(ask.askId, questions, response)
        val awakenAt = storage.append(wake)
        val commentaryAt = storage.append(assistant(MessagePhase.Commentary))
        val finalAt = storage.append(assistant(MessagePhase.FinalAnswer))
        val tool = PendingPlanUpdate("plan", arguments = plan)
        val arguments = AwaitEventArguments(message = "wait", timeoutSeconds = 5)
        val await = PendingAwait("wait", arguments = arguments, timeoutAt = arguments.timeoutAt(OracleTimestamp)!!)
        val mixedAt = storage.append(UnstableSnapshot(listOf(await, tool)))
        val awaitingAt = storage.append(UnstableSnapshot(listOf(await)), StablePlanUpdate(tool.callId, arguments = plan))
        val completedAt = storage.append(UnstableSnapshot(emptyList()))
        val compactedAt = storage.append(StableSummaryCompaction("summary"))
        val errorAt = storage.append(StableError("error"))
        val observedAt = storage.append(AskUserSnapshot(listOf(answer)), StableRetry(1, "retry"))

        for ((index, state) in listOf(
            -1 to AgentState.Empty,
            initial.headIndex to AgentState.Empty,
            (awakenAt - 1) to AgentState.Empty,
            awakenAt to AgentState.UserMessage,
            commentaryAt to AgentState.AssistantCommentary,
            finalAt to AgentState.AssistantFinal,
            mixedAt to AgentState.ToolPending(listOf(await, tool)),
            awaitingAt to AgentState.AwaitPending(listOf(await)),
            completedAt to AgentState.ToolCompleted,
            compactedAt to AgentState.Compacted,
            errorAt to AgentState.Error,
            observedAt to AgentState.Error,
        )) {
            assertEquals(state, storage.getStateAt(clock, index), "at history index $index")
        }
        val frontier = storage.currentMainTrackFrontier()
        storage.revertTo(clock, frontier.turnClock, finalAt)
        assertFailsWith<RevertClockMismatchException> { storage.getStateAt(clock, -1) }
        assertEquals(AgentState.AssistantFinal, storage.getStateAt(storage.currentHead().revertClock, finalAt))
    }

    test("steer appends claimed events once in ordinal order and rotates only request turn identity") {
        val storage = InMemoryKodexAgentStorage(settings)
        storage.append(assistant(MessagePhase.FinalAnswer))
        val (_, initial) = storage.beginTurn()
        val host = TestStateHost(storage, initial)
        val first = StableUserMessage(listOf(ContentItem.InputText("one")))
        val second = StableUserMessage(listOf(ContentItem.InputText("two")))
        val agent = state(storage, host)
        val previous = storage.getSettingsAt(initial.mainTrackIndex)

        assertFalse(agent is AgentLlmProvider)
        val index = agent.consumeSteer(listOf(first, second))
        val next = storage.getSettingsAt(index)
        assertEquals(listOf(next, first, second), storage.getCommitExact(index).map { it.commit })
        assertNotEquals(previous.turnId, next.turnId)
        assertEquals(previous.copy(turnId = next.turnId), next)
        assertEquals(initial.turnClock, storage.currentMainTrackFrontier().turnClock)
        assertEquals(index, agent.consumeSteer(emptyList()))

        storage.beginTurn()
        assertFailsWith<IllegalStateException> { agent.consumeSteer(listOf(second)) }
        assertEquals(index, storage.latestIndex())
    }

    test("direct switch surfaces the typed replay rejection with no settings or compaction writes") {
        val storage = InMemoryKodexAgentStorage(settings)
        val user = StableUserMessage(listOf(ContentItem.InputText("replay")))
        storage.append(user)
        val (before, frontier) = storage.beginTurn()
        val request = SwitchLlmRequest(settings.cwd, responses.copy(providerId = "target"), before.revertClock)
        val agent = state(storage, TestStateHost(storage, frontier))
        val rejection = SwitchReplayRejection(SwitchReplayFailure.ContextBudgetExceeded, "target context is too small")
        val codec = object : SwitchCodec by AcceptReplay {
            override suspend fun validateReplay(
                window: List<AgentCommit>,
                target: SwitchLlmRequest,
                targetSettings: KodexAgentSettings,
                nativeCheckpointProviderId: String?,
            ): SwitchReplayRejection {
                assertEquals(listOf(user), window)
                assertEquals(request, target)
                return rejection
            }
        }
        assertEquals(
            SwitchLlmResult.Rejected(SwitchLlmRejection.MigrationFailed, rejection.detail, rejection.reason),
            agent.switchLlm(request, codec),
        )
        assertEquals(before, storage.currentHead())
        val applied = agent.switchLlm(request, AcceptReplay)
        assertEquals(SwitchLlmResult.Applied(before.headIndex + 1, false, false), applied)
        val saved = storage.getSettingsAt(storage.latestIndex())
        assertEquals(request.providerConfig, saved.runner.providerConfig)
        assertEquals(storage.getSettingsAt(before.headIndex).copy(runner = saved.runner), saved)
    }

    test("settings CAS uses durable value and rejects binding changes") {
        val storage = InMemoryKodexAgentStorage(settings)
        val agent = state(storage)
        val current = storage.getSettingsAt(storage.latestIndex())
        assertTrue(agent.compareAndSetSettings(current.copy(), current.copy(name = "updated")))
        assertFalse(agent.compareAndSetSettings(current, current.copy(name = "stale")))
        val latest = storage.currentHead()
        val updated = storage.getSettingsAt(latest.headIndex)
        assertTrue(agent.compareAndSetSettings(updated, updated))
        assertFailsWith<IllegalArgumentException> {
            agent.compareAndSetSettings(updated, updated.copy(cwd = AgentCwd("local", "/elsewhere")))
        }
        assertEquals(latest, storage.currentHead())
    }

    test("consumeSteer works without any LLM provider bound") {
        val storage = InMemoryKodexAgentStorage(settings)
        val (_, initial) = storage.beginTurn()
        val host = TestStateHost(storage, initial)
        val providerless = KodexAgentState(
            storage,
            { id, answer -> storage.answerAskUser(id, answer) },
            AgentStateExecution(provider = null, host = host),
        )
        val event = StableUserMessage(listOf(ContentItem.InputText("providerless steer")))
        val index = providerless.consumeSteer(listOf(event))
        assertEquals(listOf(event), storage.getCommitExact(index).map { it.commit })
        assertEquals(AgentState.UserMessage, storage.getStateAt(initial.revertClock, index))
    }

    test("getStateAt applies pIdx > sIdx precedence for Error, orphan pending cleanup, and v8 dirty prefix rewind") {
        val storage = InMemoryKodexAgentStorage(settings)
        val (_, turn) = storage.beginTurn()
        val clock = turn.revertClock
        val tool = PendingPlanUpdate("plan-1", arguments = plan)
        val orphan = PendingServerToolSearch(
            ResponseItem.ServerToolSearchCall(id = ResponseItemId("orphan-search"), arguments = JsonObject(emptyMap())),
        )

        // v8 dirty prefix: pending committed before or at the same index as Error -> Error dominates.
        val dirtyPendingAt = storage.append(UnstableSnapshot(listOf(tool)))
        val errorAt = storage.append(StableError("v8 failure"))
        assertEquals(AgentState.ToolPending(listOf(tool)), storage.getStateAt(clock, dirtyPendingAt))
        assertEquals(AgentState.Error, storage.getStateAt(clock, errorAt))

        // Single-transaction cleanup clears P and writes StableError together.
        val failedCommit = checkNotNull(tool.toFailedCommitOrNull("cancelled"))
        val cleanErrorAt = storage.append(UnstableSnapshot(emptyList()), failedCommit, StableError("clean failure"))
        assertEquals(AgentState.Error, storage.getStateAt(clock, cleanErrorAt))
        assertEquals(emptyList(), storage.getUnstableAtOrNull(cleanErrorAt))

        // Resume(Error) -> addPending (pIdx > sIdx) immediately leaves Error.
        val pendingAfterErrorAt = storage.addPendingIfAt(clock, turn.turnClock, orphan, OracleTimestamp)
        assertTrue(pendingAfterErrorAt > cleanErrorAt)
        assertEquals(AgentState.ToolPending(listOf(orphan)), storage.getStateAt(clock, pendingAfterErrorAt))

        // Stateless orphan settlement (completed = null) empties P -> re-exposes Error.
        val settledEmptyAt = storage.settlePendingIfAt(clock, turn.turnClock, orphan, completed = null, timestamp = OracleTimestamp)
        assertEquals(emptyList(), storage.getUnstableAtOrNull(settledEmptyAt))
        assertEquals(AgentState.Error, storage.getStateAt(clock, settledEmptyAt))

        // Rewinding back to the v8 dirty prefix keeps Error dominant because pIdx <= sIdx.
        val rewound = storage.revertTo(clock, turn.turnClock, errorAt)
        assertEquals(AgentState.Error, storage.getStateAt(rewound.revertClock, errorAt))
        assertEquals(listOf(tool), storage.getUnstableAtOrNull(errorAt))
    }

    test("errorPredecessorAt projects bounded O(1) non-Error predecessors at historical positions") {
        val emptyError = InMemoryKodexAgentStorage(settings)
        val emptyClock = emptyError.currentHead().revertClock
        assertEquals(AgentState.Empty, emptyError.errorPredecessorAt(emptyClock, -1))
        val emptyErrorAt = emptyError.append(StableError("empty error"))
        emptyError.append(StableSubagentCreatedEvent(AgentId(77), "child", "work"))
        val emptyPred = emptyError.errorPredecessorAt(emptyClock, emptyErrorAt)
        assertEquals(AgentState.Empty, emptyPred)
        assertFalse(emptyPred.canResumeFromErrorPredecessor)
        assertFalse(emptyPred.canCompactFromErrorPredecessor)

        // Historical AssistantFinal + Error remains AssistantFinal (canResume=false, canCompact=true)
        // even after resumable messages and later errors are appended at the live head.
        val timeline = InMemoryKodexAgentStorage(settings)
        val clock = timeline.currentHead().revertClock
        timeline.append(StableUserMessage(listOf(ContentItem.InputText("q1"))))
        val finalAt = timeline.append(assistant(MessagePhase.FinalAnswer))
        val finalError1At = timeline.append(StableError("after final 1"))
        val finalError2At = timeline.append(StableError("after final 2"))
        val laterUserAt = timeline.append(StableUserMessage(listOf(ContentItem.InputText("q2"))))
        val laterUserErrorAt = timeline.append(StableError("after q2"))
        val commentaryAt = timeline.append(assistant(MessagePhase.Commentary))
        val commentaryErrorAt = timeline.append(StableError("after commentary"))
        val toolAt = timeline.append(StablePlanUpdate("plan-err", arguments = plan))
        val toolErrorAt = timeline.append(StableError("after tool"))
        val summaryCompactAt = timeline.append(StableSummaryCompaction("summary"))
        val summaryCompactErrorAt = timeline.append(StableError("after summary compaction"))
        val nativeCompactAt = timeline.append(StableContextCompaction(encryptedContent = "opaque"))
        val nativeCompactErrorAt = timeline.append(StableError("after native compaction"))
        timeline.append(StableRetry(1, "obs"))

        var observedMaxBound = -1
        val boundedStorage = object : MutableKodexAgentStorage by timeline {
            override suspend fun getLastCommitsIn(
                range: IntRange,
                types: Set<AgentCommitType>,
                limit: Int,
                expectedRevertClock: RevertClock?,
            ): List<IndexedAgentCommit> {
                assertEquals(1, limit)
                assertFalse(AgentCommitType.Error in types)
                assertEquals(0, range.first)
                assertTrue(range.last <= observedMaxBound, "must stay bounded to requested position $observedMaxBound, got $range")
                return timeline.getLastCommitsIn(range, types, limit, expectedRevertClock)
            }
        }

        for (historicalPos in listOf(finalAt, finalError1At, finalError2At)) {
            observedMaxBound = historicalPos
            val pred = boundedStorage.errorPredecessorAt(clock, historicalPos)
            assertEquals(AgentState.AssistantFinal, pred, "at historical position $historicalPos")
            assertFalse(pred.canResumeFromErrorPredecessor)
            assertTrue(pred.canCompactFromErrorPredecessor)
        }

        for ((pos, expected) in listOf(
            laterUserAt to AgentState.UserMessage,
            laterUserErrorAt to AgentState.UserMessage,
            commentaryAt to AgentState.AssistantCommentary,
            commentaryErrorAt to AgentState.AssistantCommentary,
            toolAt to AgentState.ToolCompleted,
            toolErrorAt to AgentState.ToolCompleted,
            summaryCompactAt to AgentState.Compacted,
            summaryCompactErrorAt to AgentState.Compacted,
            nativeCompactAt to AgentState.Compacted,
            nativeCompactErrorAt to AgentState.Compacted,
        )) {
            observedMaxBound = pos
            val pred = boundedStorage.errorPredecessorAt(clock, pos)
            assertEquals(expected, pred, "at historical position $pos")
            assertTrue(pred.canResumeFromErrorPredecessor, "expected canResume=true for $expected at $pos")
            assertTrue(pred.canCompactFromErrorPredecessor, "expected canCompact=true for $expected at $pos")
        }

        assertFailsWith<RevertClockMismatchException> {
            timeline.errorPredecessorAt(RevertClock(clock.value + 1L), finalError2At)
        }
    }
}

private val responses = AgentProviderConfig.Responses("source", OpenAiModelId("test"))
private val settings = KodexAgentSettings(
    cwd = AgentCwd("local", "/project"),
    runner = AgentRunnerSettings.Responses(responses),
    threadId = "thread",
    windowNumber = 2,
)
private val plan = UpdatePlanArgs(plan = emptyList())
private val questions = RequestUserInputArgs(emptyList())
private val response = RequestUserInputResponse(emptyMap())
private fun assistant(phase: MessagePhase) = StableAssistantMessage(listOf(ContentItem.OutputText("answer")), phase = phase)

private suspend fun MutableKodexAgentStorage.append(vararg commits: AgentCommit): Int {
    val frontier = currentMainTrackFrontier()
    return commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, commits.toList())
}

private fun state(storage: MutableKodexAgentStorage, host: ProviderHost? = null): KodexAgentState =
    KodexAgentState(storage, { id, answer -> storage.answerAskUser(id, answer) }, host?.let { AgentStateExecution(NoProviderWork, it) })

private object AcceptReplay : SwitchCodec {
    override suspend fun canReuseContinuation(
        source: KodexAgentSettings, continuation: ContinuationCursor, target: SwitchLlmRequest,
    ): Boolean = false

    override suspend fun validateReplay(
        window: List<AgentCommit>, target: SwitchLlmRequest, targetSettings: KodexAgentSettings,
        nativeCheckpointProviderId: String?,
    ): SwitchReplayRejection? = null
}

private object NoProviderWork : AgentLlmProvider {
    override val switchCodec: SwitchCodec get() = AcceptReplay
    override suspend fun requestLlm(
        host: ProviderHost, turn: ProviderTurn, prefix: suspend (KodexAgentSettings) -> List<ResponseItem.HistoryItem>,
    ): RequestFinish = error("Unexpected request")
    override suspend fun compact(
        host: ProviderHost, trigger: CompactionTrigger, reason: CompactionReason, phase: CompactionPhase,
    ): Int = error("Unexpected compaction")
    override suspend fun completeToolCall(host: ProviderHost, completed: AgentCommit.CompletedTool): Int =
        error("Unexpected tool completion")
    override suspend fun clearPending(
        host: ProviderHost, message: String, includeAwaits: Boolean, onCommitted: (Int) -> Unit,
    ): Int = error("Unexpected pending cleanup")
}

private class TestStateHost(
    override val storage: MutableKodexAgentStorage,
    private val owned: MainTrackFrontier,
) : ProviderHost {
    override suspend fun currentFrontier() = storage.currentMainTrackFrontier()
    override suspend fun requireActiveTurn() {
        val current = currentFrontier()
        check(current.revertClock == owned.revertClock && current.turnClock == owned.turnClock)
    }
    override fun observePreemptingControl() = emptyFlow<Unit>()
    override suspend fun hasValidPreemptingControl() = false
    override suspend fun <T> withStreamingOutput(
        block: suspend ProviderStreamSink.() -> T,
    ): T = error("Unexpected output streaming")
    override suspend fun commit(expected: MainTrackFrontier, commits: List<AgentCommit>): Int {
        requireActiveTurn()
        return storage.commitIfAt(expected.revertClock, expected.turnClock, expected.mainTrackIndex, commits)
    }
    override suspend fun append(commits: List<AgentCommit>, patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?): Int =
        error("Unexpected append")
    override suspend fun addPending(pending: PendingRecord): Int = error("Unexpected pending addition")
    override suspend fun settlePending(
        pending: PendingRecord, completed: AgentCommit.CompletedTool?, trailingCommits: List<AgentCommit>,
        patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
    ): Int =
        error("Unexpected pending settlement")
    override suspend fun replacePending(oldPending: PendingRecord, newPending: PendingRecord): Int =
        error("Unexpected pending replacement")
    override suspend fun createAskUser(questions: RequestUserInputArgs, deliveryMode: AskUserDeliveryMode) =
        storage.createAskUser(questions, deliveryMode = deliveryMode)

    override suspend fun rollbackAcpContinuationIfPresent(
        externalSessionId: String,
        created: Boolean,
        expectedNextWatermark: Int,
        previousWatermark: Int?,
    ): Boolean = storage.rollbackAcpContinuationAt(
        owned, externalSessionId, created, expectedNextWatermark, previousWatermark, OracleTimestamp,
    )

    override suspend fun invalidateAcpContinuationIfCurrent(
        externalSessionId: String,
        reason: String,
    ): Boolean = storage.invalidateAcpContinuationAt(owned, externalSessionId, reason, OracleTimestamp)
}
