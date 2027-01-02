package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.acp.contract.AcpOptionsRevision
import io.github.stream29.kodex.agentturn.contract.TurnDetailSnapshot

public actual fun buildAgentDetailFrame(
    turnDetail: TurnDetailSnapshot,
    acpOptionsRevision: AcpOptionsRevision,
): AgentDetailFrame = AgentDetailFrame.fromTurnDetail(
    turnDetail = turnDetail,
    acpOptionsRevision = acpOptionsRevision,
)

public actual fun classifyAcpOptionsTransition(
    previous: AcpOptionsRevision?,
    current: AcpOptionsRevision,
    lastAvailable: AcpOptionsRevision.Available?,
): AgentDetailAcpOptionsTransition {
    when (previous) {
        null, AcpOptionsRevision.Unbound -> require(lastAvailable == null) {
            "lastAvailable must be null when previous is $previous (got $lastAvailable)."
        }
        is AcpOptionsRevision.Available -> require(lastAvailable == previous) {
            "lastAvailable ($lastAvailable) must equal previous ($previous)."
        }
        AcpOptionsRevision.Unavailable -> Unit
    }
    return when (current) {
        AcpOptionsRevision.Unbound -> AgentDetailAcpOptionsTransition.Unbound(
            wasBound = lastAvailable != null,
        )
        AcpOptionsRevision.Unavailable -> AgentDetailAcpOptionsTransition.Unavailable(
            hadPreviousAvailable = lastAvailable != null,
        )
        is AcpOptionsRevision.Available -> when (previous) {
            null, AcpOptionsRevision.Unbound -> AgentDetailAcpOptionsTransition.InitialAvailable(
                revision = current,
            )
            AcpOptionsRevision.Unavailable -> {
                if (lastAvailable != null && current.isSameBridgeRegressionFrom(lastAvailable)) {
                    AgentDetailAcpOptionsTransition.SameBridgeRegression(
                        bridgeId = current.bridgeId,
                        previousConfigRev = lastAvailable.configRev,
                        incomingConfigRev = current.configRev,
                    )
                } else {
                    AgentDetailAcpOptionsTransition.Recovered(
                        previousAvailable = lastAvailable,
                        current = current,
                    )
                }
            }
            is AcpOptionsRevision.Available -> when {
                !current.sameBridgeAs(previous) -> AgentDetailAcpOptionsTransition.BridgeReplaced(
                    previous = previous,
                    current = current,
                )
                current.configRev == previous.configRev -> AgentDetailAcpOptionsTransition.Unchanged(
                    revision = current,
                )
                current.configRev > previous.configRev -> AgentDetailAcpOptionsTransition.Advanced(
                    previous = previous,
                    current = current,
                )
                else -> AgentDetailAcpOptionsTransition.SameBridgeRegression(
                    bridgeId = current.bridgeId,
                    previousConfigRev = previous.configRev,
                    incomingConfigRev = current.configRev,
                )
            }
        }
    }
}

public actual fun evaluateAgentDetailSettlementBarrier(
    state: AgentDetailStreamState?,
    barrier: AgentDetailCommandBarrier,
): AgentDetailBarrierDecision {
    if (state == null) {
        return AgentDetailBarrierDecision.ObservationRoundLost(
            expectedRoundToken = barrier.observationRoundToken,
            observedRoundToken = null,
        )
    }
    if (state.observationRoundToken != barrier.observationRoundToken) {
        return AgentDetailBarrierDecision.ObservationRoundLost(
            expectedRoundToken = barrier.observationRoundToken,
            observedRoundToken = state.observationRoundToken,
        )
    }
    return when (state) {
        is AgentDetailStreamState.AwaitingFirstFrame ->
            AgentDetailBarrierDecision.AwaitingFirstFrame(state.observationRoundToken)
        is AgentDetailStreamState.Ready -> {
            val snapshot = state.currentFrame.toTurnDetailSnapshot()
            when {
                snapshot.queueVersion < barrier.admittedControlsVersion ->
                    AgentDetailBarrierDecision.BeforeAdmissionBarrier(
                        observedQueueVersion = snapshot.queueVersion,
                        admittedControlsVersion = barrier.admittedControlsVersion,
                    )
                snapshot.containsCommand(barrier.commandId) ->
                    AgentDetailBarrierDecision.CommandStillQueued
                !snapshot.isInternallyIdle ->
                    AgentDetailBarrierDecision.InternallyBusy(
                        internalActiveOrReserved = snapshot.internalActiveOrReserved,
                        retainedOrClaimed = snapshot.retainedOrClaimed,
                    )
                else -> {
                    check(
                        snapshot.satisfiesSettlementIdleBarrier(
                            commandId = barrier.commandId,
                            admittedControlsVersion = barrier.admittedControlsVersion,
                        ),
                    ) {
                        "TurnDetailSnapshot.satisfiesSettlementIdleBarrier disagreed with evaluated detail state."
                    }
                    AgentDetailBarrierDecision.EligibleForIdleGrace(
                        observedQueueVersion = snapshot.queueVersion,
                    )
                }
            }
        }
    }
}

public actual fun reduceAgentDetailWireInput(
    state: AgentDetailStreamState,
    input: AgentDetailWireInput,
): AgentDetailStreamStep = when (state) {
    is AgentDetailStreamState.AwaitingFirstFrame -> reduceAwaitingFirstFrame(state, input)
    is AgentDetailStreamState.Ready -> reduceReady(state, input)
}

private fun reduceAwaitingFirstFrame(
    state: AgentDetailStreamState.AwaitingFirstFrame,
    input: AgentDetailWireInput,
): AgentDetailStreamStep = when (input) {
    AgentDetailWireInput.Keepalive ->
        AgentDetailStreamStep.Rejected(AgentDetailFrameRejection.KeepaliveBeforeFirstFrame)
    AgentDetailWireInput.EndOfStream ->
        AgentDetailStreamStep.Rejected(AgentDetailFrameRejection.ZeroFrameEofBeforeFirstFrame)
    is AgentDetailWireInput.Frame -> AgentDetailStreamStep.ReadyEstablished(
        state = AgentDetailStreamState.Ready(
            observationRoundToken = state.observationRoundToken,
            currentFrame = input.frame,
            lastAvailableAcpRevision = input.frame.acpOptionsRevision as? AcpOptionsRevision.Available,
        ),
        acpTransition = classifyAcpOptionsTransition(
            previous = null,
            current = input.frame.acpOptionsRevision,
            lastAvailable = null,
        ),
    )
}

private fun reduceReady(
    state: AgentDetailStreamState.Ready,
    input: AgentDetailWireInput,
): AgentDetailStreamStep = when (input) {
    AgentDetailWireInput.Keepalive -> AgentDetailStreamStep.KeepaliveIgnored(state)
    AgentDetailWireInput.EndOfStream -> AgentDetailStreamStep.Closed(state)
    is AgentDetailWireInput.Frame -> {
        val previousFrame = state.currentFrame
        val incomingFrame = input.frame
        if (incomingFrame.queueVersion < previousFrame.queueVersion) {
            AgentDetailStreamStep.Rejected(
                AgentDetailFrameRejection.ControlsVersionRegression(
                    previousVersion = previousFrame.queueVersion,
                    incomingVersion = incomingFrame.queueVersion,
                ),
            )
        } else {
            val acpTransition = classifyAcpOptionsTransition(
                previous = previousFrame.acpOptionsRevision,
                current = incomingFrame.acpOptionsRevision,
                lastAvailable = state.lastAvailableAcpRevision,
            )
            if (acpTransition is AgentDetailAcpOptionsTransition.SameBridgeRegression) {
                AgentDetailStreamStep.Rejected(
                    AgentDetailFrameRejection.AcpOptionsRevisionRegression(
                        bridgeId = acpTransition.bridgeId,
                        previousConfigRev = acpTransition.previousConfigRev,
                        incomingConfigRev = acpTransition.incomingConfigRev,
                    ),
                )
            } else {
                val nextLastAvailable = when (val incomingAcp = incomingFrame.acpOptionsRevision) {
                    is AcpOptionsRevision.Available -> incomingAcp
                    AcpOptionsRevision.Unbound -> null
                    AcpOptionsRevision.Unavailable -> state.lastAvailableAcpRevision
                }
                AgentDetailStreamStep.Updated(
                    state = AgentDetailStreamState.Ready(
                        observationRoundToken = state.observationRoundToken,
                        currentFrame = incomingFrame,
                        lastAvailableAcpRevision = nextLastAvailable,
                    ),
                    controlsVersionAdvanced = incomingFrame.queueVersion > previousFrame.queueVersion,
                    acpTransition = acpTransition,
                )
            }
        }
    }
}
