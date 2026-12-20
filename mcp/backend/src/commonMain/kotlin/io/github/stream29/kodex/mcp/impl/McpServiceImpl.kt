@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.mcp.impl

import io.github.stream29.kodex.mcp.contract.McpAuthenticationState
import io.github.stream29.kodex.mcp.contract.McpClient
import io.github.stream29.kodex.mcp.contract.McpConfigurationStore
import io.github.stream29.kodex.mcp.contract.McpOAuthConfiguration
import io.github.stream29.kodex.mcp.contract.McpOAuthTokenRefresher
import io.github.stream29.kodex.mcp.contract.McpRefreshCoordinator
import io.github.stream29.kodex.mcp.contract.McpSecret
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.contract.McpService
import io.github.stream29.kodex.mcp.contract.McpSettings
import io.github.stream29.kodex.mcp.contract.persistedAuthenticationState
import io.github.stream29.kodex.mcp.contract.redactMcpDiagnostic
import io.github.stream29.kodex.mcp.stdio.openMcpStdioTransport
import io.github.stream29.kodex.mcp.streamablehttp.McpStreamableHttpClient
import io.github.stream29.kodex.mcp.streamablehttp.openMcpStreamableHttpTransport
import io.github.stream29.kodex.mcp.streamablehttp.withMcpAuthorization
import io.github.stream29.kodex.utils.coroutines.closeOnFailure
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.utils.processclient.ProcessClient
import io.ktor.client.HttpClient
import io.modelcontextprotocol.kotlin.sdk.shared.Transport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock

/**
 * Application-wide [McpService] backed by the official Kotlin MCP client.
 *
 * Complete settings snapshots retain unchanged client owners and replace only
 * configurations whose identity changed. Connecting and failed clients remain
 * published so callers can observe and reconnect them.
 */
public actual class McpServiceImpl internal constructor(
    private val scope: CoroutineScope,
    private val settings: StateFlow<McpSettings>,
    private val configurationStore: McpConfigurationStore?,
    private val tokenRefresher: McpOAuthTokenRefresher?,
    private val httpClientFactory: () -> HttpClient = { scope.McpStreamableHttpClient() },
    private val processClientFactory: () -> ProcessClient = { scope.ProcessClient() },
    private val ownsProcessClient: Boolean = true,
    private val stdioWorkingDirectoryOverride: Path? = null,
    private val coordinateRefresh: McpRefreshCoordinator? = null,
) : McpService, CoroutineScope by scope {
    actual override val coroutineContext: CoroutineContext
        get() = scope.coroutineContext

    private val transitionMutex: Mutex = Mutex()
    private var serviceState: McpServiceState = McpServiceState()
    private var lazyHttpClient: HttpClient? = null
    private var lazyProcessClient: ProcessClient? = null

    actual override val clients: StateFlow<Map<String, McpClient>>
        field = MutableStateFlow(emptyMap())
    actual override val authentication: StateFlow<Map<String, McpAuthenticationState>>
        field = MutableStateFlow(emptyMap())

    init {
        launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                settings
                    .map { snapshot -> snapshot.mcpServers }
                    .distinctUntilChanged()
                    .collect { reconcileSettings() }
            } finally {
                releaseResources()
                this@McpServiceImpl.cancel()
            }
        }
    }

    /** Cancels this service; its lifecycle coroutine then closes every client owner. */
    actual override fun close() {
        cancel()
    }

    private suspend fun reconcileSettings() {
        val reconciliation = transitionMutex.withLock {
            coroutineContext.ensureActive()
            val allConfigurations = settings.value.mcpServers
            val previousAll = serviceState.allConfigurations
            authentication.update { currentAuth ->
                allConfigurations.mapValues { (name, configuration) ->
                    if (configuration.enabled && previousAll[name] == configuration) {
                        currentAuth[name] ?: configuration.persistedAuthenticationState()
                    } else {
                        configuration.persistedAuthenticationState()
                    }
                }
            }
            val configurations = allConfigurations.enabledConfigurations()
            val identities = configurations.mapValues { (_, configuration) ->
                configuration.connectionIdentity()
            }
            if (identities == serviceState.identities) {
                serviceState = serviceState.copy(allConfigurations = allConfigurations)
                serviceState.owners.forEach { (name, owner) ->
                    configurations[name]?.let(owner::updateConfiguration)
                }
                return@withLock McpReconciliation()
            }

            val previousOwners = serviceState.owners
            val runnableConfigurations = configurations.filterValues(
                McpServerConfiguration::hasRunnableAuthentication,
            )
            val retainedOwners = runnableConfigurations.mapNotNull { (name, configuration) ->
                previousOwners[name]
                    ?.takeIf { owner ->
                        owner.configuration.connectionIdentity() ==
                            configuration.connectionIdentity()
                    }
                    ?.also { owner -> owner.updateConfiguration(configuration) }
                    ?.let { owner -> name to owner }
            }.toMap()
            val retiredOwners = previousOwners
                .filter { (name, owner) -> retainedOwners[name] !== owner }
                .values
                .toList()
            val createdOwners = runnableConfigurations
                .filter { (name, _) -> name !in retainedOwners }
                .mapValues { (name, configuration) -> createOwner(name, configuration) }
            val nextOwners = runnableConfigurations.keys.associateWith { name ->
                retainedOwners[name] ?: checkNotNull(createdOwners[name])
            }
            val currentClients = clients.value
            val nextClients = configurations.mapValues { (name, configuration) ->
                if (!configuration.hasRunnableAuthentication()) {
                    McpAuthenticationBlockedClient(
                        serverName = name,
                        tools = currentClients[name]?.listTools().orEmpty(),
                    )
                } else {
                    val owner = checkNotNull(nextOwners[name])
                    if (retainedOwners[name] === owner) {
                        currentClients[name]
                            ?.takeUnless { it is McpAuthenticationBlockedClient }
                            ?: owner.client()
                    } else {
                        owner.client()
                    }
                }
            }

            serviceState = McpServiceState(
                allConfigurations = allConfigurations,
                identities = identities,
                owners = nextOwners,
            )
            clients.value = nextClients
            McpReconciliation(
                createdOwners = createdOwners.values.toList(),
                retiredOwners = retiredOwners,
            )
        }

        withContext(NonCancellable) {
            reconciliation.retiredOwners.forEach { owner -> owner.close() }
        }
        reconciliation.createdOwners.forEach { owner ->
            launch { owner.reconnect() }
        }
    }

    private fun requireHttpClient(): HttpClient =
        lazyHttpClient ?: httpClientFactory().also { lazyHttpClient = it }

    private fun requireProcessClient(): ProcessClient =
        lazyProcessClient ?: processClientFactory().also { lazyProcessClient = it }

    private fun createOwner(
        name: String,
        configuration: McpServerConfiguration,
    ): McpClientOwner {
        val authorizationMutex = Mutex()
        val serverHttpClient = if (configuration is McpServerConfiguration.StreamableHttp) {
            requireHttpClient().withMcpAuthorization { rejectedToken ->
                authorizationMutex.withLock {
                    authorizationToken(name, rejectedToken)
                }
            }
        } else {
            null
        }
        val serverProcessClient = if (configuration is McpServerConfiguration.Stdio) {
            requireProcessClient()
        } else {
            null
        }
        return McpClientOwner(
            scope = this,
            serverName = name,
            initialConfiguration = configuration,
            openTransport = { configurationProvider ->
                configurationProvider().openTransport(serverHttpClient, serverProcessClient)
            },
            publishCatalog = ::publishCatalog,
            release = { serverHttpClient?.close() },
        )
    }

    private suspend fun McpServerConfiguration.openTransport(
        serverHttpClient: HttpClient?,
        serverProcessClient: ProcessClient?,
    ): Transport =
        when (this) {
            is McpServerConfiguration.StreamableHttp ->
                requireNotNull(serverHttpClient).openMcpStreamableHttpTransport(this)

            is McpServerConfiguration.Stdio ->
                requireNotNull(serverProcessClient).openMcpStdioTransport(this, stdioWorkingDirectoryOverride)
        }

    private suspend fun authorizationToken(
        serverName: String,
        rejectedToken: String?,
    ): String? {
        val current = settings.value.mcpServers[serverName]
            as? McpServerConfiguration.StreamableHttp
            ?: return null
        val initialized = current.oauth as? McpOAuthConfiguration.Initialized ?: return null
        val forceRefresh = rejectedToken != null
        if (forceRefresh && rejectedToken != initialized.accessToken.value) return initialized.accessToken.value
        val expiresSoon = initialized.expiresAtEpochSeconds?.let { expiresAt ->
            expiresAt <= Clock.System.now().epochSeconds + OAuthRefreshSkewSeconds
        } ?: false
        if (!forceRefresh && !expiresSoon) return initialized.accessToken.value
        val store = configurationStore
        val refresher = tokenRefresher
        if (store == null || refresher == null) {
            if (forceRefresh) {
                updateAuthentication(
                    serverName,
                    McpAuthenticationState.ReauthorizationRequired,
                )
                return null
            }
            return initialized.accessToken.value
        }
        if (initialized.refreshToken == null) {
            if (forceRefresh) {
                updateAuthentication(
                    serverName,
                    McpAuthenticationState.ReauthorizationRequired,
                )
                return null
            }
            return initialized.accessToken.value
        }

        updateAuthentication(serverName, McpAuthenticationState.Refreshing)
        var refreshedCredentials: McpOAuthConfiguration.Initialized? = null
        return try {
            suspend fun exchangeAndSave(): McpOAuthConfiguration.Initialized? {
                val refreshed = refresher.refresh(initialized)
                refreshedCredentials = refreshed
                val persisted = store.update { configurations ->
                    val latest = configurations[serverName] as? McpServerConfiguration.StreamableHttp
                        ?: return@update configurations
                    if (latest.oauth != initialized) return@update configurations
                    configurations + (serverName to latest.copy(oauth = refreshed))
                }
                val latest = persisted[serverName] as? McpServerConfiguration.StreamableHttp
                return latest?.oauth as? McpOAuthConfiguration.Initialized
            }
            val credentials = if (coordinateRefresh == null) exchangeAndSave()
                else coordinateRefresh.coordinate(serverName, initialized, ::exchangeAndSave)
            val token = credentials?.accessToken?.value
            updateAuthentication(
                serverName,
                if (token == null) {
                    McpAuthenticationState.ReauthorizationRequired
                } else {
                    McpAuthenticationState.Authorized
                },
            )
            token
        } catch (cancellation: kotlinx.coroutines.CancellationException) {
            updateAuthentication(serverName, McpAuthenticationState.Authorized)
            throw cancellation
        } catch (failure: Throwable) {
            val secrets = current.diagnosticSecrets() + listOfNotNull(
                refreshedCredentials?.accessToken?.value,
                refreshedCredentials?.refreshToken?.value,
            ).withUrlEncodings()
            val diagnostic = failure.asMcpDiagnosticException("Token refresh failed", secrets)
            updateAuthentication(
                serverName,
                McpAuthenticationState.Failed(checkNotNull(diagnostic.message)),
            )
            throw diagnostic
        }
    }

    private fun updateAuthentication(
        serverName: String,
        state: McpAuthenticationState,
    ) {
        authentication.update { current -> current + (serverName to state) }
    }

    private suspend fun publishCatalog(
        owner: McpClientOwner,
        catalog: McpClientCatalog,
    ): Boolean =
        transitionMutex.withLock {
            if (serviceState.owners[owner.serverName] !== owner) return@withLock false
            owner.publishIfCurrent(catalog) {
                clients.value = clients.value + (owner.serverName to owner.client(catalog))
            }
        }

    private suspend fun releaseResources() {
        withContext(NonCancellable) {
            val (owners, ownedProcessClient) = transitionMutex.withLock {
                val currentOwners = serviceState.owners.values.toList()
                val processClientToClose = if (ownsProcessClient) lazyProcessClient else null
                lazyProcessClient = null
                serviceState = McpServiceState()
                clients.value = emptyMap()
                authentication.value = emptyMap()
                currentOwners to processClientToClose
            }
            owners.forEach { owner -> owner.close() }
            ownedProcessClient?.close()
        }
    }
}

/**
 * Creates an independently cancellable MCP service under this scope.
 * @throws IllegalArgumentException if the initial settings contain blank or duplicate
 * trimmed server names, before creating any resource or lifecycle child.
 */
public actual fun CoroutineScope.McpServiceImpl(
    settings: StateFlow<McpSettings>,
    configurationStore: McpConfigurationStore?,
    tokenRefresher: McpOAuthTokenRefresher?,
    stdioWorkingDirectoryOverride: Path?,
    httpClientFactory: (() -> HttpClient)?,
    processClientFactory: (() -> ProcessClient)?,
    coordinateRefresh: McpRefreshCoordinator?,
): McpServiceImpl {
    val trimmedNames = settings.value.mcpServers.keys.map(String::trim)
    require(trimmedNames.none(String::isEmpty)) { "An MCP server name must not be blank." }
    require(trimmedNames.distinct().size == trimmedNames.size) { "MCP server names must be unique." }
    val serviceScope = supervisorChildScope()
    return AutoCloseable { serviceScope.cancel() }.closeOnFailure {
        McpServiceImpl(
            scope = serviceScope,
            settings = settings,
            configurationStore = configurationStore,
            tokenRefresher = tokenRefresher,
            httpClientFactory = httpClientFactory ?: { serviceScope.McpStreamableHttpClient() },
            processClientFactory = processClientFactory ?: { serviceScope.ProcessClient() },
            ownsProcessClient = processClientFactory == null,
            stdioWorkingDirectoryOverride = stdioWorkingDirectoryOverride,
            coordinateRefresh = coordinateRefresh,
        )
    }
}

private fun Map<String, McpServerConfiguration>.enabledConfigurations():
    Map<String, McpServerConfiguration> =
    entries
        .asSequence()
        .filter { (_, configuration) -> configuration.enabled }
        .sortedBy(Map.Entry<String, McpServerConfiguration>::key)
        .associate(Map.Entry<String, McpServerConfiguration>::toPair)

private data class McpServiceState(
    val allConfigurations: Map<String, McpServerConfiguration> = emptyMap(),
    val identities: Map<String, McpConnectionIdentity> = emptyMap(),
    val owners: Map<String, McpClientOwner> = emptyMap(),
)

private data class McpReconciliation(
    val createdOwners: List<McpClientOwner> = emptyList(),
    val retiredOwners: List<McpClientOwner> = emptyList(),
)

private sealed interface McpConnectionIdentity {
    data class StreamableHttp(
        val url: String,
        val headers: Map<String, McpSecret>,
        val oauth: OAuth?,
    ) : McpConnectionIdentity

    data class Stdio(
        val environmentId: String,
        val command: String,
    ) : McpConnectionIdentity {
        override fun toString(): String = "Stdio(environmentId=$environmentId, command=${redactMcpDiagnostic(command)})"
    }

    data class OAuth(
        val client: io.github.stream29.kodex.mcp.contract.McpOAuthClient,
        val resource: String?,
        val scopes: List<String>,
        val initialized: Boolean,
        val authorizationEndpoint: String?,
        val tokenEndpoint: String?,
        val tokenEndpointAuthMethod:
            io.github.stream29.kodex.mcp.contract.McpOAuthTokenEndpointAuthMethod?,
    )
}

private fun McpServerConfiguration.connectionIdentity(): McpConnectionIdentity =
    when (this) {
        is McpServerConfiguration.Stdio -> McpConnectionIdentity.Stdio(environmentId, command)
        is McpServerConfiguration.StreamableHttp -> McpConnectionIdentity.StreamableHttp(
            url = url,
            headers = headers,
            oauth = oauth?.let { configured ->
                val initialized = configured as? McpOAuthConfiguration.Initialized
                McpConnectionIdentity.OAuth(
                    client = configured.client,
                    resource = configured.resource,
                    scopes = configured.scopes,
                    initialized = initialized != null,
                    authorizationEndpoint = initialized?.resolvedAuthorizationEndpoint,
                    tokenEndpoint = initialized?.resolvedTokenEndpoint,
                    tokenEndpointAuthMethod = initialized?.tokenEndpointAuthMethod,
                )
            },
        )
    }

private fun McpServerConfiguration.hasRunnableAuthentication(): Boolean =
    this !is McpServerConfiguration.StreamableHttp ||
        oauth == null ||
        oauth is McpOAuthConfiguration.Initialized

private const val OAuthRefreshSkewSeconds: Long = 30
