package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.postgres.AgentStateObservationCloseReason
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailFrame
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateFrame
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes as S
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Registers the R5 U14 observation SSE streams onto the single Ktor typed [CloudBusinessRoutes]
 * registry using strictly existing typed route contracts (§4.1–§4.6):
 * - [G.workspaceStateChanges] (G168): routed through [CloudBusinessRoutes.protectedStream] directly
 *   into [WorkspaceObservationGateway]'s protected writer ([CloudBusinessCall.writeWorkspaceObservationStream]),
 *   preserving S-budget framing, per-frame outbound authorization, caller subscription lease,
 *   first-frame-before-HTTP-200 gating, zero-frame EOF rejection, and strict rendezvous delivery
 *   without moving unverified payloads onto a generic queue.
 * - [S.agentState] (A72): routed through [CloudBusinessRoutes.stream] (passing typed route
 *   parameters for target pinning in `validateStream`) into [AgentStateObservationStream.run],
 *   preserving target binding, pre-outbound `Observe` / independent `ListAgents` + live credential
 *   re-verification, caller subscription lease, S-budget framing, first-frame-before-HTTP-200
 *   gating, and zero-frame EOF rejection.
 * - [S.controlsSnapshot] (A52): routed through [CloudBusinessRoutes.stream] into
 *   [AgentDetailObservationService.run], delivering atomic four-field [AgentDetailFrame]s paired
 *   with independent three-state `acpOptionsRevision`, personal self-only authorization, live
 *   credential re-verification before every outbound frame, shared + per-agent wakeups, and
 *   fail-closed pre/post-snapshot error mapping.
 *
 * Does not touch legacy A50/A51/G87/G146 registrations (retained for existing consumers until U21),
 * CLI routes, ACP, route IDs, or authentication/authorization contracts.
 */
internal fun CloudBusinessRoutes.registerObservationRoutes(
    requireWorkspaceGateway: () -> WorkspaceObservationGateway,
    requireAgentStateStream: () -> AgentStateObservationStream,
    requireAgentDetailService: () -> AgentDetailObservationService,
) {
    protectedStream(G.workspaceStateChanges) { _, request, observation, subscriptions, timing ->
        val gateway = requireWorkspaceGateway()
        writeWorkspaceObservationStream(
            gateway = gateway,
            request = request,
            observation = observation,
            subscriptions = subscriptions,
            timing = timing,
        )
    }

    stream(S.agentState) { parameters, _ ->
        val observationStream = requireAgentStateStream()
        openAgentStateObservationFlow(
            stream = observationStream,
            caller = user,
            targetAgentId = parameters.agentId,
            verifyCredential = { verifyCredential() },
        )
    }

    stream(S.controlsSnapshot) { parameters, _ ->
        val detailService = requireAgentDetailService()
        openAgentDetailObservationFlow(
            service = detailService,
            caller = user,
            targetAgentId = parameters.agentId,
            verifyCredential = { verifyCredential() },
        )
    }
}

private fun openAgentDetailObservationFlow(
    service: AgentDetailObservationService,
    caller: UserContext,
    targetAgentId: AgentId,
    verifyCredential: suspend () -> Unit,
): Flow<AgentDetailFrame> = flow {
    val outcome = service.run(
        caller = caller,
        request = AgentDetailObservationRequest(
            agentId = targetAgentId,
            receiveHealthRecheckTicks = true,
        ),
        sink = AgentDetailFrameSink { frame, _ ->
            verifyCredential()
            emit(frame)
        },
    )
    handleAgentDetailStreamOutcome(outcome)
}

private fun handleAgentDetailStreamOutcome(outcome: AgentDetailStreamOutcome) {
    when (outcome) {
        is AgentDetailStreamOutcome.FailedBeforeSnapshot ->
            throw mapAgentDetailPreSnapshotFailureToRejected(outcome.failure)
        is AgentDetailStreamOutcome.TargetDeleted -> throw BusinessRejected(
            code = BusinessErrorCode.AGENT_NOT_FOUND,
            effect = BusinessEffect.NotApplied,
            message = "Observed agent is no longer available.",
        )
        is AgentDetailStreamOutcome.Revoked -> throw BusinessRejected(
            code = BusinessErrorCode.UNAUTHENTICATED,
            effect = BusinessEffect.NotApplied,
            message = "Personal agent detail observation authorization was revoked.",
        )
        is AgentDetailStreamOutcome.Interrupted -> throw BusinessRejected(
            code = BusinessErrorCode.UNAVAILABLE,
            effect = BusinessEffect.NotApplied,
            message = "Personal agent detail observation interrupted (${outcome.reason::class.simpleName}).",
        )
    }
}

private fun mapAgentDetailPreSnapshotFailureToRejected(
    failure: AgentDetailPreSnapshotFailure,
): BusinessRejected = when (failure) {
    AgentDetailPreSnapshotFailure.TargetMissing -> BusinessRejected(
        code = BusinessErrorCode.AGENT_NOT_FOUND,
        effect = BusinessEffect.NotApplied,
        message = "Observed agent is no longer available.",
    )
    AgentDetailPreSnapshotFailure.Forbidden -> BusinessRejected(
        code = BusinessErrorCode.FORBIDDEN,
        effect = BusinessEffect.NotApplied,
        message = "Caller lacks personal detail access for the target agent.",
    )
    is AgentDetailPreSnapshotFailure.Unauthenticated -> BusinessRejected(
        code = BusinessErrorCode.UNAUTHENTICATED,
        effect = BusinessEffect.NotApplied,
        message = "Caller authentication is no longer valid.",
    )
    is AgentDetailPreSnapshotFailure.Unavailable -> BusinessRejected(
        code = BusinessErrorCode.UNAVAILABLE,
        effect = BusinessEffect.NotApplied,
        message = "Agent detail observation is temporarily unavailable (${failure.reason::class.simpleName}).",
    )
    is AgentDetailPreSnapshotFailure.ProtocolRejected -> BusinessRejected(
        code = BusinessErrorCode.UNAVAILABLE,
        effect = BusinessEffect.NotApplied,
        message = "Agent detail observation frame rejected (${failure.rejection}).",
    )
}

private fun openAgentStateObservationFlow(
    stream: AgentStateObservationStream,
    caller: UserContext,
    targetAgentId: AgentId,
    verifyCredential: suspend () -> Unit,
): Flow<AgentStateFrame> = flow {
    val outcome = stream.run(
        caller = caller,
        request = AgentStateStreamRequest.Initial(targetAgentId = targetAgentId),
        sink = AgentStateFrameSink { frame ->
            verifyCredential()
            emit(frame)
        },
    )
    handleAgentStateStreamOutcome(outcome)
}

private fun handleAgentStateStreamOutcome(outcome: AgentStateStreamOutcome) {
    when (outcome) {
        is AgentStateStreamOutcome.CompletedAfterTargetDeleted -> Unit
        is AgentStateStreamOutcome.FailedBeforeSnapshot ->
            throw mapAgentStatePreSnapshotFailureToRejected(outcome.failure)
        is AgentStateStreamOutcome.Revoked ->
            throw mapAgentStateCloseReasonToRejected(outcome.reason)
        is AgentStateStreamOutcome.Interrupted ->
            throw mapAgentStateInterruptToRejected(outcome.reason)
    }
}

private fun mapAgentStatePreSnapshotFailureToRejected(
    failure: AgentStatePreSnapshotFailure,
): BusinessRejected = when (failure) {
    is AgentStatePreSnapshotFailure.Closed ->
        mapAgentStateCloseReasonToRejected(failure.reason)

    is AgentStatePreSnapshotFailure.TargetDeletedBeforeSnapshot -> BusinessRejected(
        code = BusinessErrorCode.AGENT_NOT_FOUND,
        effect = BusinessEffect.NotApplied,
        message = "Observed agent is no longer available.",
    )

    is AgentStatePreSnapshotFailure.Unavailable -> BusinessRejected(
        code = BusinessErrorCode.UNAVAILABLE,
        effect = BusinessEffect.NotApplied,
        message = "Agent state observation is temporarily unavailable.",
    )

    is AgentStatePreSnapshotFailure.ProtocolRejected -> BusinessRejected(
        code = BusinessErrorCode.UNAVAILABLE,
        effect = BusinessEffect.NotApplied,
        message = "Agent state observation handshake rejected (${failure.reason}).",
    )
}

private fun mapAgentStateCloseReasonToRejected(
    reason: AgentStateObservationCloseReason,
): BusinessRejected = when (reason) {
    AgentStateObservationCloseReason.CallerUnboundOrDrifted,
    AgentStateObservationCloseReason.CallerInactiveOrRoleChanged,
    -> BusinessRejected(
        code = BusinessErrorCode.UNAUTHENTICATED,
        effect = BusinessEffect.NotApplied,
        message = "Caller authentication is no longer valid.",
    )

    AgentStateObservationCloseReason.ObserveDenied,
    AgentStateObservationCloseReason.ListAgentsDenied,
    -> BusinessRejected(
        code = BusinessErrorCode.FORBIDDEN,
        effect = BusinessEffect.NotApplied,
        message = "Caller lacks observation access for the target agent.",
    )

    AgentStateObservationCloseReason.OwnerOrTenantDeleting,
    AgentStateObservationCloseReason.TargetNotFoundOrUnavailable,
    -> BusinessRejected(
        code = BusinessErrorCode.AGENT_NOT_FOUND,
        effect = BusinessEffect.NotApplied,
        message = "Target agent is unavailable.",
    )

    AgentStateObservationCloseReason.DeletionProofUnavailable,
    AgentStateObservationCloseReason.ScopeDataCorrupted,
    -> BusinessRejected(
        code = BusinessErrorCode.UNAVAILABLE,
        effect = BusinessEffect.NotApplied,
        message = "Agent state observation failed integrity verification.",
    )
}

private fun mapAgentStateInterruptToRejected(
    reason: AgentStateStreamInterruptReason,
): BusinessRejected = when (reason) {
    is AgentStateStreamInterruptReason.LiveUnavailable -> BusinessRejected(
        code = BusinessErrorCode.UNAVAILABLE,
        effect = BusinessEffect.NotApplied,
        message = "Agent state observation interrupted: live state unavailable.",
    )

    is AgentStateStreamInterruptReason.UpstreamWakeChannelEnded -> BusinessRejected(
        code = BusinessErrorCode.UNAVAILABLE,
        effect = BusinessEffect.NotApplied,
        message = "Agent state observation interrupted: upstream wake channel closed (${reason.channel}).",
    )

    is AgentStateStreamInterruptReason.ProtocolRejected -> BusinessRejected(
        code = BusinessErrorCode.UNAVAILABLE,
        effect = BusinessEffect.NotApplied,
        message = "Agent state observation interrupted: frame validation rejected (${reason.reason}).",
    )
}
