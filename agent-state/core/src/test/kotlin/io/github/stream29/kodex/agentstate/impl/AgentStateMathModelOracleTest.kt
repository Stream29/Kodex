package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.errorPredecessorAt
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitTrack
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.utils.testmodeldsl.stateMachineSuite
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private val OracleSeeds: List<Long> = (0L until 100L).toList()

val agentStateMathModelOracleTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    stateMachineSuite(
        name = "X_a core reference state machine",
        modelFactory = ::XaOracleModel,
        sutFactory = { XaSut.create() },
        actions = ::generateXaTrace,
        applyModel = XaOracleModel::apply,
        applySut = { sut, action -> sut.apply(action) },
        observeModel = XaOracleModel::observe,
        observeSut = { sut -> sut.observe() },
        invariants = listOf(
            ::assertFiveTrackAndFrontierInvariants,
            ::assertEightStatePartitionAndTrackErasureInvariance,
            ::assertStaleTurnClockFenceEvenWhenMainTrackUnchanged,
            ::assertSwitchLlmPreservesWindowAndNeverCompacts,
            ::assertSafePointAndControlQueueInvariants,
        ),
        edgeCases = xaNamedEdgeCases(),
        seeds = OracleSeeds,
        seedOverride = System.getenv("KODEX_TEST_SEED")?.toLong(),
        closeSut = { sut -> sut.close() },
    )

    test("oracle detects broken turn_clock fence mutant and shrinks to minimal counterexample") {
        val noisyTrace = listOf(
            XaAction.BeginTurn,
            XaAction.CommitObservationOnly(ObservationKind.Retry),
            XaAction.CommitMainTrack(MainTrackBatchKind.UserText(1)),
            XaAction.BeginTurn,
            XaAction.CommitObservationOnly(ObservationKind.Usage),
            XaAction.AttemptStaleTurnClockWrite,
        )
        val (minimal, failure) = shrinkMutantFailure(noisyTrace, MutantKind.BrokenTurnClockFence)
        assertTrue(
            failure.message.orEmpty().contains("MainTrackFrontierMismatchException") ||
                failure.message.orEmpty().contains("Stale turn_clock") ||
                failure.message.orEmpty().contains("observation mismatch"),
            "Unexpected failure: ${failure.message}",
        )
        assertTrue(minimal.size < noisyTrace.size, "Expected shrunk trace smaller than ${noisyTrace.size}, got $minimal")
        assertTrue(XaAction.BeginTurn in minimal, "Minimal trace must keep BeginTurn: $minimal")
    }

    test("oracle detects A-track advancing MainTrackCommitIndex mutant and shrinks to minimal counterexample") {
        val noisyTrace = listOf(
            XaAction.BeginTurn,
            XaAction.CommitMainTrack(MainTrackBatchKind.UserText(1)),
            XaAction.CommitObservationOnly(ObservationKind.Retry),
            XaAction.CreateAskUser(AskUserDeliveryMode.SynchronousCli),
        )
        val (minimal, failure) = shrinkMutantFailure(noisyTrace, MutantKind.ATrackAdvancesMainTrack)
        assertTrue(
            failure.message.orEmpty().contains("mainTrackIndex") ||
                failure.message.orEmpty().contains("observation mismatch"),
            "Unexpected failure: ${failure.message}",
        )
        assertEquals(listOf(XaAction.CreateAskUser(AskUserDeliveryMode.SynchronousCli)), minimal)
    }

    test("oracle detects wrong safe-point queue-jump rule mutant and shrinks to minimal counterexample") {
        for (recovery in listOf(ControlKind.Resume, ControlKind.ClearPending)) {
            val noisyTrace = listOf(
                XaAction.BeginTurn,
                XaAction.CommitObservationOnly(ObservationKind.Retry),
                XaAction.CommitMainTrack(MainTrackBatchKind.PendingMixed(1, 2)),
                XaAction.EnqueueControl(ControlKind.AwaitTimeout, EnqueueIdMode.New),
                XaAction.EnqueueControl(ControlKind.Steer, EnqueueIdMode.New),
                XaAction.EnqueueControl(ControlKind.Compact, EnqueueIdMode.New),
                XaAction.EnqueueControl(recovery, EnqueueIdMode.New),
                XaAction.SafePointStep,
            )
            val (minimal, failure) = shrinkMutantFailure(noisyTrace, MutantKind.WrongSafePointQueueJump)
            assertTrue(failure.message.orEmpty().contains("observation mismatch"), "Unexpected failure: ${failure.message}")
            assertTrue(minimal.size < noisyTrace.size, "Expected shrunk trace smaller than ${noisyTrace.size}, got $minimal")
            assertTrue(XaAction.EnqueueControl(ControlKind.Compact, EnqueueIdMode.New) in minimal)
            assertTrue(XaAction.EnqueueControl(recovery, EnqueueIdMode.New) in minimal)
            assertEquals(XaAction.SafePointStep, minimal.last())
        }
    }
}

private fun xaNamedEdgeCases(): Map<String, List<XaAction>> = mapOf(
    "A-track advances Head not MainTrackCommitIndex across create and answer" to listOf(
        XaAction.BeginTurn,
        XaAction.CommitMainTrack(MainTrackBatchKind.UserText(1)),
        XaAction.CreateAskUser(AskUserDeliveryMode.SynchronousCli),
        XaAction.CreateAskUser(AskUserDeliveryMode.SteerTurn),
        XaAction.AnswerAskUser(slot = 0, expectWaitForAnswer = true),
        XaAction.AnswerAskUser(slot = 1, expectWaitForAnswer = false),
        XaAction.AnswerAskUser(slot = 0, expectWaitForAnswer = true), // duplicate answer rejected
        XaAction.CommitMainTrack(MainTrackBatchKind.AssistantFinal(2)),
    ),
    "single AskUser cancellation is terminal and leaves the main frontier unchanged" to listOf(
        XaAction.BeginTurn,
        XaAction.CommitMainTrack(MainTrackBatchKind.UserText(1)),
        XaAction.CreateAskUser(AskUserDeliveryMode.SteerTurn),
        XaAction.CreateAskUser(AskUserDeliveryMode.SynchronousCli),
        XaAction.CancelAskUser(slot = 3, AskUserCancellationReason.WaiterDisconnected), // missing
        XaAction.CancelAskUser(slot = 0, AskUserCancellationReason.WaiterDisconnected),
        XaAction.CancelAskUser(slot = 0, AskUserCancellationReason.AgentCompleted), // cannot change the reason
        XaAction.AnswerAskUser(slot = 0, expectWaitForAnswer = false), // rejected without a wakeup
        XaAction.AnswerAskUser(slot = 1, expectWaitForAnswer = true),
        XaAction.CancelAskUser(slot = 1, AskUserCancellationReason.AgentCompleted), // already answered
    ),
    "batch AskUser cancellation closes only pending entries in a single snapshot" to listOf(
        XaAction.CancelPendingAskUsers(AskUserCancellationReason.AgentCompleted), // empty snapshot
        XaAction.CreateAskUser(AskUserDeliveryMode.SynchronousCli),
        XaAction.AnswerAskUser(slot = 0, expectWaitForAnswer = true),
        XaAction.CreateAskUser(AskUserDeliveryMode.SteerTurn),
        XaAction.CancelAskUser(slot = 1, AskUserCancellationReason.WaiterDisconnected),
        XaAction.CreateAskUser(AskUserDeliveryMode.SynchronousCli),
        XaAction.CreateAskUser(AskUserDeliveryMode.SteerTurn),
        XaAction.CancelPendingAskUsers(AskUserCancellationReason.AgentCompleted),
        XaAction.CancelPendingAskUsers(AskUserCancellationReason.WaiterDisconnected), // already closed
        XaAction.AnswerAskUser(slot = 2, expectWaitForAnswer = true),
        XaAction.AnswerAskUser(slot = 3, expectWaitForAnswer = false), // rejected without a wakeup
    ),
    "all 8 durable phases plus H_meta and O noise" to listOf(
        XaAction.BeginTurn,
        XaAction.CommitObservationOnly(ObservationKind.Retry),
        XaAction.CommitMainTrack(MainTrackBatchKind.SubagentCreated(1)), // still Empty
        XaAction.CommitMainTrack(MainTrackBatchKind.UserText(2)), // UserMessage
        XaAction.CommitObservationOnly(ObservationKind.MessageCommit), // still UserMessage, no main-track advance
        XaAction.CommitMainTrack(MainTrackBatchKind.AssistantCommentary(3)), // AssistantCommentary
        XaAction.CommitMainTrack(MainTrackBatchKind.AssistantFinal(4)), // AssistantFinal
        XaAction.CommitMainTrack(MainTrackBatchKind.PendingMixed(5, 6)), // ToolPending
        XaAction.ClearPending(includeAwaits = false), // AwaitPending
        XaAction.CommitObservationOnly(ObservationKind.MessageCommit), // still awaiting both records
        XaAction.ClearPending(includeAwaits = true), // ToolCompleted
        XaAction.CommitMainTrack(MainTrackBatchKind.CompactionSummary(7)), // Compacted
        XaAction.CommitObservationOnly(ObservationKind.Error), // Error
    ),
    "Error and pending pIdx > sIdx precedence: Resume(Error)->addPending, orphan empty snapshot re-exposes Error, v8 dirty prefix rewind, single-tx failActiveTurn" to listOf(
        XaAction.BeginTurn,
        XaAction.CommitMainTrack(MainTrackBatchKind.UserText(1)),
        // v8 dirty prefix: pending before Error (pIdx < sIdx) and same-index [P, Error] (pIdx == sIdx) keep Error dominant.
        XaAction.CommitMainTrack(MainTrackBatchKind.PendingTwoTools(2, 3)),
        XaAction.CommitObservationOnly(ObservationKind.Error), // Error dominates dirty P
        XaAction.CommitMainTrack(MainTrackBatchKind.LegacyDirtyErrorWithPending(4, 5)), // same-index pIdx == sIdx -> Error
        // Single-transaction failActiveTurn clears P and writes StableError together.
        XaAction.SingleTransactionFailActiveTurn(6),
        // Empty pending single-transaction failActiveTurn omits UnstableSnapshot(emptyList()).
        XaAction.SingleTransactionFailActiveTurn(7),
        // Resume(Error) -> addPending (pIdx > sIdx) immediately leaves Error.
        XaAction.AddPendingOverCurrent(tag = 8, orphan = true),
        // Clearing stateless orphan pending writes P=[] and re-exposes Error.
        XaAction.ClearPending(includeAwaits = true),
        // Resume(Error) -> addPending(tool) leaves Error, then single-tx failActiveTurn clears cleanly.
        XaAction.AddPendingOverCurrent(tag = 9, orphan = false),
        XaAction.SingleTransactionFailActiveTurn(10),
        // Rewinding back into the v8 dirty prefix keeps Error dominant (pIdx <= sIdx).
        XaAction.RevertTo(RevertTarget.Middle),
    ),
    "stale turn_clock fenced even when MainTrackCommitIndex is unchanged" to listOf(
        XaAction.BeginTurn,
        XaAction.CommitMainTrack(MainTrackBatchKind.UserText(1)),
        XaAction.BeginTurn, // turnClock advances; mainTrackIndex unchanged
        XaAction.AttemptStaleTurnClockWrite,
        XaAction.CreateAskUser(AskUserDeliveryMode.SynchronousCli), // head advances; mainTrackIndex still unchanged
        XaAction.AttemptStaleTurnClockWrite,
    ),
    "switchLlm exact B-1, B, B+1 budget boundaries without mutating W or compacting" to listOf(
        XaAction.BeginTurn,
        XaAction.CommitMainTrack(MainTrackBatchKind.UserWithContinuation(1)),
        XaAction.CommitMainTrack(MainTrackBatchKind.AssistantFinal(2)),
        XaAction.SwitchLlm(SwitchTargetKind.ResponsesAltModel, BudgetBoundary.OverByOne), // B+1 -> Rejected, zero mutation
        XaAction.SwitchLlm(SwitchTargetKind.ResponsesAltModel, BudgetBoundary.Exact), // B -> Applied, W unchanged
        XaAction.SwitchLlm(SwitchTargetKind.ResponsesSameUpstreamAlias, BudgetBoundary.UnderByOne), // B-1 -> Applied, W unchanged
        XaAction.SwitchLlm(SwitchTargetKind.ResponsesOtherUpstream, BudgetBoundary.OverByOne), // B+1 -> Rejected
        XaAction.SwitchLlm(SwitchTargetKind.ResponsesSameBindingReasoning, BudgetBoundary.OverByOne), // same binding reuses K if active or checks budget
    ),
    "switchLlm rejects unreadable native checkpoint and PendingTools and StaleEpoch" to listOf(
        XaAction.BeginTurn,
        XaAction.CommitMainTrack(MainTrackBatchKind.CompactionNative(1)),
        XaAction.SwitchLlm(SwitchTargetKind.ResponsesOtherUpstream, BudgetBoundary.Unlimited), // UnreadableNativeCheckpoint
        XaAction.SwitchLlm(SwitchTargetKind.ResponsesSameUpstreamAlias, BudgetBoundary.Unlimited), // readable same upstream
        XaAction.SwitchLlm(SwitchTargetKind.StaleEpochAcp, BudgetBoundary.Unlimited), // StaleEpoch
        XaAction.CommitMainTrack(MainTrackBatchKind.PendingMixed(2, 3)),
        XaAction.SwitchLlm(SwitchTargetKind.Acp1, BudgetBoundary.Unlimited), // PendingTools (ToolPending)
        XaAction.ClearPending(includeAwaits = false),
        XaAction.SwitchLlm(SwitchTargetKind.Acp1, BudgetBoundary.Unlimited), // PendingTools (AwaitPending)
        XaAction.ClearPending(includeAwaits = true),
        XaAction.SwitchLlm(SwitchTargetKind.Acp1, BudgetBoundary.Unlimited), // Applied
        XaAction.SwitchLlm(SwitchTargetKind.ResponsesProviderA, BudgetBoundary.Exact), // back to Responses at exact B
    ),
    "out-of-order tool completions and mixed multi-row commits" to listOf(
        XaAction.BeginTurn,
        XaAction.CommitMainTrack(MainTrackBatchKind.MultiRowUserAndObservation(1)),
        XaAction.CommitMainTrack(MainTrackBatchKind.PendingTwoTools(2, 3)),
        XaAction.CompleteToolCall(pickFromBack = true), // complete second first
        XaAction.CompleteToolCall(pickFromBack = false), // complete remaining first
        XaAction.CompleteToolCall(pickFromBack = false), // no pending tool -> rejected cleanly
    ),
    "safe-point priority: Cancelling > ToolPending prefix bypass > strict FIFO" to listOf(
        XaAction.BeginTurn,
        XaAction.CommitMainTrack(MainTrackBatchKind.PendingMixed(1, 2)),
        XaAction.EnqueueControl(ControlKind.Steer, EnqueueIdMode.New),
        XaAction.EnqueueControl(ControlKind.Steer, EnqueueIdMode.SameIdSamePayload), // idempotent dedup
        XaAction.EnqueueControl(ControlKind.Compact, EnqueueIdMode.SameIdDifferentPayload), // PayloadConflict
        XaAction.EnqueueControl(ControlKind.Resume, EnqueueIdMode.New),
        XaAction.SafePointStep, // jumps leading Steer and dequeues Resume ONLY
        XaAction.EnqueueControl(ControlKind.Compact, EnqueueIdMode.New),
        XaAction.EnqueueControl(ControlKind.Resume, EnqueueIdMode.New),
        XaAction.SafePointStep, // Compact sits between Steer and Resume -> blocked, no jump!
        XaAction.SignalCancel, // Cancelling preempts all
        XaAction.SafePointStep, // blocked by Cancelling, FIFO untouched
        XaAction.BeginTurn, // new lease
        XaAction.ClearPending(includeAwaits = true),
        XaAction.SafePointStep, // not ToolPending -> strict FIFO pops leading Steer
    ),
    "ToolPending selects the first recovery after an AwaitTimeout/Steer prefix, but never crosses Compact" to listOf(
        XaAction.BeginTurn,
        XaAction.CommitMainTrack(MainTrackBatchKind.PendingMixed(1, 2)),
        XaAction.EnqueueControl(ControlKind.AwaitTimeout, EnqueueIdMode.New),
        XaAction.EnqueueControl(ControlKind.Steer, EnqueueIdMode.New),
        XaAction.EnqueueControl(ControlKind.ClearPending, EnqueueIdMode.New),
        XaAction.EnqueueControl(ControlKind.Resume, EnqueueIdMode.New),
        XaAction.SafePointStep, // ClearPending first; cannot prefer the later Resume
        XaAction.SafePointStep, // Resume, still behind the same prefix
        XaAction.SafePointStep, // prefix only, so nothing dequeues
        XaAction.EnqueueControl(ControlKind.Compact, EnqueueIdMode.New),
        XaAction.EnqueueControl(ControlKind.ClearPending, EnqueueIdMode.New),
        XaAction.SafePointStep, // Compact blocks ClearPending
        XaAction.ClearPending(includeAwaits = false), // AwaitPending, bypass no longer applies
        XaAction.SafePointStep, // FIFO pops AwaitTimeout
        XaAction.SafePointStep, // FIFO pops Steer
    ),
    "revertTo advances revertClock, rewinds all tracks, and prunes stale epoch controls" to listOf(
        XaAction.BeginTurn,
        XaAction.CommitMainTrack(MainTrackBatchKind.UserWithContinuation(1)),
        XaAction.CreateAskUser(AskUserDeliveryMode.SteerTurn),
        XaAction.EnqueueControl(ControlKind.Steer, EnqueueIdMode.New),
        XaAction.EnqueueControl(ControlKind.Resume, EnqueueIdMode.New),
        XaAction.RevertTo(RevertTarget.InitialSettings),
        XaAction.RevertTo(RevertTarget.HeadNoOp), // no-op still bumps revertClock
        XaAction.RevertTo(RevertTarget.Empty), // headIndex = -1
        XaAction.SwitchLlm(SwitchTargetKind.Acp1, BudgetBoundary.Unlimited), // Rejected(InvalidState)
        XaAction.CommitMainTrack(MainTrackBatchKind.ReinitializeSettings),
        XaAction.SwitchLlm(SwitchTargetKind.Acp1, BudgetBoundary.Unlimited), // Applied
    ),
)

// ============================================================================
// Per-step mathematical model invariants
// ============================================================================

private suspend fun assertFiveTrackAndFrontierInvariants(model: XaOracleModel, sut: XaSut) {
    val head = sut.storage.currentHead()
    val frontier = sut.storage.currentMainTrackFrontier()
    assertEquals(RevertClock(model.revertClock), head.revertClock, "revertClock mismatch")
    assertEquals(model.headIndex, head.headIndex, "headIndex mismatch")
    assertEquals(RevertClock(model.revertClock), frontier.revertClock, "frontier.revertClock mismatch")
    assertEquals(TurnClock(model.turnClock), frontier.turnClock, "frontier.turnClock mismatch")
    assertEquals(model.mainTrackIndex, frontier.mainTrackIndex, "frontier.mainTrackIndex mismatch")
    assertTrue(frontier.mainTrackIndex <= head.headIndex, "MainTrackCommitIndex must never exceed HeadIndex")

    // Ask-user writes and progress notes advance HeadIndex without advancing the main frontier.
    when (model.lastAction) {
        XaAction.CommitObservationOnly(ObservationKind.MessageCommit) -> {
            assertEquals(model.previousHeadIndex + 1, head.headIndex)
            assertEquals(model.previousMainTrackIndex, frontier.mainTrackIndex)
        }
        is XaAction.CreateAskUser -> {
            assertEquals(model.previousHeadIndex + 1, head.headIndex, "CreateAskUser must advance HeadIndex by 1")
            assertEquals(model.previousMainTrackIndex, frontier.mainTrackIndex, "CreateAskUser must not advance MainTrackCommitIndex")
        }
        is XaAction.AnswerAskUser -> {
            if (model.lastOutcome.startsWith("ask_answered:")) {
                assertEquals(model.previousHeadIndex + 1, head.headIndex, "AnswerAskUser must advance HeadIndex by 1")
                assertEquals(model.previousMainTrackIndex, frontier.mainTrackIndex, "AnswerAskUser must not advance MainTrackCommitIndex")
            } else {
                assertEquals(model.previousHeadIndex, head.headIndex, "Rejected AnswerAskUser must not advance HeadIndex")
                assertEquals(model.previousMainTrackIndex, frontier.mainTrackIndex, "Rejected AnswerAskUser must not advance MainTrackCommitIndex")
            }
            assertEquals(model.steerTurnWakeupCount, sut.steerTurnWakeupCount, "SteerTurn wakeup accounting mismatch")
        }
        is XaAction.CancelAskUser, is XaAction.CancelPendingAskUsers -> {
            val commits = if (model.cancelledByAction.isEmpty()) 0 else 1
            assertEquals(model.previousHeadIndex + commits, head.headIndex, "Cancellation appends a snapshot only when it closes an entry")
            assertEquals(model.previousMainTrackIndex, frontier.mainTrackIndex, "Cancellation must not move the main track")
            assertEquals(model.steerTurnWakeupCount, sut.steerTurnWakeupCount, "Cancellation must not wake a SteerTurn")
        }
        else -> Unit
    }
}

private suspend fun assertEightStatePartitionAndTrackErasureInvariance(model: XaOracleModel, sut: XaSut) {
    val head = sut.storage.currentHead()
    val allRows = if (head.headIndex >= 0) {
        sut.storage.getCommitsIn(0..head.headIndex, AgentCommitType.All, head.revertClock)
    } else {
        emptyList()
    }
    // Strip H_meta, O, and A tracks completely to prove getStateAt depends strictly on (H_state, P).
    val strippedRows = allRows.filter {
        it.commit.commitType.track == AgentCommitTrack.State || it.commit.commitType.track == AgentCommitTrack.Pending
    }
    val stripped = InMemoryKodexAgentStorage.importCommits(null, strippedRows)
    val strippedClock = stripped.currentHead().revertClock

    for (pos in -1..head.headIndex) {
        val expected = model.projectStateAt(pos)
        val actual = sut.storage.getStateAt(head.revertClock, pos)
        val afterErasure = stripped.getStateAt(strippedClock, pos)
        assertEquals(expected, actual, "getStateAt($pos) diverged from independent 8-state oracle")
        assertEquals(actual, afterErasure, "getStateAt($pos) was NOT invariant to H_meta/O/A track removal")
        val expectedErrorPred = model.projectErrorPredecessorAt(pos)
        val actualErrorPred = sut.storage.errorPredecessorAt(head.revertClock, pos)
        val erasedErrorPred = stripped.errorPredecessorAt(strippedClock, pos)
        assertEquals(expectedErrorPred, actualErrorPred, "errorPredecessorAt($pos) diverged from oracle")
        assertEquals(actualErrorPred, erasedErrorPred, "errorPredecessorAt($pos) was NOT invariant to H_meta/O/A track removal")
        // Verify exact 9-state partition membership.
        val partitionTag = when (actual) {
            AgentState.Empty -> 1
            AgentState.UserMessage -> 2
            AgentState.AssistantCommentary -> 3
            AgentState.AssistantFinal -> 4
            is AgentState.ToolPending -> 5
            is AgentState.AwaitPending -> 6
            AgentState.ToolCompleted -> 7
            AgentState.Compacted -> 8
            AgentState.Error -> 9
        }
        assertTrue(partitionTag in 1..9)
    }
}

private suspend fun assertStaleTurnClockFenceEvenWhenMainTrackUnchanged(model: XaOracleModel, sut: XaSut) {
    val frontier = sut.storage.currentMainTrackFrontier()
    if (frontier.turnClock.value <= 0L) return
    val beforeHead = sut.storage.currentHead()
    val staleClock = TurnClock(frontier.turnClock.value - 1L)
    assertFailsWith<MainTrackFrontierMismatchException>(
        "Stale turn_clock ${staleClock.value} write must be fenced even when MainTrackCommitIndex=${frontier.mainTrackIndex} matches",
    ) {
        sut.storage.commitIfAt(
            frontier.revertClock,
            staleClock,
            frontier.mainTrackIndex,
            listOf(StableError("invariant-stale-probe")),
            OracleTimestamp,
        )
    }
    assertEquals(beforeHead, sut.storage.currentHead(), "Fenced stale turn_clock write must not mutate Head")
    assertEquals(frontier, sut.storage.currentMainTrackFrontier(), "Fenced stale turn_clock write must not mutate Frontier")
}

private suspend fun assertSwitchLlmPreservesWindowAndNeverCompacts(model: XaOracleModel, sut: XaSut) {
    val head = sut.storage.currentHead()
    val frontier = sut.storage.currentMainTrackFrontier()
    val actualWindow = if (head.headIndex >= 0) {
        sut.storage.activeMessageWindowAt(head.headIndex, head.revertClock)
    } else {
        emptyList()
    }
    assertEquals(model.activeWindowAt(model.headIndex), actualWindow, "Active window W diverged from oracle")

    val action = model.lastAction as? XaAction.SwitchLlm ?: return
    // Explicit switchLlm MUST NEVER mutate active window W or write any compaction checkpoint.
    assertEquals(model.previousWindow, actualWindow, "switchLlm($action) must never mutate active window W")
    val checkpointCountNow = if (head.headIndex >= 0) {
        sut.storage.getCommitsIn(0..head.headIndex, AgentCommitType.CompactionCheckpointTypes, head.revertClock).size
    } else {
        0
    }
    assertEquals(model.previousCheckpointCount, checkpointCountNow, "switchLlm($action) must never implicitly compact")
    if (model.lastSwitchRejected) {
        assertEquals(model.previousHeadBeforeStep, head, "Rejected switchLlm($action) must leave Head unchanged")
        assertEquals(model.previousFrontierBeforeStep, frontier, "Rejected switchLlm($action) must leave Frontier unchanged")
    }
    sut.lastBudgetCheck?.let { (boundary, estimated, budget) ->
        when (boundary) {
            BudgetBoundary.UnderByOne -> assertEquals(budget - 1L, estimated)
            BudgetBoundary.Exact -> assertEquals(budget, estimated)
            BudgetBoundary.OverByOne -> assertEquals(budget + 1L, estimated)
            BudgetBoundary.Unlimited -> Unit
        }
    }
}

private suspend fun assertSafePointAndControlQueueInvariants(model: XaOracleModel, sut: XaSut) {
    assertEquals(ControlsSnapshot(model.controlVersion, model.controls.toList()), sut.turnStore.listControlsWithVersion(OracleAgentId))
    assertEquals(model.turnState, sut.turnStore.getTurnState(OracleAgentId))
}

private suspend fun runTraceAgainstMutant(trace: List<XaAction>, mutant: MutantKind): AssertionError? {
    val model = XaOracleModel()
    val sut = XaSut.create(mutant)
    return try {
        for ((step, action) in trace.withIndex()) {
            model.apply(action)
            val expected = model.observe()
            sut.apply(action)
            val actual = sut.observe()
            if (expected != actual) {
                return AssertionError("observation mismatch at step ${step + 1} ($action)\nexpected=$expected\nactual=$actual")
            }
            assertFiveTrackAndFrontierInvariants(model, sut)
            assertEightStatePartitionAndTrackErasureInvariance(model, sut)
            assertStaleTurnClockFenceEvenWhenMainTrackUnchanged(model, sut)
            assertSwitchLlmPreservesWindowAndNeverCompacts(model, sut)
            assertSafePointAndControlQueueInvariants(model, sut)
        }
        null
    } catch (error: AssertionError) {
        error
    } finally {
        sut.close()
    }
}

private suspend fun shrinkMutantFailure(
    original: List<XaAction>,
    mutant: MutantKind,
): Pair<List<XaAction>, AssertionError> {
    var failure = requireNotNull(runTraceAgainstMutant(original, mutant)) {
        "Expected mutant $mutant to fail on trace $original"
    }
    var minimal = original
    var changed = true
    while (changed && minimal.size > 1) {
        changed = false
        for (i in minimal.indices) {
            val candidate = minimal.take(i) + minimal.drop(i + 1)
            val result = runTraceAgainstMutant(candidate, mutant)
            if (result != null) {
                minimal = candidate
                failure = result
                changed = true
                break
            }
        }
    }
    return minimal to failure
}
