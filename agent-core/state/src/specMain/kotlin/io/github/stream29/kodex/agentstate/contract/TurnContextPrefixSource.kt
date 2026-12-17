package io.github.stream29.kodex.agentstate.contract

import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Lazy prefix snapshots owned by one Turn lease. Workspace and session name are inputs to the
 * resolver; runner options, request IDs and compaction windows are not.
 */
public class TurnContextPrefixSource(
    private val delegate: AgentContextPrefixSource,
) : AgentContextPrefixSource {
    private data class Source(val cwd: AgentCwd, val name: String, val includeWorkspaceDocs: Boolean)

    private val mutex = Mutex()
    private val snapshots = mutableMapOf<Source, AgentContextPrefix>()

    override suspend fun resolve(settings: KodexAgentSettings, includeWorkspaceDocs: Boolean): AgentContextPrefix =
        mutex.withLock {
            val source = Source(settings.cwd, settings.name, includeWorkspaceDocs)
            snapshots[source] ?: delegate.resolve(settings, includeWorkspaceDocs).also { snapshots[source] = it }
        }
}
