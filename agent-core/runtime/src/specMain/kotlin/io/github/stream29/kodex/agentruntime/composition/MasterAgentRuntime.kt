package io.github.stream29.kodex.agentruntime.composition

import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks
import io.github.stream29.kodex.agentruntime.contract.TurnNotificationCallbacks
import io.github.stream29.kodex.agentruntime.contract.TurnStreamPublisher
import io.github.stream29.kodex.agentruntime.contract.TurnStreamSink
import io.github.stream29.kodex.agentruntime.impl.composeMasterAgentRuntime
import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.TurnStore
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.TimeSource

/**
 * Per-turn tracker recording failures already logged at WARN by the runtime worker catch,
 * allowing handoff callers to avoid duplicate WARN stack traces while keeping independent
 * pre-handoff or cleanup failures diagnosed.
 */
public class TurnReportedFailures : AbstractCoroutineContextElement(Key) {
    private val reported = mutableListOf<Throwable>()

    public fun markReported(failure: Throwable) {
        synchronized(reported) { reported += failure }
    }

    public fun isReported(failure: Throwable): Boolean = synchronized(reported) {
        reported.any { logged ->
            logged === failure || (
                logged::class == failure::class &&
                    logged.message == failure.message &&
                    logged.cause === failure.cause
                )
        }
    }

    public companion object Key : CoroutineContext.Key<TurnReportedFailures>
}

/** Creates a disposable runtime over durable storage. Terminal handles and ACP bridges belong to the host. */
public fun buildMasterAgentRuntime(
    storage: MutableKodexAgentStorage,
    dependencies: KodexAgentDependencies,
    turnStore: TurnStore = checkNotNull(dependencies.turnStore),
    recoverInterruptedTurns: Boolean = false,
    acpBridgeRegistry: AcpBridgeRegistry? = null,
    streamPublisher: TurnStreamPublisher? = null,
    executionReconfigureHooks: ExecutionReconfigureHooks = ExecutionReconfigureHooks.NoOp,
    isSubagent: Boolean = false,
    streamSink: TurnStreamSink? = streamPublisher as? TurnStreamSink,
    turnNotificationCallbacks: TurnNotificationCallbacks? = streamPublisher as? TurnNotificationCallbacks,
    timeSource: TimeSource = TimeSource.Monotonic,
    responsesProvider: AgentLlmProvider? = null,
    defaultResponsesProviderId: String? = null,
): AgentRuntime = composeMasterAgentRuntime(
    storage, dependencies, turnStore, recoverInterruptedTurns,
    acpBridgeRegistry, streamPublisher, streamSink, turnNotificationCallbacks,
    executionReconfigureHooks, isSubagent, timeSource, responsesProvider, defaultResponsesProviderId,
)
