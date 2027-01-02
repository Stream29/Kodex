package io.github.stream29.kodex.agentturn.contract

public actual fun prepareTurnStateTransitionSpec(
    expected: TurnState.Active,
    next: TurnState.Active,
    confirmIssued: Boolean,
): TurnStateTransitionSpecResult {
    if (expected.leaseId.isParkedStopLease() || next.leaseId.isParkedStopLease()) {
        return TurnStateTransitionSpecResult.Rejected(LiveTurnRejection.ParkedStopLease)
    }
    val expectedClock = expected.turnClock
    val nextClock = next.turnClock
    if (!canTransitionTurnState(expected, next)) {
        val reason = when {
            expected.leaseId != next.leaseId -> LiveTurnRejection.LeaseChangedWithoutCancelling
            expected.phase is TurnPhase.Cancelling && next.phase != expected.phase ->
                LiveTurnRejection.CancellingStateImmutable
            expectedClock != null && nextClock != expectedClock ->
                if (nextClock != null && nextClock.value < expectedClock.value) {
                    LiveTurnRejection.TurnClockRegression
                } else {
                    LiveTurnRejection.TurnClockMismatch
                }
            else -> LiveTurnRejection.InvalidTurnTransition
        }
        return TurnStateTransitionSpecResult.Rejected(reason)
    }
    if (expectedClock == null) {
        if (nextClock == null) {
            if (confirmIssued) {
                return TurnStateTransitionSpecResult.Rejected(LiveTurnRejection.UnboundTurnClock)
            }
            return TurnStateTransitionSpecResult.Valid(
                TurnStateTransitionSpec(
                    expectedTurnClock = null,
                    nextTurnClock = null,
                    publicChanged = false,
                    confirmIssued = false,
                    reservesProvisional = false,
                ),
            )
        }
        if (nextClock.value == 0L) {
            return TurnStateTransitionSpecResult.Rejected(LiveTurnRejection.TurnClockMismatch)
        }
        if (confirmIssued) {
            return TurnStateTransitionSpecResult.Rejected(LiveTurnRejection.ProvisionalNotReserved)
        }
        return TurnStateTransitionSpecResult.Valid(
            TurnStateTransitionSpec(
                expectedTurnClock = null,
                nextTurnClock = nextClock,
                publicChanged = false,
                confirmIssued = false,
                reservesProvisional = true,
            ),
        )
    }
    if (expectedClock.value == 0L) {
        return TurnStateTransitionSpecResult.Rejected(LiveTurnRejection.TurnClockMismatch)
    }
    return TurnStateTransitionSpecResult.Valid(
        TurnStateTransitionSpec(
            expectedTurnClock = expectedClock,
            nextTurnClock = nextClock,
            publicChanged = hasPublicLiveTurnChange(expected, next),
            confirmIssued = confirmIssued,
            reservesProvisional = false,
        ),
    )
}

public actual fun TurnState.Active.toLiveTurnActive(
    companion: LiveTurnCompanionState.Issued,
): LiveTurnState.Active {
    require(!leaseId.isParkedStopLease()) {
        "Parked-stop leases must not be projected into LiveTurnState.Active."
    }
    require(turnClock == companion.turnClock) {
        "TurnState.Active.turnClock ($turnClock) must match Issued companion clock (${companion.turnClock})."
    }
    val cancelling = phase is TurnPhase.Cancelling
    return LiveTurnState.Active(
        turnClock = companion.turnClock,
        phaseSeq = companion.phaseSeq,
        leaseId = leaseId,
        phase = phase.toLiveTurnPhase(),
        streamRef = if (cancelling) null else (phase as? TurnPhase.RequestLlm)?.stream,
    )
}

public actual fun checkLiveTurnObservationCompanion(
    observation: LiveTurnRedisObservation,
    previousConfirmed: LiveTurnVersion?,
): LiveTurnCompanionCheck {
    val liveTurn = observation.liveTurn
    val retained = observation.retainedState
    if (liveTurn == null && retained == null) {
        return validateLiveTurnCompanion(null, observation.rawCompanion, previousConfirmed)
    }
    val liveCheck = liveTurn?.let { validateLiveTurnCompanion(it, observation.rawCompanion, previousConfirmed) }
    if (liveCheck is LiveTurnCompanionCheck.Corrupted) {
        return liveCheck
    }
    val retainedCheck = retained?.let { validateLiveTurnCompanion(it, observation.rawCompanion, previousConfirmed) }
    if (retainedCheck is LiveTurnCompanionCheck.Corrupted) {
        return retainedCheck
    }
    return when {
        liveTurn != null && liveTurn.phase is TurnPhase.Cancelling -> liveCheck ?: LiveTurnCompanionCheck.Absent
        retained != null && retained.phase is TurnPhase.Cancelling -> retainedCheck ?: LiveTurnCompanionCheck.Absent
        liveTurn != null -> liveCheck ?: LiveTurnCompanionCheck.Absent
        else -> retainedCheck ?: LiveTurnCompanionCheck.Absent
    }
}

public actual fun planLiveTurnConfirmation(
    observation: LiveTurnRedisObservation,
    pg: CommittedPgTurn,
    nowMs: Long,
    expectedLeaseId: TurnLeaseId?,
    previousConfirmed: LiveTurnVersion?,
): LiveTurnConfirmResult {
    val liveTurn = observation.liveTurn
    val retained = observation.retainedState
    if (liveTurn == null && retained == null) {
        val absentCheck = validateLiveTurnCompanion(null, observation.rawCompanion, previousConfirmed)
        return when (absentCheck) {
            is LiveTurnCompanionCheck.Corrupted -> LiveTurnConfirmResult.Corrupted(absentCheck.reason)
            LiveTurnCompanionCheck.Absent -> LiveTurnConfirmResult.NotFound
            is LiveTurnCompanionCheck.Valid ->
                LiveTurnConfirmResult.Corrupted(LiveTurnCompanionCorruption.UnexpectedCompanionEntry)
        }
    }
    val liveCheck = liveTurn?.let { validateLiveTurnCompanion(it, observation.rawCompanion, previousConfirmed) }
    if (liveCheck is LiveTurnCompanionCheck.Corrupted) {
        return LiveTurnConfirmResult.Corrupted(liveCheck.reason)
    }
    val retainedCheck = retained?.let { validateLiveTurnCompanion(it, observation.rawCompanion, previousConfirmed) }
    if (retainedCheck is LiveTurnCompanionCheck.Corrupted) {
        return LiveTurnConfirmResult.Corrupted(retainedCheck.reason)
    }
    val chosen: TurnState.Active
    val effectiveDeadlineMs: Long?
    when {
        liveTurn != null && liveTurn.phase is TurnPhase.Cancelling -> {
            chosen = liveTurn
            effectiveDeadlineMs = observation.liveLeaseDeadlineMs
        }
        retained != null && retained.phase is TurnPhase.Cancelling -> {
            chosen = retained
            effectiveDeadlineMs = null
        }
        liveTurn != null -> {
            chosen = liveTurn
            effectiveDeadlineMs = observation.liveLeaseDeadlineMs
        }
        else -> {
            chosen = checkNotNull(retained)
            effectiveDeadlineMs = null
        }
    }
    if (expectedLeaseId != null && chosen.leaseId != expectedLeaseId) {
        return LiveTurnConfirmResult.Rejected(LiveTurnRejection.LeaseMismatch)
    }
    return when (
        val planned = confirmLiveTurnIssued(
            pg = pg,
            turn = chosen,
            leaseDeadlineMs = effectiveDeadlineMs,
            nowMs = nowMs,
            rawCompanion = observation.rawCompanion,
            previousConfirmed = previousConfirmed,
        )
    ) {
        is LiveTurnCompanionMutationResult.Applied -> {
            val issued = checkNotNull(planned.companion as? LiveTurnCompanionState.Issued) {
                "confirmLiveTurnIssued must produce an Issued companion, got ${planned.companion}."
            }
            val liveState = checkNotNull(planned.publicState) {
                "confirmLiveTurnIssued must produce a projected LiveTurnState.Active."
            }
            if (planned.companionChanged) {
                LiveTurnConfirmResult.Confirmed(issued, liveState)
            } else {
                LiveTurnConfirmResult.AlreadyIssued(issued, liveState)
            }
        }
        is LiveTurnCompanionMutationResult.Corrupted -> LiveTurnConfirmResult.Corrupted(planned.reason)
        is LiveTurnCompanionMutationResult.Rejected -> LiveTurnConfirmResult.Rejected(planned.reason)
        is LiveTurnCompanionMutationResult.SequenceExhausted ->
            error("Standalone confirmation cannot exhaust sequence: ${planned.current}")
    }
}

public actual fun LiveTurnObservationSnapshot.resolveWith(
    pg: CommittedPgTurn,
    previousConfirmed: LiveTurnVersion?,
): LiveTurnResolution {
    if (companionCheck is LiveTurnCompanionCheck.Corrupted) {
        return LiveTurnResolution.Corrupted(companionCheck.reason)
    }
    return resolveLiveTurnFromCompanion(
        pg = pg,
        observation = observation,
        nowMs = observedAtMs,
        previousConfirmed = previousConfirmed,
    )
}
