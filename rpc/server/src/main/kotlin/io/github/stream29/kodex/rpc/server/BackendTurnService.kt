package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.agenteventbus.AgentControlSubmission
import io.github.stream29.kodex.agentsession.contract.SessionApplicationService
import io.github.stream29.kodex.agentsession.contract.TurnApplicationService
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests

internal class BackendTurnService(
    private val access: AgentAccess,
    private val sessions: SessionApplicationService,
    private val controls: AgentControlSubmission,
    private val invocations: AgentInvocationVerifier,
) : TurnApplicationService {
    override suspend fun enqueue(agentId: AgentId, control: TurnControl): ControlAdmission {
        access.record(agentId)
        return controls.submitControl(agentId, control)
    }

    override suspend fun stop(agentId: AgentId, expectedLeaseId: TurnLeaseId?): StopResult {
        access.record(agentId)
        return controls.stop(agentId, expectedLeaseId)
    }

    suspend fun submit(agentId: AgentId, request: TurnControlRequests.Submit): TurnControlAccepted {
        invocations.requireLive(agentId, request.expectedInvocationId)
        val events = if (request.content.isEmpty()) emptyList() else
            listOf(StableUserMessage(request.content).withVerifiedAuthor(access, invocations))
        return accept(agentId, TurnControl.Steer(request.commandId, request.targetEpoch, events), reopen = true)
    }

    suspend fun resume(agentId: AgentId, request: TurnControlRequests.AtEpoch): TurnControlAccepted =
        accept(agentId, TurnControl.Resume(request.commandId, request.targetEpoch), reopen = true)

    suspend fun compact(agentId: AgentId, request: TurnControlRequests.AtEpoch): TurnControlAccepted =
        accept(agentId, TurnControl.Compact(request.commandId, request.targetEpoch))

    suspend fun switchLlm(agentId: AgentId, request: TurnControlRequests.SwitchLlm): TurnControlAccepted =
        accept(agentId, TurnControl.ReconfigureExecution(request.commandId, request.targetEpoch, request.intent))

    suspend fun revertTo(agentId: AgentId, request: TurnControlRequests.RevertTo): TurnControlAccepted =
        accept(agentId, TurnControl.Revert(request.commandId, request.targetEpoch, request.untilExclusive))

    suspend fun clearPending(agentId: AgentId, request: TurnControlRequests.AtEpoch): TurnControlAccepted =
        accept(agentId, TurnControl.ClearPending(request.commandId, request.targetEpoch))

    private suspend fun accept(agentId: AgentId, control: TurnControl, reopen: Boolean = false): TurnControlAccepted {
        if (reopen) {
            access.record(agentId)
            require(control.commandId.isNotBlank()) { "Command ID must not be blank." }
            require(control !is TurnControl.Steer || control.events.isNotEmpty()) { "Steer must contain events." }
            sessions.reopenChildIfCompleted(agentId)
        }
        return when (if (reopen) controls.submitControl(agentId, control) else enqueue(agentId, control)) {
            ControlAdmission.Accepted -> TurnControlAccepted(control.commandId)
            ControlAdmission.PayloadConflict -> throw AgentOperationRejected(
                BusinessErrorCode.CONTROL_PAYLOAD_CONFLICT, "Command ID was already used with a different payload.",
            )
        }
    }
}
