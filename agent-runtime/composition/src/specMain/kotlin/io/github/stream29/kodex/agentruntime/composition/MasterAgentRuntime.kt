package io.github.stream29.kodex.agentruntime.composition

import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentruntime.contract.AwaitLifecycleObserver
import io.github.stream29.kodex.agentruntime.contract.EventRouter
import io.github.stream29.kodex.agentruntime.contract.TurnStreamPublisher
import io.github.stream29.kodex.agentruntime.impl.composeMasterAgentRuntime
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse

/** Creates a disposable runtime over durable storage and the host's atomic AskUser answer operation. */
public fun buildMasterAgentRuntime(
    storage: MutableKodexAgentStorage,
    answerAskUser: suspend (AskId, RequestUserInputResponse) -> AskUserEntry,
    dependencies: KodexAgentDependencies,
    eventRouter: EventRouter,
    turnStore: TurnStore = checkNotNull(dependencies.turnStore),
    recoverInterruptedTurns: Boolean = false,
    awaitLifecycleObserver: AwaitLifecycleObserver? = null,
    acpBridgeRegistry: AcpBridgeRegistry? = null,
    streamPublisher: TurnStreamPublisher? = null,
): AgentRuntime = composeMasterAgentRuntime(
    storage, answerAskUser, dependencies, eventRouter, turnStore, recoverInterruptedTurns,
    awaitLifecycleObserver, acpBridgeRegistry, streamPublisher,
)
