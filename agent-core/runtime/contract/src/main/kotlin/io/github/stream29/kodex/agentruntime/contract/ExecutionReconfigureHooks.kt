package io.github.stream29.kodex.agentruntime.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings

/** Host resource cleanup after commit, outside the directory guard. */
public interface ExecutionReconfigureHooks {
    public suspend fun onReconfigured(
        agentId: AgentId,
        previous: KodexAgentSettings,
        applied: KodexAgentSettings,
        continuationReused: Boolean,
    )

    public suspend fun onEnvironmentReverted(agentId: AgentId)
}
