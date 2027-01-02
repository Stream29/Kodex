@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.mcp.impl

import io.github.stream29.kodex.mcp.backend.BoundMcpSettings
import io.github.stream29.kodex.mcp.backend.McpBackgroundAdmission
import io.github.stream29.kodex.mcp.backend.McpHttpBinding
import io.github.stream29.kodex.mcp.backend.httpBinding
import io.github.stream29.kodex.mcp.contract.McpAuthenticationState
import io.github.stream29.kodex.mcp.contract.McpClient
import io.github.stream29.kodex.mcp.contract.McpClientFailureReason
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpConfigurationStore
import io.github.stream29.kodex.mcp.contract.McpOAuthConfiguration
import io.github.stream29.kodex.mcp.contract.McpOAuthTokenRefresher
import io.github.stream29.kodex.mcp.contract.McpRefreshCoordinator
import io.github.stream29.kodex.mcp.contract.McpSecret
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.backend.ManagedMcpService
import io.github.stream29.kodex.mcp.contract.McpSettings
import io.github.stream29.kodex.mcp.contract.persistedAuthenticationState
import io.github.stream29.kodex.mcp.contract.redactMcpDiagnostic
import io.github.stream29.kodex.mcp.stdio.StdioAttemptState
import io.github.stream29.kodex.mcp.stdio.mergeDistinctFailure
import io.github.stream29.kodex.mcp.stdio.openMcpStdioTransport
import io.github.stream29.kodex.mcp.streamablehttp.McpStreamableHttpClient
import io.github.stream29.kodex.mcp.streamablehttp.openMcpStreamableHttpTransport
import io.github.stream29.kodex.mcp.streamablehttp.withMcpAuthorization
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import io.github.stream29.kodex.utils.coroutines.StorageHandoffObserver
import io.github.stream29.kodex.utils.coroutines.closeOnFailure
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.utils.shellclient.HostShellClient
import io.github.stream29.kodex.utils.shellclient.ShellClient
import io.ktor.client.HttpClient
import io.modelcontextprotocol.kotlin.sdk.shared.Transport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock

/**
 * Application-wide [ManagedMcpService] backed by the official Kotlin MCP client.
 *
 * Complete settings snapshots retain unchanged client owners and replace only
 * configurations whose identity changed. Connecting and failed clients remain
 * published so callers can observe and reconnect them.
 */
@OptIn(ExperimentalAtomicApi::class, kotlinx.coroutines.DelicateCoroutinesApi::class)
internal class McpServiceImpl(
    private val scope: CoroutineScope,
    private val settings: StateFlow<McpSettings>,
    private val configurationStore: McpConfigurationStore?,
    private val tokenRefresher: McpOAuthTokenRefresher?,
    private val httpClientFactory: () -> HttpClient = { scope.McpStreamableHttpClient() },
    private val shellClientFactory: () -> HostShellClient = { scope.ShellClient() },
    private val ownsShellClient: Boolean = true,
    private val stdioWorkingDirectoryOverride: Path? = null,
    private val coordinateRefresh: McpRefreshCoordinator? = null,
    private val backgroundAdmission: McpBackgroundAdmission? = null,
) : ManagedMcpService, CoroutineScope by scope {
    override val coroutineContext: CoroutineContext
        get() = scope.coroutineContext

    private val transitionMutex: Mutex = Mutex()
    private var serviceState: McpServiceState = McpServiceState()
    private var closing: Boolean = false
    private val presealed = AtomicBoolean(false)
    private var nextIntentId: Long = 0L
    private var lazyHttpClient: HttpClient? = null
    private var lazyShellClient: HostShellClient? = null
    private val activeStdioRetirements = mutableMapOf<String, StdioRetirement>()
    private val unconfirmedStdioFailures = mutableMapOf<String, String>()
    private val pendingStdioStarts = mutableMapOf<String, PendingStdioStart>()
    private val allRetirements = mutableSetOf<Deferred<OwnerReleaseResult>>()
    private val closeInitiated = AtomicBoolean(false)
    private val closeRequested = CompletableDeferred<Unit>()
    private val shutdownDone = CompletableDeferred<Result<Unit>>()

    override val clients: StateFlow<Map<String, McpClient>>
        field = MutableStateFlow(emptyMap())
    override val authentication: StateFlow<Map<String, McpAuthenticationState>>
        field = MutableStateFlow(emptyMap())

    init {
        val settingsJob = launch(start = CoroutineStart.UNDISPATCHED) {
            // StateFlow conflates complete snapshots, including binding-only changes.
            settings.collect { reconcileSettings() }
        }
        launch(start = CoroutineStart.ATOMIC) {
            try {
                closeRequested.await()
            } finally {
                withContext(NonCancellable) {
                    runCatching { settingsJob.cancelAndJoin() }
                    val res = releaseResources()
                    shutdownDone.complete(res)
                }
                // Errors are delivered to closeAndJoin(); avoid leaking them onto SupervisorJob.
                this@McpServiceImpl.cancel()
            }
        }
    }

    private fun isBackgroundAllowed(): Boolean =
        !presealed.load() && (backgroundAdmission?.isDispatchAllowed() != false)

    override fun preseal() {
        presealed.store(true)
    }

    override fun reopenPreseal() {
        if (presealed.exchange(false) && !closeInitiated.load()) {
            launch { reconcileSettings() }
        }
    }

    /** Seals this service and initiates asynchronous shutdown of all owners and owned resources. */
    override fun close() {
        if (closeInitiated.compareAndSet(expectedValue = false, newValue = true)) {
            closeRequested.complete(Unit)
        }
    }

    /** Seals this service, awaits parallel retirement of all owners, closes owned clients, and rethrows release failures. */
    override suspend fun closeAndJoin() {
        close()
        val result = shutdownDone.await()
        scope.coroutineContext[Job]?.join()
        result.getOrThrow()
    }

    private suspend fun reconcileSettings() {
        val toCancelPending = mutableListOf<Job>()
        val toLaunchStdioWaiters = mutableListOf<StdioWaiterPlan>()

        transitionMutex.withLock {
            if (closing) return@withLock
            coroutineContext.ensureActive()
            val snapshot = settings.value
            val allConfigurations = snapshot.mcpServers
            val bindings = (snapshot as? BoundMcpSettings)?.httpBindings
            val configurations = allConfigurations.enabledConfigurations().filter { (name, config) ->
                bindings == null || config !is McpServerConfiguration.StreamableHttp || name in bindings
            }
            val identities = configurations.mapValues { (name, configuration) ->
                configuration.connectionIdentity(bindings?.get(name))
            }
            val previousAll = serviceState.allConfigurations
            authentication.update { currentAuth ->
                allConfigurations.mapValues { (name, configuration) ->
                    if (name in identities && previousAll[name] == configuration &&
                        identities[name] == serviceState.identities[name]
                    ) {
                        currentAuth[name] ?: configuration.persistedAuthenticationState()
                    } else {
                        configuration.persistedAuthenticationState()
                    }
                }
            }
            if (identities == serviceState.identities) {
                serviceState = serviceState.copy(allConfigurations = allConfigurations)
                serviceState.owners.forEach { (name, owner) ->
                    configurations[name]?.let(owner::updateConfiguration)
                }
                return@withLock
            }

            val previousOwners = serviceState.owners
            val runnableConfigurations = configurations.filterValues(
                McpServerConfiguration::hasRunnableAuthentication,
            )
            val retainedOwners = runnableConfigurations.mapNotNull { (name, configuration) ->
                previousOwners[name]
                    ?.takeIf { serviceState.identities[name] == identities[name] }
                    ?.also { owner -> owner.updateConfiguration(configuration) }
                    ?.let { owner -> name to owner }
            }.toMap()

            // Cancel unadmitted pending stdio waiters whose identity changed or was removed.
            // Unadmitted attempts never overwrite the last admitted predecessor's retirement.
            val pendingToRemove = pendingStdioStarts.filter { (name, pending) ->
                identities[name] != pending.identity
            }
            for ((name, pending) in pendingToRemove) {
                pendingStdioStarts.remove(name)
                toCancelPending += pending.job
            }

            val retiredOwners = previousOwners
                .filter { (name, owner) -> retainedOwners[name] !== owner }
            for ((name, owner) in retiredOwners) {
                startRetirementLocked(name, owner)
            }

            val nextOwners = mutableMapOf<String, McpClientOwner>()
            nextOwners.putAll(retainedOwners)
            val currentClients = clients.value
            val nextClients = mutableMapOf<String, McpClient>()
            val nextIdentities = identities.toMutableMap()

            for ((name, configuration) in configurations) {
                val binding = bindings?.get(name)
                if (!configuration.hasRunnableAuthentication()) {
                    val old = previousAll[name] as? McpServerConfiguration.StreamableHttp
                    val previous = currentClients[name]?.takeIf {
                        old != null && old.copy(
                            oauth = old.oauth?.toUninitialized(),
                            description = configuration.description,
                        ) == configuration
                    }
                    // Only the first logout may carry the directory across an epoch boundary.
                    val prior = previous?.httpBinding
                    val logout = if (prior == null) binding == null
                        else binding != null && prior.name == binding.name && prior.epoch == binding.epoch - 1
                    nextClients[name] = when {
                        previous is McpAuthenticationBlockedClient && prior == binding -> previous
                        previous is McpClientImpl && logout ->
                            McpAuthenticationBlockedClient(name, binding, previous.listTools())
                        else -> McpAuthenticationBlockedClient(name, binding, emptyList())
                    }
                    continue
                }
                val retained = retainedOwners[name]
                if (retained != null) {
                    nextClients[name] = currentClients[name]
                        ?.takeUnless { it is McpAuthenticationBlockedClient || it is McpStaticStateClient }
                        ?: retained.client()
                    continue
                }
                if (configuration is McpServerConfiguration.Stdio) {
                    val identity = identities.getValue(name)
                    val existingPending = pendingStdioStarts[name]
                    if (existingPending != null && existingPending.identity == identity) {
                        nextClients[name] = currentClients[name]
                            ?: McpStaticStateClient(
                                serverName = name,
                                initialState = McpClientState.Connecting,
                                unavailableMessage = "MCP server $name is connecting and is not available.",
                            )
                        continue
                    }
                    val blocked = unconfirmedStdioFailures[name]
                    if (blocked != null) {
                        nextClients[name] = McpStaticStateClient(
                            serverName = name,
                            initialState = McpClientState.Failed(McpClientFailureReason.Transport, blocked),
                            unavailableMessage = "MCP server $name is not available: $blocked",
                        )
                        continue
                    }
                    val intentId = ++nextIntentId
                    val placeholder = McpStaticStateClient(
                        serverName = name,
                        initialState = McpClientState.Connecting,
                        unavailableMessage = "MCP server $name is connecting and is not available.",
                    )
                    nextClients[name] = placeholder
                    val predecessor = activeStdioRetirements[name]
                    val waiterJob = launch(start = CoroutineStart.LAZY) {
                        awaitPredecessorAndStartStdio(name, intentId, identity, predecessor)
                    }
                    pendingStdioStarts[name] = PendingStdioStart(intentId, identity, waiterJob)
                    toLaunchStdioWaiters += StdioWaiterPlan(waiterJob)
                } else if (!isBackgroundAllowed()) {
                    // Cold-boot or live pre-seal: never launch new HTTP connects or token refreshes.
                    nextIdentities.remove(name)
                    nextClients[name] = McpStaticStateClient(
                        serverName = name,
                        initialState = McpClientState.Failed(
                            McpClientFailureReason.Transport,
                            "MCP server $name is pre-sealed for upgrade.",
                        ),
                        unavailableMessage = "MCP server $name is pre-sealed for upgrade.",
                    )
                } else {
                    val owner = createOwner(name, configuration, isStdio = false, binding = binding)
                    owner.startInitialConnect()
                    nextOwners[name] = owner
                    nextClients[name] = owner.client()
                }
            }

            serviceState = McpServiceState(
                allConfigurations = allConfigurations,
                identities = nextIdentities,
                owners = nextOwners,
            )
            clients.value = nextClients
        }

        toCancelPending.forEach { it.cancel() }
        toLaunchStdioWaiters.forEach { it.job.start() }
    }

    private fun startRetirementLocked(name: String, owner: McpClientOwner): Deferred<OwnerReleaseResult> {
        val settled = CompletableDeferred<OwnerReleaseResult>()
        val isStdio = owner.configuration is McpServerConfiguration.Stdio
        val retirement = if (isStdio) StdioRetirement(settled) else null
        if (retirement != null) {
            activeStdioRetirements[name] = retirement
        }
        allRetirements += settled
        launch(start = CoroutineStart.ATOMIC) {
            val result = withContext(NonCancellable) {
                runCatching { owner.closeAndAwaitRelease() }.getOrElse { error ->
                    OwnerReleaseResult(
                        confirmed = !isStdio,
                        failure = error,
                        diagnostic = owner.diagnostic(error),
                    )
                }
            }
            if (retirement != null) {
                withContext(NonCancellable) {
                    transitionMutex.withLock {
                        if (!result.confirmed && name !in unconfirmedStdioFailures) {
                            val secrets = (owner.configuration as McpServerConfiguration.Stdio).let {
                                it.diagnosticSecrets()
                            }
                            val rawMessage = result.diagnostic?.takeIf(String::isNotBlank)
                                ?: result.failure?.let(owner::diagnostic)
                                ?: "Previous stdio MCP process release could not be confirmed."
                            unconfirmedStdioFailures[name] = redactMcpDiagnostic(rawMessage, secrets)
                        }
                        if (activeStdioRetirements[name] === retirement) {
                            activeStdioRetirements.remove(name)
                        }
                    }
                }
            }
            settled.complete(result)
            withContext(NonCancellable) {
                transitionMutex.withLock {
                    if (!closing) allRetirements.remove(settled)
                }
            }
        }
        return settled
    }

    private suspend fun awaitPredecessorAndStartStdio(
        name: String,
        intentId: Long,
        identity: McpConnectionIdentity,
        predecessor: StdioRetirement?,
    ) {
        if (predecessor != null) {
            predecessor.settled.await()
        }
        transitionMutex.withLock {
            val pending = pendingStdioStarts[name]
            if (closing || pending == null || pending.intentId != intentId) return@withLock
            pendingStdioStarts.remove(name)
            val blocked = unconfirmedStdioFailures[name]
            if (blocked != null) {
                clients.value = clients.value + (
                    name to McpStaticStateClient(
                        serverName = name,
                        initialState = McpClientState.Failed(McpClientFailureReason.Transport, blocked),
                        unavailableMessage = "MCP server $name is not available: $blocked",
                    )
                )
                return@withLock
            }
            val configuration = settings.value.mcpServers[name]
                ?.takeIf { it.enabled && it.connectionIdentity() == identity }
                ?: return@withLock
            val owner = createOwner(name, configuration, isStdio = true, binding = null)
            // Register automatic initial connect BEFORE publishing client so manual reconnect coalesces.
            owner.startInitialConnect()
            serviceState = serviceState.copy(owners = serviceState.owners + (name to owner))
            clients.value = clients.value + (name to owner.client())
        }
    }

    private fun requireHttpClient(): HttpClient =
        lazyHttpClient ?: httpClientFactory().also { lazyHttpClient = it }

    private fun requireShellClient(): HostShellClient =
        lazyShellClient ?: shellClientFactory().also { lazyShellClient = it }

    private fun createOwner(
        name: String,
        configuration: McpServerConfiguration,
        isStdio: Boolean,
        binding: McpHttpBinding?,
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
        val serverShellClient = if (configuration is McpServerConfiguration.Stdio) {
            requireShellClient()
        } else {
            null
        }
        return McpClientOwner(
            scope = this,
            serverName = name,
            creationBinding = binding,
            initialConfiguration = configuration,
            isStdio = isStdio,
            openTransport = { attemptState, configurationProvider ->
                configurationProvider().openTransport(serverHttpClient, serverShellClient, attemptState)
            },
            publishCatalog = ::publishCatalog,
            release = { serverHttpClient?.close() },
            // Real-time read on this service's own clients flow; never acquire transitionMutex here.
            isPublished = { self -> (clients.value[name] as? McpClientImpl)?.owner === self },
            isBackgroundDispatchAllowed = ::isBackgroundAllowed,
            backgroundAdmission = backgroundAdmission,
        )
    }

    private suspend fun McpServerConfiguration.openTransport(
        serverHttpClient: HttpClient?,
        serverShellClient: HostShellClient?,
        attemptState: StdioAttemptState,
    ): Transport =
        when (this) {
            is McpServerConfiguration.StreamableHttp ->
                requireNotNull(serverHttpClient).openMcpStreamableHttpTransport(this)

            is McpServerConfiguration.Stdio ->
                requireNotNull(serverShellClient).openMcpStdioTransport(
                    this,
                    stdioWorkingDirectoryOverride,
                    attemptState,
                )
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

        if (!isBackgroundAllowed()) {
            throw IllegalStateException("MCP OAuth token refresh is pre-sealed for upgrade.")
        }
        val refreshLease = backgroundAdmission?.let { admission ->
            admission.tryEnterBackground()
                ?: throw IllegalStateException("MCP OAuth token refresh is pre-sealed for upgrade.")
        }
        updateAuthentication(serverName, McpAuthenticationState.Refreshing)
        var remoteRefreshStarted = false
        var refreshedCredentials: McpOAuthConfiguration.Initialized? = null
        var persistedAfterRefresh = false
        var unknownOutcomeRecorded = false
        fun recordRefreshUnknownIfNeeded() {
            if (unknownOutcomeRecorded || !remoteRefreshStarted || persistedAfterRefresh) return
            unknownOutcomeRecorded = true
            val code = if (refreshedCredentials != null) {
                "mcp_oauth_refresh_persist_unknown"
            } else {
                "mcp_oauth_refresh_remote_unknown"
            }
            backgroundAdmission?.recordUnknownOutcome(code)
        }
        val refreshHandoff = currentCoroutineContext()[StorageHandoffObserver] ?: StorageHandoffObserver()
        return try {
            suspend fun exchangeAndSave(): McpOAuthConfiguration.Initialized? {
                remoteRefreshStarted = true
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
            val credentials = withContext(refreshHandoff) {
                if (coordinateRefresh == null) exchangeAndSave()
                else coordinateRefresh.coordinate(serverName, initialized, ::exchangeAndSave)
            }
            if (refreshHandoff.observed) {
                recordRefreshUnknownIfNeeded()
                updateAuthentication(serverName, McpAuthenticationState.Authorized)
                throw StorageHandoff()
            }
            if (remoteRefreshStarted && refreshedCredentials != null && credentials != refreshedCredentials && credentials == initialized) {
                recordRefreshUnknownIfNeeded()
            } else {
                persistedAfterRefresh = true
            }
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
        } catch (cancellation: CancellationException) {
            recordRefreshUnknownIfNeeded()
            updateAuthentication(serverName, McpAuthenticationState.Authorized)
            throw cancellation
        } catch (handoff: StorageHandoff) {
            recordRefreshUnknownIfNeeded()
            updateAuthentication(serverName, McpAuthenticationState.Authorized)
            throw handoff
        } catch (failure: Throwable) {
            recordRefreshUnknownIfNeeded()
            if (refreshHandoff.observed) {
                updateAuthentication(serverName, McpAuthenticationState.Authorized)
                throw StorageHandoff()
            }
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
        } finally {
            refreshLease?.close()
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
        onPublished: () -> Unit,
    ): Boolean =
        transitionMutex.withLock {
            if (closing || serviceState.owners[owner.serverName] !== owner) return@withLock false
            owner.publishIfCurrent(
                catalog = catalog,
                publish = {
                    clients.value = clients.value + (owner.serverName to owner.client(catalog))
                },
                onPublished = onPublished,
            )
        }

    private suspend fun releaseResources(): Result<Unit> = withContext(NonCancellable) {
        val (pendingJobs, retirements, ownedShellClient) = transitionMutex.withLock {
            closing = true
            val pending = pendingStdioStarts.values.map { it.job }
            pendingStdioStarts.clear()
            for ((name, owner) in serviceState.owners) {
                startRetirementLocked(name, owner)
            }
            val tracked = allRetirements.toList()
            val shellClientToClose = if (ownsShellClient) lazyShellClient else null
            lazyShellClient = null
            serviceState = McpServiceState()
            clients.value = emptyMap()
            authentication.value = emptyMap()
            Triple(pending, tracked, shellClientToClose)
        }
        var combinedFailure: Throwable? = null
        pendingJobs.forEach { it.cancel() }
        for (job in pendingJobs) {
            job.join()
        }
        val finalRetirements = transitionMutex.withLock {
            (retirements + allRetirements).distinct()
        }
        for (retirement in finalRetirements) {
            val outcome = runCatching { retirement.await() }.getOrElse { error ->
                OwnerReleaseResult(confirmed = false, failure = error)
            }
            if (!outcome.confirmed) {
                combinedFailure = mergeDistinctFailure(
                    combinedFailure,
                    outcome.failure ?: IllegalStateException(
                        outcome.diagnostic ?: "Stdio MCP release could not be confirmed.",
                    ),
                )
            }
        }
        transitionMutex.withLock {
            allRetirements.clear()
            activeStdioRetirements.clear()
        }
        val closeClientErr = runCatching { ownedShellClient?.close() }.exceptionOrNull()
        combinedFailure = mergeDistinctFailure(combinedFailure, closeClientErr)
        if (combinedFailure != null) Result.failure(combinedFailure) else Result.success(Unit)
    }
}

/**
 * Creates an independently cancellable MCP service under this scope.
 * @throws IllegalArgumentException if the initial settings contain blank or duplicate
 * trimmed server names, before creating any resource or lifecycle child.
 */
internal fun CoroutineScope.McpServiceImpl(
    settings: StateFlow<McpSettings>,
    configurationStore: McpConfigurationStore?,
    tokenRefresher: McpOAuthTokenRefresher?,
    stdioWorkingDirectoryOverride: Path?,
    httpClientFactory: (() -> HttpClient)?,
    shellClientFactory: (() -> HostShellClient)?,
    coordinateRefresh: McpRefreshCoordinator?,
    backgroundAdmission: McpBackgroundAdmission? = null,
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
            shellClientFactory = shellClientFactory ?: { serviceScope.ShellClient() },
            ownsShellClient = shellClientFactory == null,
            stdioWorkingDirectoryOverride = stdioWorkingDirectoryOverride,
            coordinateRefresh = coordinateRefresh,
            backgroundAdmission = backgroundAdmission,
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

private class StdioRetirement(
    val settled: Deferred<OwnerReleaseResult>,
)

private class PendingStdioStart(
    val intentId: Long,
    val identity: McpConnectionIdentity,
    val job: Job,
)

private class StdioWaiterPlan(
    val job: Job,
)

private sealed interface McpConnectionIdentity {
    data class StreamableHttp(
        val binding: McpHttpBinding?,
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

internal fun sameHttpConnection(
    before: McpServerConfiguration.StreamableHttp,
    after: McpServerConfiguration.StreamableHttp,
): Boolean = before.connectionIdentity() == after.connectionIdentity()

private fun McpServerConfiguration.connectionIdentity(binding: McpHttpBinding? = null): McpConnectionIdentity =
    when (this) {
        is McpServerConfiguration.Stdio -> McpConnectionIdentity.Stdio(environmentId, command)
        is McpServerConfiguration.StreamableHttp -> McpConnectionIdentity.StreamableHttp(
            binding = binding,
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
