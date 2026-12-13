package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.agenteventbus.AgentControlSubmission
import io.github.stream29.kodex.agentsession.contract.SessionApplicationService
import io.github.stream29.kodex.agentsession.contract.TurnApplicationService
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.withQueueObservation
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound

internal class BackendTurnService(
    private val access: AgentAccess,
    private val sessions: SessionApplicationService,
    private val turnStore: TurnStore,
    private val controls: AgentControlSubmission,
    private val invocations: AgentInvocationVerifier,
) : TurnApplicationService {
    override suspend fun enqueue(
        agentId: AgentId,
        control: TurnControl,
        deduplicationScope: ControlDeduplicationScope,
    ): ControlAdmission {
        access.record(agentId)
        return admitTurnStoreOnly(agentId, control, deduplicationScope)
    }

    override suspend fun stop(agentId: AgentId, expectedLeaseId: TurnLeaseId?): StopResult {
        access.record(agentId)
        return controls.stop(agentId, expectedLeaseId)
    }

    suspend fun submit(agentId: AgentId, request: TurnControlRequests.Submit): TurnControlAccepted =
        submitWithAdmission(agentId, request).first

    suspend fun submitWithAdmission(
        agentId: AgentId,
        request: TurnControlRequests.Submit,
    ): Pair<TurnControlAccepted, ControlAdmission> {
        invocations.requireLive(agentId, request.expectedInvocationId)
        val events = if (request.content.isEmpty()) emptyList() else
            listOf(StableUserMessage(request.content).withVerifiedAuthor(access, invocations))
        return acceptInteractive(agentId, TurnControl.Steer(request.commandId, request.targetEpoch, events))
    }

    suspend fun resume(agentId: AgentId, request: TurnControlRequests.AtEpoch): TurnControlAccepted =
        acceptInteractive(agentId, TurnControl.Resume(request.commandId, request.targetEpoch)).first

    suspend fun compact(agentId: AgentId, request: TurnControlRequests.AtEpoch): TurnControlAccepted =
        acceptNonInteractive(agentId, TurnControl.Compact(request.commandId, request.targetEpoch))

    suspend fun switchLlm(agentId: AgentId, request: TurnControlRequests.SwitchLlm): TurnControlAccepted =
        acceptNonInteractive(agentId, TurnControl.ReconfigureExecution(request.commandId, request.targetEpoch, request.intent))

    suspend fun revertTo(agentId: AgentId, request: TurnControlRequests.RevertTo): TurnControlAccepted =
        acceptNonInteractive(agentId, TurnControl.Revert(request.commandId, request.targetEpoch, request.untilExclusive))

    suspend fun clearPending(agentId: AgentId, request: TurnControlRequests.AtEpoch): TurnControlAccepted =
        acceptNonInteractive(agentId, TurnControl.ClearPending(request.commandId, request.targetEpoch))

    private suspend fun acceptInteractive(
        agentId: AgentId,
        control: TurnControl,
    ): Pair<TurnControlAccepted, ControlAdmission> {
        access.record(agentId)
        require(control.commandId.isNotBlank()) { "Command ID must not be blank." }
        require(control !is TurnControl.Steer || control.events.isNotEmpty()) { "Steer must contain events." }
        val result = sessions.admitInteractiveControl(agentId) {
            admitTurnStoreOnly(agentId, control, ControlDeduplicationScope.Client)
        } ?: throw AgentNotFound()
        return toAccepted(control, result.admission) to result.admission
    }

    private suspend fun acceptNonInteractive(agentId: AgentId, control: TurnControl): TurnControlAccepted {
        access.record(agentId)
        require(control.commandId.isNotBlank()) { "Command ID must not be blank." }
        return toAccepted(control, admitTurnStoreOnly(agentId, control, ControlDeduplicationScope.Client))
    }

    private suspend fun admitTurnStoreOnly(
        agentId: AgentId,
        control: TurnControl,
        deduplicationScope: ControlDeduplicationScope,
    ): ControlAdmission {
        // Caller-supplied propagation metadata is never trusted.
        val clean = control.withQueueObservation(null, null)
        val write: suspend (TurnControl) -> ControlAdmission = {
            turnStore.enqueueControl(agentId, it, deduplicationScope)
        }
        return controls.observeEnqueue?.enqueue(clean, write) ?: write(clean)
    }

    private fun toAccepted(control: TurnControl, admission: ControlAdmission): TurnControlAccepted = when (admission) {
        ControlAdmission.Accepted,
        ControlAdmission.AlreadyAccepted,
        -> TurnControlAccepted(control.commandId)

        ControlAdmission.PayloadConflict -> throw AgentOperationRejected(
            BusinessErrorCode.CONTROL_PAYLOAD_CONFLICT, "Command ID was already used with a different payload.",
        )
    }
}
