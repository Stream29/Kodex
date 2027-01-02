package io.github.stream29.kodex.mcp.impl

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.mcp.backend.McpBackgroundAdmission
import io.github.stream29.kodex.mcp.backend.McpHttpBinding
import io.github.stream29.kodex.mcp.contract.McpClient
import io.github.stream29.kodex.mcp.contract.McpClientFailureReason
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpOperationRejected
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.contract.McpTool
import io.github.stream29.kodex.mcp.contract.redactMcpDiagnostic
import io.github.stream29.kodex.mcp.stdio.ProcessOwnedTransport
import io.github.stream29.kodex.mcp.stdio.StdioAttemptState
import io.github.stream29.kodex.mcp.stdio.StdioCloseResult
import io.github.stream29.kodex.mcp.stdio.mergeDistinctFailure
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
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
    internal val owner: McpClientOwner,
    catalog: McpClientCatalog,
) : McpClient {
    override val serverName: String = owner.serverName
    val creationBinding: McpHttpBinding? = owner.creationBinding
    val isStdio: Boolean get() = owner.isStdio
    override val state: StateFlow<McpClientState> = owner.state
    private val sourceClient: Client? = catalog.sourceClient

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

    internal suspend fun reconnectManaged(validate: suspend () -> Unit) {
        owner.reconnectManaged(validate)
    }

    internal suspend fun awaitOrdinaryInitialFailure(): Boolean = owner.awaitOrdinaryInitialFailure()

    internal suspend fun <Value> call(
        block: suspend (Client) -> Value,
    ): McpClientCallResult<Value> = owner.call(sourceClient, block)
}

/** Logical enabled client retained while browser authentication is required or start is gated. */
internal class McpAuthenticationBlockedClient(
    override val serverName: String,
    val creationBinding: McpHttpBinding?,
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

internal class McpStaticStateClient(
    override val serverName: String,
    initialState: McpClientState,
    private val unavailableMessage: String,
    tools: List<McpTool> = emptyList(),
) : McpClient {
    override val state: StateFlow<McpClientState> = MutableStateFlow(initialState).asStateFlow()

    private val retainedTools: List<McpTool> = tools.map { tool ->
        object : McpTool by tool {
            override suspend fun call(arguments: JsonObject): CallToolResult =
                failureResult(unavailableMessage)
        }
    }

    override fun listTools(): List<McpTool> = retainedTools

    override suspend fun reconnect(): Unit = Unit
}

internal data class OwnerReleaseResult(
    val confirmed: Boolean,
    val failure: Throwable? = null,
    val diagnostic: String? = null,
)

/**
 * @property activeConnect The registered attempt, or null when none is registered.
 * @property ordinaryInitialFailure Null until a stdio initial attempt records its outcome under
 * [lifecycleMutex]. The first registration precedes client publication; manual attempts never overwrite it.
 */
@OptIn(ExperimentalAtomicApi::class, kotlinx.coroutines.DelicateCoroutinesApi::class)
internal class McpClientOwner(
    private val scope: CoroutineScope,
    val serverName: String,
    val creationBinding: McpHttpBinding?,
    initialConfiguration: McpServerConfiguration,
    val isStdio: Boolean,
    private val openTransport: suspend (StdioAttemptState, () -> McpServerConfiguration) -> Transport,
    private val publishCatalog: suspend (McpClientOwner, McpClientCatalog, onPublished: () -> Unit) -> Boolean,
    private val release: () -> Unit = {},
    private val isPublished: (McpClientOwner) -> Boolean,
    private val isBackgroundDispatchAllowed: () -> Boolean = { true },
    private val backgroundAdmission: McpBackgroundAdmission? = null,
) {
    private val lifecycleMutex = Mutex()
    private val reconnectMutex = Mutex()
    private val snapshot = AtomicReference(OwnerSnapshot())
    private var activeConnect: Job? = null
    private var ordinaryInitialFailure: Boolean? = null
    private val trackedCloses = mutableSetOf<Deferred<OwnerReleaseResult>>()
    private var unconfirmedStdioReason: String? = null
    private val closeResult = CompletableDeferred<OwnerReleaseResult>()
    private val closeStarted = AtomicBoolean(false)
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

    /**
     * Serializes catalog and Healthy publication against replacement and closure under lifecycleMutex.
     */
    suspend fun publishIfCurrent(
        catalog: McpClientCatalog,
        publish: () -> Unit,
        onPublished: () -> Unit = {},
    ): Boolean = lifecycleMutex.withLock {
        val current = snapshot.load()
        val active = current.connection
        if (active == null ||
            active.client !== catalog.sourceClient ||
            current.state == McpClientState.Closed ||
            active.transportClosed.value
        ) {
            return@withLock false
        }
        publish()
        onPublished()
        true
    }

    /**
     * Registers and starts the automatic initial connection attempt inside this owner.
     * Callers publish the client only after this registration so concurrent reconnect()
     * joins the same attempt rather than queuing a second start.
     */
    suspend fun startInitialConnect() {
        lifecycleMutex.withLock {
            val current = snapshot.load()
            if (current.state == McpClientState.Closed || activeConnect != null) return
            startConnectLocked(current)
        }
    }

    suspend fun awaitOrdinaryInitialFailure(): Boolean {
        if (!isStdio) return false
        val initial = lifecycleMutex.withLock {
            ordinaryInitialFailure?.let { return it }
            activeConnect ?: return false
        }
        initial.join()
        return lifecycleMutex.withLock { ordinaryInitialFailure == true }
    }

    suspend fun reconnect() {
        val existing = lifecycleMutex.withLock {
            val current = snapshot.load()
            if (current.state == McpClientState.Closed) return
            activeConnect
        }
        if (existing != null) {
            // Joining an in-flight automatic or manual attempt never cancels it on waiter cancel.
            existing.join()
            return
        }

        reconnectMutex.withLock reconnect@{
            val attempt = lifecycleMutex.withLock {
                val current = snapshot.load()
                if (current.state == McpClientState.Closed) return@reconnect
                val blockedReason = unconfirmedStdioReason
                if (isStdio && blockedReason != null) {
                    updateSnapshotLocked(
                        current.copy(state = McpClientState.Failed(McpClientFailureReason.Transport, blockedReason)),
                    )
                    return@reconnect
                }
                startConnectLocked(current)
            }
            try {
                attempt.join()
            } catch (cancelled: CancellationException) {
                attempt.cancel(cancelled)
                withContext(NonCancellable) { attempt.join() }
                throw cancelled
            }
        }
    }

    private fun unavailable(): Nothing =
        throw IllegalArgumentException(
            "MCP server '$serverName' is not connected.",
            McpOperationRejected.clientUnavailable(),
        )

    private suspend fun checkManagedAdmissionLocked(current: OwnerSnapshot) {
        currentCoroutineContext().ensureActive()
        if (closeStarted.load() || current.state == McpClientState.Closed || !isPublished(this)) {
            unavailable()
        }
    }

    suspend fun reconnectManaged(validate: suspend () -> Unit) {
        var closedInitially = false
        val existing = lifecycleMutex.withLock {
            val current = snapshot.load()
            if (current.state == McpClientState.Closed || closeStarted.load()) {
                closedInitially = true
                null
            } else {
                activeConnect
            }
        }
        if (closedInitially) {
            validate()
            currentCoroutineContext().ensureActive()
            unavailable()
        }
        if (existing != null) {
            validate()
            lifecycleMutex.withLock {
                checkManagedAdmissionLocked(snapshot.load())
            }
            // Joining an in-flight automatic or manual attempt never cancels it on waiter cancel.
            existing.join()
            return
        }

        reconnectMutex.withLock {
            validate()
            val attempt = lifecycleMutex.withLock {
                val current = snapshot.load()
                checkManagedAdmissionLocked(current)
                startConnectLocked(current)
            }
            try {
                attempt.join()
            } catch (cancelled: CancellationException) {
                attempt.cancel(cancelled)
                withContext(NonCancellable) { attempt.join() }
                throw cancelled
            }
        }
    }

    private fun startConnectLocked(current: OwnerSnapshot): Job {
        if (!isBackgroundDispatchAllowed()) {
            val generation = current.generation + 1L
            updateSnapshotLocked(
                OwnerSnapshot(
                    generation,
                    McpClientState.Failed(McpClientFailureReason.Transport, PresealedMcpConnectMessage),
                ),
            )
            return CompletableDeferred(Unit)
        }
        val backgroundLease = backgroundAdmission?.let { admission ->
            admission.tryEnterBackground() ?: run {
                val generation = current.generation + 1L
                updateSnapshotLocked(
                    OwnerSnapshot(
                        generation,
                        McpClientState.Failed(McpClientFailureReason.Transport, PresealedMcpConnectMessage),
                    ),
                )
                return CompletableDeferred(Unit)
            }
        }
        val generation = current.generation + 1L
        val previousClose = current.connection?.let(::beginCloseConnectionLocked)
        updateSnapshotLocked(OwnerSnapshot(generation, McpClientState.Connecting))
        // Enter even if already cancelled. Both opening and cleanup must reacquire lifecycleMutex.
        val job = try {
            scope.launch(start = CoroutineStart.ATOMIC) {
                val self = checkNotNull(currentCoroutineContext()[Job])
                var ordinaryFailure = false
                try {
                    ordinaryFailure = runAttempt(generation, previousClose)
                } finally {
                    withContext(NonCancellable) {
                        lifecycleMutex.withLock {
                            if (activeConnect !== self) return@withLock
                            val latest = snapshot.load()
                            if (isStdio && ordinaryInitialFailure == null) {
                                ordinaryInitialFailure = ordinaryFailure && self.isActive && unconfirmedStdioReason == null &&
                                    latest.generation == generation && latest.state is McpClientState.Failed
                            }
                            activeConnect = null
                            if (!self.isActive && latest.generation == generation &&
                                latest.state == McpClientState.Connecting && latest.connection == null
                            ) {
                                val reason = unconfirmedStdioReason ?: "Connection attempt cancelled."
                                updateSnapshotLocked(
                                    latest.copy(state = McpClientState.Failed(McpClientFailureReason.Transport, reason)),
                                )
                            }
                        }
                    }
                }
            }
        } catch (launchFailure: Throwable) {
            backgroundLease?.close()
            throw launchFailure
        }
        if (backgroundLease != null) {
            try {
                job.invokeOnCompletion { backgroundLease.close() }
            } catch (hookFailure: Throwable) {
                job.cancel()
                backgroundLease.close()
                throw hookFailure
            }
        }
        activeConnect = job
        return job
    }

    suspend fun <Value> call(
        expectedClient: Client?,
        block: suspend (Client) -> Value,
    ): McpClientCallResult<Value> {
        val current = snapshot.load()
        val connection = current.connection
        if (current.state != McpClientState.Healthy ||
            connection == null ||
            expectedClient == null ||
            connection.client !== expectedClient ||
            connection.transportClosed.value
        ) {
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
        closeAndAwaitRelease()
    }

    suspend fun closeAndAwaitRelease(): OwnerReleaseResult {
        if (closeStarted.compareAndSet(expectedValue = false, newValue = true)) {
            val (attempt, pendingCloses) = lifecycleMutex.withLock {
                val current = snapshot.load()
                updateSnapshotLocked(OwnerSnapshot(current.generation + 1L, McpClientState.Closed, connection = null))
                refreshTrigger.close()
                current.connection?.let(::beginCloseConnectionLocked)
                val connecting = activeConnect
                activeConnect = null
                connecting to trackedCloses.toList()
            }
            val result = withContext(NonCancellable) {
                var unconfirmed = false
                var unconfirmedDiag: String? = null
                var combinedFailure: Throwable? = null
                try {
                    attempt?.cancel()
                    attempt?.join()
                    val allCloses = lifecycleMutex.withLock {
                        (pendingCloses + trackedCloses).distinct()
                    }
                    for (closeJob in allCloses) {
                        val rel = runCatching { closeJob.await() }.getOrElse { error ->
                            OwnerReleaseResult(
                                confirmed = !isStdio,
                                failure = error,
                                diagnostic = diagnostic(error),
                            )
                        }
                        if (isStdio && !rel.confirmed) {
                            unconfirmed = true
                            if (unconfirmedDiag == null) unconfirmedDiag = rel.diagnostic
                        }
                        combinedFailure = mergeDistinctFailure(combinedFailure, rel.failure)
                    }
                    val blockedReason = lifecycleMutex.withLock { unconfirmedStdioReason }
                    if (isStdio && blockedReason != null) {
                        unconfirmed = true
                        if (unconfirmedDiag == null) unconfirmedDiag = blockedReason
                    }
                } finally {
                    val releaseErr = runCatching { release() }.exceptionOrNull()
                    if (releaseErr != null) {
                        combinedFailure = mergeDistinctFailure(combinedFailure, releaseErr)
                    }
                }
                OwnerReleaseResult(
                    confirmed = !isStdio || !unconfirmed,
                    failure = if (unconfirmed) {
                        combinedFailure ?: IllegalStateException(
                            unconfirmedDiag ?: "Stdio MCP server '$serverName' release could not be confirmed.",
                        )
                    } else {
                        null
                    },
                    diagnostic = unconfirmedDiag,
                )
            }
            closeResult.complete(result)
        }
        return closeResult.await()
    }

    private fun beginCloseConnectionLocked(active: ActiveConnection): Deferred<OwnerReleaseResult> {
        active.closeDeferred.load()?.let { return it }
        val deferred = CompletableDeferred<OwnerReleaseResult>()
        if (!active.closeDeferred.compareAndSet(null, deferred)) {
            return checkNotNull(active.closeDeferred.load())
        }
        trackedCloses += deferred
        scope.launch(start = CoroutineStart.ATOMIC) {
            val outcome = withContext(NonCancellable) {
                val sdkErr = runCatching { active.client.close() }.exceptionOrNull()
                val transportResult: StdioCloseResult? = when (val transport = active.transport) {
                    is ProcessOwnedTransport -> transport.closeAndAwaitResult()
                    else -> {
                        val tErr = runCatching { transport.close() }.exceptionOrNull()
                        if (tErr == null) null else StdioCloseResult(
                            diagnostic = diagnostic(tErr),
                            releaseConfirmed = true,
                            cleanupFailure = tErr,
                        )
                    }
                }
                val confirmed = !isStdio || (transportResult?.releaseConfirmed == true)
                val combinedFailure = mergeDistinctFailure(transportResult?.cleanupFailure, sdkErr)
                if (isStdio && !confirmed) {
                    val reason = transportResult?.diagnostic?.takeIf(String::isNotBlank)
                        ?: combinedFailure?.let(::diagnostic)
                        ?: "Previous stdio MCP process release could not be confirmed."
                    lifecycleMutex.withLock {
                        if (unconfirmedStdioReason == null) unconfirmedStdioReason = reason
                    }
                }
                OwnerReleaseResult(
                    confirmed = confirmed,
                    failure = if (!confirmed) combinedFailure else null,
                    diagnostic = transportResult?.diagnostic,
                )
            }
            deferred.complete(outcome)
            withContext(NonCancellable) {
                lifecycleMutex.withLock { trackedCloses.remove(deferred) }
            }
        }
        return deferred
    }

    private suspend fun markConnectionLost(connection: ActiveConnection, failure: Throwable): McpClientState {
        val initialDetail = diagnostic(failure)
        val failed = McpClientState.Failed(McpClientFailureReason.ConnectionLost, initialDetail)
        val closeJob = lifecycleMutex.withLock {
            val latest = snapshot.load()
            if (latest.connection === connection) {
                val nextState = if (latest.state is McpClientState.Failed) latest.state else failed
                updateSnapshotLocked(latest.copy(state = nextState, connection = null))
                val close = beginCloseConnectionLocked(connection)
                scope.launch(start = CoroutineStart.ATOMIC) {
                    val rel = close.await()
                    val fullDetail = listOfNotNull(
                        initialDetail,
                        rel.diagnostic,
                    ).distinct().joinToString("\n")
                    lifecycleMutex.withLock {
                        val current = snapshot.load()
                        if (current.generation == latest.generation &&
                            current.state is McpClientState.Failed &&
                            current.state.reason == McpClientFailureReason.ConnectionLost
                        ) {
                            updateSnapshotLocked(
                                current.copy(state = McpClientState.Failed(McpClientFailureReason.ConnectionLost, fullDetail)),
                            )
                        }
                    }
                }
                nextState to close
            } else {
                latest.state to null
            }
        }
        return closeJob.first
    }

    private fun scheduleToolCatalogRefresh(client: Client) {
        if (snapshot.load().state == McpClientState.Closed || !isBackgroundDispatchAllowed()) return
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
        if (!isBackgroundDispatchAllowed()) return
        val backgroundLease = backgroundAdmission?.let { admission ->
            admission.tryEnterBackground() ?: return
        }
        try {
            reconnectMutex.withLock {
                if (!isBackgroundDispatchAllowed()) return@withLock
                val current = snapshot.load()
                val connection = current.connection
                if (current.state != McpClientState.Healthy ||
                    connection?.client !== client ||
                    connection.transportClosed.value
                ) {
                    return@withLock
                }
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
                    publishCatalog(this@McpClientOwner, refreshed) {}
                }
            }
        } finally {
            backgroundLease?.close()
        }
    }

    /**
     * @param previousClose Null when there was no installed connection to release first.
     * @return True only for a published startup, handshake or catalog failure after confirmed cleanup.
     */
    private suspend fun runAttempt(
        generation: Long,
        previousClose: Deferred<OwnerReleaseResult>?,
    ): Boolean {
        if (previousClose != null) {
            val prevRelease = withContext(NonCancellable) { previousClose.await() }
            if (isStdio && !prevRelease.confirmed) {
                val reason = prevRelease.diagnostic?.takeIf(String::isNotBlank)
                    ?: prevRelease.failure?.let(::diagnostic)
                    ?: "Previous stdio MCP process release could not be confirmed."
                recordUnconfirmedAndFail(generation, reason)
                return false
            }
        }

        lifecycleMutex.withLock {
            val current = snapshot.load()
            if (current.state == McpClientState.Closed || current.generation != generation) return false
            val blocked = unconfirmedStdioReason
            if (isStdio && blocked != null) {
                updateSnapshotLocked(
                    current.copy(state = McpClientState.Failed(McpClientFailureReason.Transport, blocked)),
                )
                return false
            }
        }
        currentCoroutineContext().ensureActive()

        val attemptState = StdioAttemptState()
        val transport = try {
            openTransport(attemptState) { mutableConfiguration.value }
        } catch (cancelled: CancellationException) {
            val release = withContext(NonCancellable) { attemptState.awaitRelease() }
            if (isStdio && release != null && !release.releaseConfirmed) {
                val reason = release.diagnostic
                recordUnconfirmedAndFail(generation, reason)
            } else {
                publishFailureIfCurrent(
                    generation,
                    McpClientFailureReason.Transport,
                    "Connection attempt cancelled." + (release?.diagnostic?.let { "\n$it" }.orEmpty()),
                )
            }
            throw cancelled
        } catch (failure: Throwable) {
            if (failure is Error) {
                if (isStdio) {
                    val release = withContext(NonCancellable) { attemptState.awaitRelease() }
                    if (release != null && !release.releaseConfirmed) {
                        recordUnconfirmedAndFail(generation, release.diagnostic)
                    }
                }
                throw failure
            }
            val release = withContext(NonCancellable) { attemptState.awaitRelease() }
            val command = (configuration as? McpServerConfiguration.Stdio)
                ?.let { "\nCommand: " + redactMcpDiagnostic(it.command, it.diagnosticSecrets()) }.orEmpty()
            val merged = mergeDistinctFailure(failure, release?.cleanupFailure) ?: failure
            val detail = listOfNotNull(
                diagnostic(merged) + command,
                release?.diagnostic,
            ).distinct().joinToString("\n")
            if (isStdio && release != null && !release.releaseConfirmed) {
                recordUnconfirmedAndFail(generation, detail)
                return false
            }
            return publishFailureIfCurrent(generation, McpClientFailureReason.Transport, detail)
        }

        val client = Client(Implementation(name = "kodex", version = GeneratedKodexApplicationVersion))
        val transportClosed = MutableStateFlow(false)
        val transportError = MutableStateFlow<Throwable?>(null)
        val active = ActiveConnection(client, transport, transportClosed, transportError)
        client.setNotificationHandler<ToolListChangedNotification>(Method.Defined.NotificationsToolsListChanged) {
            scheduleToolCatalogRefresh(client)
            CompletableDeferred(Unit)
        }
        transport.onError { transportError.value = it }
        transport.onClose {
            transportClosed.value = true
            connectionClosed(generation, active, transportError.value)
        }

        suspend fun failBeforeInstall(reason: McpClientFailureReason, failure: Throwable): Boolean {
            val rel = closeActiveAndWait(active)
            val detail = formatAttemptFailure(failure, transportError.value, rel)
            if (isStdio && !rel.confirmed) {
                recordUnconfirmedAndFail(generation, detail)
                return false
            }
            return publishFailureIfCurrent(generation, reason, detail) && failure !is Error
        }

        var installed = false
        var published = false
        try {
            currentCoroutineContext().ensureActive()
            val initialized = runCatchingCancellable { client.connect(transport) }
            initialized.exceptionOrNull()?.let { failure ->
                return failBeforeInstall(McpClientFailureReason.Initialization, failure)
            }

            val catalog = runCatchingCancellable { client.readCatalog().also(::validateCatalog) }
                .getOrElse { failure ->
                    return failBeforeInstall(McpClientFailureReason.ToolCatalog, failure)
                }

            if (transportClosed.value) {
                val rel = closeActiveAndWait(active)
                val detail = formatAttemptFailure(transportError.value, null, rel)
                if (isStdio && !rel.confirmed) {
                    recordUnconfirmedAndFail(generation, detail)
                } else {
                    publishFailureIfCurrent(generation, McpClientFailureReason.ConnectionLost, detail)
                }
                return false
            }

            currentCoroutineContext().ensureActive()
            installed = lifecycleMutex.withLock {
                val current = snapshot.load()
                if (current.state == McpClientState.Closed ||
                    current.generation != generation ||
                    transportClosed.value
                ) {
                    false
                } else {
                    updateSnapshotLocked(current.copy(state = McpClientState.Connecting, connection = active))
                    true
                }
            }
            if (!installed) {
                val rel = closeActiveAndWait(active)
                if (isStdio && !rel.confirmed) {
                    recordUnconfirmedAndFail(generation, formatAttemptFailure(transportError.value, null, rel))
                } else if (transportClosed.value) {
                    publishFailureIfCurrent(
                        generation,
                        McpClientFailureReason.ConnectionLost,
                        formatAttemptFailure(transportError.value, null, rel),
                    )
                }
                return false
            }

            currentCoroutineContext().ensureActive()
            published = publishCatalog(this@McpClientOwner, catalog) {
                val current = snapshot.load()
                if (current.connection === active && current.state == McpClientState.Connecting) {
                    updateSnapshotLocked(current.copy(state = McpClientState.Healthy))
                }
            }
            if (!published) {
                val rel = closeActiveAndWait(active)
                val detail = formatAttemptFailure(transportError.value, null, rel)
                if (isStdio && !rel.confirmed) {
                    recordUnconfirmedAndFail(generation, detail)
                } else {
                    publishFailureIfCurrent(generation, McpClientFailureReason.ConnectionLost, detail)
                }
            }
        } catch (cancelled: CancellationException) {
            if (!published) {
                val rel = closeActiveAndWait(active)
                if (isStdio && !rel.confirmed) {
                    recordUnconfirmedAndFail(generation, formatAttemptFailure(cancelled, transportError.value, rel))
                } else {
                    publishFailureIfCurrent(
                        generation,
                        McpClientFailureReason.Transport,
                        formatAttemptFailure(cancelled, transportError.value, rel),
                    )
                }
            }
            throw cancelled
        } catch (failure: Throwable) {
            if (!published) {
                val rel = closeActiveAndWait(active)
                if (isStdio && !rel.confirmed) {
                    recordUnconfirmedAndFail(generation, formatAttemptFailure(failure, transportError.value, rel))
                } else {
                    publishFailureIfCurrent(
                        generation,
                        McpClientFailureReason.Transport,
                        formatAttemptFailure(failure, transportError.value, rel),
                    )
                }
            }
            if (failure is Error) throw failure
        }
        return false
    }

    private suspend fun closeActiveAndWait(active: ActiveConnection): OwnerReleaseResult =
        withContext(NonCancellable) {
            val closeJob = lifecycleMutex.withLock {
                val current = snapshot.load()
                if (current.connection === active) {
                    updateSnapshotLocked(current.copy(connection = null))
                }
                beginCloseConnectionLocked(active)
            }
            closeJob.await()
        }

    private suspend fun recordUnconfirmedAndFail(generation: Long, reason: String) {
        withContext(NonCancellable) {
            lifecycleMutex.withLock {
                if (unconfirmedStdioReason == null) unconfirmedStdioReason = reason
                val current = snapshot.load()
                if (current.generation == generation && current.state != McpClientState.Closed) {
                    updateSnapshotLocked(
                        current.copy(
                            state = McpClientState.Failed(McpClientFailureReason.Transport, reason),
                            connection = null,
                        ),
                    )
                }
            }
        }
    }

    private suspend fun publishFailureIfCurrent(
        generation: Long,
        reason: McpClientFailureReason,
        detail: String,
    ): Boolean = withContext(NonCancellable) {
        lifecycleMutex.withLock {
            val current = snapshot.load()
            if (current.generation != generation || current.state != McpClientState.Connecting) return@withLock false
            logger.warn { "Failed to prepare MCP server $serverName: $reason. $detail" }
            updateSnapshotLocked(
                current.copy(state = McpClientState.Failed(reason, detail), connection = null),
            )
            true
        }
    }

    private fun formatAttemptFailure(
        failure: Throwable?,
        transportError: Throwable?,
        release: OwnerReleaseResult,
    ): String {
        val merged = mergeDistinctFailure(failure, release.failure)
        return listOfNotNull(
            merged?.let(::diagnostic),
            transportError?.takeUnless { it === failure || it === failure?.cause }?.let(::diagnostic),
            release.diagnostic,
        ).distinct().joinToString("\n").ifBlank { "The MCP transport closed." }
    }

    private fun connectionClosed(generation: Long, active: ActiveConnection, error: Throwable?) {
        scope.launch(start = CoroutineStart.ATOMIC) {
            val shouldClose = lifecycleMutex.withLock {
                val current = snapshot.load()
                if (current.generation != generation || current.connection !== active) return@withLock null
                // Revoke dispatch eligibility immediately while retaining the published catalog.
                val nextState = if (current.state is McpClientState.Failed) {
                    current.state
                } else {
                    McpClientState.Failed(
                        McpClientFailureReason.ConnectionLost,
                        error?.let(::diagnostic) ?: "The MCP transport closed.",
                    )
                }
                updateSnapshotLocked(current.copy(state = nextState, connection = null))
                beginCloseConnectionLocked(active)
            } ?: return@launch
            val rel = withContext(NonCancellable) { shouldClose.await() }
            val detail = formatAttemptFailure(error, null, rel)
            lifecycleMutex.withLock {
                val current = snapshot.load()
                if (current.generation == generation &&
                    current.state is McpClientState.Failed &&
                    current.state.reason == McpClientFailureReason.ConnectionLost
                ) {
                    updateSnapshotLocked(
                        current.copy(state = McpClientState.Failed(McpClientFailureReason.ConnectionLost, detail)),
                    )
                    logger.warn { "MCP server $serverName disconnected: $detail" }
                }
            }
        }
    }
}

@OptIn(ExperimentalAtomicApi::class)
private class ActiveConnection(
    val client: Client,
    val transport: Transport,
    val transportClosed: MutableStateFlow<Boolean>,
    val transportError: MutableStateFlow<Throwable?>,
    val closeDeferred: AtomicReference<Deferred<OwnerReleaseResult>?> = AtomicReference(null),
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

private const val PresealedMcpConnectMessage: String =
    "MCP background connect is pre-sealed for upgrade."

private val logger by lazy {
    KotlinLogging.logger {}.global()
}
