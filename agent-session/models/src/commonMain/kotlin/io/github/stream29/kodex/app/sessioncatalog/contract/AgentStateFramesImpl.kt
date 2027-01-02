package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentturn.contract.LiveBaselineMode
import io.github.stream29.kodex.agentturn.contract.LiveTurnState

public actual fun buildAgentStateSnapshotFrame(
    target: AgentIdentity,
    durable: DurableAgentState,
    live: IdentifiedLiveTurnState,
    liveBaselineMode: LiveBaselineMode,
): AgentStateFrameBuildResult<AgentStateFrame.Snapshot> {
    if (durable.identity != target) {
        return AgentStateFrameBuildResult.Rejected(
            AgentStateFrameBuildRejection.ProjectionRejected(
                AgentProjectionRejection.IdentityMismatch(expected = target, actual = durable.identity),
            ),
        )
    }
    if (live.identity != target) {
        return AgentStateFrameBuildResult.Rejected(
            AgentStateFrameBuildRejection.ProjectionRejected(
                AgentProjectionRejection.IdentityMismatch(expected = target, actual = live.identity),
            ),
        )
    }
    return when (val composed = composeAgentProjection(durable = durable, live = live)) {
        is AgentProjectionMergeResult.Rejected -> AgentStateFrameBuildResult.Rejected(
            AgentStateFrameBuildRejection.ProjectionRejected(composed.rejection),
        )
        is AgentProjectionMergeResult.Accepted -> AgentStateFrameBuildResult.Accepted(
            AgentStateFrame.Snapshot(
                target = target,
                projection = composed.projection,
                liveBaselineMode = liveBaselineMode,
            ),
        )
    }
}

public actual fun buildAgentStateUpdatedFrame(
    target: AgentIdentity,
    durable: DurableAgentState?,
    live: IdentifiedLiveTurnState?,
): AgentStateFrameBuildResult<AgentStateFrame.Updated> {
    if (durable == null && live == null) {
        return AgentStateFrameBuildResult.Rejected(AgentStateFrameBuildRejection.EmptyUpdate)
    }
    if (durable != null) {
        if (durable.identity != target) {
            return AgentStateFrameBuildResult.Rejected(
                AgentStateFrameBuildRejection.ProjectionRejected(
                    AgentProjectionRejection.IdentityMismatch(expected = target, actual = durable.identity),
                ),
            )
        }
        if (durable.durableVersion < InitialDurableVersion) {
            return AgentStateFrameBuildResult.Rejected(
                AgentStateFrameBuildRejection.ProjectionRejected(
                    AgentProjectionRejection.InvalidDurableVersion(durable.durableVersion),
                ),
            )
        }
    }
    if (live != null) {
        if (live.identity != target) {
            return AgentStateFrameBuildResult.Rejected(
                AgentStateFrameBuildRejection.ProjectionRejected(
                    AgentProjectionRejection.IdentityMismatch(expected = target, actual = live.identity),
                ),
            )
        }
        if (!isValidLiveTurnState(live.state)) {
            return AgentStateFrameBuildResult.Rejected(
                AgentStateFrameBuildRejection.ProjectionRejected(invalidLiveTurnRejection(live.state)),
            )
        }
    }
    return AgentStateFrameBuildResult.Accepted(
        AgentStateFrame.Updated(
            target = target,
            durable = durable,
            live = live?.state,
        ),
    )
}

public actual fun evaluateAgentStateFirstFrame(
    binding: AgentStateTargetBinding,
    input: AgentStateWireInput,
    priorProjection: AgentProjection?,
): AgentStateHandshakeDecision = when (input) {
    AgentStateWireInput.Keepalive ->
        AgentStateHandshakeDecision.Rejected(AgentStateFrameRejection.KeepaliveBeforeSnapshot)
    AgentStateWireInput.EmptyReady ->
        AgentStateHandshakeDecision.Rejected(AgentStateFrameRejection.EmptyReadyBeforeSnapshot)
    AgentStateWireInput.EndOfStream ->
        AgentStateHandshakeDecision.Rejected(AgentStateFrameRejection.ZeroFrameEofBeforeSnapshot)
    is AgentStateWireInput.Frame -> evaluateFirstBusinessFrame(binding, input.frame, priorProjection)
}

public actual fun reduceAgentStateWireInput(
    state: AgentStateStreamState,
    input: AgentStateWireInput,
): AgentStateStreamStep = when (state) {
    is AgentStateStreamState.AwaitingSnapshot -> reduceAwaitingSnapshot(state, input)
    is AgentStateStreamState.Ready -> reduceReady(state, input)
    is AgentStateStreamState.TargetDeleted -> reduceAfterDeleted(state, input)
}

private fun evaluateFirstBusinessFrame(
    binding: AgentStateTargetBinding,
    frame: AgentStateFrame,
    priorProjection: AgentProjection?,
): AgentStateHandshakeDecision {
    if (frame.targetAgentId != binding.targetAgentId) {
        return AgentStateHandshakeDecision.Rejected(
            AgentStateFrameRejection.TargetAgentIdMismatch(
                expected = binding.targetAgentId,
                actual = frame.targetAgentId,
            ),
        )
    }
    if (frame !is AgentStateFrame.Snapshot) {
        return AgentStateHandshakeDecision.Rejected(AgentStateFrameRejection.NonSnapshotFirstFrame(frame))
    }
    val expectedIdentity = binding.expectedIdentity
    if (expectedIdentity != null && frame.target != expectedIdentity) {
        return AgentStateHandshakeDecision.Rejected(
            AgentStateFrameRejection.TargetIdentityMismatch(
                expected = expectedIdentity,
                actual = frame.target,
            ),
        )
    }
    if (frame.projection.identity != frame.target) {
        return AgentStateHandshakeDecision.Rejected(
            AgentStateFrameRejection.TargetIdentityMismatch(
                expected = frame.target,
                actual = frame.projection.identity,
            ),
        )
    }
    if (frame.durable.durableVersion < InitialDurableVersion) {
        return AgentStateHandshakeDecision.Rejected(
            AgentStateFrameRejection.ProjectionRejected(
                AgentProjectionRejection.InvalidDurableVersion(frame.durable.durableVersion),
            ),
        )
    }
    if (!isValidLiveTurnState(frame.live)) {
        return AgentStateHandshakeDecision.Rejected(
            AgentStateFrameRejection.ProjectionRejected(invalidLiveTurnRejection(frame.live)),
        )
    }
    if (priorProjection == null) {
        return AgentStateHandshakeDecision.Established(
            target = frame.target,
            projection = frame.projection,
            liveBaselineMode = frame.liveBaselineMode,
        )
    }
    if (priorProjection.identity != frame.target) {
        return AgentStateHandshakeDecision.Rejected(
            AgentStateFrameRejection.TargetIdentityMismatch(
                expected = priorProjection.identity,
                actual = frame.target,
            ),
        )
    }
    return when (val applied = priorProjection.applyBaseline(frame.projection, frame.liveBaselineMode)) {
        is AgentProjectionMergeResult.Rejected -> AgentStateHandshakeDecision.Rejected(
            AgentStateFrameRejection.ProjectionRejected(applied.rejection),
        )
        is AgentProjectionMergeResult.Accepted -> AgentStateHandshakeDecision.Established(
            target = frame.target,
            projection = applied.projection,
            liveBaselineMode = frame.liveBaselineMode,
        )
    }
}

private fun reduceAwaitingSnapshot(
    state: AgentStateStreamState.AwaitingSnapshot,
    input: AgentStateWireInput,
): AgentStateStreamStep = when (
    val decision = evaluateAgentStateFirstFrame(
        binding = state.binding,
        input = input,
        priorProjection = state.priorProjection,
    )
) {
    is AgentStateHandshakeDecision.Rejected -> AgentStateStreamStep.Rejected(decision.reason)
    is AgentStateHandshakeDecision.Established -> AgentStateStreamStep.ReadyEstablished(
        state = AgentStateStreamState.Ready(
            binding = state.binding,
            target = decision.target,
            projection = decision.projection,
        ),
        liveBaselineMode = decision.liveBaselineMode,
    )
}

private fun reduceReady(
    state: AgentStateStreamState.Ready,
    input: AgentStateWireInput,
): AgentStateStreamStep = when (input) {
    AgentStateWireInput.Keepalive -> AgentStateStreamStep.KeepaliveIgnored(state)
    AgentStateWireInput.EmptyReady -> AgentStateStreamStep.Rejected(AgentStateFrameRejection.UnexpectedEmptyReady)
    AgentStateWireInput.EndOfStream -> AgentStateStreamStep.Closed(state = state, afterTargetDeleted = false)
    is AgentStateWireInput.Frame -> reduceReadyFrame(state, input.frame)
}

private fun reduceReadyFrame(
    state: AgentStateStreamState.Ready,
    frame: AgentStateFrame,
): AgentStateStreamStep {
    if (frame.targetAgentId != state.target.agentId) {
        return AgentStateStreamStep.Rejected(
            AgentStateFrameRejection.TargetAgentIdMismatch(
                expected = state.target.agentId,
                actual = frame.targetAgentId,
            ),
        )
    }
    return when (frame) {
        is AgentStateFrame.Snapshot -> {
            if (frame.target != state.target) {
                return AgentStateStreamStep.Rejected(
                    AgentStateFrameRejection.TargetIdentityMismatch(expected = state.target, actual = frame.target),
                )
            }
            when (val applied = state.projection.applyBaseline(frame.projection, frame.liveBaselineMode)) {
                is AgentProjectionMergeResult.Rejected -> AgentStateStreamStep.Rejected(
                    AgentStateFrameRejection.ProjectionRejected(applied.rejection),
                )
                is AgentProjectionMergeResult.Accepted -> AgentStateStreamStep.Updated(
                    state = state.copy(projection = applied.projection),
                )
            }
        }
        is AgentStateFrame.Updated -> {
            if (frame.target != state.target) {
                return AgentStateStreamStep.Rejected(
                    AgentStateFrameRejection.TargetIdentityMismatch(expected = state.target, actual = frame.target),
                )
            }
            val incomingDurable = frame.durable
            val incomingLive = frame.identifiedLive
            val merged = when {
                incomingDurable != null && incomingLive != null -> {
                    when (val composed = composeAgentProjection(incomingDurable, incomingLive)) {
                        is AgentProjectionMergeResult.Rejected -> composed
                        is AgentProjectionMergeResult.Accepted -> state.projection.merge(composed.projection)
                    }
                }
                incomingDurable != null -> state.projection.mergeDurable(incomingDurable)
                incomingLive != null -> state.projection.mergeLive(incomingLive)
                else -> error("AgentStateFrame.Updated invariant violated: both durable and live are null for ${frame.target}.")
            }
            when (merged) {
                is AgentProjectionMergeResult.Rejected -> AgentStateStreamStep.Rejected(
                    AgentStateFrameRejection.ProjectionRejected(merged.rejection),
                )
                is AgentProjectionMergeResult.Accepted -> AgentStateStreamStep.Updated(
                    state = state.copy(projection = merged.projection),
                )
            }
        }
        is AgentStateFrame.Deleted -> {
            if (frame.target != state.target) {
                return AgentStateStreamStep.Rejected(
                    AgentStateFrameRejection.TargetIdentityMismatch(expected = state.target, actual = frame.target),
                )
            }
            AgentStateStreamStep.Deleted(
                state = AgentStateStreamState.TargetDeleted(
                    binding = state.binding,
                    target = state.target,
                    lastProjection = state.projection,
                ),
            )
        }
        is AgentStateFrame.ChildrenChanged -> AgentStateStreamStep.ChildrenInvalidated(
            state = state,
            parentAgentId = frame.parentAgentId,
        )
    }
}

private fun reduceAfterDeleted(
    state: AgentStateStreamState.TargetDeleted,
    input: AgentStateWireInput,
): AgentStateStreamStep = when (input) {
    AgentStateWireInput.Keepalive -> AgentStateStreamStep.KeepaliveIgnored(state)
    AgentStateWireInput.EmptyReady -> AgentStateStreamStep.Rejected(AgentStateFrameRejection.UnexpectedEmptyReady)
    AgentStateWireInput.EndOfStream -> AgentStateStreamStep.Closed(state = state, afterTargetDeleted = true)
    is AgentStateWireInput.Frame -> AgentStateStreamStep.Rejected(
        AgentStateFrameRejection.FrameAfterTargetDeleted(input.frame),
    )
}

private fun invalidLiveTurnRejection(state: LiveTurnState): AgentProjectionRejection.InvalidLiveState =
    AgentProjectionRejection.InvalidLiveState(
        turnClock = state.turnClock,
        phaseSeq = state.phaseSeq,
        isIdle = state is LiveTurnState.Idle,
    )
