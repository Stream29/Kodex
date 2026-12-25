package io.github.stream29.kodex.frontend.component.history.viewmodel

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.Boundary
import io.github.stream29.kodex.agentstorage.contract.HistoryPaging
import io.github.stream29.kodex.agentstorage.contract.HistoryDisplayRow
import io.github.stream29.kodex.agentstorage.contract.PageContinuation
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.Span
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.UnitRow
import io.github.stream29.kodex.agentstorage.contract.WindowView
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStopReason
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.app.history.contract.HistoryStreamingOutput
import io.github.stream29.kodex.app.history.contract.HistoryStreamingPart
import io.github.stream29.kodex.openai.MessagePhase
import kotlinx.coroutines.Job
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Instant

private val handoffLeaseA = TurnLeaseId("lease-A")
private val handoffLeaseB = TurnLeaseId("lease-B")

private fun streamAt(
    generation: Long = 3L,
    turn: Long = 1L,
    flowId: String = "flow-F",
    anchor: Long = 10L,
): TurnStream = TurnStream(RevertClock(generation), TurnClock(turn), flowId, anchor)

private fun bindingOf(
    lease: TurnLeaseId = handoffLeaseA,
    generation: Long = 3L,
    turn: Long = 1L,
    flowId: String = "flow-F",
    anchor: Long = 10L,
): StreamBinding = StreamBinding(lease, streamAt(generation, turn, flowId, anchor))

private fun msgPart(index: UInt = 0u, text: String = "P") =
    HistoryStreamingPart.Message(index, MessagePhase.FinalAnswer, text)

private fun hostedToolPart(index: UInt = 1u, callId: String = "shared-id") =
    HistoryStreamingPart.ToolCall(index, callId, "tool_search", "{}", pendingTool = false)

private fun localToolPart(index: UInt = 2u, callId: String = "shared-id") =
    HistoryStreamingPart.ToolCall(index, callId, "tool_search", "{}", pendingTool = true)

private fun windowView(
    headIndex: Long,
    scanned: Span? = if (headIndex > 0L) Span(1L, headIndex) else null,
    older: PageContinuation = PageContinuation.Exhausted,
    newer: PageContinuation = PageContinuation.Exhausted,
): WindowView {
    val items = if (headIndex > 0L) {
        listOf(
            UnitRow.Stable(
                HistoryDisplayRow(headIndex, StableUserMessage(emptyList()), Instant.DISTANT_PAST, 0),
                Duration.ZERO,
                turnDuration = null,
            ),
        )
    } else emptyList()
    return WindowView(
        items = items,
        scannedRange = scanned,
        older = older,
        newer = newer,
        openBoundary = Boundary(if (headIndex > 0L) HistoryPosition(headIndex, 0) else null),
        targetResolution = null,
        expandedGroups = emptyList(),
    )
}

private data class RefHandoffExpectation(
    val shouldHold: Boolean,
    val historyTarget: Long? = null,
    val localToolTarget: Long? = null,
    val needsFreshRead: Boolean = false,
)

/** Independent reference specification for the single-round handoff decision table. */
private fun expectedHandoff(
    anchor: Long,
    sealedCommit: Long?,
    hasHistory: Boolean,
    hasUnhandedLocal: Boolean,
    followingLatest: Boolean,
    hasExpired: Boolean,
    explicitlyRevokedOrLeaseOrTurnChangedOrSameAnchor: Boolean,
    nextStillSameStream: Boolean,
    alreadyCalibrated: Boolean,
    blockedByFailure: Boolean,
    windowAuthoritative: Boolean,
    windowHead: Long,
    windowInv: Long,
    windowHasNewer: Boolean,
    replacingAnchor: Long?,
    coreInv: Long,
    unexplained409: Boolean,
): RefHandoffExpectation {
    if (nextStillSameStream || (!hasHistory && !hasUnhandedLocal) || !followingLatest || hasExpired) {
        return RefHandoffExpectation(shouldHold = false)
    }
    if (explicitlyRevokedOrLeaseOrTurnChangedOrSameAnchor) {
        return RefHandoffExpectation(shouldHold = false)
    }
    val validLatest = windowAuthoritative && !windowHasNewer
    val historyDone = !hasHistory || if (sealedCommit != null) {
        validLatest && windowHead >= sealedCommit && windowInv >= sealedCommit
    } else {
        validLatest && windowInv > anchor
    }
    val corePastAnchor = coreInv > anchor
    val qualifyingTrigger = replacingAnchor != null || corePastAnchor || unexplained409
    if (!qualifyingTrigger) return RefHandoffExpectation(shouldHold = false)

    val historyTarget = when {
        historyDone -> null
        sealedCommit != null -> sealedCommit
        else -> listOfNotNull(replacingAnchor, coreInv.takeIf { corePastAnchor }).minOrNull()
    }
    val localSuccessor = replacingAnchor ?: coreInv.takeIf { corePastAnchor }
    val needLocal = hasUnhandedLocal &&
        !(localSuccessor != null && validLatest && windowHead >= localSuccessor && windowInv >= localSuccessor)
    if (historyDone && !needLocal) return RefHandoffExpectation(shouldHold = false)
    val localTarget = if (needLocal) localSuccessor else null
    if (alreadyCalibrated || blockedByFailure) return RefHandoffExpectation(shouldHold = false)
    return RefHandoffExpectation(
        shouldHold = true,
        historyTarget = historyTarget,
        localToolTarget = localTarget,
        needsFreshRead = historyTarget == null && localTarget == null,
    )
}

private fun assertMatchesReference(
    label: String,
    decision: HandoffDecision,
    expected: RefHandoffExpectation,
) {
    if (expected.shouldHold) {
        val hold = assertIs<HandoffDecision.Hold>(decision, label)
        assertEquals(expected.historyTarget, hold.demand.historyTarget, "$label historyTarget")
        assertEquals(expected.localToolTarget, hold.demand.localToolTarget, "$label localToolTarget")
        assertEquals(expected.needsFreshRead, hold.demand.freshRead != null, "$label needsFreshRead")
    } else {
        assertFalse(decision is HandoffDecision.Hold, "$label should not hold, got $decision")
    }
}

/** Minimal event-sequence simulator verifying visible frames, reads, and F -> G -> J transitions. */
private class HandoffSequenceModel(
    val generation: Long = 3L,
    initialWindowHead: Long = 10L,
    initialWindowInv: Long = 10L,
) {
    var windowHead: Long = initialWindowHead
    var windowInv: Long = initialWindowInv
    var windowAuthoritative: Boolean = true
    var coreInv: Long = initialWindowInv
    var pendingCallIds: Set<String>? = null
    var followingLatest: Boolean = true
    var turnState: TurnState = TurnState.NotActive
    var urgent: UrgentReadRequest? = null
    var publishedBinding: StreamBinding? = null
    var publishedParts: List<HistoryStreamingPart> = emptyList()
    var publishedSealed: SealedTailProof? = null
    var publishedRetirement: StreamRetirement? = null
    var publishedLifetimeActive: Boolean = true
    var lastCalibrated: StreamBinding? = null
    var holdingBinding: StreamBinding? = null
    var blockedByFailure: Boolean = false
    val frameLog = mutableListOf<String>()
    var readCount = 0

    fun publishPreview(binding: StreamBinding, parts: List<HistoryStreamingPart>, sealed: SealedTailProof? = null) {
        publishedBinding = binding
        publishedParts = parts
        publishedSealed = sealed
        publishedRetirement = null
        publishedLifetimeActive = true
        turnState = TurnState.Active(binding.leaseId, binding.stream.turnClock, TurnPhase.RequestLlm(binding.stream))
        frameLog += "P:${binding.stream.flowId}:${parts.size}"
    }

    fun tryTransition(
        nextLabel: String,
        nextStreamSameBinding: Boolean = false,
        nextCandidateBinding: StreamBinding? = null,
        nextCandidateParts: List<HistoryStreamingPart> = emptyList(),
    ): HandoffDecision {
        val binding = publishedBinding ?: run {
            frameLog += nextLabel
            return HandoffDecision.Release
        }
        val input = HandoffInput(
            published = PublishedOutputSnapshot(
                binding = binding,
                parts = publishedParts,
                sealed = publishedSealed,
                lifetimeActive = publishedLifetimeActive,
                retirement = publishedRetirement,
            ),
            generation = generation,
            followingLatest = followingLatest,
            hasExpiredStream = urgent?.expired != null,
            turnState = turnState,
            coreInvalidatingIndex = coreInv,
            corePendingCallIds = pendingCallIds,
            window = WindowCoverage(generation, windowHead, null, windowInv, windowAuthoritative),
            nextStreamSameBinding = nextStreamSameBinding,
            alreadyCalibrated = lastCalibrated == binding && holdingBinding != binding,
            blockedByFailure = blockedByFailure,
        )
        val decision = evaluateHandoff(input)
        when (decision) {
            is HandoffDecision.Hold -> {
                holdingBinding = binding
                lastCalibrated = binding
                val base = urgent
                urgent = UrgentReadRequest(
                    generation,
                    expired = base?.expired,
                    calibration = base?.calibration?.merge(decision.demand) ?: decision.demand,
                )
            }
            is HandoffDecision.QueueWithoutHold -> {
                holdingBinding = null
                lastCalibrated = binding
                val base = urgent
                urgent = UrgentReadRequest(
                    generation,
                    expired = base?.expired,
                    calibration = base?.calibration?.merge(decision.demand) ?: decision.demand,
                )
                publishedBinding = nextCandidateBinding
                publishedParts = nextCandidateParts
                frameLog += nextLabel
            }
            HandoffDecision.Release -> {
                holdingBinding = null
                publishedBinding = nextCandidateBinding
                publishedParts = nextCandidateParts
                frameLog += nextLabel
            }
        }
        return decision
    }

    fun runCalibrationRound(
        serverHead: Long,
        serverInv: Long,
        isProbeSameHead: Boolean = false,
        nextLabelAfter: String,
        nextCandidateBinding: StreamBinding? = null,
        nextCandidateParts: List<HistoryStreamingPart> = emptyList(),
    ): UrgentSettlement {
        val ticket = urgent ?: return UrgentSettlement(null, false)
        readCount++
        val coverage = WindowCoverage(generation, serverHead, null, serverInv, authoritative = true)
        val settlement = settleUrgentRead(
            current = urgent,
            ticket = ticket,
            generation = generation,
            isFullLatest = false,
            isNavigationInstall = false,
            isProbeSameHead = isProbeSameHead,
            coverage = coverage,
            rawLastInvalidatingIndex = serverInv,
            previousWindowInvalidatingIndex = windowInv,
            satisfiedFreshRead = ticket.calibration?.freshRead,
        )
        if (!isProbeSameHead) {
            windowHead = serverHead
            windowInv = maxOf(windowInv, serverInv)
        }
        urgent = settlement.remaining
        holdingBinding = null
        if (settlement.notCaughtUp) blockedByFailure = true
        publishedBinding = nextCandidateBinding
        publishedParts = nextCandidateParts
        frameLog += nextLabelAfter
        return settlement
    }
}

val streamHandoffModelTest by testSuite {
    test("direct transition from P to formal P without waiting gap, duplicate, or extra read when already covered") {
        val f = bindingOf(flowId = "F", anchor = 10L)
        val g = bindingOf(flowId = "G", anchor = 12L)
        val proofF = SealedTailProof(finalOffset = 3uL, commitIndex = 11L, sealedThrough = 11L)

        // Normal calibration: window starts at 10, G arrives at 12, F is verified at K=11.
        val seq = HandoffSequenceModel(generation = 3L, initialWindowHead = 10L, initialWindowInv = 10L)
        seq.publishPreview(f, listOf(msgPart(0u, "P")), proofF)
        seq.turnState = TurnState.Active(handoffLeaseA, TurnClock(1L), TurnPhase.RequestLlm(g.stream))
        seq.publishedRetirement = StreamRetirement.Replaced(g)
        seq.publishedLifetimeActive = false

        val hold = assertIs<HandoffDecision.Hold>(seq.tryTransition("WAIT"))
        assertEquals(11L, hold.demand.historyTarget)
        assertNull(hold.demand.localToolTarget)
        assertEquals(listOf("P:F:1"), seq.frameLog)

        val settled = seq.runCalibrationRound(serverHead = 11L, serverInv = 11L, nextLabelAfter = "FORMAL_P@11")
        assertNull(settled.remaining)
        assertFalse(settled.notCaughtUp)
        assertEquals(1, seq.readCount)
        assertEquals(listOf("P:F:1", "FORMAL_P@11"), seq.frameLog)

        // Window already arrived at K=11 before G=12: zero hold, zero extra read.
        val already = HandoffSequenceModel(generation = 3L, initialWindowHead = 11L, initialWindowInv = 11L)
        already.publishPreview(f, listOf(msgPart(0u, "P")), proofF)
        already.turnState = TurnState.Active(handoffLeaseA, TurnClock(1L), TurnPhase.RequestLlm(g.stream))
        already.publishedRetirement = StreamRetirement.Replaced(g)
        already.publishedLifetimeActive = false
        assertSame(HandoffDecision.Release, already.tryTransition("FORMAL_P@11"))
        assertEquals(0, already.readCount)
        assertEquals(listOf("P:F:1", "FORMAL_P@11"), already.frameLog)
    }

    test("matches independent reference table across sealed, unverified, core-first, 409-only, revoke, lease, turn, and same-anchor cases") {
        val f = bindingOf(flowId = "F", anchor = 10L)
        val g11 = bindingOf(flowId = "G11", anchor = 11L)
        val g12 = bindingOf(flowId = "G12", anchor = 12L)
        val gSame = bindingOf(flowId = "Gsame", anchor = 10L)
        val gOtherLease = bindingOf(lease = handoffLeaseB, flowId = "Glease", anchor = 12L)
        val gOtherTurn = bindingOf(turn = 2L, flowId = "Gturn", anchor = 12L)
        val proof = SealedTailProof(4uL, commitIndex = 11L, sealedThrough = 13L)

        data class Case(
            val name: String,
            val parts: List<HistoryStreamingPart> = listOf(msgPart()),
            val sealed: SealedTailProof? = null,
            val lifetimeActive: Boolean = true,
            val retirement: StreamRetirement? = null,
            val turnState: TurnState? = TurnState.Active(handoffLeaseA, TurnClock(1L), TurnPhase.RequestLlm(f.stream)),
            val coreInv: Long = 10L,
            val pending: Set<String>? = null,
            val windowHead: Long = 10L,
            val windowInv: Long = 10L,
            val windowAuth: Boolean = true,
            val windowNewer: Long? = null,
            val following: Boolean = true,
            val expired: Boolean = false,
            val nextSame: Boolean = false,
            val alreadyCalibrated: Boolean = false,
            val blocked: Boolean = false,
            val expected: RefHandoffExpectation,
        )

        val cases = listOf(
            Case(
                name = "verified-coalesced-wakeup-before-G",
                sealed = proof,
                lifetimeActive = false,
                retirement = StreamRetirement.Replaced(g12),
                turnState = TurnState.Active(handoffLeaseA, TurnClock(1L), TurnPhase.RequestLlm(g12.stream)),
                expected = expectedHandoff(10L, 11L, true, false, true, false, false, false, false, false, true, 10L, 10L, false, 12L, 10L, false),
            ),
            Case(
                name = "unverified-replaced-by-G",
                lifetimeActive = false,
                retirement = StreamRetirement.Replaced(g12),
                turnState = TurnState.Active(handoffLeaseA, TurnClock(1L), TurnPhase.RequestLlm(g12.stream)),
                expected = expectedHandoff(10L, null, true, false, true, false, false, false, false, false, true, 10L, 10L, false, 12L, 10L, false),
            ),
            Case(
                name = "core-past-anchor-first-no-G",
                coreInv = 11L,
                expected = expectedHandoff(10L, null, true, false, true, false, false, false, false, false, true, 10L, 10L, false, null, 11L, false),
            ),
            Case(
                name = "core-at-companion-H-keeps-sealed-F",
                sealed = proof,
                coreInv = 13L,
                nextSame = true,
                expected = expectedHandoff(10L, 11L, true, false, true, false, false, true, false, false, true, 10L, 10L, false, null, 13L, false),
            ),
            Case(
                name = "core-past-companion-H-calibrates-to-K",
                sealed = proof,
                coreInv = 14L,
                expected = expectedHandoff(10L, 11L, true, false, true, false, false, false, false, false, true, 10L, 10L, false, null, 14L, false),
            ),
            Case(
                name = "409-only-no-advancement-requires-fresh-read",
                lifetimeActive = false,
                retirement = StreamRetirement.Unexplained,
                turnState = TurnState.NotActive,
                expected = expectedHandoff(10L, null, true, false, true, false, false, false, false, false, true, 10L, 10L, false, null, 10L, true),
            ),
            Case(
                name = "old-empty-not-active-without-409-no-hold",
                turnState = TurnState.NotActive,
                expected = expectedHandoff(10L, null, true, false, true, false, false, false, false, false, true, 10L, 10L, false, null, 10L, false),
            ),
            Case(
                name = "settings-only-commit-advances-G",
                lifetimeActive = false,
                retirement = StreamRetirement.Replaced(g11),
                turnState = TurnState.Active(handoffLeaseA, TurnClock(1L), TurnPhase.RequestLlm(g11.stream)),
                coreInv = 11L,
                expected = expectedHandoff(10L, null, true, false, true, false, false, false, false, false, true, 10L, 10L, false, 11L, 11L, false),
            ),
            Case(
                name = "pure-log-does-not-advance-invalidating",
                coreInv = 10L,
                windowHead = 15L,
                windowInv = 10L,
                expected = expectedHandoff(10L, null, true, false, true, false, false, false, false, false, true, 15L, 10L, false, null, 10L, false),
            ),
            Case(
                name = "explicit-revoke-cancelling-stops-waiting",
                lifetimeActive = false,
                retirement = StreamRetirement.Unexplained,
                turnState = TurnState.Active(handoffLeaseA, TurnClock(1L), TurnPhase.Cancelling(TurnStopReason.Cancelled)),
                expected = expectedHandoff(10L, null, true, false, true, false, true, false, false, false, true, 10L, 10L, false, null, 10L, true),
            ),
            Case(
                name = "explicit-revoke-compacting-stops-waiting",
                lifetimeActive = false,
                retirement = StreamRetirement.ExplicitRevoke,
                turnState = TurnState.Active(handoffLeaseA, TurnClock(1L), TurnPhase.Compacting),
                expected = expectedHandoff(10L, null, true, false, true, false, true, false, false, false, true, 10L, 10L, false, null, 10L, false),
            ),
            Case(
                name = "same-anchor-retry-after-409-no-hold",
                lifetimeActive = false,
                retirement = StreamRetirement.Unexplained,
                turnState = TurnState.Active(handoffLeaseA, TurnClock(1L), TurnPhase.RequestLlm(gSame.stream)),
                expected = expectedHandoff(10L, null, true, false, true, false, true, false, false, false, true, 10L, 10L, false, null, 10L, true),
            ),
            Case(
                name = "lease-change-no-hold",
                lifetimeActive = false,
                retirement = StreamRetirement.Replaced(gOtherLease),
                turnState = TurnState.Active(handoffLeaseB, TurnClock(1L), TurnPhase.RequestLlm(gOtherLease.stream)),
                expected = expectedHandoff(10L, null, true, false, true, false, true, false, false, false, true, 10L, 10L, false, null, 10L, false),
            ),
            Case(
                name = "turn-change-no-hold",
                lifetimeActive = false,
                retirement = StreamRetirement.Replaced(gOtherTurn),
                turnState = TurnState.Active(handoffLeaseA, TurnClock(2L), TurnPhase.RequestLlm(gOtherTurn.stream)),
                expected = expectedHandoff(10L, null, true, false, true, false, true, false, false, false, true, 10L, 10L, false, null, 10L, false),
            ),
            Case(
                name = "410-expired-no-hold",
                expired = true,
                coreInv = 12L,
                expected = expectedHandoff(10L, null, true, false, true, true, false, false, false, false, true, 10L, 10L, false, null, 12L, false),
            ),
            Case(
                name = "detached-not-following-no-hold",
                following = false,
                coreInv = 12L,
                expected = expectedHandoff(10L, null, true, false, false, false, false, false, false, false, true, 10L, 10L, false, null, 12L, false),
            ),
            Case(
                name = "visibility-dead-without-retirement-no-hold",
                lifetimeActive = false,
                retirement = null,
                coreInv = 12L,
                expected = RefHandoffExpectation(shouldHold = false),
            ),
            Case(
                name = "non-authoritative-window-cannot-hand-off",
                sealed = proof,
                windowHead = 11L,
                windowInv = 11L,
                windowAuth = false,
                retirement = StreamRetirement.Replaced(g12),
                turnState = TurnState.Active(handoffLeaseA, TurnClock(1L), TurnPhase.RequestLlm(g12.stream)),
                expected = expectedHandoff(10L, 11L, true, false, true, false, false, false, false, false, false, 11L, 11L, false, 12L, 10L, false),
            ),
            Case(
                name = "older-page-with-newer-cursor-cannot-hand-off",
                sealed = proof,
                windowHead = 12L,
                windowInv = 12L,
                windowNewer = 11L,
                retirement = StreamRetirement.Replaced(g12),
                turnState = TurnState.Active(handoffLeaseA, TurnClock(1L), TurnPhase.RequestLlm(g12.stream)),
                expected = expectedHandoff(10L, 11L, true, false, true, false, false, false, false, false, true, 12L, 12L, true, 12L, 10L, false),
            ),
            Case(
                name = "mixed-segment-G-at-K+1-separates-history-and-local-targets",
                parts = listOf(msgPart(0u), hostedToolPart(1u, "shared-id"), localToolPart(2u, "shared-id")),
                sealed = SealedTailProof(5uL, commitIndex = 11L, sealedThrough = 11L),
                lifetimeActive = false,
                retirement = StreamRetirement.Replaced(g12),
                turnState = TurnState.Active(handoffLeaseA, TurnClock(1L), TurnPhase.RequestLlm(g12.stream)),
                coreInv = 11L,
                pending = emptySet(),
                windowHead = 10L,
                windowInv = 10L,
                expected = expectedHandoff(10L, 11L, true, true, true, false, false, false, false, false, true, 10L, 10L, false, 12L, 11L, false),
            ),
            Case(
                name = "mixed-segment-window-at-K-does-not-satisfy-local-tool-when-G-at-K+1",
                parts = listOf(msgPart(0u), localToolPart(1u, "local-1")),
                sealed = SealedTailProof(5uL, commitIndex = 11L, sealedThrough = 11L),
                lifetimeActive = false,
                retirement = StreamRetirement.Replaced(g12),
                turnState = TurnState.Active(handoffLeaseA, TurnClock(1L), TurnPhase.RequestLlm(g12.stream)),
                coreInv = 11L,
                pending = emptySet(),
                windowHead = 11L,
                windowInv = 11L,
                expected = expectedHandoff(10L, 11L, true, true, true, false, false, false, false, false, true, 11L, 11L, false, 12L, 11L, false),
            ),
            Case(
                name = "pure-local-tool-already-in-pending-releases-without-read",
                parts = listOf(localToolPart(0u, "local-1")),
                sealed = SealedTailProof(2uL, commitIndex = 11L, sealedThrough = 11L),
                lifetimeActive = false,
                retirement = StreamRetirement.Replaced(g12),
                turnState = TurnState.Active(handoffLeaseA, TurnClock(1L), TurnPhase.RequestLlm(g12.stream)),
                coreInv = 11L,
                pending = setOf("local-1"),
                windowHead = 10L,
                windowInv = 10L,
                expected = expectedHandoff(10L, 11L, false, false, true, false, false, false, false, false, true, 10L, 10L, false, 12L, 11L, false),
            ),
            Case(
                name = "same-callId-hosted-tool-not-satisfied-by-pending",
                parts = listOf(hostedToolPart(0u, "shared-id")),
                sealed = SealedTailProof(2uL, commitIndex = 11L, sealedThrough = 11L),
                lifetimeActive = false,
                retirement = StreamRetirement.Replaced(g12),
                turnState = TurnState.Active(handoffLeaseA, TurnClock(1L), TurnPhase.RequestLlm(g12.stream)),
                coreInv = 11L,
                pending = setOf("shared-id"),
                windowHead = 10L,
                windowInv = 10L,
                expected = expectedHandoff(10L, 11L, true, false, true, false, false, false, false, false, true, 10L, 10L, false, 12L, 11L, false),
            ),
            Case(
                name = "blocked-by-failure-releases-and-queues-demand",
                lifetimeActive = false,
                retirement = StreamRetirement.Replaced(g12),
                turnState = TurnState.Active(handoffLeaseA, TurnClock(1L), TurnPhase.RequestLlm(g12.stream)),
                blocked = true,
                expected = expectedHandoff(10L, null, true, false, true, false, false, false, false, true, true, 10L, 10L, false, 12L, 10L, false),
            ),
            Case(
                name = "already-calibrated-releases-without-second-hold",
                parts = listOf(localToolPart(0u, "missing")),
                lifetimeActive = false,
                retirement = StreamRetirement.Replaced(g12),
                turnState = TurnState.Active(handoffLeaseA, TurnClock(1L), TurnPhase.RequestLlm(g12.stream)),
                alreadyCalibrated = true,
                expected = expectedHandoff(10L, null, false, true, true, false, false, false, true, false, true, 10L, 10L, false, 12L, 10L, false),
            ),
        )

        for (case in cases) {
            val decision = evaluateHandoff(
                HandoffInput(
                    published = PublishedOutputSnapshot(f, case.parts, case.sealed, case.lifetimeActive, case.retirement),
                    generation = 3L,
                    followingLatest = case.following,
                    hasExpiredStream = case.expired,
                    turnState = case.turnState,
                    coreInvalidatingIndex = case.coreInv,
                    corePendingCallIds = case.pending,
                    window = WindowCoverage(3L, case.windowHead, case.windowNewer, case.windowInv, case.windowAuth),
                    nextStreamSameBinding = case.nextSame,
                    alreadyCalibrated = case.alreadyCalibrated,
                    blockedByFailure = case.blocked,
                ),
            )
            assertMatchesReference(case.name, decision, case.expected)
            if (case.blocked) {
                assertIs<HandoffDecision.QueueWithoutHold>(decision, case.name)
            }
        }
    }

    test("F -> G -> J does not buffer unseen G or extend the single calibration round") {
        val f = bindingOf(flowId = "F", anchor = 10L)
        val g = bindingOf(flowId = "G", anchor = 11L)
        val j = bindingOf(flowId = "J", anchor = 13L)
        val seq = HandoffSequenceModel(generation = 3L, initialWindowHead = 10L, initialWindowInv = 10L)
        seq.publishPreview(f, listOf(msgPart(0u, "P_F")))

        seq.turnState = TurnState.Active(handoffLeaseA, TurnClock(1L), TurnPhase.RequestLlm(g.stream))
        seq.publishedRetirement = StreamRetirement.Replaced(g)
        seq.publishedLifetimeActive = false
        assertIs<HandoffDecision.Hold>(seq.tryTransition("G_BLOCKED"))

        // J supersedes G while F is still held; hold stays on F and does not emit G.
        seq.turnState = TurnState.Active(handoffLeaseA, TurnClock(1L), TurnPhase.RequestLlm(j.stream))
        assertIs<HandoffDecision.Hold>(seq.tryTransition("J_BLOCKED"))
        assertEquals(listOf("P:F:1"), seq.frameLog)

        val settled = seq.runCalibrationRound(
            serverHead = 11L,
            serverInv = 11L,
            nextLabelAfter = "FORMAL_F+J",
            nextCandidateBinding = j,
            nextCandidateParts = listOf(msgPart(0u, "P_J")),
        )
        assertNull(settled.remaining)
        assertEquals(listOf("P:F:1", "FORMAL_F+J"), seq.frameLog)
        assertEquals(1, seq.readCount)
    }

    test("HistoryPreviewSlot preserves sealed proof across replacement and enforces explicit-revoke precedence") {
        val job = Job()
        val slot = HistoryPreviewSlot {}
        val f = bindingOf(flowId = "F", anchor = 10L)
        val g = bindingOf(flowId = "G", anchor = 12L)
        val proofF = SealedTailProof(finalOffset = 2uL, commitIndex = 11L, sealedThrough = 11L)
        val outF = HistoryStreamingOutput(f.stream, listOf(msgPart(0u, "PF")))
        val outG = HistoryStreamingOutput(g.stream, listOf(msgPart(0u, "PG")))

        slot.bind(f)
        slot.publish(f, outF, job)
        val acceptedF = assertNotNull(slot.read(null, generation = 3L, lastInvalidatingIndex = 10L))

        // Finished arrives, then G replaces F before runHistoryLoop wakes up.
        slot.publish(f, outF, job, proofF)
        slot.revoke(null, StreamRetirement.Replaced(g))
        slot.bind(g)
        slot.publish(g, outG, job)

        assertFalse(acceptedF.lifetime.active)
        assertEquals(proofF, acceptedF.effectiveSealed)
        assertEquals(StreamRetirement.Replaced(g), acceptedF.lifetime.retirement)
        assertEquals(g, assertNotNull(slot.read(acceptedF, generation = 3L, lastInvalidatingIndex = 10L)).binding)

        // Unexplained 409 followed by ExplicitRevoke promotes retirement to ExplicitRevoke.
        val h = bindingOf(flowId = "H", anchor = 14L)
        val outH = HistoryStreamingOutput(h.stream, listOf(msgPart(0u, "PH")))
        slot.bind(h)
        slot.publish(h, outH, job)
        val acceptedH = assertNotNull(slot.read(null, generation = 3L, lastInvalidatingIndex = 10L))
        slot.revoke(h, StreamRetirement.Unexplained)
        assertEquals(StreamRetirement.Unexplained, acceptedH.lifetime.retirement)
        slot.revoke(null, StreamRetirement.ExplicitRevoke)
        assertEquals(StreamRetirement.ExplicitRevoke, acceptedH.lifetime.retirement)
        assertNull(slot.read(acceptedH, generation = 3L, lastInvalidatingIndex = 10L))

        // Hide/clear explicitly revokes so cached replay cannot resurrect it.
        val m = bindingOf(flowId = "M", anchor = 16L)
        val outM = HistoryStreamingOutput(m.stream, listOf(msgPart(0u, "PM")))
        slot.bind(m)
        slot.publish(m, outM, job)
        val acceptedM = assertNotNull(slot.read(null, generation = 3L, lastInvalidatingIndex = 10L))
        slot.clear()
        assertFalse(acceptedM.lifetime.active)
        assertEquals(StreamRetirement.ExplicitRevoke, acceptedM.lifetime.retirement)
        assertNull(slot.read(acceptedM, generation = 3L, lastInvalidatingIndex = 10L))
        job.cancel()
    }

    test("classifies authoritative latest windows across gaps, trims, cursor-only scans, and non-latest pages") {
        val head12 = TimelineHead(RevertClock(3L), 12L)
        val head0 = TimelineHead(RevertClock(3L), 0L)

        assertTrue(windowView(0L, scanned = null).isAuthoritativeLatest(head0, 3L, null, false, false))
        assertTrue(windowView(12L, Span(1L, 12L)).isAuthoritativeLatest(head12, 3L, null, false, false))
        assertFalse(windowView(12L, Span(1L, 11L)).isAuthoritativeLatest(head12, 3L, null, false, false))
        assertFalse(windowView(12L, Span(1L, 12L), newer = PageContinuation.MoreVisible(12L)).isAuthoritativeLatest(head12, 3L, null, false, false))

        // Contiguous Tail from 10 -> 12.
        assertTrue(windowView(12L, Span(11L, 12L)).isAuthoritativeLatest(head12, 3L, 10L, true, true, 10L))
        // Unscanned gap on Tail (older = Exhausted, first = 12 != 11) is rejected.
        assertFalse(windowView(12L, Span(12L, 12L)).isAuthoritativeLatest(head12, 3L, 10L, true, true, 10L))
        // Gap where older continuation drops old chunks is authoritative new bounded tail.
        assertTrue(windowView(12L, Span(12L, 12L), older = PageContinuation.MoreVisible(11L)).isAuthoritativeLatest(head12, 3L, 10L, true, true, 10L))
        // Tail when previous was non-authoritative is rejected if contiguous (no gap drop).
        assertFalse(windowView(12L, Span(11L, 12L)).isAuthoritativeLatest(head12, 3L, 10L, false, true, 10L))
        // Newer catch-up joining detached cursor to head is authoritative even when previous was non-authoritative.
        assertTrue(
            windowView(12L, Span(11L, 12L)).isAuthoritativeLatest(
                head12, 3L, 10L, false, true, 10L, requirePreviousAuthoritative = false,
            ),
        )
        // Same-head cursor-only Tail preserves authority only if previous was authoritative.
        val head10 = TimelineHead(RevertClock(3L), 10L)
        assertTrue(windowView(10L, scanned = null).isAuthoritativeLatest(head10, 3L, 10L, true, true, 10L))
        assertFalse(windowView(10L, scanned = null).isAuthoritativeLatest(head10, 3L, 10L, false, true, 10L))
    }

    test("selects read plans preserving 410 full Latest, ACP probe-then-tail, and probed head retry reuse") {
        // 410 always uses full Latest even with expanded ACP.
        assertEquals(
            ReadPlan.FullLatest(bypassSeed = true),
            selectReadPlan(ReadPlanInput(true, true, 12L, 10L, true, 12L, true, true, 12L, true)),
        )
        // Known target already in currentHead with contiguous authoritative window uses Tail.
        assertEquals(
            ReadPlan.Tail(useProbedHead = false),
            selectReadPlan(ReadPlanInput(false, false, 12L, 10L, true, 12L, true, true, null, false)),
        )
        // 409-only with expanded ACP uses Latest(1) probe before Tail.
        assertEquals(
            ReadPlan.ProbeThenTail,
            selectReadPlan(ReadPlanInput(false, true, null, 10L, true, 10L, true, true, null, false)),
        )
        // Lagging head without expanded ACP uses full Latest bypassing seed.
        assertEquals(
            ReadPlan.FullLatest(bypassSeed = true),
            selectReadPlan(ReadPlanInput(false, false, 12L, 10L, true, 10L, false, true, null, false)),
        )
        // Retry after Tail failure reuses probed head when it still covers freshRead and target.
        assertEquals(
            ReadPlan.Tail(useProbedHead = true),
            selectReadPlan(ReadPlanInput(false, true, 12L, 10L, true, 12L, true, true, 12L, true)),
        )
        // New freshRead invalidates old probed head and re-probes.
        assertEquals(
            ReadPlan.ProbeThenTail,
            selectReadPlan(ReadPlanInput(false, true, 12L, 10L, true, 12L, true, true, 12L, false)),
        )
        // Detached user does not issue calibration read.
        assertEquals(
            ReadPlan.NoOp,
            selectReadPlan(ReadPlanInput(false, true, 12L, 10L, true, 12L, true, false, null, false)),
        )
        assertEquals(HistoryPaging.InitialLoadSize, 48)
    }

    test("yields LoadOlder and lagging Refresh while accepting windows that already hand off history") {
        val fresh1 = FreshReadToken()
        val fresh2 = FreshReadToken()
        val exp1 = ExpiredReadToken(streamAt(flowId = "F1"))
        val exp2 = ExpiredReadToken(streamAt(flowId = "F2"))
        val pre = UrgentReadRequest(3L, expired = exp1, calibration = CalibrationDemand(historyTarget = 11L, freshRead = fresh1))
        val cur = UrgentReadRequest(3L, expired = exp1, calibration = CalibrationDemand(historyTarget = 11L, localToolTarget = 12L, freshRead = fresh1))

        assertTrue(shouldYieldInFlightWindow(cur, pre, 3L, true, isLoadOlder = true, windowCoverage = null, heldAnchor = 10L))
        // Window at 11 hands off historyTarget=11 -> accept immediately, do not hold back text for localToolTarget=12.
        assertFalse(
            shouldYieldInFlightWindow(
                cur, pre, 3L, true, isLoadOlder = false,
                windowCoverage = WindowCoverage(3L, 11L, null, 11L, authoritative = true),
                heldAnchor = 10L,
            ),
        )
        // Window at 10 misses historyTarget=11 -> yield.
        assertTrue(
            shouldYieldInFlightWindow(
                cur, pre, 3L, true, isLoadOlder = false,
                windowCoverage = WindowCoverage(3L, 10L, null, 10L, authoritative = true),
                heldAnchor = 10L,
            ),
        )
        // New 410 arriving in flight forces yield.
        val withNewExpired = UrgentReadRequest(3L, expired = exp2, calibration = cur.calibration)
        assertTrue(
            shouldYieldInFlightWindow(
                withNewExpired, pre, 3L, true, isLoadOlder = false,
                windowCoverage = WindowCoverage(3L, 12L, null, 12L, authoritative = true),
                heldAnchor = 10L,
            ),
        )
        // New 409 freshRead without known target yields unless window already passed heldAnchor.
        val curFresh = UrgentReadRequest(3L, calibration = CalibrationDemand(freshRead = fresh2))
        val preFresh = UrgentReadRequest(3L, calibration = CalibrationDemand(freshRead = fresh1))
        assertTrue(
            shouldYieldInFlightWindow(
                curFresh, preFresh, 3L, true, isLoadOlder = false,
                windowCoverage = WindowCoverage(3L, 10L, null, 10L, authoritative = true),
                heldAnchor = 10L,
            ),
        )
        assertFalse(
            shouldYieldInFlightWindow(
                curFresh, preFresh, 3L, true, isLoadOlder = false,
                windowCoverage = WindowCoverage(3L, 11L, null, 11L, authoritative = true),
                heldAnchor = 10L,
            ),
        )
    }

    test("settles urgent read demands by reference identity, preserves 410 on Tail/probe, and flags contradictions") {
        val stream = streamAt(flowId = "F")
        val expOld = ExpiredReadToken(stream)
        val expNew = ExpiredReadToken(stream)
        val freshOld = FreshReadToken()
        val freshNew = FreshReadToken()

        // Equal TurnStream with a newer ExpiredReadToken is NOT cleared by the old ticket.
        val ticketExp = UrgentReadRequest(3L, expired = expOld)
        val currentExp = UrgentReadRequest(3L, expired = expNew)
        val expResult = settleUrgentRead(
            current = currentExp,
            ticket = ticketExp,
            generation = 3L,
            isFullLatest = true,
            isNavigationInstall = false,
            isProbeSameHead = false,
            coverage = WindowCoverage(3L, 12L, null, 12L, authoritative = true),
            rawLastInvalidatingIndex = 12L,
        )
        assertSame(expNew, expResult.remaining?.expired)
        assertFalse(expResult.notCaughtUp)

        // Tail never clears 410 even for matching token.
        val tailExp = settleUrgentRead(
            current = ticketExp,
            ticket = ticketExp,
            generation = 3L,
            isFullLatest = false,
            isNavigationInstall = false,
            isProbeSameHead = false,
            coverage = WindowCoverage(3L, 12L, null, 12L, authoritative = true),
            rawLastInvalidatingIndex = 12L,
        )
        assertSame(expOld, tailExp.remaining?.expired)

        // Same-head probe clears ONLY matching freshRead, keeping 410, newer freshRead, and targets.
        val probeTicket = UrgentReadRequest(3L, expired = expOld, calibration = CalibrationDemand(freshRead = freshOld))
        val probeCurrent = UrgentReadRequest(3L, expired = expOld, calibration = CalibrationDemand(historyTarget = 12L, freshRead = freshOld))
        val probeSettled = settleUrgentRead(
            current = probeCurrent,
            ticket = probeTicket,
            generation = 3L,
            isFullLatest = false,
            isNavigationInstall = false,
            isProbeSameHead = true,
            coverage = WindowCoverage(3L, 10L, null, 10L, authoritative = true),
            rawLastInvalidatingIndex = 10L,
        )
        assertSame(expOld, probeSettled.remaining?.expired)
        assertNull(probeSettled.remaining?.calibration?.freshRead)
        assertEquals(12L, probeSettled.remaining?.calibration?.historyTarget)
        assertFalse(probeSettled.notCaughtUp) // 12L was not in probeTicket

        // Probe with newer freshRead keeps newer token.
        val probeNewFresh = UrgentReadRequest(3L, calibration = CalibrationDemand(freshRead = freshNew))
        val probeKeptNew = settleUrgentRead(
            current = probeNewFresh,
            ticket = probeTicket,
            generation = 3L,
            isFullLatest = false,
            isNavigationInstall = false,
            isProbeSameHead = true,
            coverage = WindowCoverage(3L, 10L, null, 10L, authoritative = true),
            rawLastInvalidatingIndex = 10L,
        )
        assertSame(freshNew, probeKeptNew.remaining?.calibration?.freshRead)

        // Contradiction: window head >= target but lastStreamInvalidatingIndex < target.
        val targetTicket = UrgentReadRequest(3L, calibration = CalibrationDemand(historyTarget = 11L, localToolTarget = 12L))
        val contradicted = settleUrgentRead(
            current = targetTicket,
            ticket = targetTicket,
            generation = 3L,
            isFullLatest = true,
            isNavigationInstall = false,
            isProbeSameHead = false,
            coverage = WindowCoverage(3L, 12L, null, 10L, authoritative = true),
            rawLastInvalidatingIndex = 10L,
        )
        assertTrue(contradicted.notCaughtUp)
        assertEquals(11L, contradicted.remaining?.calibration?.historyTarget)
        assertEquals(12L, contradicted.remaining?.calibration?.localToolTarget)

        // Partial catch-up settles historyTarget=11 while keeping localToolTarget=12 and marking notCaughtUp.
        val partial = settleUrgentRead(
            current = targetTicket,
            ticket = targetTicket,
            generation = 3L,
            isFullLatest = false,
            isNavigationInstall = false,
            isProbeSameHead = false,
            coverage = WindowCoverage(3L, 11L, null, 11L, authoritative = true),
            rawLastInvalidatingIndex = 11L,
        )
        assertTrue(partial.notCaughtUp)
        assertNull(partial.remaining?.calibration?.historyTarget)
        assertEquals(12L, partial.remaining?.calibration?.localToolTarget)

        // In-flight newly added target (15 > ticket's 11) keeps 15 without marking compatible old cut (11) as failed.
        val ticket11 = UrgentReadRequest(3L, calibration = CalibrationDemand(historyTarget = 11L))
        val current15 = UrgentReadRequest(3L, calibration = CalibrationDemand(historyTarget = 15L))
        val compat = settleUrgentRead(
            current = current15,
            ticket = ticket11,
            generation = 3L,
            isFullLatest = false,
            isNavigationInstall = false,
            isProbeSameHead = false,
            coverage = WindowCoverage(3L, 11L, null, 11L, authoritative = true),
            rawLastInvalidatingIndex = 11L,
        )
        assertFalse(compat.notCaughtUp)
        assertEquals(15L, compat.remaining?.calibration?.historyTarget)

        // Main-track regression flags contradiction.
        val regressed = settleUrgentRead(
            current = ticket11,
            ticket = ticket11,
            generation = 3L,
            isFullLatest = true,
            isNavigationInstall = false,
            isProbeSameHead = false,
            coverage = WindowCoverage(3L, 12L, null, 11L, authoritative = true),
            rawLastInvalidatingIndex = 11L,
            previousWindowInvalidatingIndex = 12L,
        )
        assertTrue(regressed.notCaughtUp)
        assertEquals(11L, regressed.remaining?.calibration?.historyTarget)
    }
}
