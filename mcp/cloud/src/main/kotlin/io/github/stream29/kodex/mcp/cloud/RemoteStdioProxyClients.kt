package io.github.stream29.kodex.mcp.cloud

import io.github.stream29.kodex.mcp.contract.McpSettings
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.mcp.contract.McpClient
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpOperationRejected
import io.github.stream29.kodex.mcp.contract.McpTool
import io.github.stream29.kodex.openai.CallToolResult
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

/** Binds the live settings source synchronously, including across hub replacement. */
public class RemoteStdioBinding(
    initial: EnvironmentStdioMcpControl?,
    internal val formatFailure: (EnvironmentId, RemoteCallState) -> String,
) {
    private val mounted = MutableStateFlow(initial)
    internal val controls = mounted.asStateFlow()
    private var source: StateFlow<McpSettings>? = null

    public fun mount(control: EnvironmentStdioMcpControl?): Unit = synchronized(this) {
        mounted.value?.takeIf { it !== control }?.bindTargets(null)
        control?.bindTargets(source?.let { settings -> { settings.value.enabledStdioTargets() } })
        mounted.value = control
    }

    internal fun bind(settings: StateFlow<McpSettings>): Unit = synchronized(this) {
        check(source == null) { "An MCP service is already bound to this environment bridge." }
        mounted.value?.bindTargets { settings.value.enabledStdioTargets() }
        source = settings
    }

    internal fun refresh(settings: StateFlow<McpSettings>): Unit = synchronized(this) {
        if (source === settings) mounted.value?.refreshTargets()
    }

    internal fun unbind(settings: StateFlow<McpSettings>): Unit = synchronized(this) {
        if (source === settings) {
            source = null
            mounted.value?.bindTargets(null)
        }
    }
}

/** Publishes fixed catalog generations while retaining a client's catalog across unavailability. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class RemoteStdioProxyClients(
    scope: CoroutineScope,
    private val settings: StateFlow<McpSettings>,
    private val bridge: RemoteStdioBinding,
) {
    private val lock = Any()
    private var closed = false
    private val mutableClients = MutableStateFlow<Map<String, RemoteStdioMcpClient>>(emptyMap())
    val clients = mutableClients.asStateFlow()

    init {
        bridge.bind(settings)
        reconcile()
        scope.launch {
            bridge.controls.collectLatest { control ->
                control?.runDirectory()
            }
        }
        scope.launch { settings.collect { bridge.refresh(settings) } }
        scope.launch {
            val runtimes = bridge.controls.flatMapLatest { it?.runtimes ?: flowOf(emptyMap()) }
            combine(settings, runtimes) { _, _ -> Unit }.collect { reconcile() }
        }
    }

    private fun reconcile() = synchronized(lock) {
        if (closed) return@synchronized
        val runtimes = bridge.controls.value?.runtimes?.value.orEmpty()
        val previous = mutableClients.value
        val next = settings.value.enabledStdioTargets().mapValues { (name, target) ->
            val runtime = runtimes[name]?.takeIf { it.target == target }
            val old = previous[name]?.takeIf { it.target == target }
            val catalog = runtime?.catalog ?: old?.catalog
            val state = runtime?.state ?: StdioEnvironmentOffline
            if (old != null && old.catalog === catalog) {
                old.also { it.publish(state) }
            } else {
                RemoteStdioMcpClient(name, target, catalog, state, bridge, ::dispatch)
            }
        }
        previous.forEach { (name, old) ->
            if (next[name] !== old) old.publish(McpClientState.Closed)
        }
        mutableClients.value = next
    }

    private suspend fun dispatch(client: RemoteStdioMcpClient, operation: EnvironmentOperation): RemoteCallState {
        fun unavailable() = RemoteCallState.FailedNotDispatched(
            NotDispatchedReason.EnvironmentOffline, "The remote MCP environment is unavailable.",
        )
        val control = bridge.controls.value ?: return unavailable()
        val environmentId = client.environmentId ?: return unavailable()
        val clientState = client.state.value
        val runtime = control.runtimes.value[client.serverName]
        val admission = runtime?.admission
        if (mutableClients.value[client.serverName] !== client || clientState == McpClientState.Closed ||
            settings.value.mcpServers[client.serverName].enabledStdioTarget() != client.target ||
            runtime == null || runtime.target != client.target ||
            admission == null || admission.serverName != client.serverName ||
            admission.commandHash != client.target.commandHash
        ) {
            return unavailable()
        }
        val admitted = when (operation) {
            is EnvironmentOperation.McpReconnect -> true
            is EnvironmentOperation.McpCallTool -> {
                val catalog = client.catalog
                catalog != null && clientState == McpClientState.Healthy &&
                    runtime.state == McpClientState.Healthy && runtime.catalog === catalog &&
                    catalog.generation == admission.generation && catalog.remoteGeneration == admission.remoteGeneration
            }
            else -> false
        }
        if (!admitted) return unavailable()
        return control.transport.dispatch(
            environmentId = environmentId,
            operation = operation,
            admission = admission,
        )
    }

    fun close() {
        synchronized(lock) {
            closed = true
            mutableClients.value.values.forEach { it.publish(McpClientState.Closed) }
            mutableClients.value = emptyMap()
        }
        bridge.unbind(settings)
    }
}

internal class RemoteStdioMcpClient(
    override val serverName: String,
    val target: StdioMcpTarget,
    val catalog: StdioMcpCatalog?,
    initialState: McpClientState,
    private val bridge: RemoteStdioBinding,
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
            .toMcpToolResult(environmentId, bridge)
    }

    override suspend fun reconnect() {
        val outcome = dispatch(this, EnvironmentOperation.McpReconnect(serverName))
        when (outcome) {
            is RemoteCallState.Succeeded -> check(outcome.result == EnvironmentOperationResult.McpReconnectOutput) {
                "Remote MCP reconnect returned an unexpected result type."
            }
            is RemoteCallState.CancelledByBackend -> throw CancellationException(outcome.reason ?: "Remote MCP reconnect cancelled.")
            is RemoteCallState.FailedNotDispatched -> {
                val message = if (environmentId != null) bridge.formatFailure(environmentId, outcome)
                else "Remote MCP reconnect was not dispatched because the environment is unavailable."
                throw IllegalArgumentException(message, McpOperationRejected.clientUnavailable())
            }
            is RemoteCallState.FailedDisconnectedUnknownOutcome,
            is RemoteCallState.FailedToolError,
            -> error(outcome.mcpFailureMessage(checkNotNull(environmentId), bridge))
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

internal fun RemoteCallState.toMcpToolResult(environmentId: EnvironmentId, bridge: RemoteStdioBinding): CallToolResult = when (this) {
    is RemoteCallState.Succeeded -> (result as? EnvironmentOperationResult.McpCallToolOutput)?.result
        ?: mcpError("Remote MCP tool returned an unexpected result type.")
    is RemoteCallState.CancelledByBackend -> throw CancellationException(reason ?: "Remote MCP tool cancelled.")
    is RemoteCallState.FailedNotDispatched,
    is RemoteCallState.FailedToolError,
    is RemoteCallState.FailedDisconnectedUnknownOutcome,
    -> mcpError(mcpFailureMessage(environmentId, bridge))
}

private fun RemoteCallState.mcpFailureMessage(environmentId: EnvironmentId, bridge: RemoteStdioBinding): String =
    bridge.formatFailure(environmentId, this) + when (this) {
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
