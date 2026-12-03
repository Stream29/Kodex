@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.agentcontext.prefix.impl

import io.github.stream29.kodex.agentcontext.contract.AgentContextSettings
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentcontext.contract.RemoteContextDocument
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import kotlinx.coroutines.flow.StateFlow

/**
 * Resolves application-wide and Agent-specific data into one request prefix.
 *
 * AgentState owns this helper rather than accepting an executable context
 * provider. Each [resolve] call captures one complete [contextSettings]
 * snapshot together with the supplied Agent settings; when [remoteContextProvider]
 * returns non-null remote documents for a bound execution environment, those
 * documents supply instructions and skills in place of the local filesystem.
 */
public expect class AgentContextPrefixResolver(
    contextSettings: StateFlow<AgentContextSettings>,
    remoteContextProvider: (suspend (agentId: AgentId?, cwd: String, sources: AgentContextSourceSettings) -> List<RemoteContextDocument>?)? = null,
) {
    /** Captures global state and resolves Agent-specific context for [settings]. */
    public suspend fun resolve(settings: KodexAgentSettings, agentId: AgentId?): AgentContextPrefix
}
