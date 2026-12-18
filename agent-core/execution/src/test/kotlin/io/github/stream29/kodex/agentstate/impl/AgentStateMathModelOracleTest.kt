package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.errorPredecessorAt
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.utils.testmodeldsl.stateMachineSuite
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private val OracleSeeds: List<Long> = (0L until 100L).toList()

private val XaInvariants: List<suspend (XaOracleModel, XaSut) -> Unit> = listOf(
    ::assertInv01FrontierTracksAndGroupCounts,
    ::assertInv02OrderedActiveWindowAndSwitchNoMutation,
    ::assertInv03PendingIdentityOrderSettingsAndContinuation,
    ::assertInv04RejectionCategoryOutcomeAndAsks,
    ::assertInv05PhasePartitionAndIndependentTrackErasure,
    ::assertInv06StaleTurnClockFence,
    ::assertInv07ControlsAndTurnState,
)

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
        invariants = XaInvariants,
        edgeCases = xaNamedEdgeCases(),
        seeds = OracleSeeds,
        seedOverride = System.getenv("KODEX_TEST_SEED")?.toLong(),
        closeSut = { sut -> sut.close() },
    )

    test("independent history vectors agree with production display invalidation") {
        val vectors = independentTrackVectors()
        assertEquals(TrackKind.entries.toSet(), vectors.map { it.second }.toSet())
        for ((commit, expectedTrack) in vectors) {
            assertEquals(expectedTrack, classifyTrack(commit), "Independent classifier drifted on ${commit::class.simpleName}")
            val invalidates = expectedTrack == TrackKind.HState || expectedTrack == TrackKind.HMeta || expectedTrack == TrackKind.P
            assertEquals(invalidates, commit.commitType in AgentCommitType.DisplayStreamInvalidatingTypes)
        }
    }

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

    test("oracle catches equal-length active-window reorder via INV-02 even when coarse observation agrees") {
        val noisyTrace = listOf(
            XaAction.BeginTurn,
            XaAction.CommitObservationOnly(ObservationKind.Retry),
            XaAction.CommitMainTrack(MainTrackBatchKind.UserText(1)),
            XaAction.CommitObservationOnly(ObservationKind.Usage),
            XaAction.CommitMainTrack(MainTrackBatchKind.AssistantFinal(2)),
        )
        val (minimal, failure) = shrinkMutantFailure(noisyTrace, MutantKind.EqualLengthWindowReorder)
        assertTrue("[INV-02 ordered-active-window]" in failure.message.orEmpty(), "Unexpected failure: ${failure.message}")
        assertEquals(
            listOf(
                XaAction.CommitMainTrack(MainTrackBatchKind.UserText(1)),
                XaAction.CommitMainTrack(MainTrackBatchKind.AssistantFinal(2)),
            ),
            minimal,
        )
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
        XaAction.AnswerAskUser(slot = 0, expectWaitForAnswer = true),
        XaAction.CommitMainTrack(MainTrackBatchKind.AssistantFinal(2)),
    ),
    "single AskUser cancellation is terminal and leaves the main frontier unchanged" to listOf(
        XaAction.BeginTurn,
        XaAction.CommitMainTrack(MainTrackBatchKind.UserText(1)),
        XaAction.CreateAskUser(AskUserDeliveryMode.SteerTurn),
        XaAction.CreateAskUser(AskUserDeliveryMode.SynchronousCli),
        XaAction.CancelAskUser(slot = 3, AskUserCancellationReason.WaiterDisconnected),
        XaAction.CancelAskUser(slot = 0, AskUserCancellationReason.WaiterDisconnected),
        XaAction.CancelAskUser(slot = 0, AskUserCancellationReason.AgentCompleted),
        XaAction.AnswerAskUser(slot = 0, expectWaitForAnswer = false),
        XaAction.AnswerAskUser(slot = 1, expectWaitForAnswer = true),
        XaAction.CancelAskUser(slot = 1, AskUserCancellationReason.AgentCompleted),
    ),
    "batch AskUser cancellation closes only pending entries in a single snapshot" to listOf(
        XaAction.CancelPendingAskUsers(AskUserCancellationReason.AgentCompleted),
        XaAction.CreateAskUser(AskUserDeliveryMode.SynchronousCli),
        XaAction.AnswerAskUser(slot = 0, expectWaitForAnswer = true),
        XaAction.CreateAskUser(AskUserDeliveryMode.SteerTurn),
        XaAction.CancelAskUser(slot = 1, AskUserCancellationReason.WaiterDisconnected),
        XaAction.CreateAskUser(AskUserDeliveryMode.SynchronousCli),
        XaAction.CreateAskUser(AskUserDeliveryMode.SteerTurn),
        XaAction.CancelPendingAskUsers(AskUserCancellationReason.AgentCompleted),
        XaAction.CancelPendingAskUsers(AskUserCancellationReason.WaiterDisconnected),
        XaAction.AnswerAskUser(slot = 2, expectWaitForAnswer = true),
        XaAction.AnswerAskUser(slot = 3, expectWaitForAnswer = false),
    ),
    "all 8 durable phases plus H_meta and O noise" to listOf(
        XaAction.BeginTurn,
        XaAction.CommitObservationOnly(ObservationKind.Retry),
        XaAction.CommitMainTrack(MainTrackBatchKind.SubagentCreated(1)),
        XaAction.CommitMainTrack(MainTrackBatchKind.UserText(2)),
        XaAction.CommitObservationOnly(ObservationKind.MessageCommit),
        XaAction.CommitMainTrack(MainTrackBatchKind.AssistantCommentary(3)),
        XaAction.CommitMainTrack(MainTrackBatchKind.AssistantFinal(4)),
        XaAction.CommitMainTrack(MainTrackBatchKind.PendingMixed(5, 6)),
        XaAction.ClearPending(includeAwaits = false),
        XaAction.CommitObservationOnly(ObservationKind.MessageCommit),
        XaAction.ClearPending(includeAwaits = true),
        XaAction.CommitMainTrack(MainTrackBatchKind.CompactionSummary(7)),
        XaAction.CommitObservationOnly(ObservationKind.Error),
    ),
    "Error and pending pIdx > sIdx precedence: Resume(Error)->addPending, orphan empty snapshot re-exposes Error, v8 dirty prefix rewind, single-tx failActiveTurn" to listOf(
        XaAction.BeginTurn,
        XaAction.CommitMainTrack(MainTrackBatchKind.UserText(1)),
        XaAction.CommitMainTrack(MainTrackBatchKind.PendingTwoTools(2, 3)),
        XaAction.CommitObservationOnly(ObservationKind.Error),
        XaAction.BeginTurn,
        XaAction.CommitMainTrack(MainTrackBatchKind.LegacyDirtyErrorWithPending(4, 5)),
        XaAction.BeginTurn,
        XaAction.SingleTransactionFailActiveTurn(6),
        XaAction.SingleTransactionFailActiveTurn(7),
        XaAction.AddPendingOverCurrent(tag = 8, orphan = true),
        XaAction.ClearPending(includeAwaits = true),
        XaAction.AddPendingOverCurrent(tag = 9, orphan = false),
        XaAction.BeginTurn,
        XaAction.SingleTransactionFailActiveTurn(10),
        XaAction.RevertTo(RevertTarget.Middle),
    ),
    "stale turn_clock fenced even when MainTrackCommitIndex is unchanged" to listOf(
        XaAction.BeginTurn,
        XaAction.CommitMainTrack(MainTrackBatchKind.UserText(1)),
        XaAction.BeginTurn,
        XaAction.AttemptStaleTurnClockWrite,
        XaAction.CreateAskUser(AskUserDeliveryMode.SynchronousCli),
        XaAction.AttemptStaleTurnClockWrite,
    ),
    "switchLlm exact B-1, B, B+1 budget boundaries without mutating W or compacting" to listOf(
        XaAction.BeginTurn,
        XaAction.CommitMainTrack(MainTrackBatchKind.UserWithContinuation(1)),
        XaAction.CommitMainTrack(MainTrackBatchKind.AssistantFinal(2)),
        XaAction.SwitchLlm(SwitchTargetKind.ResponsesAltModel, BudgetBoundary.OverByOne),
        XaAction.SwitchLlm(SwitchTargetKind.ResponsesAltModel, BudgetBoundary.Exact),
        XaAction.SwitchLlm(SwitchTargetKind.ResponsesSameUpstreamAlias, BudgetBoundary.UnderByOne),
        XaAction.SwitchLlm(SwitchTargetKind.ResponsesOtherUpstream, BudgetBoundary.OverByOne),
        XaAction.SwitchLlm(SwitchTargetKind.ResponsesSameBindingReasoning, BudgetBoundary.OverByOne),
    ),
    "switchLlm rejects unreadable native checkpoint and StaleEpoch and atomically settles pending tools and awaits" to listOf(
        XaAction.BeginTurn,
        XaAction.CommitMainTrack(MainTrackBatchKind.CompactionNative(1)),
        XaAction.SwitchLlm(SwitchTargetKind.ResponsesOtherUpstream, BudgetBoundary.Unlimited),
        XaAction.SwitchLlm(SwitchTargetKind.ResponsesSameUpstreamAlias, BudgetBoundary.Unlimited),
        XaAction.SwitchLlm(SwitchTargetKind.StaleEpochAcp, BudgetBoundary.Unlimited),
        XaAction.CommitMainTrack(MainTrackBatchKind.PendingMixed(2, 3)),
        XaAction.SwitchLlm(SwitchTargetKind.ResponsesOtherUpstream, BudgetBoundary.Unlimited),
        XaAction.SwitchLlm(SwitchTargetKind.ResponsesProviderA, BudgetBoundary.OverByOne),
        XaAction.SwitchLlm(SwitchTargetKind.Acp1, BudgetBoundary.Unlimited),
        XaAction.CommitMainTrack(MainTrackBatchKind.PendingAwaitOnly(4)),
        XaAction.SwitchLlm(SwitchTargetKind.ResponsesProviderA, BudgetBoundary.Exact),
        XaAction.CommitMainTrack(MainTrackBatchKind.LegacyDirtyErrorWithPending(5, 6)),
        XaAction.SwitchLlm(SwitchTargetKind.Acp2, BudgetBoundary.Unlimited),
    ),
    "out-of-order tool completions and mixed multi-row commits" to listOf(
        XaAction.BeginTurn,
        XaAction.CommitMainTrack(MainTrackBatchKind.MultiRowUserAndObservation(1)),
        XaAction.CommitMainTrack(MainTrackBatchKind.PendingTwoTools(2, 3)),
        XaAction.CompleteToolCall(pickFromBack = true),
        XaAction.CompleteToolCall(pickFromBack = false),
        XaAction.CompleteToolCall(pickFromBack = false),
    ),
    "safe-point priority: Cancelling > ToolPending prefix bypass > strict FIFO" to listOf(
        XaAction.BeginTurn,
        XaAction.CommitMainTrack(MainTrackBatchKind.PendingMixed(1, 2)),
        XaAction.EnqueueControl(ControlKind.Steer, EnqueueIdMode.New),
        XaAction.EnqueueControl(ControlKind.Steer, EnqueueIdMode.SameIdSamePayload),
        XaAction.EnqueueControl(ControlKind.Compact, EnqueueIdMode.SameIdDifferentPayload),
        XaAction.EnqueueControl(ControlKind.Resume, EnqueueIdMode.New),
        XaAction.SafePointStep,
        XaAction.EnqueueControl(ControlKind.Compact, EnqueueIdMode.New),
        XaAction.EnqueueControl(ControlKind.Resume, EnqueueIdMode.New),
        XaAction.SafePointStep,
        XaAction.SignalCancel,
        XaAction.SafePointStep,
        XaAction.BeginTurn,
        XaAction.ClearPending(includeAwaits = true),
        XaAction.SafePointStep,
    ),
    "ToolPending selects the first recovery after an AwaitTimeout/Steer prefix, but never crosses Compact" to listOf(
        XaAction.BeginTurn,
        XaAction.CommitMainTrack(MainTrackBatchKind.PendingMixed(1, 2)),
        XaAction.EnqueueControl(ControlKind.AwaitTimeout, EnqueueIdMode.New),
        XaAction.EnqueueControl(ControlKind.Steer, EnqueueIdMode.New),
        XaAction.EnqueueControl(ControlKind.ClearPending, EnqueueIdMode.New),
        XaAction.EnqueueControl(ControlKind.Resume, EnqueueIdMode.New),
        XaAction.SafePointStep,
        XaAction.SafePointStep,
        XaAction.SafePointStep,
        XaAction.EnqueueControl(ControlKind.Compact, EnqueueIdMode.New),
        XaAction.EnqueueControl(ControlKind.ClearPending, EnqueueIdMode.New),
        XaAction.SafePointStep,
        XaAction.ClearPending(includeAwaits = false),
        XaAction.SafePointStep,
        XaAction.SafePointStep,
    ),
    "revertTo advances revertClock, rewinds all tracks, and prunes stale epoch controls" to listOf(
        XaAction.BeginTurn,
        XaAction.CommitMainTrack(MainTrackBatchKind.UserWithContinuation(1)),
        XaAction.CreateAskUser(AskUserDeliveryMode.SteerTurn),
        XaAction.EnqueueControl(ControlKind.Steer, EnqueueIdMode.New),
        XaAction.EnqueueControl(ControlKind.Resume, EnqueueIdMode.New),
        XaAction.RevertTo(RevertTarget.InitialSettings),
        XaAction.RevertTo(RevertTarget.HeadNoOp),
        XaAction.RevertTo(RevertTarget.Empty),
        XaAction.SwitchLlm(SwitchTargetKind.Acp1, BudgetBoundary.Unlimited),
        XaAction.CommitMainTrack(MainTrackBatchKind.ReinitializeSettings),
        XaAction.SwitchLlm(SwitchTargetKind.Acp1, BudgetBoundary.Unlimited),
    ),
)

// ============================================================================
// Per-step numbered invariants over the shared single-capture XaDetailedSnapshot
// ============================================================================

private suspend fun assertInv01FrontierTracksAndGroupCounts(model: XaOracleModel, sut: XaSut) {
    val expected = model.detailedSnapshot()
    val actual = sut.requireSnapshot()
    assertEquals(RevertClock(model.revertClock), actual.head.revertClock, "[INV-01 frontier-and-tracks] revertClock mismatch")
    assertEquals(model.headIndex, actual.head.headIndex, "[INV-01 frontier-and-tracks] headIndex mismatch")
    assertEquals(RevertClock(model.revertClock), actual.frontier.revertClock, "[INV-01 frontier-and-tracks] frontier.revertClock mismatch")
    assertEquals(TurnClock(model.turnClock), actual.frontier.turnClock, "[INV-01 frontier-and-tracks] frontier.turnClock mismatch")
    assertEquals(model.mainTrackIndex, actual.frontier.mainTrackIndex, "[INV-01 frontier-and-tracks] frontier.mainTrackIndex mismatch")
    assertTrue(actual.frontier.mainTrackIndex <= actual.head.headIndex, "[INV-01 frontier-and-tracks] mainTrackIndex > headIndex")
    assertEquals(expected.groupRowCounts, actual.groupRowCounts, "[INV-01 frontier-and-tracks] written group count/layout mismatch")

    when (model.lastAction) {
        XaAction.CommitObservationOnly(ObservationKind.MessageCommit) -> {
            assertEquals(model.previousHeadIndex + 1, actual.head.headIndex, "[INV-01 frontier-and-tracks] MessageCommit head delta")
            assertEquals(model.previousMainTrackIndex, actual.frontier.mainTrackIndex, "[INV-01 frontier-and-tracks] MessageCommit main delta")
        }
        is XaAction.CreateAskUser -> {
            val delta = if (model.lastOutcome.startsWith("ask_created:")) 1 else 0
            assertEquals(model.previousHeadIndex + delta, actual.head.headIndex, "[INV-01 frontier-and-tracks] CreateAskUser head delta")
            assertEquals(model.previousMainTrackIndex, actual.frontier.mainTrackIndex, "[INV-01 frontier-and-tracks] CreateAskUser main delta")
        }
        is XaAction.AnswerAskUser -> {
            val delta = if (model.lastOutcome.startsWith("ask_answered:")) 1 else 0
            assertEquals(model.previousHeadIndex + delta, actual.head.headIndex, "[INV-01 frontier-and-tracks] AnswerAskUser head delta")
            assertEquals(model.previousMainTrackIndex, actual.frontier.mainTrackIndex, "[INV-01 frontier-and-tracks] AnswerAskUser main delta")
            assertEquals(model.steerTurnWakeupCount, sut.steerTurnWakeupCount, "[INV-01 frontier-and-tracks] SteerTurn wakeup mismatch")
        }
        is XaAction.CancelAskUser, is XaAction.CancelPendingAskUsers -> {
            val delta = if (model.cancelledByAction.isEmpty()) 0 else 1
            assertEquals(model.previousHeadIndex + delta, actual.head.headIndex, "[INV-01 frontier-and-tracks] CancelAsk head delta")
            assertEquals(model.previousMainTrackIndex, actual.frontier.mainTrackIndex, "[INV-01 frontier-and-tracks] CancelAsk main delta")
            assertEquals(model.steerTurnWakeupCount, sut.steerTurnWakeupCount, "[INV-01 frontier-and-tracks] CancelAsk SteerTurn wakeup")
        }
        else -> Unit
    }
}

private suspend fun assertInv02OrderedActiveWindowAndSwitchNoMutation(model: XaOracleModel, sut: XaSut) {
    val expected = model.detailedSnapshot()
    val actual = sut.requireSnapshot()
    assertEquals(expected.activeWindow, actual.activeWindow, "[INV-02 ordered-active-window] Active window content/order diverged")

    val action = model.lastAction as? XaAction.SwitchLlm ?: return
    val checkpointCountNow = actual.allRows.count {
        it.commit is StableContextCompaction || it.commit is StableSummaryCompaction
    }
    if (model.lastSwitchCompacted) {
        assertEquals(
            model.previousCheckpointCount + 1,
            checkpointCountNow,
            "[INV-02 ordered-active-window] switchLlm($action) fallback must emit exactly one SwitchBoundary",
        )
        val boundary = actual.activeWindow.singleOrNull() as? StableSummaryCompaction
        assertTrue(
            boundary != null && boundary.handoff != null,
            "[INV-02 ordered-active-window] switchLlm($action) fallback active window must start with SwitchBoundary",
        )
    } else {
        assertEquals(
            model.previousWindow,
            actual.activeWindow.take(model.previousWindow.size),
            "[INV-02 ordered-active-window] switchLlm($action) mutated prior W prefix",
        )
        assertEquals(
            model.previousWindow + model.lastSwitchDelta,
            actual.activeWindow,
            "[INV-02 ordered-active-window] switchLlm($action) active window diverged from W ++ delta",
        )
        assertEquals(model.previousCheckpointCount, checkpointCountNow, "[INV-02 ordered-active-window] switchLlm($action) implicitly compacted")
    }
}

private suspend fun assertInv03PendingIdentityOrderSettingsAndContinuation(model: XaOracleModel, sut: XaSut) {
    val expected = model.detailedSnapshot()
    val actual = sut.requireSnapshot()
    assertEquals(expected.pendingRecords, actual.pendingRecords, "[INV-03 pending-identity-and-order] pending records diverged")
    assertEquals(expected.phaseAtMain, actual.phaseAtMain, "[INV-03 pending-identity-and-order] phaseAtMain diverged")
    assertEquals(expected.phaseAtHead, actual.phaseAtHead, "[INV-03 pending-identity-and-order] phaseAtHead diverged")
    assertEquals(expected.activeSettings, actual.activeSettings, "[INV-03 pending-identity-and-order] activeSettings diverged")
    assertEquals(expected.activeContinuation, actual.activeContinuation, "[INV-03 pending-identity-and-order] activeContinuation diverged")
}

private suspend fun assertInv04RejectionCategoryOutcomeAndAsks(model: XaOracleModel, sut: XaSut) {
    val expected = model.detailedSnapshot()
    val actual = sut.requireSnapshot()
    assertEquals(expected.lastRejectionCategory, actual.lastRejectionCategory, "[INV-04 rejection-category-and-outcome] rejection category mismatch")
    assertEquals(expected.lastOutcome, actual.lastOutcome, "[INV-04 rejection-category-and-outcome] lastOutcome mismatch")
    assertEquals(expected.askUsers, actual.askUsers, "[INV-04 rejection-category-and-outcome] askUsers mismatch")
    assertEquals(expected.cancelledByAction, actual.cancelledByAction, "[INV-04 rejection-category-and-outcome] cancelledByAction mismatch")

    if (model.lastAction is XaAction.SwitchLlm) {
        if (model.lastSwitchRejected) {
            assertEquals(model.previousHeadBeforeStep, actual.head, "[INV-04 rejection-category-and-outcome] rejected switch mutated Head")
            assertEquals(model.previousFrontierBeforeStep, actual.frontier, "[INV-04 rejection-category-and-outcome] rejected switch mutated Frontier")
        }
        sut.lastBudgetCheck?.let { (boundary, estimated, budget) ->
            when (boundary) {
                BudgetBoundary.UnderByOne -> assertEquals(budget - 1L, estimated, "[INV-04 rejection-category-and-outcome] B-1 boundary")
                BudgetBoundary.Exact -> assertEquals(budget, estimated, "[INV-04 rejection-category-and-outcome] B boundary")
                BudgetBoundary.OverByOne -> assertEquals(budget + 1L, estimated, "[INV-04 rejection-category-and-outcome] B+1 boundary")
                BudgetBoundary.Unlimited -> Unit
            }
        }
    }
}

private suspend fun assertInv05PhasePartitionAndIndependentTrackErasure(model: XaOracleModel, sut: XaSut) {
    val actual = sut.requireSnapshot()
    val head = actual.head
    // Strip H_meta, O, and A using the independent classifier to prove getStateAt depends strictly on (H_state, P).
    val strippedRows = actual.allRows.filter {
        val track = classifyTrack(it.commit)
        track == TrackKind.HState || track == TrackKind.P
    }
    val stripped = InMemoryKodexAgentStorage.importCommits(null, strippedRows)
    val strippedClock = stripped.currentHead().revertClock

    for (pos in -1..head.headIndex) {
        val expectedState = model.projectStateAt(pos)
        val actualState = sut.storage.getStateAt(head.revertClock, pos)
        val erasedState = stripped.getStateAt(strippedClock, pos)
        assertEquals(expectedState, actualState, "[INV-05 phase-partition-and-track-erasure] getStateAt($pos) diverged")
        assertEquals(actualState, erasedState, "[INV-05 phase-partition-and-track-erasure] getStateAt($pos) changed under track erasure")

        val expectedPred = model.projectErrorPredecessorAt(pos)
        val actualPred = sut.storage.errorPredecessorAt(head.revertClock, pos)
        val erasedPred = stripped.errorPredecessorAt(strippedClock, pos)
        assertEquals(expectedPred, actualPred, "[INV-05 phase-partition-and-track-erasure] errorPredecessorAt($pos) diverged")
        assertEquals(actualPred, erasedPred, "[INV-05 phase-partition-and-track-erasure] errorPredecessorAt($pos) changed under track erasure")
        assertTrue(actualState.toPhaseTag() in XaPhaseTag.entries)
    }
}

private suspend fun assertInv06StaleTurnClockFence(model: XaOracleModel, sut: XaSut) {
    val snapshot = sut.requireSnapshot()
    val frontier = snapshot.frontier
    if (frontier.turnClock.value <= 0L) return
    val staleClock = TurnClock(frontier.turnClock.value - 1L)
    assertFailsWith<MainTrackFrontierMismatchException>(
        "[INV-06 stale-turn-clock-fence] Stale turn_clock ${staleClock.value} must be fenced (model.turnClock=${model.turnClock})",
    ) {
        sut.storage.commitIfAt(
            frontier.revertClock, staleClock, frontier.mainTrackIndex,
            listOf(StableError("invariant-stale-probe")), OracleTimestamp,
        )
    }
    assertEquals(snapshot.head, sut.storage.currentHead(), "[INV-06 stale-turn-clock-fence] fenced write mutated Head")
    assertEquals(frontier, sut.storage.currentMainTrackFrontier(), "[INV-06 stale-turn-clock-fence] fenced write mutated Frontier")
}

private suspend fun assertInv07ControlsAndTurnState(model: XaOracleModel, sut: XaSut) {
    val expected = model.detailedSnapshot()
    val actual = sut.requireSnapshot()
    assertEquals(expected.controls, actual.controls, "[INV-07 controls-and-turn-state] controls snapshot mismatch")
    assertEquals(expected.turnState, actual.turnState, "[INV-07 controls-and-turn-state] turnState mismatch")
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
            for (invariant in XaInvariants) {
                invariant(model, sut)
            }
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
