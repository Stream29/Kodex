package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.auth.AgentInvocationVerifier
import io.github.stream29.kodex.auth.AuthenticatedAgentCaller
import io.github.stream29.kodex.auth.requireLive
import io.github.stream29.kodex.auth.withVerifiedAuthor

import io.github.stream29.kodex.eventbus.contract.AgentControlSubmission
import io.github.stream29.kodex.agentsession.contract.SessionApplicationService
import io.github.stream29.kodex.agentsession.contract.TurnApplicationService
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnStopReason
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import kotlinx.coroutines.currentCoroutineContext

internal data class InteractiveTurnSubmission(
    val accepted: TurnControlAccepted,
    val firstAdmission: Boolean,
)

internal class BackendTurnService(
    private val access: AgentAccess,
    private val sessions: SessionApplicationService,
    private val controls: AgentControlSubmission,
    private val invocations: AgentInvocationVerifier,
) : TurnApplicationService {
    override suspend fun enqueue(
        agentId: AgentId,
        control: TurnControl,
        deduplicationScope: ControlDeduplicationScope,
    ): ControlAdmission {
        access.record(agentId)
        return controls.admitVerifiedControl(agentId, control, deduplicationScope)
    }

    override suspend fun stop(agentId: AgentId, expectedLeaseId: TurnLeaseId?, reason: TurnStopReason): StopResult {
        access.record(agentId)
        return controls.stop(agentId, expectedLeaseId, reason)
    }

    suspend fun throwTurn(agentId: AgentId, expectedLeaseId: TurnLeaseId, message: String): StopResult {
        val caller = currentCoroutineContext()[AuthenticatedAgentCaller]
        if (caller == null || caller.agentId != agentId) {
            throw AgentOperationRejected(BusinessErrorCode.FORBIDDEN, "Throw requires the calling Agent's own invocation.")
        }
        invocations.requireLive(caller.agentId, caller.invocationId)
        return stop(agentId, expectedLeaseId, TurnStopReason.Failed(message))
    }

    suspend fun submit(agentId: AgentId, request: TurnControlRequests.Submit): TurnControlAccepted =
        submitWithAdmission(agentId, request).accepted

    suspend fun submitWithAdmission(
        agentId: AgentId,
        request: TurnControlRequests.Submit,
    ): InteractiveTurnSubmission {
        invocations.requireLive(agentId, request.expectedInvocationId)
        val events = if (request.content.isEmpty()) emptyList() else
            listOf(StableUserMessage(request.content).withVerifiedAuthor({ access.record(it) }, invocations))
        return acceptInteractive(agentId, TurnControl.Steer(request.commandId, request.targetEpoch, events))
    }

    suspend fun resume(agentId: AgentId, request: TurnControlRequests.AtEpoch): TurnControlAccepted =
        acceptInteractive(agentId, TurnControl.Resume(request.commandId, request.targetEpoch)).accepted

    suspend fun compact(agentId: AgentId, request: TurnControlRequests.Compact): TurnControlAccepted =
        acceptNonInteractive(agentId, TurnControl.Compact(request.commandId, request.targetEpoch, request.resume))

    suspend fun switchLlm(agentId: AgentId, request: TurnControlRequests.SwitchLlm): TurnControlAccepted =
        acceptNonInteractive(agentId, TurnControl.ReconfigureExecution(request.commandId, request.targetEpoch, request.intent, request.resume))

    suspend fun revertTo(agentId: AgentId, request: TurnControlRequests.RevertTo): TurnControlAccepted =
        acceptNonInteractive(agentId, TurnControl.Revert(request.commandId, request.targetEpoch, request.untilExclusive, request.resume))

    suspend fun clearPending(agentId: AgentId, request: TurnControlRequests.ClearPending): TurnControlAccepted =
        acceptNonInteractive(agentId, TurnControl.ClearPending(
            request.commandId, request.targetEpoch, includeAwaits = request.includeAwaits, resume = request.resume,
        ))

    private suspend fun acceptInteractive(
        agentId: AgentId,
        control: TurnControl,
    ): InteractiveTurnSubmission {
        access.record(agentId)
        require(control.commandId.isNotBlank()) { "Command ID must not be blank." }
        require(control !is TurnControl.Steer || control.events.isNotEmpty()) { "Steer must contain events." }
        val result = sessions.admitInteractiveControl(agentId, control) {
            controls.admitVerifiedControl(agentId, control, ControlDeduplicationScope.Client)
        } ?: throw AgentNotFound()
        return InteractiveTurnSubmission(toAccepted(control, result.admission), result.firstAdmission)
    }

    private suspend fun acceptNonInteractive(agentId: AgentId, control: TurnControl): TurnControlAccepted {
        access.record(agentId)
        require(control.commandId.isNotBlank()) { "Command ID must not be blank." }
        return toAccepted(control, controls.admitVerifiedControl(agentId, control, ControlDeduplicationScope.Client))
    }

    private fun toAccepted(control: TurnControl, admission: ControlAdmission): TurnControlAccepted = when (admission) {
        ControlAdmission.Accepted,
        ControlAdmission.AlreadyAccepted,
        -> TurnControlAccepted(control.commandId)

        ControlAdmission.PayloadConflict -> throw AgentOperationRejected(
            BusinessErrorCode.CONTROL_PAYLOAD_CONFLICT, "Command ID was already used with a different payload.",
        )

        ControlAdmission.WindowExpired -> throw AgentOperationRejected(
            BusinessErrorCode.UNAVAILABLE, "Control admission window expired.",
        )
    }
}
