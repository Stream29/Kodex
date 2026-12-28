package io.github.stream29.kodex.agentstate.contract

import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Separates built-in workspace, ACP remote custom-root, and document-free prefix snapshots. */
public enum class ContextPrefixPurpose {
    BuiltIn,
    AcpRemote,
    NoDocs,
}

/**
 * Lazy prefix snapshots owned by one Turn lease. Purpose, workspace, session name, and context
 * source snapshot are inputs to the cache; runner options, request IDs and compaction windows are not.
 */
public class TurnContextPrefixSource(
    private val delegate: AgentContextPrefixSource,
) : AgentContextPrefixSource {
    private data class Source(
        val purpose: ContextPrefixPurpose,
        val cwd: AgentCwd,
        val name: String,
        val sourceKey: Any?,
    )

    private class Snapshot<T>(
        val value: T,
        val mount: Any? = null,
        val generations: Map<String, Long>? = null,
        val displayNames: Map<String, String?>? = null,
    )

    /** A null [generations] means this projection is usable only by the request that obtained it. */
    public class WorkspaceProjection(
        public val prefix: AgentContextPrefix,
        public val generations: Map<String, Long>?,
        public val displayNames: Map<String, String?>? = null,
    )

    /** A null [generations] means this snapshot is usable only by the request that obtained it. */
    public class AcpRemoteProjection(
        public val snapshot: AcpRemoteSnapshot,
        public val generations: Map<String, Long>?,
        public val displayNames: Map<String, String?>? = null,
    )

    override val hasRemoteWorkspace: Boolean get() = delegate.hasRemoteWorkspace
    private val mutex = Mutex()
    private val prefixSnapshots = mutableMapOf<Source, Snapshot<AgentContextPrefix>>()
    private val acpRemoteSnapshots = mutableMapOf<Source, Snapshot<AcpRemoteSnapshot>>()

    override suspend fun resolve(settings: KodexAgentSettings, includeWorkspaceDocs: Boolean): AgentContextPrefix {
        val purpose = if (includeWorkspaceDocs) ContextPrefixPurpose.BuiltIn else ContextPrefixPurpose.NoDocs
        val source = Source(purpose, settings.cwd, settings.name, sourceKey = null)
        mutex.withLock { prefixSnapshots[source]?.let { return it.value } }
        val loaded = delegate.resolve(settings, includeWorkspaceDocs)
        return mutex.withLock { prefixSnapshots.getOrPut(source) { Snapshot(loaded) }.value }
    }

    override suspend fun resolveAcpRemote(settings: KodexAgentSettings): AcpRemoteSnapshot {
        val source = Source(ContextPrefixPurpose.AcpRemote, settings.cwd, settings.name, sourceKey = null)
        mutex.withLock { acpRemoteSnapshots[source]?.let { return it.value } }
        val loaded = delegate.resolveAcpRemote(settings)
        return mutex.withLock { acpRemoteSnapshots.getOrPut(source) { Snapshot(loaded) }.value }
    }

    /** Check the current mount and every participating owner even on hits. Never hold the cache lock during I/O. */
    public suspend fun resolveWorkspace(
        settings: KodexAgentSettings,
        mount: Any?,
        generations: Map<String, Long>?,
        sourceKey: Any? = null,
        displayNames: Map<String, String?>? = null,
        load: suspend () -> WorkspaceProjection,
    ): AgentContextPrefix {
        val key = Source(ContextPrefixPurpose.BuiltIn, settings.cwd, settings.name, sourceKey)
        mutex.withLock {
            val cached = prefixSnapshots[key]
            if (cached != null && matchesEvidence(cached, mount, generations, displayNames)) {
                return cached.value
            }
            prefixSnapshots.remove(key)
        }
        val result = load()
        if (mount != null && result.generations != null) {
            mutex.withLock {
                prefixSnapshots[key] = Snapshot(result.prefix, mount, result.generations, result.displayNames)
            }
        }
        return result.prefix
    }

    /** Check the current mount and every participating remote owner even on hits. Never hold the cache lock during I/O. */
    public suspend fun resolveAcpRemoteWorkspace(
        settings: KodexAgentSettings,
        mount: Any?,
        generations: Map<String, Long>?,
        sourceKey: Any? = null,
        displayNames: Map<String, String?>? = null,
        load: suspend () -> AcpRemoteProjection,
    ): AcpRemoteSnapshot {
        val key = Source(ContextPrefixPurpose.AcpRemote, settings.cwd, settings.name, sourceKey)
        mutex.withLock {
            val cached = acpRemoteSnapshots[key]
            if (cached != null && matchesEvidence(cached, mount, generations, displayNames)) {
                return cached.value
            }
            acpRemoteSnapshots.remove(key)
        }
        val result = load()
        if (mount != null && result.generations != null) {
            mutex.withLock {
                acpRemoteSnapshots[key] = Snapshot(result.snapshot, mount, result.generations, result.displayNames)
            }
        }
        return result.snapshot
    }

    private fun <T> matchesEvidence(
        cached: Snapshot<T>,
        mount: Any?,
        generations: Map<String, Long>?,
        displayNames: Map<String, String?>?,
    ): Boolean = mount != null &&
        generations != null &&
        cached.mount === mount &&
        cached.generations == generations &&
        cached.displayNames == displayNames
}
