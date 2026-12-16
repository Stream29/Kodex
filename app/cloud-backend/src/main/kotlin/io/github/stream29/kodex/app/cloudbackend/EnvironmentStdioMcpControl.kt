package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.StdioMcpSpec
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.mcp.contract.McpClientFailureReason
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable

internal data class StdioMcpTarget(val environmentId: String, val spec: StdioMcpSpec) {
    val commandHash by lazy { sha256Hex(spec.command) }
    val id = runCatching { EnvironmentId(environmentId) }.getOrNull()
}

internal fun McpServerConfiguration?.enabledStdioTarget(): StdioMcpTarget? =
    (this as? McpServerConfiguration.Stdio)?.takeIf { it.enabled }?.let {
        StdioMcpTarget(it.environmentId, StdioMcpSpec(it.command))
    }

internal val StdioEnvironmentOffline = McpClientState.Failed(McpClientFailureReason.EnvironmentOffline)

/** Identity (not just a number) pins a published tool handle to its original catalog. */
internal class StdioMcpCatalog(
    val generation: ConnectionGeneration,
    val remoteGeneration: Long,
    val tools: List<McpCatalogTool>,
)

internal data class StdioMcpRuntime(
    val target: StdioMcpTarget,
    val state: McpClientState,
    val catalog: StdioMcpCatalog?,
)

/** Sync and dispatch share the hub's lock and the socket's ordered outgoing mailbox. */
internal class EnvironmentStdioMcpControl(
    private val stateLock: Any,
    private val liveSessions: Map<EnvironmentId, LiveAgentSession>,
) {
    private val local = MutableStateFlow<Map<EnvironmentId, StdioMcpSnapshot>>(emptyMap())
    private val wanted = MutableStateFlow<List<EnvironmentId>>(emptyList())
    private var shared = emptyMap<EnvironmentId, StdioMcpSnapshot>()

    suspend fun runDirectory(directory: StdioMcpDirectory): Nothing = directory.run(local, wanted) { ids, snapshots ->
        synchronized(stateLock) {
            if (ids == wanted.value) {
                shared = snapshots
                publishRuntimesLocked()
            }
        }
    }

    // Only an explicit detach clears the projection without reconciling daemon configuration.
    private var targets: Map<String, StdioMcpTarget>? = emptyMap()
    private var readTargets: (() -> Map<String, StdioMcpTarget>)? = null
    private val mutableRuntimes = MutableStateFlow<Map<String, StdioMcpRuntime>>(emptyMap())
    val runtimes = mutableRuntimes.asStateFlow()

    fun bindTargets(source: (() -> Map<String, StdioMcpTarget>)?) = synchronized(stateLock) {
        readTargets = source
        if (source == null) {
            targets = null
            publishLocked()
        } else {
            updateTargetsLocked(source())
        }
    }

    fun refreshTargets() = synchronized(stateLock) {
        readTargets?.let { updateTargetsLocked(it()) }
    }

    private fun updateTargetsLocked(next: Map<String, StdioMcpTarget>) {
        if (targets == next) return
        targets = next
        val byEnvironment = next.entries.groupBy({ it.value.environmentId }, { it.key to it.value.spec })
        liveSessions.values.forEach { live ->
            if (!live.closed) syncLocked(live, byEnvironment[live.environmentId.value].orEmpty().toMap())
        }
        publishLocked()
    }

    // The session has just been published under stateLock, after its Welcome was sent.
    fun connectedLocked(live: LiveAgentSession) {
        // Sample the durable settings projection directly; the async settings collector
        // need not have observed the last commit for this handshake to send the right specs.
        readTargets?.let { updateTargetsLocked(it()) }
        val targets = targets ?: return
        val specs = targets.filterValues { it.environmentId == live.environmentId.value }.mapValues { it.value.spec }
        syncLocked(live, specs)
        publishLocked()
    }

    fun disconnectedLocked() = publishLocked()

    fun accept(live: LiveAgentSession, frame: EnvironmentControlFrame.McpStdioStatePush) = synchronized(stateLock) {
        if (live.closed || liveSessions[live.environmentId] !== live ||
            frame.generation != live.generation || frame.revision != live.stdioSync?.revision
        ) return@synchronized
        // A push is a complete snapshot of the enabled servers sent for this environment.
        live.stdioStates = frame.servers.filterKeys { it in checkNotNull(live.stdioSync).servers }
        publishLocked()
    }

    fun admitsLocked(
        live: LiveAgentSession,
        admission: StdioMcpDispatchAdmission,
        operation: EnvironmentOperation,
    ): Boolean {
        val name = when (operation) {
            is EnvironmentOperation.McpCallTool -> operation.serverName
            is EnvironmentOperation.McpReconnect -> operation.serverName
            else -> return false
        }
        val target = targets?.get(name) ?: return false
        val remote = live.stdioStates[name] ?: return false
        return liveSessions[live.environmentId] === live && !live.closed &&
            target == readTargets?.invoke()?.get(name) && live.environmentId == target.id &&
            live.stdioSync?.servers?.get(name) == target.spec &&
            admission.serverName == name && admission.commandHash == target.commandHash &&
            admission.generation == live.generation && admission.remoteGeneration == remote.catalogGeneration &&
            (operation !is EnvironmentOperation.McpCallTool || remote.state == McpClientState.Healthy &&
                remote.tools.any { it.serverName == name && it.toolName == operation.toolName })
    }

    private fun syncLocked(live: LiveAgentSession, specs: Map<String, StdioMcpSpec>) {
        if (live.stdioSync?.servers == specs) return
        val revision = (live.stdioSync?.revision ?: 0L) + 1L
        val sync = EnvironmentControlFrame.McpStdioConfigSync(live.generation, revision, specs)
        live.stdioStates = emptyMap()
        if (live.outgoing.enqueueConfigSync(sync)) {
            live.stdioSync = sync
        }
    }

    private fun publishLocked() {
        val targets = targets.orEmpty()
        val ids = targets.values.mapNotNullTo(linkedSetOf()) { it.id }
        local.value = buildMap {
            for (id in ids) {
                val live = liveSessions[id]?.takeUnless { it.closed } ?: continue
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
            val previousCatalog = previous[name]?.takeIf { it.target == target }?.catalog
            val catalog = if (snapshot != null && remote != null) {
                val tools = remote.tools.filter { it.serverName == name }
                previousCatalog?.takeIf {
                    it.generation == snapshot.generation && it.remoteGeneration == remote.catalogGeneration && it.tools == tools
                } ?: StdioMcpCatalog(snapshot.generation, remote.catalogGeneration, tools)
            } else {
                previousCatalog
            }
            StdioMcpRuntime(target, state, catalog)
        }
    }
}

/** No command or closure crosses the relay. The owner rechecks this pin at WS enqueue. */
@Serializable
internal data class StdioMcpDispatchAdmission(
    val serverName: String,
    val commandHash: String,
    val generation: ConnectionGeneration,
    val remoteGeneration: Long,
)
