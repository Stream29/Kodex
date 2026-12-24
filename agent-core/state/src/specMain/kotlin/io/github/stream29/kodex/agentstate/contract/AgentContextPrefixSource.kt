package io.github.stream29.kodex.agentstate.contract

import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings

public fun interface AgentContextPrefixSource {
    /** Remote instructions can change without a settings or history commit. */
    public val hasRemoteWorkspace: Boolean get() = false

    public suspend fun resolve(
        settings: KodexAgentSettings,
        includeWorkspaceDocs: Boolean,
    ): AgentContextPrefix

    public suspend fun resolve(settings: KodexAgentSettings): AgentContextPrefix =
        resolve(settings, includeWorkspaceDocs = true)
}
