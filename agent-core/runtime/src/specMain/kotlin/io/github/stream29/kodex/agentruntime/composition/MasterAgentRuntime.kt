package io.github.stream29.kodex.agentruntime.composition

import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks
import io.github.stream29.kodex.agentruntime.contract.TurnNotificationCallbacks
import io.github.stream29.kodex.agentruntime.contract.TurnStreamPublisher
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
    streamPublisher: TurnStreamPublisher? = null,
    executionReconfigureHooks: ExecutionReconfigureHooks,
    isSubagent: Boolean = false,
    streamSink: TurnStreamSink? = streamPublisher as? TurnStreamSink,
    turnNotificationCallbacks: TurnNotificationCallbacks? = streamPublisher as? TurnNotificationCallbacks,
    timeSource: TimeSource = TimeSource.Monotonic,
): AgentRuntime = TurnRunner(
    storage, dependencies, turnStore, recoverInterruptedTurns,
    streamPublisher, streamSink, turnNotificationCallbacks,
    executionReconfigureHooks, isSubagent, timeSource,
)
