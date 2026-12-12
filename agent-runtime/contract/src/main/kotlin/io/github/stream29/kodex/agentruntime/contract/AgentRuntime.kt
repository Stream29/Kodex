package io.github.stream29.kodex.agentruntime.contract

import io.github.stream29.kodex.agentstate.contract.KodexAgentState
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchLlmResult
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalClient

/** Execution for one Agent. Distributed observation and admission are owned by TurnStore. */
public interface AgentRuntime : KodexAgentState {
    public val agentId: AgentId
    public val llmProviders: AgentLlmProviderRegistry

    /** Ephemeral identity of this execution owner for its launched tools. */
    public val invocationId: String

    /** Terminal client borrowed from the host; runtime exit does not retire its terminal handles. */
    public val spawnTerminalClient: SpawnTerminalClient

    /** Resolves and validates a direct switch at the caller's already owned safe point. */
    public suspend fun switchLlm(request: SwitchLlmRequest): SwitchLlmResult {
        val target = llmProviders.resolve(agentId, request.cwd, request.providerConfig)
            ?: return SwitchLlmResult.Rejected(SwitchLlmRejection.TargetUnavailable)
        return switchLlm(request, target.switchCodec)
    }

    public suspend fun drainControls(): Unit = drainControls {}

    /**
     * Acquires the execution lease and establishes the durable Turn fence before draining work.
     * Calls [onLeaseAcquired] only when this invocation owns the work and can take over wakeup
     * consumption. A wakeup is not itself an implicit Resume.
     */
    public suspend fun drainControls(onLeaseAcquired: () -> Unit)
}
