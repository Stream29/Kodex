package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentturn.contract.LiveBaselineMode
import io.github.stream29.kodex.agentturn.contract.LiveTurnMergeResult
import io.github.stream29.kodex.agentturn.contract.LiveTurnPhase
import io.github.stream29.kodex.agentturn.contract.LiveTurnState
import io.github.stream29.kodex.agentturn.contract.applyLiveTurnBaseline
import io.github.stream29.kodex.agentturn.contract.isParkedStopLease

internal actual fun isValidLiveTurnState(state: LiveTurnState): Boolean = when (state) {
    is LiveTurnState.Idle -> state.phaseSeq == LiveTurnState.FINAL_SEQ
    is LiveTurnState.Active -> {
        val streamRef = state.streamRef
        state.turnClock.value > 0L &&
            state.phaseSeq in 0L..LiveTurnState.MAX_ACTIVE_SEQ &&
            !state.leaseId.isParkedStopLease() &&
            (streamRef == null || (state.phase == LiveTurnPhase.RequestLlm && streamRef.turnClock == state.turnClock))
    }
}

private sealed interface DurableMergeStep {
    data class Winner(val state: DurableAgentState) : DurableMergeStep
    data class Conflict(val rejection: AgentProjectionRejection) : DurableMergeStep
}

private sealed interface LiveMergeStep {
    data class Winner(val state: LiveTurnState) : LiveMergeStep
    data class Conflict(val rejection: AgentProjectionRejection) : LiveMergeStep
}

private fun invalidLiveRejection(state: LiveTurnState): AgentProjectionRejection.InvalidLiveState =
    AgentProjectionRejection.InvalidLiveState(
        turnClock = state.turnClock,
        phaseSeq = state.phaseSeq,
        isIdle = state is LiveTurnState.Idle,
    )

private fun resolveDurable(current: DurableAgentState, incoming: DurableAgentState): DurableMergeStep {
    if (current.durableVersion < InitialDurableVersion) {
        return DurableMergeStep.Conflict(AgentProjectionRejection.InvalidDurableVersion(current.durableVersion))
    }
    if (incoming.durableVersion < InitialDurableVersion) {
        return DurableMergeStep.Conflict(AgentProjectionRejection.InvalidDurableVersion(incoming.durableVersion))
    }
    val cmp = current.durableVersion.compareTo(incoming.durableVersion)
    return when {
        cmp < 0 -> DurableMergeStep.Winner(incoming)
        cmp > 0 -> DurableMergeStep.Winner(current)
        current == incoming -> DurableMergeStep.Winner(current)
        else -> DurableMergeStep.Conflict(AgentProjectionRejection.DurableVersionConflict(current.durableVersion))
    }
}

private fun resolveLive(
    current: LiveTurnState,
    incoming: LiveTurnState,
    mode: LiveBaselineMode,
): LiveMergeStep {
    if (mode == LiveBaselineMode.Merge && !isValidLiveTurnState(current)) {
        return LiveMergeStep.Conflict(invalidLiveRejection(current))
    }
    if (!isValidLiveTurnState(incoming)) {
        return LiveMergeStep.Conflict(invalidLiveRejection(incoming))
    }
    return when (val applied = applyLiveTurnBaseline(current, incoming, mode)) {
        is LiveTurnMergeResult.Accepted -> LiveMergeStep.Winner(applied.state)
        is LiveTurnMergeResult.RebuildRequired -> LiveMergeStep.Conflict(
            AgentProjectionRejection.LiveVersionConflict(applied.version.turnClock, applied.version.phaseSeq),
        )
    }
}

public actual fun composeAgentProjection(
    durable: DurableAgentState,
    live: IdentifiedLiveTurnState,
): AgentProjectionMergeResult {
    if (durable.identity != live.identity) {
        return AgentProjectionMergeResult.Rejected(
            AgentProjectionRejection.IdentityMismatch(expected = durable.identity, actual = live.identity),
        )
    }
    if (durable.durableVersion < InitialDurableVersion) {
        return AgentProjectionMergeResult.Rejected(
            AgentProjectionRejection.InvalidDurableVersion(durable.durableVersion),
        )
    }
    if (!isValidLiveTurnState(live.state)) {
        return AgentProjectionMergeResult.Rejected(invalidLiveRejection(live.state))
    }
    return AgentProjectionMergeResult.Accepted(AgentProjection.fromVerifiedComponents(durable, live.state))
}

public actual fun AgentProjection.mergeDurable(
    incoming: DurableAgentState,
): AgentProjectionMergeResult {
    if (identity != incoming.identity) {
        return AgentProjectionMergeResult.Rejected(
            AgentProjectionRejection.IdentityMismatch(expected = identity, actual = incoming.identity),
        )
    }
    return when (val step = resolveDurable(durable, incoming)) {
        is DurableMergeStep.Conflict -> AgentProjectionMergeResult.Rejected(step.rejection)
        is DurableMergeStep.Winner -> AgentProjectionMergeResult.Accepted(
            if (step.state === durable) this else AgentProjection.fromVerifiedComponents(step.state, live),
        )
    }
}

public actual fun AgentProjection.mergeLive(
    incoming: IdentifiedLiveTurnState,
): AgentProjectionMergeResult = applyLiveBaseline(incoming, LiveBaselineMode.Merge)

public actual fun AgentProjection.applyLiveBaseline(
    incoming: IdentifiedLiveTurnState,
    mode: LiveBaselineMode,
): AgentProjectionMergeResult {
    if (identity != incoming.identity) {
        return AgentProjectionMergeResult.Rejected(
            AgentProjectionRejection.IdentityMismatch(expected = identity, actual = incoming.identity),
        )
    }
    return when (val step = resolveLive(live, incoming.state, mode)) {
        is LiveMergeStep.Conflict -> AgentProjectionMergeResult.Rejected(step.rejection)
        is LiveMergeStep.Winner -> AgentProjectionMergeResult.Accepted(
            if (step.state === live) this else AgentProjection.fromVerifiedComponents(durable, step.state),
        )
    }
}

public actual fun AgentProjection.merge(
    incoming: AgentProjection,
): AgentProjectionMergeResult = applyBaseline(incoming, LiveBaselineMode.Merge)

public actual fun AgentProjection.applyBaseline(
    incoming: AgentProjection,
    liveBaselineMode: LiveBaselineMode,
): AgentProjectionMergeResult {
    if (identity != incoming.identity) {
        return AgentProjectionMergeResult.Rejected(
            AgentProjectionRejection.IdentityMismatch(expected = identity, actual = incoming.identity),
        )
    }
    val durableStep = resolveDurable(durable, incoming.durable)
    val liveStep = resolveLive(live, incoming.live, liveBaselineMode)
    return when (durableStep) {
        is DurableMergeStep.Conflict -> when (liveStep) {
            is LiveMergeStep.Conflict -> {
                val d = durableStep.rejection
                val l = liveStep.rejection
                val combined = if (
                    d is AgentProjectionRejection.DurableVersionConflict &&
                    l is AgentProjectionRejection.LiveVersionConflict
                ) {
                    AgentProjectionRejection.BothVersionsConflict(
                        durableVersion = d.version,
                        turnClock = l.turnClock,
                        phaseSeq = l.phaseSeq,
                    )
                } else {
                    d
                }
                AgentProjectionMergeResult.Rejected(combined)
            }
            is LiveMergeStep.Winner -> AgentProjectionMergeResult.Rejected(durableStep.rejection)
        }
        is DurableMergeStep.Winner -> when (liveStep) {
            is LiveMergeStep.Conflict -> AgentProjectionMergeResult.Rejected(liveStep.rejection)
            is LiveMergeStep.Winner -> {
                val next = when {
                    durableStep.state === durable && liveStep.state === live -> this
                    durableStep.state === incoming.durable && liveStep.state === incoming.live -> incoming
                    else -> AgentProjection.fromVerifiedComponents(durableStep.state, liveStep.state)
                }
                AgentProjectionMergeResult.Accepted(next)
            }
        }
    }
}
