@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.agentcontext.prefix.impl

import io.github.stream29.kodex.agentcontext.contract.AgentContextSettings
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentcontext.contract.RemoteContextScan
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import kotlinx.coroutines.flow.StateFlow

/**
 * Resolves application-wide and Agent-specific data into one request prefix.
 *
 * Each [resolve] call captures one [contextSettings] snapshot. Instructions and
 * skills come only from [remoteContextProvider]; without a provider the prefix
 * contains no external documents. A configured provider's failure propagates.
 */
public expect class AgentContextPrefixResolver(
    contextSettings: StateFlow<AgentContextSettings>,
    remoteContextProvider: (suspend (agentId: AgentId?, cwd: String, sources: AgentContextSourceSettings) -> RemoteContextScan?)? = null,
    agentPathProvider: (suspend (AgentId) -> List<Int>)? = null,
) {
    /** Resolves context from cwd, name, and question policy. Provider and cache-routing state are not part of the prefix. */
    public suspend fun resolve(settings: KodexAgentSettings, agentId: AgentId?): AgentContextPrefix
}
