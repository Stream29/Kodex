package io.github.stream29.kodex.agentturn.contract

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

private fun referenceLiveJoin(
    current: LiveTurnState,
    incoming: LiveTurnState,
): LiveTurnMergeResult {
    val clockCmp = current.turnClock.value.compareTo(incoming.turnClock.value)
    val cmp = if (clockCmp != 0) clockCmp else current.phaseSeq.compareTo(incoming.phaseSeq)
    return when {
        cmp < 0 -> LiveTurnMergeResult.Accepted(incoming)
        cmp > 0 -> LiveTurnMergeResult.Accepted(current)
        current == incoming -> LiveTurnMergeResult.Accepted(current)
        else -> LiveTurnMergeResult.RebuildRequired(
            version = LiveTurnVersion(current.turnClock, current.phaseSeq),
            current = current,
            incoming = incoming,
        )
    }
}

val liveTurnStateAlgebraTest by testSuite {
    val leaseA = TurnLeaseId("lease-a")
    val leaseB = TurnLeaseId("lease-b")
    val leaseC = TurnLeaseId("lease-c")
    val parkedLease = TurnLeaseId("${ParkedStopLeasePrefix}slot-1")
    val k0 = TurnClock(0L)
    val k5 = TurnClock(5L)
    val k6 = TurnClock(6L)
    val kMaxMinusOne = TurnClock(Long.MAX_VALUE - 1L)
    val kMax = TurnClock(Long.MAX_VALUE)
    val streamK5A = TurnStream(RevertClock(0L), k5, "flow-a", 1L)
    val streamK5B = TurnStream(RevertClock(0L), k5, "flow-b", 2L)
    val streamK6 = TurnStream(RevertClock(0L), k6, "flow-6", 0L)
    val expectedFinalSeq = 9_223_372_036_854_775_807L
    val expectedMaxActiveSeq = 9_223_372_036_854_775_806L

    test("version coordinate enforces strict lexicographic total order without overflow") {
        assertEquals(expectedFinalSeq, LiveTurnState.FINAL_SEQ)
        assertEquals(expectedMaxActiveSeq, LiveTurnState.MAX_ACTIVE_SEQ)

        val ordered = listOf(
            LiveTurnVersion(k0, 0L),
            LiveTurnVersion(k0, expectedFinalSeq),
            LiveTurnVersion(k5, 0L),
            LiveTurnVersion(k5, 7L),
            LiveTurnVersion(k5, expectedMaxActiveSeq),
            LiveTurnVersion(k5, expectedFinalSeq),
            LiveTurnVersion(k6, 0L),
            LiveTurnVersion(kMaxMinusOne, expectedFinalSeq),
            LiveTurnVersion(kMax, 0L),
            LiveTurnVersion(kMax, expectedMaxActiveSeq),
            LiveTurnVersion(kMax, expectedFinalSeq),
        )
        for (i in ordered.indices) {
            assertEquals(ordered[i].phaseSeq == expectedFinalSeq, ordered[i].isFinal)
            for (j in ordered.indices) {
                assertEquals(i.compareTo(j), ordered[i].compareTo(ordered[j]).coerceIn(-1, 1))
            }
        }
    }

    test("constructors reject out-of-range sequences, parked leases, and mismatched stream refs") {
        assertFailsWith<IllegalArgumentException> { LiveTurnVersion(k5, -1L) }
        assertFailsWith<IllegalArgumentException> { LiveTurnState.Idle(k5, expectedMaxActiveSeq) }
        assertFailsWith<IllegalArgumentException> { LiveTurnState.Idle(k5, 0L) }
        assertFailsWith<IllegalArgumentException> { LiveTurnState.Idle(k5, -1L) }
        assertFailsWith<IllegalArgumentException> { LiveTurnState.Active(k5, -1L, leaseA, LiveTurnPhase.Running) }
        assertFailsWith<IllegalArgumentException> { LiveTurnState.Active(k5, expectedFinalSeq, leaseA, LiveTurnPhase.Running) }
        assertFailsWith<IllegalArgumentException> { LiveTurnState.Active(k5, 0L, parkedLease, LiveTurnPhase.Running) }
        assertFailsWith<IllegalArgumentException> {
            LiveTurnState.Active(k5, 0L, leaseA, LiveTurnPhase.Running, streamRef = streamK5A)
        }
        assertFailsWith<IllegalArgumentException> {
            LiveTurnState.Active(k5, 0L, leaseA, LiveTurnPhase.Cancelling(), streamRef = streamK5A)
        }
        assertFailsWith<IllegalArgumentException> {
            LiveTurnState.Active(k5, 0L, leaseA, LiveTurnPhase.RequestLlm, streamRef = streamK6)
        }
        assertFailsWith<IllegalArgumentException> { CommittedPgTurn(k0, turnOpen = true) }
        assertEquals(k0, CommittedPgTurn(k0, turnOpen = false).turnClock)
    }

    test("phase projection drops failure message and non-public field changes never advance sequence") {
        val failedA = TurnPhase.Cancelling(TurnStopReason.Failed("secret stack trace A"))
        val failedB = TurnPhase.Cancelling(TurnStopReason.Failed("completely different detail B"))
        assertEquals(LiveCancelReason.Cancelled, TurnStopReason.Cancelled.toLiveCancelReason())
        assertEquals(LiveCancelReason.Failed, TurnStopReason.Failed("secret").toLiveCancelReason())
        assertEquals(LiveTurnPhase.Running, TurnPhase.Running.toLiveTurnPhase())
        assertEquals(LiveTurnPhase.RequestLlm, TurnPhase.RequestLlm(streamK5A).toLiveTurnPhase())
        assertEquals(LiveTurnPhase.ExecuteTool, TurnPhase.ExecuteTool.toLiveTurnPhase())
        assertEquals(LiveTurnPhase.Compacting, TurnPhase.Compacting.toLiveTurnPhase())
        assertEquals(LiveTurnPhase.Cancelling(LiveCancelReason.Cancelled), TurnPhase.Cancelling(TurnStopReason.Cancelled).toLiveTurnPhase())
        assertEquals(LiveTurnPhase.Cancelling(LiveCancelReason.Failed), failedA.toLiveTurnPhase())
        assertEquals(failedA.toLiveTurnPhase(), failedB.toLiveTurnPhase())

        val pgOpen = CommittedPgTurn(k5, turnOpen = true)
        val base = TurnState.Active(leaseA, turnClock = k5, phase = TurnPhase.Running)
        val initial = assertIs<LiveTurnTransitionResult.Advanced>(
            projectLiveTurnForPublish(pgOpen, base, leaseDeadlineMs = 100L, nowMs = 50L),
        ).state
        assertEquals(LiveTurnState.Active(k5, 0L, leaseA, LiveTurnPhase.Running), initial)

        val withWorkBoundary = base.copy(workBoundary = TurnWorkBoundary(RevertClock(1L), 2L, revertedHeadIndex = 3L))
        val withUpdatedWorkBoundary = withWorkBoundary.copy(
            workBoundary = TurnWorkBoundary(RevertClock(1L), 2L, revertedHeadIndex = null),
        )
        assertFalse(hasPublicLiveTurnChange(base, withWorkBoundary))
        assertFalse(hasPublicLiveTurnChange(withWorkBoundary, withUpdatedWorkBoundary))
        assertEquals(
            LiveTurnTransitionResult.Unchanged(initial),
            projectLiveTurnForPublish(pgOpen, withWorkBoundary, leaseDeadlineMs = 200L, nowMs = 50L, current = initial),
        )
        assertEquals(
            LiveTurnTransitionResult.Unchanged(initial),
            projectLiveTurnForPublish(pgOpen, withUpdatedWorkBoundary, leaseDeadlineMs = 300L, nowMs = 50L, current = initial),
        )

        val pgClosed = CommittedPgTurn(k5, turnOpen = false)
        val publishedFailed = assertIs<LiveTurnTransitionResult.Advanced>(
            projectLiveTurnForPublish(
                pgClosed,
                TurnState.Active(leaseA, turnClock = k5, phase = failedA),
                leaseDeadlineMs = null,
                nowMs = 999L,
                current = initial,
            ),
        ).state
        assertEquals(LiveTurnState.Active(k5, 1L, leaseA, LiveTurnPhase.Cancelling(LiveCancelReason.Failed)), publishedFailed)
        assertEquals(
            LiveTurnTransitionResult.Unchanged(publishedFailed),
            projectLiveTurnForPublish(
                pgClosed,
                TurnState.Active(leaseA, turnClock = k5, phase = failedB),
                leaseDeadlineMs = 10L,
                nowMs = 999L,
                current = publishedFailed,
            ),
        )
    }

    test("same-clock cancelling handoff, permanent sealing, and sequence exhaustion follow strict rules") {
        val sealedK5 = LiveTurnState.Idle(k5)
        val activeK5Seq0 = LiveTurnState.Active(k5, 0L, leaseA, LiveTurnPhase.Running)
        val activeK5Seq1 = LiveTurnState.Active(k5, 1L, leaseA, LiveTurnPhase.RequestLlm, streamK5A)
        val activeK5Seq2 = LiveTurnState.Active(k5, 2L, leaseA, LiveTurnPhase.RequestLlm, streamK5B)
        val cancellingK5A = LiveTurnState.Active(k5, 3L, leaseA, LiveTurnPhase.Cancelling(LiveCancelReason.Cancelled))
        val cancellingK5B = LiveTurnState.Active(k5, 4L, leaseB, LiveTurnPhase.Cancelling(LiveCancelReason.Cancelled))
        val cancellingK5Failed = LiveTurnState.Active(k5, 4L, leaseB, LiveTurnPhase.Cancelling(LiveCancelReason.Failed))
        val activeK6Seq0 = LiveTurnState.Active(k6, 0L, leaseB, LiveTurnPhase.Running)
        val activeK6Seq1 = LiveTurnState.Active(k6, 1L, leaseB, LiveTurnPhase.Running)

        assertEquals(LiveTurnTransitionResult.Unchanged(activeK5Seq0), validateLiveTurnTransition(activeK5Seq0, activeK5Seq0))
        assertEquals(LiveTurnTransitionResult.Advanced(activeK5Seq1), validateLiveTurnTransition(activeK5Seq0, activeK5Seq1))
        assertEquals(LiveTurnTransitionResult.Advanced(activeK5Seq2), validateLiveTurnTransition(activeK5Seq1, activeK5Seq2))
        assertEquals(LiveTurnTransitionResult.Advanced(cancellingK5A), validateLiveTurnTransition(activeK5Seq2, cancellingK5A))
        assertEquals(LiveTurnTransitionResult.Advanced(cancellingK5B), validateLiveTurnTransition(cancellingK5A, cancellingK5B))
        assertEquals(LiveTurnTransitionResult.Advanced(sealedK5), validateLiveTurnTransition(cancellingK5B, sealedK5))
        assertEquals(LiveTurnTransitionResult.Unchanged(sealedK5), validateLiveTurnTransition(sealedK5, sealedK5))
        assertEquals(LiveTurnTransitionResult.Advanced(LiveTurnState.Idle(k6)), validateLiveTurnTransition(sealedK5, LiveTurnState.Idle(k6)))
        assertEquals(LiveTurnTransitionResult.Advanced(activeK6Seq0), validateLiveTurnTransition(sealedK5, activeK6Seq0))
        assertEquals(LiveTurnTransitionResult.Advanced(activeK6Seq0), validateLiveTurnTransition(cancellingK5B, activeK6Seq0))

        assertEquals(LiveTurnTransitionResult.Rejected(LiveTurnRejection.TurnAlreadySealed), validateLiveTurnTransition(sealedK5, activeK5Seq0))
        assertEquals(LiveTurnTransitionResult.Rejected(LiveTurnRejection.InitialPhaseSeqNotZero), validateLiveTurnTransition(sealedK5, activeK6Seq1))
        assertEquals(LiveTurnTransitionResult.Rejected(LiveTurnRejection.InitialPhaseSeqNotZero), validateLiveTurnTransition(activeK5Seq0, activeK6Seq1))
        assertEquals(LiveTurnTransitionResult.Rejected(LiveTurnRejection.TurnClockRegression), validateLiveTurnTransition(activeK6Seq0, sealedK5))
        assertEquals(
            LiveTurnTransitionResult.Rejected(LiveTurnRejection.LeaseChangedWithoutCancelling),
            validateLiveTurnTransition(activeK5Seq0, LiveTurnState.Active(k5, 1L, leaseB, LiveTurnPhase.Running)),
        )
        assertEquals(
            LiveTurnTransitionResult.Rejected(LiveTurnRejection.CancellingStateImmutable),
            validateLiveTurnTransition(cancellingK5A, cancellingK5Failed),
        )
        assertEquals(
            LiveTurnTransitionResult.Rejected(LiveTurnRejection.CancellingStateImmutable),
            validateLiveTurnTransition(cancellingK5A, LiveTurnState.Active(k5, 4L, leaseA, LiveTurnPhase.Running)),
        )
        assertEquals(
            LiveTurnTransitionResult.Rejected(LiveTurnRejection.PhaseSeqNotAdvancing),
            validateLiveTurnTransition(cancellingK5A, cancellingK5B.copy(phaseSeq = cancellingK5A.phaseSeq)),
        )
        assertEquals(
            LiveTurnTransitionResult.Rejected(LiveTurnRejection.PhaseSeqWithoutPublicChange),
            validateLiveTurnTransition(activeK5Seq0, activeK5Seq0.copy(phaseSeq = 1L)),
        )

        assertEquals(
            LiveTurnTransitionResult.Advanced(cancellingK5B),
            advanceLiveTurn(cancellingK5A, leaseB, LiveTurnPhase.Cancelling(LiveCancelReason.Cancelled)),
        )
        assertEquals(
            LiveTurnTransitionResult.Unchanged(cancellingK5A),
            advanceLiveTurn(cancellingK5A, leaseA, LiveTurnPhase.Cancelling(LiveCancelReason.Cancelled)),
        )
        assertEquals(
            LiveTurnTransitionResult.Rejected(LiveTurnRejection.ParkedStopLease),
            advanceLiveTurn(cancellingK5A, parkedLease, LiveTurnPhase.Cancelling(LiveCancelReason.Cancelled)),
        )
        assertEquals(
            LiveTurnTransitionResult.Advanced(activeK5Seq2),
            advanceLiveTurn(activeK5Seq1, leaseA, LiveTurnPhase.RequestLlm, streamRef = streamK5B),
        )
        assertEquals(
            LiveTurnTransitionResult.Unchanged(activeK5Seq1),
            advanceLiveTurn(activeK5Seq1, leaseA, LiveTurnPhase.RequestLlm, streamRef = streamK5A),
        )
        assertEquals(
            LiveTurnTransitionResult.Rejected(LiveTurnRejection.InvalidStreamRef),
            advanceLiveTurn(activeK5Seq0, leaseA, LiveTurnPhase.ExecuteTool, streamRef = streamK5A),
        )
        assertEquals(
            LiveTurnTransitionResult.Rejected(LiveTurnRejection.InvalidStreamRef),
            advanceLiveTurn(activeK5Seq0, leaseA, LiveTurnPhase.RequestLlm, streamRef = streamK6),
        )

        val atLimit = LiveTurnState.Active(k5, expectedMaxActiveSeq, leaseA, LiveTurnPhase.Cancelling(LiveCancelReason.Cancelled))
        assertEquals(
            LiveTurnTransitionResult.Unchanged(atLimit),
            advanceLiveTurn(atLimit, leaseA, LiveTurnPhase.Cancelling(LiveCancelReason.Cancelled)),
        )
        assertEquals(
            LiveTurnTransitionResult.SequenceExhausted(atLimit),
            advanceLiveTurn(atLimit, leaseB, LiveTurnPhase.Cancelling(LiveCancelReason.Cancelled)),
        )
        assertEquals(
            LiveTurnTransitionResult.Unchanged(sealedK5),
            sealLiveTurn(sealedK5, k5),
        )
        assertEquals(
            LiveTurnTransitionResult.Rejected(LiveTurnRejection.TurnClockRegression),
            sealLiveTurn(activeK6Seq0, k5),
        )
        assertEquals(
            LiveTurnTransitionResult.Advanced(sealedK5),
            sealLiveTurn(atLimit),
        )
    }

    test("publish rejects unbound clock, parked stop, pre-reservation, closed non-cancelling, expired lease, and sealed turn") {
        val pgOpen = CommittedPgTurn(k5, turnOpen = true)
        val pgClosed = CommittedPgTurn(k5, turnOpen = false)

        assertEquals(
            LiveTurnTransitionResult.Rejected(LiveTurnRejection.UnboundTurnClock),
            projectLiveTurnForPublish(pgOpen, TurnState.Active(leaseA, turnClock = null), leaseDeadlineMs = 100L, nowMs = 50L),
        )
        assertEquals(
            LiveTurnTransitionResult.Rejected(LiveTurnRejection.ParkedStopLease),
            projectLiveTurnForPublish(pgOpen, TurnState.Active(parkedLease, turnClock = k5), leaseDeadlineMs = 100L, nowMs = 50L),
        )
        assertEquals(
            LiveTurnTransitionResult.Rejected(LiveTurnRejection.TurnClockMismatch),
            projectLiveTurnForPublish(pgOpen, TurnState.Active(leaseA, turnClock = k0), leaseDeadlineMs = 100L, nowMs = 50L),
        )
        assertEquals(
            LiveTurnTransitionResult.Rejected(LiveTurnRejection.TurnClockMismatch),
            projectLiveTurnForPublish(pgOpen, TurnState.Active(leaseA, turnClock = k6), leaseDeadlineMs = 100L, nowMs = 50L),
        )
        assertEquals(
            LiveTurnTransitionResult.Rejected(LiveTurnRejection.TurnNotOpen),
            projectLiveTurnForPublish(pgClosed, TurnState.Active(leaseA, turnClock = k5), leaseDeadlineMs = 100L, nowMs = 50L),
        )
        assertEquals(
            LiveTurnTransitionResult.Rejected(LiveTurnRejection.LeaseExpired),
            projectLiveTurnForPublish(pgOpen, TurnState.Active(leaseA, turnClock = k5), leaseDeadlineMs = null, nowMs = 50L),
        )
        assertEquals(
            LiveTurnTransitionResult.Rejected(LiveTurnRejection.LeaseExpired),
            projectLiveTurnForPublish(pgOpen, TurnState.Active(leaseA, turnClock = k5), leaseDeadlineMs = 50L, nowMs = 50L),
        )
        assertEquals(
            LiveTurnTransitionResult.Rejected(LiveTurnRejection.TurnAlreadySealed),
            projectLiveTurnForPublish(
                pgClosed,
                TurnState.Active(leaseA, turnClock = k5, phase = TurnPhase.Cancelling()),
                leaseDeadlineMs = null,
                nowMs = 50L,
                current = LiveTurnState.Idle(k5),
            ),
        )
        assertEquals(
            LiveTurnTransitionResult.Rejected(LiveTurnRejection.TurnClockRegression),
            projectLiveTurnForPublish(
                pgOpen,
                TurnState.Active(leaseA, turnClock = k5),
                leaseDeadlineMs = 100L,
                nowMs = 50L,
                current = LiveTurnState.Active(k6, 0L, leaseB, LiveTurnPhase.Running),
            ),
        )
    }

    test("three-state read rule covers refresh, expiry boundary, cancelling retention, and bounded fallback") {
        val pgOpen = CommittedPgTurn(k5, turnOpen = true)
        val pgClosed = CommittedPgTurn(k5, turnOpen = false)
        val liveActive = LiveTurnState.Active(k5, 2L, leaseA, LiveTurnPhase.ExecuteTool)
        val liveCancelling = LiveTurnState.Active(k5, 2L, leaseA, LiveTurnPhase.Cancelling(LiveCancelReason.Failed))

        assertEquals(
            LiveTurnResolution.RefreshPgRequired,
            resolveLiveTurnState(pgOpen, LiveTurnState.Active(k6, 0L, leaseB, LiveTurnPhase.Running), 100L, 50L),
        )
        assertEquals(
            LiveTurnResolution.RefreshPgRequired,
            resolveLiveTurnState(pgClosed, LiveTurnState.Idle(k6), null, 50L),
        )

        assertEquals(LiveTurnResolution.Resolved(LiveTurnState.Idle(k5)), resolveLiveTurnState(pgOpen, LiveTurnState.Idle(k5), 100L, 50L))
        assertEquals(LiveTurnResolution.Resolved(liveActive), resolveLiveTurnState(pgOpen, liveActive, 51L, 50L))
        assertEquals(LiveTurnResolution.Resolved(LiveTurnState.Idle(k5)), resolveLiveTurnState(pgOpen, liveActive, 50L, 50L))
        assertEquals(LiveTurnResolution.Resolved(LiveTurnState.Idle(k5)), resolveLiveTurnState(pgOpen, liveActive, null, 50L))
        assertEquals(LiveTurnResolution.Resolved(liveCancelling), resolveLiveTurnState(pgClosed, liveCancelling, 10L, 50L))
        assertEquals(LiveTurnResolution.Resolved(liveCancelling), resolveLiveTurnState(pgClosed, liveCancelling, null, 50L))

        assertEquals(LiveTurnResolution.Resolved(LiveTurnState.Idle(k5)), resolveLiveTurnState(pgClosed, null, null, 50L))
        assertEquals(LiveTurnResolution.Resolved(LiveTurnState.Idle(k5)), resolveLiveTurnState(pgClosed, LiveTurnState.Idle(TurnClock(4L)), null, 50L))
        assertEquals(LiveTurnResolution.FallbackRequired, resolveLiveTurnState(pgOpen, null, null, 50L))
        assertEquals(LiveTurnResolution.FallbackRequired, resolveLiveTurnState(pgOpen, LiveTurnState.Idle(TurnClock(4L)), null, 50L))

        val preReserved = TurnState.Active(leaseB, turnClock = k6, phase = TurnPhase.Running)
        assertEquals(
            LiveTurnResolution.Resolved(LiveTurnState.Idle(k5)),
            resolveLiveTurnState(pgOpen, null, null, 50L, LiveTurnFallback(preReserved, 999L, null)),
        )
        assertEquals(
            LiveTurnResolution.Resolved(LiveTurnState.Idle(k5)),
            resolveLiveTurnState(
                pgOpen,
                null,
                null,
                50L,
                LiveTurnFallback(TurnState.Active(leaseA, turnClock = null), 999L, null),
            ),
        )
        assertEquals(
            LiveTurnResolution.Resolved(LiveTurnState.Idle(k5)),
            resolveLiveTurnState(
                pgOpen,
                null,
                null,
                50L,
                LiveTurnFallback(TurnState.Active(parkedLease, turnClock = k5), 999L, null),
            ),
        )

        val liveLlm = TurnState.Active(leaseA, turnClock = k5, phase = TurnPhase.RequestLlm(streamK5A))
        assertEquals(
            LiveTurnResolution.Resolved(
                LiveTurnState.Active(k5, 0L, leaseA, LiveTurnPhase.RequestLlm, streamRef = streamK5A),
                needsInstall = true,
            ),
            resolveLiveTurnState(pgOpen, null, null, 50L, LiveTurnFallback(liveLlm, 51L, null)),
        )
        val retainedCancel = TurnState.Active(leaseB, turnClock = k5, phase = TurnPhase.Cancelling(TurnStopReason.Failed("msg")))
        assertEquals(
            LiveTurnResolution.Resolved(
                LiveTurnState.Active(k5, 0L, leaseB, LiveTurnPhase.Cancelling(LiveCancelReason.Failed)),
                needsInstall = true,
            ),
            resolveLiveTurnState(pgOpen, null, null, 50L, LiveTurnFallback(liveLlm, 50L, retainedCancel)),
        )
        val liveCancel = TurnState.Active(leaseC, turnClock = k5, phase = TurnPhase.Cancelling(TurnStopReason.Cancelled))
        assertEquals(
            LiveTurnResolution.Resolved(
                LiveTurnState.Active(k5, 0L, leaseC, LiveTurnPhase.Cancelling(LiveCancelReason.Cancelled)),
                needsInstall = true,
            ),
            resolveLiveTurnState(pgOpen, null, null, 50L, LiveTurnFallback(liveCancel, 10L, retainedCancel)),
        )
        assertEquals(
            LiveTurnResolution.Resolved(LiveTurnState.Idle(k5)),
            resolveLiveTurnState(
                pgOpen,
                null,
                null,
                50L,
                LiveTurnFallback(null, null, TurnState.Active(leaseB, turnClock = k5, phase = TurnPhase.Running)),
            ),
        )
        val resolvedInstalled = assertIs<LiveTurnResolution.Resolved>(
            resolveLiveTurnState(pgOpen, null, null, 50L, LiveTurnFallback(liveLlm, 100L, null)),
        )
        assertTrue(resolvedInstalled.needsInstall)
        assertFalse(
            assertIs<LiveTurnResolution.Resolved>(
                resolveLiveTurnState(pgClosed, null, null, 50L),
            ).needsInstall,
        )
    }

    test("mergeLiveTurnState satisfies join laws, sealing irreversibility, and ABA conflict detection") {
        val sample = listOf(
            LiveTurnState.Idle(k0),
            LiveTurnState.Active(k5, 0L, leaseA, LiveTurnPhase.Running),
            LiveTurnState.Active(k5, 0L, leaseB, LiveTurnPhase.Running),
            LiveTurnState.Active(k5, 0L, leaseA, LiveTurnPhase.ExecuteTool),
            LiveTurnState.Active(k5, 1L, leaseA, LiveTurnPhase.RequestLlm, streamK5A),
            LiveTurnState.Active(k5, 1L, leaseA, LiveTurnPhase.RequestLlm, streamK5B),
            LiveTurnState.Active(k5, 1L, leaseA, LiveTurnPhase.Cancelling(LiveCancelReason.Cancelled)),
            LiveTurnState.Active(k5, 2L, leaseB, LiveTurnPhase.Cancelling(LiveCancelReason.Cancelled)),
            LiveTurnState.Active(k5, 2L, leaseB, LiveTurnPhase.Cancelling(LiveCancelReason.Failed)),
            LiveTurnState.Idle(k5),
            LiveTurnState.Active(k6, 0L, leaseA, LiveTurnPhase.Running),
            LiveTurnState.Idle(kMax),
        )

        for (a in sample) {
            assertEquals(LiveTurnMergeResult.Accepted(a), mergeLiveTurnState(a, a))
            for (b in sample) {
                val expected = referenceLiveJoin(a, b)
                val actual = mergeLiveTurnState(a, b)
                assertEquals(expected, actual)

                val reverse = mergeLiveTurnState(b, a)
                if (actual is LiveTurnMergeResult.Accepted) {
                    assertEquals(actual, reverse)
                } else {
                    val c1 = assertIs<LiveTurnMergeResult.RebuildRequired>(actual)
                    val c2 = assertIs<LiveTurnMergeResult.RebuildRequired>(reverse)
                    assertEquals(c1.version, c2.version)
                    assertEquals(c1.current, c2.incoming)
                    assertEquals(c1.incoming, c2.current)
                }
            }
        }

        val chain = listOf(
            LiveTurnState.Idle(k0),
            LiveTurnState.Active(k5, 0L, leaseA, LiveTurnPhase.Running),
            LiveTurnState.Active(k5, 1L, leaseA, LiveTurnPhase.Cancelling(LiveCancelReason.Cancelled)),
            LiveTurnState.Active(k5, 2L, leaseB, LiveTurnPhase.Cancelling(LiveCancelReason.Cancelled)),
            LiveTurnState.Idle(k5),
            LiveTurnState.Active(k6, 0L, leaseA, LiveTurnPhase.Running),
            LiveTurnState.Idle(kMax),
        )
        for (a in chain) {
            for (b in chain) {
                val ab = assertIs<LiveTurnMergeResult.Accepted>(mergeLiveTurnState(a, b)).state
                for (c in chain) {
                    val bc = assertIs<LiveTurnMergeResult.Accepted>(mergeLiveTurnState(b, c)).state
                    assertEquals(mergeLiveTurnState(ab, c), mergeLiveTurnState(a, bc))
                }
            }
        }

        val sealed = LiveTurnState.Idle(k5)
        val staleActive = LiveTurnState.Active(k5, expectedMaxActiveSeq, leaseA, LiveTurnPhase.Running)
        assertEquals(LiveTurnMergeResult.Accepted(sealed), mergeLiveTurnState(sealed, staleActive))
        assertEquals(LiveTurnMergeResult.Accepted(sealed), mergeLiveTurnState(staleActive, sealed))
        val nextTurn = LiveTurnState.Active(k6, 0L, leaseA, LiveTurnPhase.Running)
        assertEquals(LiveTurnMergeResult.Accepted(nextTurn), mergeLiveTurnState(sealed, nextTurn))
        assertEquals(LiveTurnMergeResult.Accepted(nextTurn), mergeLiveTurnState(staleActive, nextTurn))
    }
}
