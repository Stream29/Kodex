@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.agentcontext.prefix.impl

import io.github.stream29.kodex.agentcontext.contract.AgentContextSettings
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentcontext.contract.RemoteContextScan
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import kotlinx.coroutines.flow.StateFlow

/**
 * Resolves application-wide and Agent-specific data into one request prefix.
 *
 * Each [resolve] call captures one [contextSettings] snapshot. Instructions and
 * skills come only from [remoteContextProvider] when `includeWorkspaceDocs` is `true`;
 * without a provider or when `includeWorkspaceDocs` is `false`, the prefix contains
 * no external documents. A configured provider's failure propagates.
 */
public expect class AgentContextPrefixResolver(
    contextSettings: StateFlow<AgentContextSettings>,
    remoteContextProvider: (suspend (agentId: AgentId?, cwd: AgentCwd, sources: AgentContextSourceSettings) -> RemoteContextScan?)? = null,
    agentPathProvider: (suspend (AgentId) -> List<Int>)? = null,
    availableShellsProvider: (suspend (environmentId: String) -> List<String>)? = null,
) {
    /** Resolves context from cwd, name, question policy, and optional workspace/shell providers. */
    public suspend fun resolve(
        settings: KodexAgentSettings,
        agentId: AgentId?,
        includeWorkspaceDocs: Boolean = true,
    ): AgentContextPrefix
}

/** An explicit workspace scan rejection, distinct from loading agent history or losing the lease. */
public class ContextScanRejected(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)
