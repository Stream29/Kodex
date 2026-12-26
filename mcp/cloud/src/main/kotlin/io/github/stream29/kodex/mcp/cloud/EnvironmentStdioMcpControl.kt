package io.github.stream29.kodex.mcp.cloud

import io.github.stream29.kodex.env.protocol.StdioMcpDispatchAdmission
import io.github.stream29.kodex.env.protocol.RemoteCallState

import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.RemoteStdioMcpState
import io.github.stream29.kodex.env.protocol.StdioMcpSpec
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.mcp.contract.McpClientFailureReason
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.contract.McpSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable

internal data class StdioMcpTarget(public val environmentId: String, public val spec: StdioMcpSpec) {
    public val commandHash: String by lazy {
        java.security.MessageDigest.getInstance("SHA-256").digest(spec.command.encodeToByteArray()).toHexString()
    }
    public val id: EnvironmentId? = runCatching { EnvironmentId(environmentId) }.getOrNull()
}

internal fun McpServerConfiguration?.enabledStdioTarget(): StdioMcpTarget? =
    (this as? McpServerConfiguration.Stdio)?.takeIf { it.enabled }?.let {
        StdioMcpTarget(it.environmentId, StdioMcpSpec(it.command))
    }

internal val StdioEnvironmentOffline: McpClientState.Failed = McpClientState.Failed(McpClientFailureReason.EnvironmentOffline)

/** Identity (not just a number) pins a published tool handle to its original catalog. */
internal class StdioMcpCatalog(
    public val generation: ConnectionGeneration,
    public val remoteGeneration: Long,
    public val tools: List<McpCatalogTool>,
)

internal data class StdioMcpRuntime(
    public val target: StdioMcpTarget,
    public val state: McpClientState,
    public val catalog: StdioMcpCatalog?,
    public val admission: StdioMcpDispatchAdmission?,
)

public fun interface RemoteStdioMcpTransport {
    public suspend fun dispatch(
        environmentId: EnvironmentId, operation: EnvironmentOperation, admission: StdioMcpDispatchAdmission,
    ): RemoteCallState
}

/** Session callbacks and dispatch admission run under the channel's state lock. */
public class EnvironmentStdioMcpControl(
    private val stateLock: Any,
    internal val transport: RemoteStdioMcpTransport,
    private val directory: StdioMcpDirectory,
) {
    private class Session(
        val environmentId: EnvironmentId,
        val generation: ConnectionGeneration,
        val enqueue: (EnvironmentControlFrame.McpStdioConfigSync) -> Boolean,
    ) {
        var stdioSync: EnvironmentControlFrame.McpStdioConfigSync? = null
        var stdioStates: Map<String, RemoteStdioMcpState> = emptyMap()
    }

    private val liveSessions = mutableMapOf<EnvironmentId, Session>()
    private val local = MutableStateFlow<Map<EnvironmentId, StdioMcpSnapshot>>(emptyMap())
    private val wanted = MutableStateFlow<List<EnvironmentId>>(emptyList())
    private var shared = emptyMap<EnvironmentId, StdioMcpSnapshot>()

    internal suspend fun runDirectory(): Nothing = directory.run(local, wanted) { ids, snapshots ->
        synchronized(stateLock) {
            if (ids == wanted.value) {
                shared = snapshots
                publishRuntimesLocked()
            }
        }
    }

    // Only an explicit detach clears the projection without reconciling daemon configuration.
    private var targets: Map<String, StdioMcpTarget>? = emptyMap()
    private var settings: StateFlow<McpSettings>? = null
    private val mutableRuntimes = MutableStateFlow<Map<String, StdioMcpRuntime>>(emptyMap())
    internal val runtimes: StateFlow<Map<String, StdioMcpRuntime>> = mutableRuntimes.asStateFlow()

    internal fun bindTargets(source: StateFlow<McpSettings>?): Unit = synchronized(stateLock) {
        settings = source
        if (source == null) {
            targets = null
            publishLocked()
        } else {
            updateTargetsLocked(source.value.enabledStdioTargets())
        }
    }

    internal fun refreshTargets() {
        synchronized(stateLock) { settings?.let { updateTargetsLocked(it.value.enabledStdioTargets()) } }
    }

    private fun updateTargetsLocked(next: Map<String, StdioMcpTarget>) {
        if (targets == next) return
        targets = next
        val byEnvironment = next.entries.groupBy({ it.value.environmentId }, { it.key to it.value.spec })
        liveSessions.values.forEach { live ->
            syncLocked(live, byEnvironment[live.environmentId.value].orEmpty().toMap())
        }
        publishLocked()
    }

    // The session has just been published under stateLock, after its Welcome was sent.
    public fun connectedLocked(
        id: EnvironmentId, generation: ConnectionGeneration, enqueue: (EnvironmentControlFrame.McpStdioConfigSync) -> Boolean,
    ) {
        val live = Session(id, generation, enqueue)
        liveSessions[id] = live
        // Sample the durable settings projection directly; the async settings collector
        // need not have observed the last commit for this handshake to send the right specs.
        settings?.let { updateTargetsLocked(it.value.enabledStdioTargets()) }
        val targets = targets ?: return
        val specs = targets.filterValues { it.environmentId == live.environmentId.value }.mapValues { it.value.spec }
        syncLocked(live, specs)
        publishLocked()
    }

    public fun disconnectedLocked(id: EnvironmentId) {
        liveSessions.remove(id)
        publishLocked()
    }

    public fun accept(id: EnvironmentId, frame: EnvironmentControlFrame.McpStdioStatePush): Unit = synchronized(stateLock) {
        val live = liveSessions[id] ?: return@synchronized
        if (
            frame.generation != live.generation || frame.revision != live.stdioSync?.revision
        ) return@synchronized
        // A push is a complete snapshot of the enabled servers sent for this environment.
        live.stdioStates = frame.servers.filterKeys { it in checkNotNull(live.stdioSync).servers }
        publishLocked()
    }

    public fun admitsLocked(
        id: EnvironmentId,
        admission: StdioMcpDispatchAdmission,
        operation: EnvironmentOperation,
    ): Boolean {
        val live = liveSessions[id] ?: return false
        val name = when (operation) {
            is EnvironmentOperation.McpCallTool -> operation.serverName
            is EnvironmentOperation.McpReconnect -> operation.serverName
            else -> return false
        }
        val target = targets?.get(name) ?: return false
        val remote = live.stdioStates[name] ?: return false
        return target == settings?.value?.mcpServers?.get(name).enabledStdioTarget() && live.environmentId == target.id &&
            live.stdioSync?.servers?.get(name) == target.spec &&
            admission.serverName == name && admission.commandHash == target.commandHash &&
            admission.generation == live.generation && admission.remoteGeneration == remote.catalogGeneration &&
            (operation !is EnvironmentOperation.McpCallTool ||
                remote.catalogGeneration > 0L && remote.state == McpClientState.Healthy &&
                remote.tools.any { it.serverName == name && it.toolName == operation.toolName })
    }

    private fun syncLocked(live: Session, specs: Map<String, StdioMcpSpec>) {
        if (live.stdioSync?.servers == specs) return
        val revision = (live.stdioSync?.revision ?: 0L) + 1L
        val sync = EnvironmentControlFrame.McpStdioConfigSync(live.generation, revision, specs)
        live.stdioStates = emptyMap()
        if (live.enqueue(sync)) {
            live.stdioSync = sync
        }
    }

    private fun publishLocked() {
        val targets = targets.orEmpty()
        val ids = targets.values.mapNotNullTo(linkedSetOf()) { it.id }
        local.value = buildMap {
            for (id in ids) {
                val live = liveSessions[id] ?: continue
                val sync = live.stdioSync ?: continue
                val servers = sync.servers.mapNotNull { (name, spec) ->
                    val target = targets[name]?.takeIf { it.environmentId == id.value && it.spec == spec }
                        ?: return@mapNotNull null
                    name to PublishedStdioServer(target.commandHash, live.stdioStates[name])
                }.toMap()
                put(id, StdioMcpSnapshot(live.generation, servers))
            }
        }
        wanted.value = ids.filterNot { it in liveSessions }
        shared = shared.filterKeys { it in ids && it !in liveSessions }
        publishRuntimesLocked()
    }

    private fun publishRuntimesLocked() {
        val previous = mutableRuntimes.value
        mutableRuntimes.value = targets.orEmpty().mapValues { (name, target) ->
            val snapshot = target.id?.let { local.value[it] ?: shared[it] }
            val remote = snapshot?.servers?.get(name)?.takeIf { it.commandHash == target.commandHash }?.state
            val state = when {
                snapshot == null -> StdioEnvironmentOffline
                remote == null -> McpClientState.Initializing
                else -> remote.state
            }
            val admission = if (snapshot != null && remote != null) {
                StdioMcpDispatchAdmission(name, target.commandHash, snapshot.generation, remote.catalogGeneration)
            } else {
                null
            }
            val previousCatalog = previous[name]?.takeIf { it.target == target }?.catalog
            val catalog = if (snapshot != null && remote != null && remote.catalogGeneration > 0L) {
                val tools = remote.tools.filter { it.serverName == name }
                previousCatalog?.takeIf {
                    it.generation == snapshot.generation && it.remoteGeneration == remote.catalogGeneration && it.tools == tools
                } ?: StdioMcpCatalog(snapshot.generation, remote.catalogGeneration, tools)
            } else {
                previousCatalog
            }
            StdioMcpRuntime(target, state, catalog, admission)
        }
    }
}

@Serializable
public data class PublishedStdioServer(public val commandHash: String, public val state: RemoteStdioMcpState?)

@Serializable
public data class StdioMcpSnapshot(
    public val generation: ConnectionGeneration,
    public val servers: Map<String, PublishedStdioServer>,
)
