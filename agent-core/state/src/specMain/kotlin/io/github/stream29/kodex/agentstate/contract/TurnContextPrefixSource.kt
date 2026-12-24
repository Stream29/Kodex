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

    private class Snapshot(val prefix: AgentContextPrefix, val mount: Any? = null, val generation: Long? = null)

    /** A null generation means this projection is usable only by the request that obtained it. */
    public class WorkspaceProjection(public val prefix: AgentContextPrefix, public val generation: Long?)

    override val hasRemoteWorkspace: Boolean get() = delegate.hasRemoteWorkspace
    private val mutex = Mutex()
    private val snapshots = mutableMapOf<Source, Snapshot>()

    override suspend fun resolve(settings: KodexAgentSettings, includeWorkspaceDocs: Boolean): AgentContextPrefix {
        val source = Source(settings.cwd, settings.name, includeWorkspaceDocs)
        mutex.withLock { snapshots[source]?.let { return it.prefix } }
        val loaded = delegate.resolve(settings, includeWorkspaceDocs)
        return mutex.withLock { snapshots.getOrPut(source) { Snapshot(loaded) }.prefix }
    }

    /** Check the current owner even on hits. Never hold the cache lock while waiting for a connection. */
    public suspend fun resolveWorkspace(
        settings: KodexAgentSettings,
        mount: Any?,
        generation: Long?,
        load: suspend () -> WorkspaceProjection,
    ): AgentContextPrefix {
        val key = Source(settings.cwd, settings.name, true)
        mutex.withLock {
            val cached = snapshots[key]
            if (mount != null && generation != null && cached != null &&
                cached.mount === mount && cached.generation == generation
            ) return cached.prefix
            snapshots.remove(key)
        }
        val result = load()
        if (mount != null && result.generation != null) {
            mutex.withLock { snapshots[key] = Snapshot(result.prefix, mount, result.generation) }
        }
        return result.prefix
    }
}
