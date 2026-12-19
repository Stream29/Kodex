package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.environment.host.StdioEnvironmentOffline
import io.github.stream29.kodex.environment.host.StdioMcpCatalog
import io.github.stream29.kodex.environment.host.StdioMcpDispatchAdmission
import io.github.stream29.kodex.environment.host.StdioMcpTarget
import io.github.stream29.kodex.environment.host.enabledStdioTarget
import io.github.stream29.kodex.environment.host.formatRemoteCallFailureForAgent
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.mcp.contract.McpClient
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpTool
import io.github.stream29.kodex.openai.CallToolResult
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.server.validateImagePayloadBudget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.schema.json.ObjectPropertyDefinition
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Publishes fixed catalog generations while retaining a client's catalog across unavailability. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class RemoteStdioProxyClients(
    scope: CoroutineScope,
    private val settings: StateFlow<BackendSettings>,
    private val bridge: CloudEnvironmentRuntimeBridge,
) {
    private val lock = Any()
    private var closed = false
    private val mutableClients = MutableStateFlow<Map<String, RemoteStdioMcpClient>>(emptyMap())
    val clients = mutableClients.asStateFlow()

    init {
        bridge.bindStdioSettings(settings)
        reconcile()
        scope.launch {
            bridge.hubs.collectLatest { hub ->
                if (hub != null) hub.channel.stdioMcp.runDirectory(StdioMcpDirectory(hub))
            }
        }
        scope.launch { settings.collect { bridge.refreshStdioSettings(settings) } }
        scope.launch {
            val runtimes = bridge.hubs.flatMapLatest { it?.channel?.stdioMcp?.runtimes ?: flowOf(emptyMap()) }
            combine(settings, runtimes) { _, _ -> Unit }.collect { reconcile() }
        }
    }

    private fun reconcile() = synchronized(lock) {
        if (closed) return@synchronized
        val runtimes = bridge.currentHub()?.channel?.stdioMcp?.runtimes?.value.orEmpty()
        val previous = mutableClients.value
        val next = settings.value.enabledStdioTargets().mapValues { (name, target) ->
            val runtime = runtimes[name]?.takeIf { it.target == target }
            val old = previous[name]?.takeIf { it.target == target }
            val catalog = runtime?.catalog ?: old?.catalog
            val state = runtime?.state ?: StdioEnvironmentOffline
            if (old != null && old.catalog === catalog) {
                old.also { it.publish(state) }
            } else {
                RemoteStdioMcpClient(name, target, catalog, state, ::dispatch)
            }
        }
        previous.forEach { (name, old) ->
            if (next[name] !== old) old.publish(McpClientState.Closed)
        }
        mutableClients.value = next
    }

    private suspend fun dispatch(client: RemoteStdioMcpClient, operation: EnvironmentOperation): RemoteCallState {
        val hub = bridge.currentHub()
        val environmentId = client.environmentId
        val catalog = client.catalog
        if (hub == null || environmentId == null || catalog == null || client.state.value == McpClientState.Closed ||
            settings.value.mcpServers[client.serverName].enabledStdioTarget() != client.target ||
            hub.channel.stdioMcp.runtimes.value[client.serverName]?.catalog !== catalog
        ) {
            return RemoteCallState.FailedNotDispatched(
                NotDispatchedReason.EnvironmentOffline, "The remote MCP environment is unavailable.",
            )
        }
        return hub.channel.dispatchCall(
            environmentId = environmentId,
            operation = operation,
            agentId = null,
            callId = null,
            invocationId = null,
            stdioAdmission = StdioMcpDispatchAdmission(
                client.serverName, client.target.commandHash, catalog.generation, catalog.remoteGeneration,
            ),
        )
    }

    fun close() {
        synchronized(lock) {
            closed = true
            mutableClients.value.values.forEach { it.publish(McpClientState.Closed) }
            mutableClients.value = emptyMap()
        }
        bridge.unbindStdioSettings(settings)
    }
}

internal class RemoteStdioMcpClient(
    override val serverName: String,
    val target: StdioMcpTarget,
    val catalog: StdioMcpCatalog?,
    initialState: McpClientState,
    private val dispatch: suspend (RemoteStdioMcpClient, EnvironmentOperation) -> RemoteCallState,
) : McpClient {
    val environmentId = target.id
    private val mutableState = MutableStateFlow(initialState)
    override val state: StateFlow<McpClientState> = mutableState.asStateFlow()
    private val tools: List<McpTool> = catalog?.tools.orEmpty().map { RemoteStdioMcpTool(this, it) }

    fun publish(state: McpClientState) {
        mutableState.value = state
    }

    override fun listTools(): List<McpTool> = tools

    suspend fun call(toolName: String, arguments: JsonObject): CallToolResult {
        val current = state.value
        if (current != McpClientState.Healthy || environmentId == null) {
            return mcpError("MCP server '$serverName' is unavailable ($current). The tool was not executed; safe to retry.")
        }
        return dispatch(this, EnvironmentOperation.McpCallTool(serverName, toolName, arguments))
            .toMcpToolResult(environmentId)
    }

    override suspend fun reconnect() {
        val outcome = dispatch(this, EnvironmentOperation.McpReconnect(serverName))
        when (outcome) {
            is RemoteCallState.Succeeded -> check(outcome.result == EnvironmentOperationResult.McpReconnectOutput) {
                "Remote MCP reconnect returned an unexpected result type."
            }
            is RemoteCallState.CancelledByBackend -> throw CancellationException(outcome.reason ?: "Remote MCP reconnect cancelled.")
            else -> error(
                if (environmentId != null) outcome.mcpFailureMessage(environmentId)
                else "The remote MCP environment is unavailable. Reconnect was not executed; safe to retry.",
            )
        }
    }
}

private class RemoteStdioMcpTool(
    private val owner: RemoteStdioMcpClient,
    private val metadata: McpCatalogTool,
) : McpTool {
    override val serverName: String get() = owner.serverName
    override val serverInstructions: String get() = metadata.serverInstructions
    override val toolName: String get() = metadata.toolName
    override val description: String get() = metadata.description
    override val inputSchema: ObjectPropertyDefinition get() = metadata.inputSchema
    override val outputSchema: ObjectPropertyDefinition? get() = metadata.outputSchema

    override suspend fun call(arguments: JsonObject): CallToolResult = owner.call(toolName, arguments)
}

internal fun RemoteCallState.toMcpToolResult(environmentId: EnvironmentId): CallToolResult = when (this) {
    is RemoteCallState.Succeeded -> (result as? EnvironmentOperationResult.McpCallToolOutput)?.result
        ?.also { it.validateImagePayloadBudget() }
        ?: mcpError("Remote MCP tool returned an unexpected result type.")
    is RemoteCallState.CancelledByBackend -> throw CancellationException(reason ?: "Remote MCP tool cancelled.")
    is RemoteCallState.FailedNotDispatched,
    is RemoteCallState.FailedToolError,
    is RemoteCallState.FailedDisconnectedUnknownOutcome,
    -> mcpError(mcpFailureMessage(environmentId))
}

private fun RemoteCallState.mcpFailureMessage(environmentId: EnvironmentId): String =
    formatRemoteCallFailureForAgent(environmentId, this) + when (this) {
        is RemoteCallState.FailedNotDispatched -> " The operation was not executed; safe to retry."
        is RemoteCallState.FailedDisconnectedUnknownOutcome -> " The outcome is unknown; do not retry automatically."
        else -> ""
    }

private fun mcpError(message: String): CallToolResult = CallToolResult(
    content = listOf(buildJsonObject {
        put("type", "text")
        put("text", message)
    }),
    isError = true,
)
