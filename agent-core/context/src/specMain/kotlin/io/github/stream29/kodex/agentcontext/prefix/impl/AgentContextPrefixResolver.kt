@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.agentcontext.prefix.impl

import io.github.stream29.kodex.agentcontext.contract.AgentContextSettings
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentcontext.contract.RemoteContextDocument
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import kotlinx.coroutines.flow.StateFlow

/**
 * Resolves application-wide and Agent-specific data into one request prefix.
 *
 * The configured cwd is independent of scanning. A null result from [remoteContextProvider]
 * means the environment is unavailable; an empty list is a successful scan.
 * [agentPathProvider] supplies the ancestors from root to parent, even when offline or
 * when managed ACP skips document and shell lookups. Thrown failures propagate.
 */
public expect class AgentContextPrefixResolver(
    contextSettings: StateFlow<AgentContextSettings>,
    cwdEnvironmentName: (environmentId: String) -> String,
    agentPathProvider: suspend (AgentId) -> List<AgentId>,
    remoteContextProvider: (suspend (agentId: AgentId, cwd: AgentCwd, sources: AgentContextSourceSettings) -> List<RemoteContextDocument>?)? = null,
    availableShellsProvider: (suspend (environmentId: String) -> List<String>)? = null,
) {
    /** Resolves cwd, session identity, agent hierarchy and optional workspace context. */
    public suspend fun resolve(
        settings: KodexAgentSettings,
        agentId: AgentId,
        includeWorkspaceDocs: Boolean = true,
        workspaceScan: (suspend (AgentContextSourceSettings) -> List<RemoteContextDocument>?)? = null,
    ): AgentContextPrefix
}

/** An explicit workspace scan rejection, distinct from loading agent history or losing the lease. */
public class ContextScanRejected(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)
