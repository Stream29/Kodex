package io.github.stream29.kodex.agenteventbus

import io.github.stream29.kodex.agentruntime.contract.ConcurrentAgentRuntimeResumeException
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.ControlCommandStorage
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.StorageFrontier
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlQueueSnapshot
import io.github.stream29.kodex.agentturn.contract.ControlResult
import io.github.stream29.kodex.agentturn.contract.StopInputPolicy
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.withQueueObservation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlin.uuid.Uuid

/**
 * Backend ingress for durable controls. Distributed admission never opens a runtime;
 * only the queue worker owns execution. Local hosts use the same queue and receipts.
 */
public class AgentControlSubmission(
    private val repository: KodexSessionRepository,
    private val distributedStore: TurnStore? = null,
    private val readStorage: (suspend (AgentId) -> KodexAgentStorage?)? = null,
    private val readTargetEpoch: (suspend (AgentId) -> Long?)? = null,
    private val checkAdmission: () -> Unit = {},
) {
    private val store: TurnStore = distributedStore ?: repository.turnStore
    private val localWorkers = mutableSetOf<AgentId>()
    private val workersMutex = Mutex()

    /** Host callback installed before local worker execution; distributed workers install it explicitly. */
    public var configureLocalRuntime: (KodexAgentSession) -> Unit = {}

    /** Host observation wraps only actual queue admission, not the durable receipt lookup or wait. */
    public var observeEnqueue: ControlEnqueueObserver? = null

    public suspend fun storage(agentId: AgentId): KodexAgentStorage? =
        readStorage?.invoke(agentId)
            ?: repository.openSessions.value[agentId]?.storage
            ?: if (distributedStore == null) repository.openAgent(agentId)?.storage else null

    public suspend fun frontier(agentId: AgentId): StorageFrontier? =
        storage(agentId)?.currentFrontier()

    public suspend fun targetEpoch(agentId: AgentId): Long? =
        readTargetEpoch?.invoke(agentId) ?: frontier(agentId)?.epoch

    @OptIn(kotlin.uuid.ExperimentalUuidApi::class)
    internal suspend fun submitSteer(agentId: AgentId, event: AgentCommit.Steerable) {
        if (!canSubmitSteer(agentId, event)) return
        val command = TurnControl.Steer(
            commandId = Uuid.generateV7().toString(),
            targetEpoch = targetEpoch(agentId),
            events = listOf(event),
        )
        checkAdmission()
        // The frontier read can suspend while a child completes or the target is deleted.
        if (!canSubmitSteer(agentId, event)) return
        val admitted = admitControl(agentId, command)
        check(admitted != ControlAdmission.PayloadConflict) { "Control command ID collision." }
    }

    private suspend fun canSubmitSteer(agentId: AgentId, event: AgentCommit.Steerable): Boolean {
        val record = requireNotNull(repository.getAgentRecord(agentId)) { "Agent $agentId does not exist." }
        return event is StableUserMessage || record.parentAgentId == null || !record.completed
    }

    /**
     * Check the durable receipt before and after queue admission. A racing worker may
     * have settled and removed the original entry while the submitter was in flight.
     */
    public suspend fun submitControl(agentId: AgentId, command: TurnControl): ControlAdmission {
        checkAdmission()
        requireNotNull(repository.getAgentRecord(agentId)) { "Agent $agentId does not exist." }
        return admitControl(agentId, command)
    }

    private suspend fun admitControl(agentId: AgentId, command: TurnControl): ControlAdmission {
        val commandStorage = storage(agentId) as? ControlCommandStorage
        commandStorage?.getControlAdmission(command)?.let { return it }
        currentCoroutineContext().ensureActive()
        // Admission callers cannot supply internal propagation metadata (even with telemetry off).
        val clean = if (command.traceparent == null && command.enqueuedAtEpochMs == null) command
        else command.withQueueObservation(null, null)
        val enqueue: suspend (TurnControl) -> ControlAdmission = { queued ->
            if (distributedStore == null) withContext(NonCancellable) {
                store.submitControl(agentId, queued).also {
                    if (it == ControlAdmission.Accepted) wakeLocal(agentId)
                }
            } else store.submitControl(agentId, queued)
        }
        val admission = observeEnqueue?.enqueue(clean, enqueue) ?: enqueue(clean)
        val settled = commandStorage?.getControlAdmission(command)
        return settled ?: admission
    }

    public suspend fun getControlResult(agentId: AgentId, commandId: String): ControlResult? =
        (storage(agentId) as? ControlCommandStorage)?.getControlResult(commandId)

    public fun observeControls(agentId: AgentId): Flow<ControlQueueSnapshot> = flow {
        checkAdmission()
        requireNotNull(repository.getAgentRecord(agentId)) { "Agent $agentId does not exist." }
        emitAll(store.observeControls(agentId))
    }

    /** Waiters own no execution job: RPC cancellation does not cancel an accepted command. */
    public suspend fun awaitResult(agentId: AgentId, command: TurnControl): ControlResult {
        val commandStorage = storage(agentId) as? ControlCommandStorage
            ?: error("Agent $agentId has no durable control storage.")
        while (true) {
            checkAdmission()
            when (val admission = commandStorage.getControlAdmission(command)) {
                is ControlAdmission.AlreadySettled -> return admission.result
                ControlAdmission.PayloadConflict -> error("Control command identity conflict.")
                else -> Unit
            }
            checkNotNull(repository.getAgentRecord(agentId)) { "Agent $agentId no longer exists." }
            delay(50)
        }
    }

    public suspend fun stop(agentId: AgentId): StopResult {
        checkAdmission()
        requireNotNull(repository.getAgentRecord(agentId)) { "Agent $agentId does not exist." }
        return stop(agentId, store.getTurnState(agentId)?.leaseId)
    }

    public suspend fun stop(agentId: AgentId, expectedLeaseId: TurnLeaseId?): StopResult {
        checkAdmission()
        requireNotNull(repository.getAgentRecord(agentId)) { "Agent $agentId does not exist." }
        return store.stop(agentId, expectedLeaseId, StopInputPolicy.Preserve)
    }

    private suspend fun wakeLocal(agentId: AgentId) {
        workersMutex.withLock {
            if (!localWorkers.add(agentId)) return
            repository.launch {
                try {
                    while (store.hasPendingControls(agentId)) {
                        val session = repository.openAgent(agentId) ?: break
                        configureLocalRuntime(session)
                        session.runtime.runningTurn.first { it == null }
                        supervisorScope {
                            val turn = async { session.runtime.drainControls() }
                            try {
                                turn.await()
                            } catch (cancelled: CancellationException) {
                                // A Stop cancels this child turn, never the queue worker.
                                if (!currentCoroutineContext().isActive) throw cancelled
                            } catch (_: ConcurrentAgentRuntimeResumeException) {
                                // A competing operation owns the lease; retry after release.
                            }
                        }
                        if (store.hasPendingControls(agentId)) delay(50)
                    }
                } finally {
                    withContext(NonCancellable) { workersMutex.withLock { localWorkers.remove(agentId) } }
                    // Close the race with an enqueue after the final empty-queue read.
                    if (currentCoroutineContext().isActive &&
                        store.hasPendingControls(agentId) && repository.getAgentRecord(agentId) != null
                    ) {
                        wakeLocal(agentId)
                    }
                }
            }
        }
    }
}

public fun interface ControlEnqueueObserver {
    public suspend fun enqueue(
        command: TurnControl,
        write: suspend (TurnControl) -> ControlAdmission,
    ): ControlAdmission
}
