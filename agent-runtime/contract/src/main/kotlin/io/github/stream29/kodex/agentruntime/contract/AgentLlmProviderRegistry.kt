package io.github.stream29.kodex.agentruntime.contract

import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig

/** Selects a provider for one resident runtime, including a prospective switch target. */
public fun interface AgentLlmProviderRegistry {
    /**
     * Resolves the target without attaching a remote session or requiring the source to be online.
     * The runtime owns provider lifetimes. Resolving the same binding (for ACP: client, environment
     * and cwd) reuses its resident instance; per-request settings such as ACP option overrides are
     * not a new binding. Null denotes an unavailable provider, not a temporarily offline source.
     */
    public suspend fun resolve(cwd: AgentCwd, providerConfig: AgentProviderConfig): AgentLlmProvider?

    public companion object {
        /** Transitional default for runtimes not yet using provider dispatch. */
        public val Empty: AgentLlmProviderRegistry = AgentLlmProviderRegistry { _, _ -> null }
    }
}
