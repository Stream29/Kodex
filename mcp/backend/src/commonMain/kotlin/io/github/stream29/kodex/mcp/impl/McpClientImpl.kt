package io.github.stream29.kodex.mcp.impl

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.mcp.contract.McpClient
import io.github.stream29.kodex.mcp.contract.McpClientFailureReason
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.contract.McpTool
import io.github.stream29.kodex.mcp.contract.redactMcpDiagnostic
import io.github.stream29.kodex.mcp.stdio.ProcessOwnedTransport
import io.github.stream29.kodex.openai.CallToolResult
import io.github.stream29.kodex.utils.coroutines.runCatchingCancellable
import io.github.stream29.kodex.utils.logging.global
import kotlinx.serialization.json.JsonObject
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpError
import io.modelcontextprotocol.kotlin.sdk.shared.Transport
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ListToolsRequest
import io.modelcontextprotocol.kotlin.sdk.types.McpException
import io.modelcontextprotocol.kotlin.sdk.types.Method
import io.modelcontextprotocol.kotlin.sdk.types.PaginatedRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.RPCError
import io.modelcontextprotocol.kotlin.sdk.types.ToolListChangedNotification
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import io.modelcontextprotocol.kotlin.sdk.types.Tool as SdkTool

internal data class McpClientCatalog(
    val sourceClient: Client? = null,
    val instructions: String = "",
    val tools: List<SdkTool> = emptyList(),
)

internal sealed interface McpClientCallResult<out Value> {
    data class Success<Value>(val value: Value) : McpClientCallResult<Value>

    data class Failure(val cause: Throwable) : McpClientCallResult<Nothing>

    data class Unavailable(val state: McpClientState) : McpClientCallResult<Nothing>
}

internal class McpClientImpl(
    private val owner: McpClientOwner,
    catalog: McpClientCatalog,
) : McpClient {
    override val serverName: String = owner.serverName
    override val state: StateFlow<McpClientState> = owner.state

    internal fun diagnostic(cause: Throwable): String = owner.diagnostic(cause)

    private val tools: List<McpTool> = catalog.tools
        .map { tool ->
            McpToolImpl(
                owner = this,
                serverInstructions = catalog.instructions,
                tool = tool,
            )
        }

    override fun listTools(): List<McpTool> = tools

    override suspend fun reconnect() {
        owner.reconnect()
    }

    internal suspend fun <Value> call(
        block: suspend (Client) -> Value,
    ): McpClientCallResult<Value> = owner.call(block)
}

/** Logical enabled client retained while browser authentication is required. */
internal class McpAuthenticationBlockedClient(
    override val serverName: String,
    tools: List<McpTool>,
) : McpClient {
    override val state: StateFlow<McpClientState> =
        MutableStateFlow<McpClientState>(McpClientState.AuthenticationBlocked).asStateFlow()

    private val blockedTools: List<McpTool> = tools.map { tool ->
        object : McpTool by tool {
            override suspend fun call(arguments: JsonObject): CallToolResult =
                failureResult("MCP server $serverName requires authentication.")
        }
    }
    override fun listTools(): List<McpTool> = blockedTools

    /** Authentication, rather than transport reconnection, is the required next action. */
    override suspend fun reconnect(): Unit = Unit
}

@OptIn(ExperimentalAtomicApi::class)
internal class McpClientOwner(
    private val scope: CoroutineScope,
    val serverName: String,
    initialConfiguration: McpServerConfiguration,
    private val openTransport: suspend (() -> McpServerConfiguration) -> Transport,
    private val publishCatalog: suspend (McpClientOwner, McpClientCatalog) -> Boolean,
    private val release: () -> Unit = {},
) {
    private val lifecycleMutex = Mutex()
    private val reconnectMutex = Mutex()
    private val snapshot = AtomicReference(OwnerSnapshot())
    private var activeConnectJob: Job? = null
    private val refreshTrigger = Channel<Client>(capacity = Channel.CONFLATED)
    private val refreshWorkerStarted = AtomicBoolean(false)
    private val mutableState = MutableStateFlow<McpClientState>(McpClientState.Connecting)
    private val mutableConfiguration = MutableStateFlow(initialConfiguration)

    val state: StateFlow<McpClientState> = mutableState.asStateFlow()
    val configuration: McpServerConfiguration
        get() = mutableConfiguration.value

    fun diagnostic(cause: Throwable): String = cause.toMcpDiagnostic(configuration.diagnosticSecrets())

    fun updateConfiguration(configuration: McpServerConfiguration) {
        mutableConfiguration.value = configuration
    }

    fun client(catalog: McpClientCatalog = McpClientCatalog()): McpClientImpl =
        McpClientImpl(owner = this, catalog = catalog)

    private fun updateSnapshotLocked(next: OwnerSnapshot) {
        snapshot.store(next)
        mutableState.value = next.state
    }

    /** Serializes publication against generation replacement and closure under the lifecycle mutex. */
    suspend fun publishIfCurrent(catalog: McpClientCatalog, publish: () -> Unit): Boolean =
        lifecycleMutex.withLock {
            val current = snapshot.load()
            val active = current.connection
            if (active == null || active.client !== catalog.sourceClient || current.state == McpClientState.Closed) {
                return@withLock false
            }
            publish()
            true
        }

    suspend fun reconnect() {
        reconnectMutex.withLock reconnect@{
            val (reconnectGeneration, previousClient) = lifecycleMutex.withLock {
                val current = snapshot.load()
                if (current.state == McpClientState.Closed) return@reconnect
                val nextGen = current.generation + 1L
                updateSnapshotLocked(OwnerSnapshot(nextGen, McpClientState.Connecting, connection = null))
                nextGen to current.connection?.client
            }
            previousClient?.closeSafely()

            val attempt = runConnectCancellable(reconnectGeneration) ?: return@reconnect

            when (attempt) {
                is ConnectionAttempt.Failed -> {
                    logger.warn {
                        "Failed to prepare MCP server $serverName: ${attempt.reason}. ${attempt.diagnostic}"
                    }
                    lifecycleMutex.withLock {
                        val current = snapshot.load()
                        if (current.generation == reconnectGeneration && current.state == McpClientState.Connecting) {
                            updateSnapshotLocked(
                                current.copy(state = McpClientState.Failed(attempt.reason, attempt.diagnostic)),
                            )
                        }
                    }
                }

                is ConnectionAttempt.Succeeded -> {
                    val active = ActiveConnection(attempt.client, attempt.transport)
                    val installed = lifecycleMutex.withLock {
                        val current = snapshot.load()
                        if (current.state == McpClientState.Closed || current.generation != reconnectGeneration) {
                            false
                        } else {
                            updateSnapshotLocked(current.copy(state = McpClientState.Connecting, connection = active))
                            true
                        }
                    }
                    if (!installed) {
                        attempt.client.closeSafely()
                        return@reconnect
                    }
                    if (attempt.transportClosed.value) {
                        val detail = attempt.transport.failureDiagnostic(attempt.transportError.value)
                        val staleToClose = lifecycleMutex.withLock {
                            val current = snapshot.load()
                            if (current.connection === active) {
                                updateSnapshotLocked(
                                    current.copy(
                                        state = McpClientState.Failed(McpClientFailureReason.ConnectionLost, detail),
                                        connection = null,
                                    ),
                                )
                                active.client
                            } else {
                                null
                            }
                        }
                        staleToClose?.closeSafely()
                        return@reconnect
                    }
                    withContext(NonCancellable) {
                        if (!publishCatalog(this@McpClientOwner, attempt.catalog)) {
                            close()
                            return@withContext
                        }
                        lifecycleMutex.withLock {
                            val current = snapshot.load()
                            if (current.connection === active && current.state == McpClientState.Connecting) {
                                updateSnapshotLocked(current.copy(state = McpClientState.Healthy))
                            }
                        }
                    }
                }
            }
        }
    }

    suspend fun <Value> call(
        block: suspend (Client) -> Value,
    ): McpClientCallResult<Value> {
        val current = snapshot.load()
        val connection = current.connection
        if (current.state != McpClientState.Healthy || connection == null) {
            return McpClientCallResult.Unavailable(current.state)
        }
        return runCatchingCancellable { block(connection.client) }.fold(
            onSuccess = { McpClientCallResult.Success(it) },
            onFailure = { failure ->
                if (failure.isConnectionLoss()) {
                    McpClientCallResult.Unavailable(markConnectionLost(connection, failure))
                } else {
                    McpClientCallResult.Failure(failure)
                }
            },
        )
    }

    suspend fun close() {
        val (client, connectJob) = lifecycleMutex.withLock {
            val current = snapshot.load()
            if (current.state == McpClientState.Closed) return
            updateSnapshotLocked(OwnerSnapshot(current.generation + 1L, McpClientState.Closed, connection = null))
            refreshTrigger.close()
            val job = activeConnectJob
            activeConnectJob = null
            current.connection?.client to job
        }
        withContext(NonCancellable) {
            try {
                connectJob?.cancel()
                client?.closeSafely()
            } finally {
                release()
            }
            connectJob?.join()
        }
    }

    private suspend fun markConnectionLost(connection: ActiveConnection, failure: Throwable): McpClientState {
        val failed = McpClientState.Failed(
            McpClientFailureReason.ConnectionLost,
            connection.transport.failureDiagnostic(failure),
        )
        return lifecycleMutex.withLock {
            val latest = snapshot.load()
            if (latest.connection === connection && latest.state == McpClientState.Healthy) {
                updateSnapshotLocked(latest.copy(state = failed))
                failed
            } else {
                latest.state
            }
        }
    }

    private suspend fun runConnectCancellable(generation: Long): ConnectionAttempt? {
        val connectJob = scope.async(start = CoroutineStart.LAZY) { openConnection() }
        val admitted = lifecycleMutex.withLock {
            val current = snapshot.load()
            if (current.state == McpClientState.Closed || current.generation != generation) {
                false
            } else {
                activeConnectJob = connectJob
                true
            }
        }
        if (!admitted) {
            connectJob.cancel()
            return null
        }
        connectJob.start()
        return try {
            connectJob.await()
        } catch (cancelled: CancellationException) {
            connectJob.cancel(cancelled)
            withContext(NonCancellable) { connectJob.join() }
            if (snapshot.load().state == McpClientState.Closed && currentCoroutineContext().isActive) null
            else throw cancelled
        } finally {
            withContext(NonCancellable) {
                lifecycleMutex.withLock {
                    if (activeConnectJob === connectJob) activeConnectJob = null
                }
            }
        }
    }

    private fun scheduleToolCatalogRefresh(client: Client) {
        if (snapshot.load().state == McpClientState.Closed) return
        refreshTrigger.trySend(client)
        if (refreshWorkerStarted.compareAndSet(expectedValue = false, newValue = true)) {
            scope.launch {
                for (targetClient in refreshTrigger) {
                    refreshToolCatalog(targetClient)
                }
            }
        }
    }

    private suspend fun refreshToolCatalog(client: Client) {
        reconnectMutex.withLock {
            val current = snapshot.load()
            val connection = current.connection
            if (current.state != McpClientState.Healthy || connection?.client !== client) return@withLock
            val refreshed = runCatchingCancellable { client.readCatalog().also(::validateCatalog) }
                .onFailure { failure ->
                    if (failure.isConnectionLoss()) markConnectionLost(connection, failure)
                    logger.warn {
                        "Failed to refresh MCP tool catalog for $serverName after tools/list_changed: ${diagnostic(failure)}"
                    }
                }
                .getOrNull()
                ?: return@withLock

            withContext(NonCancellable) {
                publishCatalog(this@McpClientOwner, refreshed)
            }
        }
    }

    private suspend fun openConnection(): ConnectionAttempt {
        val transport = runCatchingCancellable {
            openTransport { mutableConfiguration.value }
        }
            .getOrElse { failure ->
                val command = (configuration as? McpServerConfiguration.Stdio)
                    ?.let { "\nCommand: " + redactMcpDiagnostic(it.command, it.diagnosticSecrets()) }.orEmpty()
                return ConnectionAttempt.Failed(McpClientFailureReason.Transport, diagnostic(failure) + command)
            }
        val client = Client(Implementation(name = "kodex", version = GeneratedKodexApplicationVersion))
        client.setNotificationHandler<ToolListChangedNotification>(Method.Defined.NotificationsToolsListChanged) {
            scheduleToolCatalogRefresh(client)
            CompletableDeferred(Unit)
        }
        val transportClosed = MutableStateFlow(false)
        val transportError = MutableStateFlow<Throwable?>(null)
        transport.onError { transportError.value = it }
        transport.onClose {
            transportClosed.value = true
            connectionClosed(client, transport, transportError.value)
        }

        try {
            val initialized = runCatchingCancellable { client.connect(transport) }
            initialized.exceptionOrNull()?.let { failure ->
                client.closeSafely()
                return ConnectionAttempt.Failed(
                    McpClientFailureReason.Initialization,
                    transport.failureDiagnostic(failure, transportError.value),
                )
            }

            val catalog = runCatchingCancellable { client.readCatalog().also(::validateCatalog) }
                .getOrElse { failure ->
                    client.closeSafely()
                    return ConnectionAttempt.Failed(
                        McpClientFailureReason.ToolCatalog,
                        transport.failureDiagnostic(failure, transportError.value),
                    )
                }
            if (transportClosed.value) {
                client.closeSafely()
                return ConnectionAttempt.Failed(
                    reason = McpClientFailureReason.ConnectionLost,
                    diagnostic = transport.failureDiagnostic(transportError.value),
                )
            }
            return ConnectionAttempt.Succeeded(
                client = client,
                catalog = catalog,
                transport = transport,
                transportClosed = transportClosed,
                transportError = transportError,
            )
        } catch (cancellation: CancellationException) {
            client.closeSafely()
            throw cancellation
        }
    }

    private suspend fun Transport.failureDiagnostic(failure: Throwable?, transportError: Throwable? = null): String =
        listOfNotNull(
            failure?.let(::diagnostic),
            transportError?.takeUnless { it === failure || it === failure?.cause }?.let(::diagnostic),
            (this as? ProcessOwnedTransport)?.closeDiagnostic(),
        ).distinct().joinToString("\n").ifBlank { "The MCP transport closed." }

    private fun connectionClosed(client: Client, transport: Transport, error: Throwable?) {
        scope.launch {
            val detached = lifecycleMutex.withLock {
                val current = snapshot.load()
                if (current.connection?.client !== client) return@withLock null
                // A failed in-flight call may have published a richer diagnostic already.
                if (current.state is McpClientState.Failed) {
                    updateSnapshotLocked(current.copy(connection = null))
                    return@withLock null
                }
                current.connection
            } ?: return@launch
            val detail = transport.failureDiagnostic(error)
            lifecycleMutex.withLock {
                val current = snapshot.load()
                if (current.connection !== detached) return@withLock
                if (current.state is McpClientState.Failed) {
                    updateSnapshotLocked(current.copy(connection = null))
                    return@withLock
                }
                updateSnapshotLocked(
                    current.copy(
                        state = McpClientState.Failed(McpClientFailureReason.ConnectionLost, detail),
                        connection = null,
                    ),
                )
                logger.warn { "MCP server $serverName disconnected: $detail" }
            }
        }
    }

    private suspend fun Client.closeSafely() {
        withContext(NonCancellable) {
            runCatching { close() }
                .onFailure { failure ->
                    logger.warn { "Failed to close MCP server $serverName: ${diagnostic(failure)}" }
                }
        }
    }
}

private class ActiveConnection(
    val client: Client,
    val transport: Transport,
)

private data class OwnerSnapshot(
    val generation: Long = 0L,
    val state: McpClientState = McpClientState.Connecting,
    val connection: ActiveConnection? = null,
)

private fun validateCatalog(catalog: McpClientCatalog) {
    val names = catalog.tools.map { tool -> tool.name.trim() }
    require(names.none(String::isEmpty)) { "An MCP tool name must not be blank." }
    require(names.distinct().size == names.size) { "MCP tool names must be unique." }
}

private sealed interface ConnectionAttempt {
    data class Succeeded(
        val client: Client,
        val catalog: McpClientCatalog,
        val transport: Transport,
        val transportClosed: StateFlow<Boolean>,
        val transportError: StateFlow<Throwable?>,
    ) : ConnectionAttempt

    data class Failed(
        val reason: McpClientFailureReason,
        val diagnostic: String,
    ) : ConnectionAttempt
}

private suspend fun Client.readCatalog(): McpClientCatalog =
    McpClientCatalog(
        sourceClient = this,
        instructions = serverInstructions.orEmpty(),
        tools = listEveryTool(),
    )

private suspend fun Client.listEveryTool(): List<SdkTool> {
    if (serverCapabilities?.tools == null) return emptyList()
    return buildList {
        // `null` starts pagination and later marks its final page.
        var cursor: String? = null
        do {
            val page = listTools(ListToolsRequest(cursor?.let(::PaginatedRequestParams)))
            addAll(page.tools)
            cursor = page.nextCursor
        } while (cursor != null)
    }
}

private fun Throwable.isConnectionLoss(): Boolean =
    when (this) {
        is StreamableHttpError -> true
        is McpException ->
            code == RPCError.ErrorCode.CONNECTION_CLOSED ||
                cause?.isConnectionLoss() == true

        else -> cause?.isConnectionLoss() == true
    }

private val logger by lazy {
    KotlinLogging.logger {}.global()
}
