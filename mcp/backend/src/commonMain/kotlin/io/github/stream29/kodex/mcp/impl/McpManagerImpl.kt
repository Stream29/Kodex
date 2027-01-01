@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.mcp.impl

import io.github.stream29.kodex.mcp.contract.McpAuthenticationState
import io.github.stream29.kodex.mcp.contract.McpClient
import io.github.stream29.kodex.mcp.contract.McpConfigurationStore
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.mcp.backend.McpBackendManager
import io.github.stream29.kodex.mcp.contract.McpOAuthConfiguration
import io.github.stream29.kodex.mcp.contract.McpOAuthLoginPreparer
import io.github.stream29.kodex.mcp.contract.McpOAuthPendingContext
import io.github.stream29.kodex.mcp.contract.McpOperationRejected
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.contract.McpService
import io.github.stream29.kodex.mcp.contract.PreparedMcpOAuthLogin
import io.github.stream29.kodex.mcp.contract.loginIdentity
import io.github.stream29.kodex.mcp.contract.matchesPreparationTarget
import io.github.stream29.kodex.mcp.contract.projectMcpServers
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import io.github.stream29.kodex.utils.coroutines.StorageHandoffObserver
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Default application-wide [McpBackendManager] implementation. */
@OptIn(ExperimentalAtomicApi::class)
internal class McpManagerImpl(
    scope: CoroutineScope,
    private val store: McpConfigurationStore,
    private val service: McpService,
    private val loginPreparer: McpOAuthLoginPreparer,
    private val authorizingServers: StateFlow<Set<String>>? = null,
) : McpBackendManager {
    private val scope = scope.supervisorChildScope()
    // Strict lock order: slot.mutex -> commandMutex -> preparationSlotsMutex (O(1) leaf).
    private val commandMutex = Mutex()
    private val preparationSlotsMutex = Mutex()
    private val preparationSlots = mutableMapOf<String, PreparationSlot>()
    private val publishMutex = Mutex()
    private val mutableServers = MutableStateFlow(projectNow())
    private val closed = AtomicBoolean(false)

    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    override val servers: StateFlow<List<McpManagedServerState>> =
        object : StateFlow<List<McpManagedServerState>> {
            override val value: List<McpManagedServerState> get() = projectNow()
            override val replayCache: List<List<McpManagedServerState>> get() = listOf(value)
            override suspend fun collect(collector: FlowCollector<List<McpManagedServerState>>): Nothing {
                publishNow()
                mutableServers.collect(collector)
            }
        }

    init {
        this.scope.launch {
            @OptIn(ExperimentalCoroutinesApi::class)
            val clientStates = service.clients.flatMapLatest { clients ->
                val activeClients = clients.values.toList()
                if (activeClients.isEmpty()) {
                    flowOf(emptyList())
                } else {
                    combine(activeClients.map(McpClient::state)) { states -> states.toList() }
                }
            }
            combine(
                store.management,
                clientStates,
                service.authentication,
                authorizingServers ?: flowOf(emptySet()),
            ) { _, _, _, _ -> Unit }
                .collect { publishNow() }
        }
    }

    override suspend fun prepareLogin(
        serverName: String,
        expectedRedirectUri: String?,
    ): PreparedMcpOAuthLogin {
        check(!closed.load()) { "The MCP manager is closed." }
        return withPreparationSlot(serverName) { slot ->
            var activeTicket: PreparationTicket? = null
            try {
                // Phase 1: short command lock for authoritative snapshot, validation, and ticket registration.
                val snapshot = command {
                    // Read through the store: registration on another replica may precede its notification.
                    val configuration = store.update { it }[serverName]
                        as? McpServerConfiguration.StreamableHttp
                        ?: throw IllegalArgumentException(
                            "MCP server '$serverName' does not support browser OAuth.",
                        )
                    val oauth = configuration.oauth
                        ?: throw IllegalArgumentException(
                            "MCP server '$serverName' has no OAuth configuration.",
                        )
                    require(expectedRedirectUri == null || oauth.client.redirectUri == expectedRedirectUri) {
                        "The callback address does not match the MCP configuration."
                    }
                    val uninitialized = oauth.toUninitialized()
                    val loginConfiguration = configuration.copy(oauth = uninitialized)
                    val ticket = PreparationTicket()
                    preparationSlotsMutex.withLock {
                        slot.current = ticket
                        activeTicket = ticket
                    }
                    store.clearPreparationFailures(setOf(serverName))
                    PreparationSnapshot(configuration, uninitialized, loginConfiguration, ticket)
                }

                // Phase 2: external OAuth discovery / dynamic registration outside commandMutex.
                val preparedResult = try {
                    Result.success(loginPreparer.prepare(snapshot.loginConfiguration))
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (handoff: StorageHandoff) {
                    throw handoff
                } catch (failure: Throwable) {
                    Result.failure(failure)
                }

                // Phase 3: short command lock to revalidate lifecycle, ticket, snapshot, and conditionally persist.
                currentCoroutineContext().ensureActive()
                command {
                    currentCoroutineContext().ensureActive()
                    val stillValid = preparationSlotsMutex.withLock {
                        slot.current === snapshot.ticket && !snapshot.ticket.invalidated
                    }
                    if (!stillValid) {
                        throw IllegalStateException("MCP server '$serverName' changed during authorization.")
                    }

                    val failure = preparedResult.exceptionOrNull()
                    if (failure != null) {
                        if (failure is StorageHandoff) throw failure
                        val latestConfigurations = try {
                            store.update { it }
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (handoff: StorageHandoff) {
                            throw handoff
                        } catch (_: Throwable) {
                            if (currentCoroutineContext()[StorageHandoffObserver]?.observed == true) {
                                throw StorageHandoff()
                            }
                            store.management.value.configurations
                        }
                        if (!matchesPreparationSnapshot(latestConfigurations[serverName], snapshot.configuration, expectedRedirectUri)) {
                            throw IllegalStateException("MCP server '$serverName' changed during authorization.")
                        }
                        val diagnostic = failure.asMcpDiagnosticException(
                            "Authorization preparation failed",
                            snapshot.configuration.diagnosticSecrets(),
                        )
                        store.recordPreparationFailure(
                            snapshot.configuration, McpAuthenticationState.Failed(checkNotNull(diagnostic.message)),
                        )
                        if (failure is IllegalArgumentException) throw IllegalArgumentException(diagnostic.message)
                        throw diagnostic
                    }

                    val preparedLogin = preparedResult.getOrThrow()
                    val prepared = preparedLogin.preparedConfiguration
                    val saveHandoff = currentCoroutineContext()[StorageHandoffObserver]
                    try {
                        store.update { current ->
                            val latest = current[serverName]
                            if (!matchesPreparationSnapshot(latest, snapshot.configuration, expectedRedirectUri)) {
                                throw PreparationInvalidatedException(serverName)
                            }
                            require(expectedRedirectUri == null || prepared.client.redirectUri == expectedRedirectUri) {
                                "The callback address does not match the MCP configuration."
                            }
                            val httpLatest = latest as McpServerConfiguration.StreamableHttp
                            if (prepared != snapshot.uninitialized) {
                                current + (serverName to httpLatest.copy(oauth = prepared))
                            } else {
                                current
                            }
                        }
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (handoff: StorageHandoff) {
                        throw handoff
                    } catch (invalidated: PreparationInvalidatedException) {
                        throw IllegalStateException(invalidated.message)
                    } catch (saveFailure: Throwable) {
                        if (saveHandoff?.observed == true) throw StorageHandoff()
                        val diagnostic = saveFailure.asMcpDiagnosticException(
                            "Saving prepared authorization failed",
                            snapshot.configuration.diagnosticSecrets() +
                                listOfNotNull(prepared.client.clientSecret?.value).withUrlEncodings(),
                        )
                        store.recordPreparationFailure(
                            snapshot.configuration, McpAuthenticationState.Failed(checkNotNull(diagnostic.message)),
                        )
                        if (saveFailure is IllegalArgumentException) throw IllegalArgumentException(diagnostic.message)
                        throw diagnostic
                    }
                    preparedLogin
                }
            } finally {
                val ticket = activeTicket
                if (ticket != null) {
                    withContext(NonCancellable) {
                        preparationSlotsMutex.withLock {
                            if (slot.current === ticket) slot.current = null
                        }
                    }
                }
            }
        }
    }

    override suspend fun commitLogin(
        serverName: String,
        context: McpOAuthPendingContext,
        initialized: McpOAuthConfiguration.Initialized,
    ): Unit = command {
        store.update { current ->
            val latest = current[serverName] as? McpServerConfiguration.StreamableHttp
            check(
                latest != null && latest.url == context.serverUrl &&
                    latest.oauth?.loginIdentity() == context.oauth.loginIdentity(),
            ) {
                "MCP server '$serverName' changed during authorization."
            }
            current + (serverName to latest.copy(oauth = initialized))
        }
        withContext(NonCancellable) {
            invalidatePreparations(listOf(serverName))
            store.clearPreparationFailures(setOf(serverName))
        }
    }

    /*
     * Keep logout independent from browser-attempt cancellation: the caller
     * explicitly cancels first when dismissing a pending authorization.
     */
    override suspend fun logout(serverName: String) {
        command {
            store.update { current ->
                val latest = current[serverName]
                val http = latest as? McpServerConfiguration.StreamableHttp
                    ?: throw IllegalArgumentException(
                        "MCP server '$serverName' does not support OAuth.",
                        if (latest == null) McpOperationRejected(McpOperationRejected.Reason.MissingServer) else null,
                    )
                val oauth = http.oauth
                    ?: throw IllegalArgumentException(
                        "MCP server '$serverName' has no OAuth configuration.",
                    )
                current + (serverName to http.copy(oauth = oauth.toUninitialized()))
            }
            withContext(NonCancellable) {
                invalidatePreparations(listOf(serverName))
                store.clearPreparationFailures(setOf(serverName))
            }
        }
    }

    override suspend fun reconnect(serverId: String, validate: suspend (McpClient?) -> Unit) {
        val client = service.clients.value[serverId]
        when {
            client == null -> {
                validate(null)
                currentCoroutineContext().ensureActive()
                throw IllegalArgumentException(
                    "MCP server '$serverId' is not connected.",
                    McpOperationRejected.clientUnavailable(),
                )
            }
            client is McpClientImpl && !client.isStdio -> client.reconnectManaged { validate(client) }
            else -> {
                validate(client)
                currentCoroutineContext().ensureActive()
                client.reconnect()
            }
        }
    }

    /**
     * Coordinates a full-value settings commit with manager commands.
     * [commit] must compare/persist at the actual store's write boundary; this
     * command lock is not a replacement for file CAS or token-refresh locking.
     * No Replace intent, invalidate or reconnect is inferred from equal values.
     */
    override suspend fun commitConfigurationChange(
        expect: Map<String, McpServerConfiguration>,
        update: Map<String, McpServerConfiguration>,
        commit: suspend () -> Boolean,
    ): Boolean = command {
        if (!commit()) return@command false
        val invalidatedNames = (expect.keys + update.keys).filterTo(mutableSetOf()) {
            expect[it] != update[it] && !isSamePreparationTarget(expect[it], update[it])
        }
        if (invalidatedNames.isNotEmpty()) withContext(NonCancellable) {
            invalidatePreparations(invalidatedNames)
            store.clearPreparationFailures(invalidatedNames)
        }
        true
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        scope.cancel()
    }

    private suspend fun <T> command(block: suspend () -> T): T {
        check(!closed.load()) { "The MCP manager is closed." }
        return commandMutex.withLock {
            check(!closed.load()) { "The MCP manager is closed." }
            block()
        }
    }

    private suspend fun <T> withPreparationSlot(
        serverName: String,
        block: suspend (PreparationSlot) -> T,
    ): T {
        val slot = preparationSlotsMutex.withLock {
            preparationSlots.getOrPut(serverName) { PreparationSlot() }.also { it.waiters += 1 }
        }
        try {
            return slot.mutex.withLock {
                block(slot)
            }
        } finally {
            withContext(NonCancellable) {
                preparationSlotsMutex.withLock {
                    slot.waiters -= 1
                    if (slot.waiters == 0 && preparationSlots[serverName] === slot) {
                        preparationSlots.remove(serverName)
                    }
                }
            }
        }
    }

    private suspend fun invalidatePreparations(serverNames: Iterable<String>) {
        preparationSlotsMutex.withLock {
            for (name in serverNames) {
                preparationSlots[name]?.current?.invalidated = true
            }
        }
    }

    private fun projectNow(): List<McpManagedServerState> {
        val current = store.management.value
        val states = projectMcpServers(
            configs = current.configurations,
            clients = service.clients.value,
            authStates = service.authentication.value + current.preparationFailures,
            authorizingServers = authorizingServers?.value.orEmpty(),
        )
        return current.bind(states)
    }

    private suspend fun publishNow() {
        publishMutex.withLock {
            mutableServers.value = projectNow()
        }
    }

    private class PreparationSlot {
        val mutex = Mutex()
        var waiters: Int = 0
        var current: PreparationTicket? = null
    }

    private class PreparationTicket {
        var invalidated: Boolean = false
    }

    private data class PreparationSnapshot(
        val configuration: McpServerConfiguration.StreamableHttp,
        val uninitialized: McpOAuthConfiguration.Uninitialized,
        val loginConfiguration: McpServerConfiguration.StreamableHttp,
        val ticket: PreparationTicket,
    )

    private class PreparationInvalidatedException(serverName: String) :
        IllegalStateException("MCP server '$serverName' changed during authorization.")
}

/** Creates an independently owned manager under this scope. */
internal fun CoroutineScope.McpManagerImpl(
    store: McpConfigurationStore,
    service: McpService,
    loginPreparer: McpOAuthLoginPreparer,
    authorizingServers: StateFlow<Set<String>>?,
): McpManagerImpl =
    McpManagerImpl(
        scope = this,
        store = store,
        service = service,
        loginPreparer = loginPreparer,
        authorizingServers = authorizingServers,
    )

internal fun McpOAuthConfiguration.toUninitialized(): McpOAuthConfiguration.Uninitialized =
    McpOAuthConfiguration.Uninitialized(
        client = client,
        resource = resource,
        scopes = scopes,
    )

private fun isSamePreparationTarget(
    before: McpServerConfiguration?,
    after: McpServerConfiguration?,
): Boolean =
    before is McpServerConfiguration.StreamableHttp && after.matchesPreparationTarget(before.url, before.oauth)

private fun matchesPreparationSnapshot(
    candidate: McpServerConfiguration?,
    snapshot: McpServerConfiguration.StreamableHttp,
    expectedRedirectUri: String?,
): Boolean =
    isSamePreparationTarget(snapshot, candidate) &&
        (expectedRedirectUri == null ||
            (candidate as McpServerConfiguration.StreamableHttp).oauth?.client?.redirectUri == expectedRedirectUri)
