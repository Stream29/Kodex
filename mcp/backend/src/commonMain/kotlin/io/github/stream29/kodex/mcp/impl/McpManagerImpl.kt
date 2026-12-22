@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.mcp.impl

import io.github.stream29.kodex.mcp.contract.McpAuthenticationState
import io.github.stream29.kodex.mcp.contract.McpClient
import io.github.stream29.kodex.mcp.contract.McpConfigurationStore
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.mcp.contract.McpManager
import io.github.stream29.kodex.mcp.contract.McpOAuthConfiguration
import io.github.stream29.kodex.mcp.contract.McpOAuthLoginPreparer
import io.github.stream29.kodex.mcp.contract.McpOAuthPendingContext
import io.github.stream29.kodex.mcp.contract.McpOperationRejected
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.contract.McpService
import io.github.stream29.kodex.mcp.contract.PreparedMcpOAuthLogin
import io.github.stream29.kodex.mcp.contract.loginIdentity
import io.github.stream29.kodex.mcp.contract.projectMcpServers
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

/** Default application-wide [McpManager] implementation. */
@OptIn(ExperimentalAtomicApi::class)
public actual class McpManagerImpl internal constructor(
    scope: CoroutineScope,
    private val store: McpConfigurationStore,
    private val service: McpService,
    private val loginPreparer: McpOAuthLoginPreparer,
    private val authorizingServers: StateFlow<Set<String>>? = null,
) : McpManager {
    private val scope = scope.supervisorChildScope()
    // Strict lock order: slot.mutex -> commandMutex -> preparationSlotsMutex (O(1) leaf).
    private val commandMutex = Mutex()
    private val preparationSlotsMutex = Mutex()
    private val preparationSlots = mutableMapOf<String, PreparationSlot>()
    private val publishMutex = Mutex()
    private val authenticationOverrides =
        MutableStateFlow<Map<String, McpAuthenticationState>>(emptyMap())
    private val mutableServers = MutableStateFlow(projectNow())
    private val closed = AtomicBoolean(false)

    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    actual override val servers: StateFlow<List<McpManagedServerState>> =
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
                store.configurations,
                clientStates,
                service.authentication,
                authenticationOverrides,
                authorizingServers ?: flowOf(emptySet()),
            ) { _, _, _, _, _ -> Unit }
                .collect { publishNow() }
        }
    }

    public actual suspend fun prepareLogin(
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
                    authenticationOverrides.value -= serverName
                    PreparationSnapshot(configuration, uninitialized, loginConfiguration, ticket)
                }

                // Phase 2: external OAuth discovery / dynamic registration outside commandMutex.
                val preparedResult = try {
                    Result.success(loginPreparer.prepare(snapshot.loginConfiguration))
                } catch (cancellation: CancellationException) {
                    throw cancellation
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
                        val latestConfigurations = try {
                            store.update { it }
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (_: Throwable) {
                            store.configurations.value
                        }
                        if (!matchesPreparationSnapshot(latestConfigurations[serverName], snapshot.configuration, expectedRedirectUri)) {
                            throw IllegalStateException("MCP server '$serverName' changed during authorization.")
                        }
                        val diagnostic = failure.asMcpDiagnosticException(
                            "Authorization preparation failed",
                            snapshot.configuration.diagnosticSecrets(),
                        )
                        authenticationOverrides.value +=
                            serverName to McpAuthenticationState.Failed(checkNotNull(diagnostic.message))
                        if (failure is IllegalArgumentException) throw IllegalArgumentException(diagnostic.message)
                        throw diagnostic
                    }

                    val preparedLogin = preparedResult.getOrThrow()
                    val prepared = preparedLogin.preparedConfiguration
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
                    } catch (invalidated: PreparationInvalidatedException) {
                        throw IllegalStateException(invalidated.message)
                    } catch (saveFailure: Throwable) {
                        val diagnostic = saveFailure.asMcpDiagnosticException(
                            "Saving prepared authorization failed",
                            snapshot.configuration.diagnosticSecrets() +
                                listOfNotNull(prepared.client.clientSecret?.value).withUrlEncodings(),
                        )
                        authenticationOverrides.value +=
                            serverName to McpAuthenticationState.Failed(checkNotNull(diagnostic.message))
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

    public actual suspend fun commitLogin(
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
            authenticationOverrides.value -= serverName
        }
    }

    /*
     * Keep logout independent from browser-attempt cancellation: the caller
     * explicitly cancels first when dismissing a pending authorization.
     */
    actual override suspend fun logout(serverName: String) {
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
                authenticationOverrides.value -= serverName
            }
        }
    }

    actual override suspend fun reconnect(serverName: String) {
        val client = service.clients.value[serverName] ?: run {
            val reason = when (store.configurations.value[serverName]?.enabled) {
                null -> McpOperationRejected.Reason.MissingServer
                false -> McpOperationRejected.Reason.DisabledServer
                true -> McpOperationRejected.Reason.ClientUnavailable
            }
            throw IllegalArgumentException("MCP server '$serverName' is not connected.", McpOperationRejected(reason))
        }
        client.reconnect()
    }

    /**
     * Coordinates a full-value settings commit with manager commands.
     * [commit] must compare/persist at the actual store's write boundary; this
     * command lock is not a replacement for file CAS or token-refresh locking.
     * No Replace intent, invalidate or reconnect is inferred from equal values.
     */
    public actual suspend fun commitConfigurationChange(
        expect: Map<String, McpServerConfiguration>,
        update: Map<String, McpServerConfiguration>,
        commit: suspend () -> Boolean,
    ): Boolean = command {
        if (!commit()) return@command false
        val changedNames = (expect.keys + update.keys).filter { expect[it] != update[it] }
        val invalidatedNames = changedNames.filter { !isSamePreparationTarget(expect[it], update[it]) }
        withContext(NonCancellable) {
            if (invalidatedNames.isNotEmpty()) invalidatePreparations(invalidatedNames)
            authenticationOverrides.value -= changedNames.toSet()
        }
        true
    }

    actual override fun close() {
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

    private fun projectNow(): List<McpManagedServerState> =
        projectMcpServers(
            configs = store.configurations.value,
            clients = service.clients.value,
            authStates = service.authentication.value + authenticationOverrides.value,
            authorizingServers = authorizingServers?.value.orEmpty(),
        )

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
public actual fun CoroutineScope.McpManagerImpl(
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

private fun McpOAuthConfiguration.toUninitialized(): McpOAuthConfiguration.Uninitialized =
    McpOAuthConfiguration.Uninitialized(
        client = client,
        resource = resource,
        scopes = scopes,
    )

private fun isSamePreparationTarget(
    before: McpServerConfiguration?,
    after: McpServerConfiguration?,
): Boolean =
    before is McpServerConfiguration.StreamableHttp &&
        after is McpServerConfiguration.StreamableHttp &&
        before.url == after.url &&
        before.oauth == after.oauth

private fun matchesPreparationSnapshot(
    candidate: McpServerConfiguration?,
    snapshot: McpServerConfiguration.StreamableHttp,
    expectedRedirectUri: String?,
): Boolean =
    isSamePreparationTarget(snapshot, candidate) &&
        (expectedRedirectUri == null ||
            (candidate as McpServerConfiguration.StreamableHttp).oauth?.client?.redirectUri == expectedRedirectUri)
