package io.github.stream29.kodex.clientagent

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.RemoteStdioMcpState
import io.github.stream29.kodex.env.protocol.StdioMcpSpec
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.mcp.contract.McpClient
import io.github.stream29.kodex.mcp.contract.McpClientFailureReason
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.contract.McpService
import io.github.stream29.kodex.mcp.contract.McpSettings
import io.github.stream29.kodex.mcp.contract.formatMcpDiagnostic
import io.github.stream29.kodex.mcp.contract.mcpCommandDiagnosticSecrets
import io.github.stream29.kodex.mcp.impl.McpServiceImpl
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.utils.processclient.ProcessClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path

private val StdioMcpHostLogger = KotlinLogging.logger {}

/** Persists hosted stdio MCP servers across WebSocket reconnects for the daemon's lifetime. */
internal class ClientAgentStdioMcpHost(
    daemonScope: CoroutineScope,
    private val environmentId: EnvironmentId,
    private val userHome: Path?,
    private val processClientFactory: (CoroutineScope) -> ProcessClient = { it.ProcessClient() },
) {
    private val hostScope = daemonScope.supervisorChildScope()
    private val sharedProcessClient = lazy { processClientFactory(hostScope) }
    private val activeSession = MutableStateFlow<SessionBinding?>(null)
    private val applied = MutableStateFlow<AppliedConfig?>(null)
    private val changes = Channel<Unit>(Channel.CONFLATED)
    private val catalogSequence = MutableStateFlow(0L)
    private var nextSyncNonce: Long = 0L

    init {
        hostScope.launch {
            var lastSentSyncNonce = -1L
            var lastPush: EnvironmentControlFrame.McpStdioStatePush? = null
            for (ignored in changes) {
                val session = activeSession.value ?: continue
                val config = applied.value ?: continue
                if (config.session !== session) continue
                val push = EnvironmentControlFrame.McpStdioStatePush(
                    generation = session.generation,
                    revision = config.revision,
                    servers = config.servers.mapValues { (_, server) -> server.state.value },
                )
                if ((lastSentSyncNonce != config.syncNonce || push != lastPush) &&
                    activeSession.value === session &&
                    applied.value === config
                ) {
                    try {
                        session.sendState(push)
                        lastSentSyncNonce = config.syncNonce
                        lastPush = push
                    } catch (failure: Exception) {
                        currentCoroutineContext().ensureActive()
                        StdioMcpHostLogger.warn {
                            "Failed sending MCP stdio state for revision ${config.revision}: ${formatMcpDiagnostic(failure)}"
                        }
                    }
                }
            }
        }
    }

    /** Binds the currently welcomed WebSocket session to receive state pushes. */
    fun attachSession(
        generation: ConnectionGeneration,
        sendState: suspend (EnvironmentControlFrame.McpStdioStatePush) -> Unit,
    ) {
        activeSession.value = SessionBinding(generation, sendState)
    }

    /** Detaches a closing WebSocket session without stopping already-hosted stdio servers. */
    fun detachSession(generation: ConnectionGeneration) {
        val current = activeSession.value ?: return
        if (current.generation == generation) {
            activeSession.value = null
        }
    }

    /** Called by the active session's single frame reader, never by jobs handling concurrent dispatches. */
    fun apply(frame: EnvironmentControlFrame.McpStdioConfigSync) {
        val session = activeSession.value ?: return
        if (frame.generation != session.generation) return
        val previous = applied.value
        // The backend can reuse a generation after restarting; revisions belong to this binding.
        if (previous != null && previous.session === session && frame.revision < previous.revision) return

        val previousServers = previous?.servers.orEmpty()
        for ((name, server) in previousServers) {
            if (frame.servers[name] != server.spec) server.scope.cancel()
        }
        val servers = frame.servers.mapValues { (name, spec) ->
            previousServers[name]?.takeIf { it.spec == spec } ?: HostedServer(name, spec)
        }
        applied.value = AppliedConfig(session, frame.revision, ++nextSyncNonce, servers)
        changes.trySend(Unit)
    }

    /** Releases all hosted stdio servers immediately without awaiting subprocess shutdown. */
    fun releaseConfigurationNow() {
        activeSession.value = null
        applied.value = null
        changes.close()
        if (sharedProcessClient.isInitialized()) sharedProcessClient.value.close()
        hostScope.cancel()
    }

    /** Stops and joins all hosted stdio servers when the daemon shuts down or hits terminal rejection. */
    suspend fun releaseConfigurationAndJoin() {
        withContext(NonCancellable) {
            releaseConfigurationNow()
            hostScope.coroutineContext[Job]?.join()
        }
    }

    suspend fun callTool(
        operation: EnvironmentOperation.McpCallTool,
    ): EnvironmentOperationResult.McpCallToolOutput = withClient(operation.serverName) { client ->
        val state = client.state.value
        check(state == McpClientState.Healthy) {
            "Stdio MCP server '${operation.serverName}' is not healthy ($state)."
        }
        val tool = client.listTools().firstOrNull { it.toolName == operation.toolName }
            ?: throw IllegalArgumentException(
                "Stdio MCP server '${operation.serverName}' has no tool '${operation.toolName}'.",
            )
        // Keep the call suspending: CancelCall cancels this request and the MCP SDK sends
        // notifications/cancelled to the stdio server.
        EnvironmentOperationResult.McpCallToolOutput(tool.call(operation.arguments))
    }

    suspend fun reconnect(
        operation: EnvironmentOperation.McpReconnect,
    ): EnvironmentOperationResult.McpReconnectOutput {
        withClient(operation.serverName) { it.reconnect() }
        return EnvironmentOperationResult.McpReconnectOutput
    }

    suspend fun <T> withClient(name: String, block: suspend (McpClient) -> T): T {
        val session = activeSession.value
        val config = applied.value
        val server = if (session != null && config != null && config.session === session) {
            config.servers[name]
        } else {
            null
        } ?: throw IllegalArgumentException("Stdio MCP server '$name' is not configured in this session.")

        // The request belongs to both lifetimes: CancelCall cancels/joins it below, and replacing
        // or disconnecting the server cancels it through the server scope before transport cleanup.
        val request = server.scope.async {
            val client = server.service.value?.clients?.value?.get(name)
                ?: error("Stdio MCP server '$name' is not available (${server.state.value.state}).")
            block(client)
        }
        try {
            return request.await()
        } catch (cancelled: CancellationException) {
            request.cancel(cancelled)
            currentCoroutineContext().ensureActive()
            error("Stdio MCP request for '$name' was interrupted; the outcome may be unknown.")
        } finally {
            withContext(NonCancellable) { request.cancelAndJoin() }
        }
    }

    private class SessionBinding(
        val generation: ConnectionGeneration,
        val sendState: suspend (EnvironmentControlFrame.McpStdioStatePush) -> Unit,
    )

    private class AppliedConfig(
        val session: SessionBinding,
        val revision: Long,
        val syncNonce: Long,
        val servers: Map<String, HostedServer>,
    )

    private inner class HostedServer(name: String, val spec: StdioMcpSpec) {
        // Independent, immutable-identity service slots prevent slow initialization from
        // blocking other servers and prevent older clients from being reported under a replacement.
        val scope = hostScope.supervisorChildScope()
        val state = MutableStateFlow(RemoteStdioMcpState(McpClientState.Connecting, 0, emptyList()))
        val service = MutableStateFlow<McpService?>(null)

        init {
            scope.launch {
                val configuration = try {
                    require(name.isNotBlank()) { "MCP server name must not be blank." }
                    McpServerConfiguration.Stdio(
                        command = spec.command,
                        environmentId = environmentId.value,
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    reportFailure(name, failure)
                    return@launch
                }
                val settings = MutableStateFlow<McpSettings>(SessionMcpSettings(mapOf(name to configuration)))
                try {
                    val mcp = scope.McpServiceImpl(
                        settings = settings,
                        stdioWorkingDirectoryOverride = userHome,
                        httpClientFactory = { error("Client-agent stdio MCP host must not instantiate HttpClient.") },
                        processClientFactory = { sharedProcessClient.value },
                    )
                    service.value = mcp
                    var catalogClient: McpClient? = null
                    mcp.clients.collectLatest { clients ->
                        val client = clients[name] ?: return@collectLatest
                        client.state.collect { health ->
                            // State is shared by successive catalog generations. Do not publish an
                            // old catalog as healthy once the service has installed a new client.
                            if (mcp.clients.value[name] !== client) return@collect
                            val previous = state.value
                            if (health == McpClientState.Healthy && catalogClient !== client) {
                                catalogClient = client
                                publish(RemoteStdioMcpState(
                                    state = health,
                                    catalogGeneration = catalogSequence.updateAndGet { it + 1 },
                                    tools = client.listTools().map { tool ->
                                        McpCatalogTool(
                                            serverName = tool.serverName,
                                            serverInstructions = tool.serverInstructions,
                                            toolName = tool.toolName,
                                            description = tool.description,
                                            inputSchema = tool.inputSchema,
                                            outputSchema = tool.outputSchema,
                                        )
                                    },
                                ))
                            } else {
                                publish(previous.copy(state = health))
                            }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    reportFailure(name, failure)
                } finally {
                    service.value = null
                    settings.value = SessionMcpSettings(emptyMap())
                }
            }
        }

        private fun reportFailure(name: String, failure: Exception) {
            val detail = "Failed hosting MCP server '$name' ($spec): " +
                formatMcpDiagnostic(failure, mcpCommandDiagnosticSecrets(spec.command))
            StdioMcpHostLogger.warn { detail }
            publish(state.value.copy(state = McpClientState.Failed(McpClientFailureReason.Transport, detail)))
        }

        private fun publish(status: RemoteStdioMcpState) {
            state.value = status
            changes.trySend(Unit)
        }
    }
}

private data class SessionMcpSettings(
    override val mcpServers: Map<String, McpServerConfiguration>,
) : McpSettings
