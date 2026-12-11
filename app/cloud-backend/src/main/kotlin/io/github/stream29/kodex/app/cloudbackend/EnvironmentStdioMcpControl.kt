package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.RemoteStdioMcpState
import io.github.stream29.kodex.env.protocol.StdioMcpSpec
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.mcp.contract.McpClientFailureReason
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class StdioMcpTarget(val environmentId: String, val spec: StdioMcpSpec)

internal fun McpServerConfiguration?.enabledStdioTarget(): StdioMcpTarget? =
    (this as? McpServerConfiguration.Stdio)?.takeIf { it.enabled }?.let {
        StdioMcpTarget(it.environmentId, StdioMcpSpec(it.command))
    }

internal val StdioEnvironmentOffline = McpClientState.Failed(McpClientFailureReason.EnvironmentOffline)
internal val StdioEnvironmentUnsupported = McpClientState.Failed(McpClientFailureReason.EnvironmentUnsupported)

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
        if (live.closed || live.stdioSyncFailed || liveSessions[live.environmentId] !== live || !live.capabilities.mcpStdio ||
            frame.generation != live.generation || frame.revision != live.stdioSync?.revision
        ) return@synchronized
        // A push is a complete snapshot of the enabled servers sent for this environment.
        live.stdioStates = frame.servers.filterKeys { it in checkNotNull(live.stdioSync).servers }
        publishLocked()
    }

    fun admitsLocked(live: LiveAgentSession, admission: StdioMcpDispatchAdmission): Boolean {
        val runtime = runtimes.value[admission.serverName] ?: return false
        return live.capabilities.mcpStdio && !live.stdioSyncFailed && live.environmentId.value == admission.target.environmentId &&
            runtime.target == admission.target && runtime.catalog === admission.catalog &&
            admission.stillConfigured() && admission.serverName in live.stdioStates &&
            (!admission.requiresHealthy || runtime.state == McpClientState.Healthy)
    }

    private fun syncLocked(live: LiveAgentSession, specs: Map<String, StdioMcpSpec>) {
        if (!live.capabilities.mcpStdio || live.stdioSyncFailed || live.stdioSync?.servers == specs) return
        val revision = (live.stdioSync?.revision ?: 0L) + 1L
        val sync = EnvironmentControlFrame.McpStdioConfigSync(live.generation, revision, specs)
        live.stdioStates = emptyMap()
        if (live.outgoing.trySend(sync).isSuccess) {
            live.stdioSync = sync
        } else {
            // Never leave a capable peer permanently on an old revision. The socket's
            // normal detach path fails in-flight calls; a new handshake gets the latest specs.
            live.stdioSyncFailed = true
            live.sessionJob?.cancel(CancellationException("Could not queue MCP stdio configuration sync."))
        }
    }

    private fun publishLocked() {
        val previous = mutableRuntimes.value
        val liveById = liveSessions.values.associateBy { it.environmentId.value }
        mutableRuntimes.value = targets.orEmpty().mapValues { (name, target) ->
            val live = liveById[target.environmentId]?.takeUnless { it.closed }
            val remote = live?.stdioStates?.get(name)
            val state = when {
                live == null -> StdioEnvironmentOffline
                !live.capabilities.mcpStdio -> StdioEnvironmentUnsupported
                remote == null -> McpClientState.Initializing
                else -> remote.state
            }
            val previousCatalog = previous[name]?.takeIf { it.target == target }?.catalog
            val catalog = if (live != null && remote != null) {
                val tools = remote.tools.filter { it.serverName == name }
                previousCatalog?.takeIf {
                    it.generation == live.generation && it.remoteGeneration == remote.catalogGeneration && it.tools == tools
                } ?: StdioMcpCatalog(live.generation, remote.catalogGeneration, tools)
            } else {
                previousCatalog
            }
            StdioMcpRuntime(target, state, catalog)
        }
    }
}

internal class StdioMcpDispatchAdmission(
    val serverName: String,
    val target: StdioMcpTarget,
    val catalog: StdioMcpCatalog?,
    val requiresHealthy: Boolean,
    val stillConfigured: () -> Boolean,
)
