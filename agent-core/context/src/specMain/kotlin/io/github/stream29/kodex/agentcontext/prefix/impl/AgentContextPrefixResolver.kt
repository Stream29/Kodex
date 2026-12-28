@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.agentcontext.prefix.impl

import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentcontext.contract.RemoteContextDocument
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings

/**
 * Resolves context sources and Agent-specific data into one request prefix.
 *
 * [contextSources] is bound when the resolver is constructed; callers must not mutate its
 * [AgentContextSourceSettings.customSources] list in place, and the bound daemon still resolves
 * all directories on each scan.
 *
 * The configured cwd is independent of scanning. A null result from [remoteContextProvider]
 * means the environment is unavailable; an empty list is a successful scan.
 * Documents preserve their structured source fields (`environmentId`, `environmentName`, and
 * post-merge global `customRootIndex`) without prefixing environment names onto logical paths.
 * [agentPathProvider] supplies the ancestors from root to parent, even when offline or
 * when managed ACP skips document and shell lookups. Thrown failures propagate.
 */
public expect class AgentContextPrefixResolver(
    contextSources: AgentContextSourceSettings,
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
