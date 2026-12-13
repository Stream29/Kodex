package io.github.stream29.kodex.agenteventbus

import io.github.stream29.kodex.agentsession.contract.AgentReadService
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.withQueueObservation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlin.uuid.Uuid

/** Queue ingress only. The worker owns execution and publishes failures to the live error stream. */
public class AgentControlSubmission(
    private val agents: AgentReadService,
    private val store: TurnStore,
    private val checkAdmission: () -> Unit = {},
) {
    /** Wraps queue admission, for example to attach server-generated trace context. */
    public var observeEnqueue: ControlEnqueueObserver? = null

    public suspend fun targetEpoch(agentId: AgentId): RevertClock? =
        agents.getAgentStorage(agentId)?.currentHead()?.revertClock

    @OptIn(kotlin.uuid.ExperimentalUuidApi::class)
    internal suspend fun submitSteer(agentId: AgentId, event: AgentCommit.Steerable) {
        checkAdmission()
        if (!canSubmitSteer(agentId, event)) return
        val epoch = targetEpoch(agentId)
        // The frontier read can suspend while the child completes or the target is deleted.
        checkAdmission()
        if (!canSubmitSteer(agentId, event)) return

        val command = TurnControl.Steer(Uuid.generateV7().toString(), epoch, listOf(event))
        val scope = if (event is StableUserMessage) {
            ControlDeduplicationScope.Client
        } else {
            ControlDeduplicationScope.System
        }
        check(admitControl(agentId, command, scope).isAccepted) { "Control command ID collision." }
    }

    private suspend fun canSubmitSteer(agentId: AgentId, event: AgentCommit.Steerable): Boolean {
        val record = requireNotNull(agents.getAgentRecord(agentId)) { "Agent $agentId does not exist." }
        return record.canReceiveSteer(event)
    }

    private fun StoredAgent.canReceiveSteer(event: AgentCommit.Steerable): Boolean =
        event is StableUserMessage || event is StableScheduleEvent || completionStatus == null

    /**
     * Delivers a terminal outbox event. Returns `null` when the owner is gone or a completed subagent.
     * Retry with the same [commandId] and [event]; the mailbox deduplicates within its admission window.
     * Terminal notices are not epoch-fenced, so a revert cannot change the retry's payload.
     */
    public suspend fun submitTerminalExited(
        agentId: AgentId,
        commandId: String,
        event: StableTerminalExitedEvent,
    ): ControlAdmission? {
        checkAdmission()
        val record = agents.getAgentRecord(agentId) ?: return null
        if (!record.canReceiveSteer(event)) return null
        return admitControl(
            agentId,
            TurnControl.Steer(commandId, targetEpoch = null, events = listOf(event)),
            ControlDeduplicationScope.System,
        )
    }

    /** Returns admission for [command]'s ID, not a settlement or proof of execution. */
    public suspend fun submitControl(
        agentId: AgentId,
        command: TurnControl,
        deduplicationScope: ControlDeduplicationScope = ControlDeduplicationScope.Client,
    ): ControlAdmission {
        checkAgent(agentId)
        return admitControl(agentId, command, deduplicationScope)
    }

    private suspend fun admitControl(
        agentId: AgentId,
        command: TurnControl,
        deduplicationScope: ControlDeduplicationScope,
    ): ControlAdmission {
        // Caller-supplied propagation metadata is never trusted.
        val clean = command.withQueueObservation(null, null)
        val enqueue: suspend (TurnControl) -> ControlAdmission = {
            store.enqueueControl(agentId, it, deduplicationScope)
        }
        return observeEnqueue?.enqueue(clean, enqueue) ?: enqueue(clean)
    }

    public fun observeControls(agentId: AgentId): Flow<ControlsSnapshot> = flow {
        checkAgent(agentId)
        emitAll(store.subscribeControls(agentId))
    }

    /** No replay. Subscribe before submitting the corresponding control. */
    public fun observeTurnErrors(agentId: AgentId): Flow<TurnError> = flow {
        checkAgent(agentId)
        emitAll(store.subscribeTurnErrors(agentId))
    }

    public suspend fun stop(agentId: AgentId): StopResult {
        checkAgent(agentId)
        val leaseId = (store.getTurnState(agentId) as? TurnState.Active)?.leaseId
        return store.signalCancel(agentId, leaseId)
    }

    public suspend fun stop(agentId: AgentId, expectedLeaseId: TurnLeaseId?): StopResult {
        checkAgent(agentId)
        return store.signalCancel(agentId, expectedLeaseId)
    }

    private suspend fun checkAgent(agentId: AgentId) {
        checkAdmission()
        requireNotNull(agents.getAgentRecord(agentId)) { "Agent $agentId does not exist." }
    }
}

public fun interface ControlEnqueueObserver {
    public suspend fun enqueue(
        command: TurnControl,
        write: suspend (TurnControl) -> ControlAdmission,
    ): ControlAdmission
}
