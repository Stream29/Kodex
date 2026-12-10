package io.github.stream29.kodex.agentruntime.contract

import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig

/** Selects a provider for an Agent, including a prospective switch target. */
public fun interface AgentLlmProviderRegistry {
    /**
     * Resolves the target without attaching a remote session or requiring the source to be online.
     * A provider can borrow live resources through the appropriate registry. Null denotes an
     * unavailable binding, not a temporarily offline source.
     */
    public suspend fun resolve(agentId: AgentId, cwd: AgentCwd, providerConfig: AgentProviderConfig): AgentLlmProvider?
}
