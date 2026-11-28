package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.mcp.contract.McpClient
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpConfigurationStore
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.contract.McpSettings
import io.github.stream29.kodex.mcp.impl.McpManagerImpl
import io.github.stream29.kodex.mcp.impl.McpOAuthLoginPreparer
import io.github.stream29.kodex.mcp.impl.McpServiceImpl
import io.github.stream29.kodex.openai.CallToolResult
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * Hosts device-local `stdio` and local HTTP MCP servers via [McpServiceImpl] and [McpManagerImpl].
 */
internal class ClientAgentLocalMcpHost(
    parentScope: CoroutineScope,
    initialServers: Map<String, McpServerConfiguration>,
) : AutoCloseable {
    private val ownerScope: CoroutineScope = parentScope.supervisorChildScope()
    private val configStore: InMemoryMcpConfigurationStore = InMemoryMcpConfigurationStore(initialServers)
    private val settingsFlow: MutableStateFlow<McpSettings> =
        MutableStateFlow(LocalMcpSettingsSnapshot(initialServers))

    private val service: McpServiceImpl? = if (initialServers.isEmpty()) {
        null
    } else {
        ownerScope.McpServiceImpl(
            settings = settingsFlow.asStateFlow(),
            configurationStore = configStore,
        )
    }

    private val manager: McpManagerImpl? = service?.let { activeService ->
        ownerScope.McpManagerImpl(
            store = configStore,
            service = activeService,
            loginPreparer = McpOAuthLoginPreparer {
                throw UnsupportedOperationException(
                    "Interactive OAuth browser login is not supported on headless Client Agent nodes.",
                )
            },
        )
    }

    suspend fun listServers(): EnvironmentOperationResult.LocalMcpServers {
        val activeManager = manager
            ?: return EnvironmentOperationResult.LocalMcpServers(serversJson = "[]")
        val configuredCount = configStore.configurations.value.size
        if (configuredCount > 0 && activeManager.servers.value.size < configuredCount) {
            withTimeoutOrNull(2_000L) {
                activeManager.servers.first { it.size >= configuredCount }
            }
        }
        val servers = activeManager.servers.value.sortedBy { it.serverName }
        return EnvironmentOperationResult.LocalMcpServers(
            serversJson = LocalMcpJson.encodeToString(
                ListSerializer(McpManagedServerState.serializer()),
                servers,
            ),
        )
    }

    suspend fun listTools(serverName: String): EnvironmentOperationResult.LocalMcpTools {
        val client = resolveReadyClient(serverName)
        val tools = client.listTools().map { tool ->
            McpCatalogTool(
                serverName = tool.serverName,
                serverInstructions = tool.serverInstructions,
                toolName = tool.toolName,
                description = tool.description,
                inputSchema = tool.inputSchema,
                outputSchema = tool.outputSchema,
            )
        }
        return EnvironmentOperationResult.LocalMcpTools(
            toolsJson = LocalMcpJson.encodeToString(
                ListSerializer(McpCatalogTool.serializer()),
                tools,
            ),
        )
    }

    suspend fun callTool(
        serverName: String,
        toolName: String,
        argumentsJson: String,
    ): EnvironmentOperationResult.LocalMcpToolResult {
        val client = resolveReadyClient(serverName)
        val tool = client.listTools().firstOrNull { it.toolName == toolName }
            ?: throw IllegalArgumentException("Local MCP server '$serverName' has no tool named '$toolName'.")
        val arguments: JsonObject = if (argumentsJson.isBlank()) {
            JsonObject(emptyMap())
        } else {
            LocalMcpJson.parseToJsonElement(argumentsJson).jsonObject
        }
        val result = tool.call(arguments)
        return EnvironmentOperationResult.LocalMcpToolResult(
            contentJson = LocalMcpJson.encodeToString(CallToolResult.serializer(), result),
            isError = result.isError == true,
        )
    }

    suspend fun reconnectServer(serverName: String): EnvironmentOperationResult.LocalMcpServers {
        val activeManager = manager
            ?: throw IllegalArgumentException("Local MCP server '$serverName' is not configured on this environment.")
        require(serverName in configStore.configurations.value) {
            "Local MCP server '$serverName' is not configured on this environment."
        }
        activeManager.reconnect(serverName)
        return listServers()
    }

    override fun close() {
        runCatching { manager?.close() }
        runCatching { service?.close() }
        ownerScope.cancel()
    }

    private suspend fun resolveReadyClient(serverName: String): McpClient {
        val activeService = service
            ?: throw IllegalArgumentException("Local MCP server '$serverName' is not configured on this environment.")
        val client = activeService.clients.value[serverName]
            ?: withTimeoutOrNull(2_000L) {
                activeService.clients.first { serverName in it }[serverName]
            }
            ?: throw IllegalArgumentException("Local MCP server '$serverName' is not enabled or does not exist.")
        if (client.state.value is McpClientState.Connecting) {
            withTimeoutOrNull(LocalMcpConnectWaitMillis) {
                client.state.first { it !is McpClientState.Connecting }
            }
        }
        return activeService.clients.value[serverName] ?: client
    }
}

private class InMemoryMcpConfigurationStore(
    initial: Map<String, McpServerConfiguration>,
) : McpConfigurationStore {
    private val mutex: Mutex = Mutex()
    private val state: MutableStateFlow<Map<String, McpServerConfiguration>> = MutableStateFlow(initial)
    override val configurations: StateFlow<Map<String, McpServerConfiguration>> = state.asStateFlow()

    override suspend fun update(
        transform: (Map<String, McpServerConfiguration>) -> Map<String, McpServerConfiguration>,
    ): Map<String, McpServerConfiguration> = mutex.withLock {
        val updated = transform(state.value)
        state.value = updated
        updated
    }
}

private data class LocalMcpSettingsSnapshot(
    override val mcpServers: Map<String, McpServerConfiguration>,
) : McpSettings

@OptIn(ExperimentalSerializationApi::class)
private val LocalMcpJson: Json = Json {
    encodeDefaults = false
    explicitNulls = false
    ignoreUnknownKeys = true
}

private const val LocalMcpConnectWaitMillis: Long = 10_000L
