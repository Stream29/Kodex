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
import io.github.stream29.kodex.mcp.contract.McpSettings
import io.github.stream29.kodex.mcp.contract.McpTool
import io.github.stream29.kodex.mcp.contract.formatMcpDiagnostic
import io.github.stream29.kodex.mcp.contract.mcpCommandDiagnosticSecrets
import io.github.stream29.kodex.mcp.backend.ManagedMcpService
import io.github.stream29.kodex.mcp.backend.awaitOrdinaryStdioInitialFailure
import io.github.stream29.kodex.mcp.backend.createMcpService
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.utils.shellclient.HostShellClient
import io.github.stream29.kodex.utils.shellclient.ShellClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlinx.serialization.json.JsonObject
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

private val StdioMcpHostLogger = KotlinLogging.logger {}

/** Admitted snapshot captured right after DispatchCall tryAdmit and before callsScope scheduling. */
internal interface AdmittedMcpCall<out Result> {
    suspend fun execute(): Result
    fun abortIfUnused()
}

/** Persists hosted stdio MCP servers across WebSocket reconnects for the daemon's lifetime. */
@OptIn(ExperimentalAtomicApi::class, kotlinx.coroutines.DelicateCoroutinesApi::class)
internal class ClientAgentStdioMcpHost(
    daemonScope: CoroutineScope,
    private val environmentId: EnvironmentId,
    private val userHome: Path?,
    private val shellClientFactory: (CoroutineScope) -> HostShellClient = { it.ShellClient() },
) {
    private val hostScope = daemonScope.supervisorChildScope()
    private val sharedShellClient = lazy {
        if (hostState.value.sealed) {
            throw CancellationException("Stdio MCP host is shutting down.")
        }
        shellClientFactory(hostScope)
    }
    private val hostState = MutableStateFlow(HostState())
    private val changes = Channel<Unit>(Channel.CONFLATED)
    private val catalogSequence = MutableStateFlow(0L)
    private var nextSyncNonce: Long = 0L

    init {
        hostScope.launch {
            var lastSentSyncNonce = -1L
            var lastPush: EnvironmentControlFrame.McpStdioStatePush? = null
            for (ignored in changes) {
                val snapshot = hostState.value
                val session = snapshot.session ?: continue
                val config = snapshot.applied ?: continue
                if (config.session !== session || snapshot.sealed) continue
                val push = EnvironmentControlFrame.McpStdioStatePush(
                    generation = session.generation,
                    revision = config.revision,
                    servers = config.servers.mapValues { (_, server) -> server.state.value },
                )
                val latest = hostState.value
                if ((lastSentSyncNonce != config.syncNonce || push != lastPush) &&
                    !latest.sealed &&
                    latest.session === session &&
                    latest.applied === config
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

    /** Binds the currently welcomed WebSocket session to receive state pushes unless already sealed. */
    fun attachSession(
        generation: ConnectionGeneration,
        sendState: suspend (EnvironmentControlFrame.McpStdioStatePush) -> Unit,
    ) {
        val binding = SessionBinding(generation, sendState)
        hostState.update { state ->
            if (state.sealed) state else state.copy(session = binding)
        }
    }

    /** Detaches a closing WebSocket session without stopping already-hosted stdio servers. */
    fun detachSession(generation: ConnectionGeneration) {
        hostState.update { state ->
            if (state.session?.generation == generation) state.copy(session = null) else state
        }
    }

    /** Called by the active session's single frame reader, never by jobs handling concurrent dispatches. */
    fun apply(frame: EnvironmentControlFrame.McpStdioConfigSync) {
        val toRetire = mutableListOf<HostedServer>()
        val toStart = mutableListOf<HostedServer>()
        var changed = false
        hostState.update { state ->
            toRetire.clear()
            toStart.clear()
            changed = false
            val session = state.session
            if (state.sealed || session == null || frame.generation != session.generation) return@update state
            val previous = state.applied
            // The backend can reuse a generation after restarting; revisions belong to this binding.
            if (previous != null && previous.session === session && frame.revision < previous.revision) {
                return@update state
            }

            val previousServers = previous?.servers.orEmpty()
            val nextGates = state.nameGates.toMutableMap()
            val nextRetirements = state.retirements.toMutableList()
            for ((name, oldServer) in previousServers) {
                if (frame.servers[name] != oldServer.spec) {
                    toRetire += oldServer
                    val gate = state.nameGates[name]
                    // Only an admitted predecessor becomes the release gate for future namesakes.
                    if (gate?.admittedServer === oldServer) {
                        nextRetirements += oldServer.retirementResult
                        nextGates[name] = gate.copy(admittedServer = null, lastRetirement = oldServer.retirementResult)
                    }
                }
            }
            val nextServers = mutableMapOf<String, HostedServer>()
            for ((name, spec) in frame.servers) {
                val retained = previousServers[name]?.takeIf { it.spec == spec }
                if (retained != null) {
                    nextServers[name] = retained
                } else {
                    val gate = nextGates[name]
                    val server = HostedServer(
                        name = name,
                        spec = spec,
                        predecessor = gate?.lastRetirement,
                        initialUnconfirmed = gate?.unconfirmedFailure,
                    )
                    nextServers[name] = server
                    toStart += server
                }
            }
            changed = true
            state.copy(
                applied = AppliedConfig(session, frame.revision, ++nextSyncNonce, nextServers),
                nameGates = nextGates,
                retirements = nextRetirements,
            )
        }
        toRetire.forEach { it.beginRetirement() }
        toStart.forEach { it.start() }
        if (changed) changes.trySend(Unit)
    }

    /**
     * Seals the host non-blockingly and initiates parallel retirement of all active slots
     * without closing the shared shell client or cancelling `hostScope` before retirements finish.
     */
    fun releaseConfigurationNow() {
        val toRetire = mutableListOf<HostedServer>()
        hostState.update { state ->
            toRetire.clear()
            val servers = state.applied?.servers?.values.orEmpty()
            toRetire.addAll(servers)
            val nextRetirements = state.retirements.toMutableList()
            for (server in servers) {
                if (state.nameGates[server.name]?.admittedServer === server) {
                    nextRetirements += server.retirementResult
                }
            }
            state.copy(
                sealed = true,
                session = null,
                applied = null,
                retirements = nextRetirements.distinct(),
            )
        }
        changes.close()
        toRetire.forEach { it.beginRetirement() }
    }

    /** Stops and joins all hosted stdio slots and retirements before closing the shared shell client. */
    suspend fun releaseConfigurationAndJoin(): Throwable? = withContext(NonCancellable) {
        var failure: Throwable? = null
        try {
            try {
                releaseConfigurationNow()
            } catch (cause: Throwable) {
                failure = mergeMcpCleanupFailure(failure, cause)
            }
            while (true) {
                val pending = hostState.value.retirements
                if (pending.isEmpty()) break
                for (retirement in pending) {
                    val releaseErr = try {
                        retirement.await()
                    } catch (cause: Throwable) {
                        cause
                    }
                    if (releaseErr != null) {
                        failure = mergeMcpCleanupFailure(failure, releaseErr)
                    }
                }
                hostState.update { state ->
                    state.copy(retirements = state.retirements.filterNot { it in pending })
                }
            }
            val unconfirmed = hostState.value.nameGates.values.mapNotNull { it.unconfirmedFailure }
            for (detail in unconfirmed) {
                failure = mergeMcpCleanupFailure(failure, IllegalStateException(detail))
            }
            if (sharedShellClient.isInitialized()) {
                try {
                    sharedShellClient.value.close()
                } catch (cause: Throwable) {
                    failure = mergeMcpCleanupFailure(failure, cause)
                }
            }
        } finally {
            try {
                hostScope.cancel()
                hostScope.coroutineContext[Job]?.join()
            } catch (cause: Throwable) {
                failure = mergeMcpCleanupFailure(failure, cause)
            }
        }
        failure
    }

    /** Synchronously captures binding, concrete slot, client, and tool before callsScope scheduling. */
    fun admitToolCall(
        operation: EnvironmentOperation.McpCallTool,
    ): AdmittedMcpCall<EnvironmentOperationResult.McpCallToolOutput> {
        val snapshot = hostState.value
        val session = snapshot.session
        if (snapshot.sealed || session == null) {
            return RejectedMcpCall("Stdio MCP server '${operation.serverName}' is not configured in this session.")
        }
        val config = snapshot.applied?.takeIf { it.session === session }
            ?: return RejectedMcpCall("Stdio MCP server '${operation.serverName}' is not configured in this session.")
        val server = config.servers[operation.serverName]
            ?: return RejectedMcpCall("Stdio MCP server '${operation.serverName}' is not configured in this session.")
        val slotState = server.state.value.state
        if (slotState != McpClientState.Healthy) {
            return RejectedMcpCall("Stdio MCP server '${operation.serverName}' is not healthy ($slotState).")
        }
        val client = server.service.value?.clients?.value?.get(operation.serverName)
            ?: return RejectedMcpCall("Stdio MCP server '${operation.serverName}' is not available ($slotState).")
        val clientState = client.state.value
        if (clientState != McpClientState.Healthy) {
            return RejectedMcpCall("Stdio MCP server '${operation.serverName}' is not healthy ($clientState).")
        }
        val tool = client.listTools().firstOrNull { it.toolName == operation.toolName }
            ?: return RejectedMcpCall("Stdio MCP server '${operation.serverName}' has no tool '${operation.toolName}'.")
        return AdmittedToolCall(session, server, tool, operation.arguments)
    }

    /** Synchronously captures binding, concrete slot, and coalesced attempt before callsScope scheduling. */
    fun admitReconnect(
        operation: EnvironmentOperation.McpReconnect,
    ): AdmittedMcpCall<EnvironmentOperationResult.McpReconnectOutput> {
        val snapshot = hostState.value
        val session = snapshot.session
        if (snapshot.sealed || session == null) {
            return RejectedMcpCall("Stdio MCP server '${operation.serverName}' is not configured in this session.")
        }
        val config = snapshot.applied?.takeIf { it.session === session }
            ?: return RejectedMcpCall("Stdio MCP server '${operation.serverName}' is not configured in this session.")
        val server = config.servers[operation.serverName]
            ?: return RejectedMcpCall("Stdio MCP server '${operation.serverName}' is not configured in this session.")

        server.activeReconnect.load()?.let { inFlight ->
            return AdmittedReconnectWait(session, server, inFlight)
        }
        if (!server.initialAttempt.isCompleted) {
            return AdmittedReconnectWait(session, server, server.initialAttempt)
        }
        while (true) {
            val existing = server.activeReconnect.load()
            if (existing != null) return AdmittedReconnectWait(session, server, existing)
            val created = CompletableDeferred<Result<Unit>>()
            if (server.activeReconnect.compareAndSet(null, created)) {
                return AdmittedReconnectInitiator(session, server, created)
            }
        }
    }

    private fun isSlotCurrent(session: SessionBinding, server: HostedServer): Boolean {
        val latest = hostState.value
        return !latest.sealed &&
            latest.session === session &&
            latest.applied?.session === session &&
            latest.applied.servers[server.name] === server
    }

    private fun recordUnconfirmedFailure(name: String, diagnostic: String) {
        hostState.update { state ->
            val gate = state.nameGates[name] ?: NameGate()
            if (gate.unconfirmedFailure != null) state
            else state.copy(nameGates = state.nameGates + (name to gate.copy(unconfirmedFailure = diagnostic)))
        }
    }

    private fun clearRetirementIfSame(name: String, retirement: Deferred<Throwable?>, releaseErr: Throwable?) {
        hostState.update { state ->
            val gate = state.nameGates[name] ?: return@update state
            if (gate.lastRetirement !== retirement) return@update state
            if (releaseErr != null && gate.unconfirmedFailure == null) return@update state
            val gates = if (gate.admittedServer == null && gate.unconfirmedFailure == null) {
                state.nameGates - name
            } else {
                state.nameGates + (name to gate.copy(lastRetirement = null))
            }
            state.copy(nameGates = gates)
        }
    }

    private inner class AdmittedToolCall(
        private val session: SessionBinding,
        private val server: HostedServer,
        private val tool: McpTool,
        private val arguments: JsonObject,
    ) : AdmittedMcpCall<EnvironmentOperationResult.McpCallToolOutput> {
        override suspend fun execute(): EnvironmentOperationResult.McpCallToolOutput {
            check(isSlotCurrent(session, server)) {
                "Stdio MCP server '${server.name}' slot is no longer active in this session."
            }
            val request = server.scope.async {
                check(isSlotCurrent(session, server)) {
                    "Stdio MCP server '${server.name}' slot is no longer active in this session."
                }
                EnvironmentOperationResult.McpCallToolOutput(tool.call(arguments))
            }
            return awaitSlotRequest(server.name, request)
        }

        override fun abortIfUnused() = Unit
    }

    private inner class AdmittedReconnectWait(
        private val session: SessionBinding,
        private val server: HostedServer,
        private val attempt: Deferred<Result<Unit>>,
    ) : AdmittedMcpCall<EnvironmentOperationResult.McpReconnectOutput> {
        override suspend fun execute(): EnvironmentOperationResult.McpReconnectOutput {
            check(isSlotCurrent(session, server)) {
                "Stdio MCP server '${server.name}' slot is no longer active in this session."
            }
            try {
                attempt.await().getOrThrow()
            } catch (_: CancellationException) {
                interruptedSlotRequest(server.name)
            }
            return EnvironmentOperationResult.McpReconnectOutput
        }

        override fun abortIfUnused() = Unit
    }

    private inner class AdmittedReconnectInitiator(
        private val session: SessionBinding,
        private val server: HostedServer,
        private val attempt: CompletableDeferred<Result<Unit>>,
    ) : AdmittedMcpCall<EnvironmentOperationResult.McpReconnectOutput> {
        override suspend fun execute(): EnvironmentOperationResult.McpReconnectOutput {
            try {
                check(isSlotCurrent(session, server)) {
                    "Stdio MCP server '${server.name}' slot is no longer active in this session."
                }
                val request = server.scope.async {
                    val client = server.service.value?.clients?.value?.get(server.name)
                        ?: error("Stdio MCP server '${server.name}' is not available (${server.state.value.state}).")
                    client.reconnect()
                }
                awaitSlotRequest(server.name, request)
            } catch (failure: Throwable) {
                settle { Result.failure(failure) }
                throw failure
            }
            settle { Result.success(Unit) }
            return EnvironmentOperationResult.McpReconnectOutput
        }

        override fun abortIfUnused() {
            settle { Result.failure(CancellationException("Reconnect dispatch aborted.")) }
        }

        private inline fun settle(result: () -> Result<Unit>) {
            // A resumed waiter may immediately request a new reconnect.
            if (server.activeReconnect.compareAndSet(attempt, null)) attempt.complete(result())
        }
    }

    private suspend fun interruptedSlotRequest(name: String): Nothing {
        currentCoroutineContext().ensureActive()
        error("Stdio MCP request for '$name' was interrupted; the outcome may be unknown.")
    }

    private suspend fun <T> awaitSlotRequest(name: String, request: Deferred<T>): T {
        try {
            return request.await()
        } catch (cancelled: CancellationException) {
            request.cancel(cancelled)
            interruptedSlotRequest(name)
        } finally {
            withContext(NonCancellable) {
                request.cancel()
                request.join()
            }
        }
    }

    private class RejectedMcpCall(private val message: String) : AdmittedMcpCall<Nothing> {
        override suspend fun execute(): Nothing = error(message)
        override fun abortIfUnused() = Unit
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

    private data class NameGate(
        val admittedServer: HostedServer? = null,
        val lastRetirement: Deferred<Throwable?>? = null,
        val unconfirmedFailure: String? = null,
    )

    private data class HostState(
        val sealed: Boolean = false,
        val session: SessionBinding? = null,
        val applied: AppliedConfig? = null,
        val nameGates: Map<String, NameGate> = emptyMap(),
        val retirements: List<Deferred<Throwable?>> = emptyList(),
    )

    private inner class HostedServer(
        val name: String,
        val spec: StdioMcpSpec,
        private val predecessor: Deferred<Throwable?>?,
        private val initialUnconfirmed: String?,
    ) {
        // Independent, immutable-identity service slots prevent slow initialization from
        // blocking other servers and prevent older clients from being reported under a replacement.
        val scope = hostScope.supervisorChildScope()
        val state = MutableStateFlow(RemoteStdioMcpState(McpClientState.Connecting, 0, emptyList()))
        val service = MutableStateFlow<ManagedMcpService?>(null)
        val initialAttempt = CompletableDeferred<Result<Unit>>()
        val activeReconnect = AtomicReference<CompletableDeferred<Result<Unit>>?>(null)
        val retirementResult = CompletableDeferred<Throwable?>()
        private val retirementStarted = AtomicBoolean(false)
        private val localReleaseFailure = AtomicReference<Throwable?>(null)
        private var lifecycleJob: Job? = null

        fun start() {
            lifecycleJob = scope.launch(start = CoroutineStart.ATOMIC) {
                var localService: ManagedMcpService? = null
                val secrets = mcpCommandDiagnosticSecrets(spec.command)
                try {
                    if (initialUnconfirmed != null) {
                        reportUnconfirmed(initialUnconfirmed)
                        return@launch
                    }
                    if (predecessor != null) {
                        val prevFailure = predecessor.await()
                        if (prevFailure != null) {
                            val detail = "Previous stdio MCP server '$name' release could not be confirmed: " +
                                formatMcpDiagnostic(prevFailure, secrets)
                            recordUnconfirmedFailure(name, detail)
                            reportUnconfirmed(detail)
                            return@launch
                        }
                    }

                    val configuration = try {
                        require(name.isNotBlank()) { "MCP server name must not be blank." }
                        McpServerConfiguration.Stdio(
                            command = spec.command,
                            environmentId = environmentId.value,
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        reportFailure(failure)
                        return@launch
                    }

                    val updated = hostState.updateAndGet { snapshot ->
                        val gate = snapshot.nameGates[name] ?: NameGate()
                        if (snapshot.sealed || snapshot.applied?.servers?.get(name) !== this@HostedServer ||
                            gate.unconfirmedFailure != null
                        ) {
                            snapshot
                        } else {
                            snapshot.copy(
                                nameGates = snapshot.nameGates + (name to gate.copy(admittedServer = this@HostedServer)),
                            )
                        }
                    }
                    if (updated.nameGates[name]?.admittedServer !== this@HostedServer) {
                        val unconfirmed = hostState.value.nameGates[name]?.unconfirmedFailure
                        if (unconfirmed != null) reportUnconfirmed(unconfirmed)
                        else initialAttempt.complete(Result.failure(CancellationException("MCP server '$name' superseded.")))
                        return@launch
                    }

                    val settings = MutableStateFlow<McpSettings>(SessionMcpSettings(mapOf(name to configuration)))
                    val mcp = scope.createMcpService(
                        settings = settings,
                        stdioWorkingDirectoryOverride = userHome,
                        httpClientFactory = { error("Client-agent stdio MCP host must not instantiate HttpClient.") },
                        shellClientFactory = { sharedShellClient.value },
                    )
                    localService = mcp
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
                                publish(
                                    RemoteStdioMcpState(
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
                                    ),
                                )
                                initialAttempt.complete(Result.success(Unit))
                            } else {
                                publish(previous.copy(state = health))
                                if (health is McpClientState.Failed && !initialAttempt.isCompleted) {
                                    val ordinaryFailure = client.awaitOrdinaryStdioInitialFailure()
                                    currentCoroutineContext().ensureActive()
                                    if (mcp.clients.value[name] !== client ||
                                        hostState.value.applied?.servers?.get(name) !== this@HostedServer
                                    ) return@collect
                                    if (ordinaryFailure) {
                                        initialAttempt.complete(Result.success(Unit))
                                        return@collect
                                    }
                                    val latest = client.state.value as? McpClientState.Failed ?: health
                                    initialAttempt.complete(
                                        Result.failure(
                                            IllegalStateException(
                                                latest.diagnostic ?: "MCP server '$name' failed (${latest.reason}).",
                                            ),
                                        ),
                                    )
                                }
                            }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    reportFailure(failure)
                } finally {
                    withContext(NonCancellable) {
                        service.value = null
                        val owned = localService
                        if (owned != null) {
                            val releaseError = runCatching { owned.closeAndJoin() }.exceptionOrNull()
                            if (releaseError != null) {
                                localReleaseFailure.store(releaseError)
                                val detail = "Failed releasing MCP server '$name': " +
                                    formatMcpDiagnostic(releaseError, secrets)
                                recordUnconfirmedFailure(name, detail)
                                reportUnconfirmed(detail)
                            }
                        }
                        if (!initialAttempt.isCompleted) {
                            initialAttempt.complete(
                                Result.failure(CancellationException("MCP server '$name' stopped before connecting.")),
                            )
                        }
                    }
                }
            }
        }

        fun beginRetirement() {
            if (!retirementStarted.compareAndSet(expectedValue = false, newValue = true)) return
            hostScope.launch(start = CoroutineStart.ATOMIC) {
                withContext(NonCancellable) {
                    scope.cancel()
                    lifecycleJob?.join()
                    scope.coroutineContext[Job]?.join()
                    val releaseErr = localReleaseFailure.load()
                    clearRetirementIfSame(name, retirementResult, releaseErr)
                    retirementResult.complete(releaseErr)
                    hostState.update { state ->
                        if (state.sealed) state
                        else state.copy(retirements = state.retirements.filterNot { it === retirementResult })
                    }
                }
            }
        }

        private fun reportUnconfirmed(detail: String) {
            StdioMcpHostLogger.warn { detail }
            publish(state.value.copy(state = McpClientState.Failed(McpClientFailureReason.Transport, detail)))
            initialAttempt.complete(Result.failure(IllegalStateException(detail)))
        }

        private fun reportFailure(failure: Exception) {
            val detail = "Failed hosting MCP server '$name' ($spec): " +
                formatMcpDiagnostic(failure, mcpCommandDiagnosticSecrets(spec.command))
            StdioMcpHostLogger.warn { detail }
            publish(state.value.copy(state = McpClientState.Failed(McpClientFailureReason.Transport, detail)))
            initialAttempt.complete(Result.failure(IllegalStateException(detail, failure)))
        }

        private fun publish(status: RemoteStdioMcpState) {
            state.value = status
            changes.trySend(Unit)
        }
    }
}

private fun mergeMcpCleanupFailure(current: Throwable?, next: Throwable): Throwable {
    if (current == null) return next
    if (current !== next && current.suppressedExceptions.none { it === next } && next.suppressedExceptions.none { it === current }) {
        current.addSuppressed(next)
    }
    return current
}

private data class SessionMcpSettings(
    override val mcpServers: Map<String, McpServerConfiguration>,
) : McpSettings
