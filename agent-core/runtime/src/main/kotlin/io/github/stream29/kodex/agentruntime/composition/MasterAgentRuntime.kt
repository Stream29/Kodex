package io.github.stream29.kodex.agentruntime.composition

import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentruntime.contract.AgentRuntimeFactory
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentruntime.contract.TurnNotificationCallbacks
import io.github.stream29.kodex.agentruntime.contract.TurnStreamSink
import io.github.stream29.kodex.agentruntime.impl.TurnRunner
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.userContextElement
import kotlinx.coroutines.withContext
import kotlin.time.TimeSource

/**
 * Bind resources on the execution coroutine, not the request or wakeup that opened storage.
 * [activeOwner] returns null for absent agents and owners being removed; lookup failures propagate.
 */
public fun ownerBoundAgentRuntimeFactory(
    activeOwner: suspend (AgentId) -> UserContext?,
    build: suspend (
        owner: UserContext,
        storage: MutableKodexAgentStorage,
        isSubagent: Boolean,
        loadAgentPath: suspend (AgentId) -> List<AgentId>,
        readAgentState: suspend (AgentId) -> AgentState?,
        readAcpHistoryBound: suspend (AgentId, MainTrackFrontier) -> Long,
    ) -> AgentRuntime,
): AgentRuntimeFactory = AgentRuntimeFactory { storage, isSubagent, loadAgentPath, readAgentState, readAcpHistoryBound ->
    val agentId = checkNotNull(storage.agentId)
    object : AgentRuntime {
        override suspend fun drainControls(onLeaseAcquired: () -> Unit) {
            val owner = activeOwner(agentId) ?: return
            withContext(userContextElement(owner)) {
                val runtime = build(owner, storage, isSubagent, loadAgentPath, readAgentState, readAcpHistoryBound)
                // Building the effective settings and tools can suspend across a removal or role change.
                val current = activeOwner(agentId) ?: return@withContext
                if (current != owner) throw RecoverableTurnInterruptionException("Turn owner changed during admission.")
                runtime.drainControls(onLeaseAcquired)
            }
        }
    }
}

/** Creates a disposable runtime over durable storage. Terminal handles and ACP bridges belong to the host. */
public fun buildMasterAgentRuntime(
    storage: MutableKodexAgentStorage,
    dependencies: KodexAgentDependencies,
    turnStore: TurnStore = checkNotNull(dependencies.turnStore),
    recoverInterruptedTurns: Boolean = false,
    executionReconfigureHooks: ExecutionReconfigureHooks,
    isSubagent: Boolean = false,
    turnStreamSink: TurnStreamSink? = null,
    turnNotificationCallbacks: TurnNotificationCallbacks? = null,
    timeSource: TimeSource = TimeSource.Monotonic,
): AgentRuntime = TurnRunner(
    storage, dependencies, turnStore, recoverInterruptedTurns,
    turnStreamSink, turnNotificationCallbacks,
    executionReconfigureHooks, isSubagent, timeSource,
)
