package io.github.stream29.kodex.agentruntime.composition

import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks
import io.github.stream29.kodex.agentruntime.contract.TurnNotificationCallbacks
import io.github.stream29.kodex.agentruntime.contract.TurnStreamSink
import io.github.stream29.kodex.agentruntime.impl.TurnRunner
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.TurnStore
import kotlin.time.TimeSource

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
