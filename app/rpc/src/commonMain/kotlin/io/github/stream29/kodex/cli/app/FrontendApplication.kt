@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.app

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.application.contract.*
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerDependencies
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerViewModel
import io.github.stream29.kodex.app.pathpicker.createDirectoryPickerViewModel
import io.github.stream29.kodex.app.schedules.SchedulesCatalogPort
import io.github.stream29.kodex.app.session.contract.NewSessionViewModelArguments
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.app.settings.createOpenAiLoginViewModel
import io.github.stream29.kodex.app.settings.createSessionSettingsViewModel
import io.github.stream29.kodex.app.settings.createSettingsViewModel
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.newsession.DefaultNewSessionViewModelFactory
import io.github.stream29.kodex.cli.newsession.NewSessionAcpClientsPort
import io.github.stream29.kodex.cli.rpc.*
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.parseNormalizedBackendEndpoint
import io.github.stream29.kodex.env.protocol.validateRemoteBackendUrl
import io.github.stream29.kodex.rpc.client.RestoringRpcClient
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.client.http.httpAgentBusiness
import io.github.stream29.kodex.rpc.client.http.httpAgentPreview
import io.github.stream29.kodex.rpc.client.http.httpGlobalBusiness
import io.github.stream29.kodex.rpc.client.http.httpOAuthAttemptBusiness
import io.github.stream29.kodex.rpc.client.http.withFailureObserver
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.local.BackendConnectionState
import io.github.stream29.kodex.rpc.local.FrontendRpcConnection
import io.github.stream29.kodex.rpc.models.FrontendErrorAdmission
import io.github.stream29.kodex.rpc.models.OAuthTarget
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.*

public actual suspend fun <R> withFrontendApplication(
    connection: FrontendRpcConnection,
    workingDirectory: String,
    applicationWidth: Int?,
    backendUrl: String?,
    render: suspend CoroutineScope.(KodexApplication) -> R,
): R = assembleFrontendApplication(
    legacyFrontendServices(connection), workingDirectory, applicationWidth, backendUrl,
    connection.state, connection.failureReason, render,
)

public actual suspend fun <R> withFrontendApplication(
    services: FrontendApplicationServices,
    workingDirectory: String,
    applicationWidth: Int?,
    backendUrl: String?,
    render: suspend CoroutineScope.(KodexApplication) -> R,
): R = assembleFrontendApplication(
    // Presentation-only compatibility with the old renderer signature, not an HTTP readiness
    // signal and never available to injected domain adapters. Removed with the legacy UI in 09.
    services, workingDirectory, applicationWidth, backendUrl, MutableStateFlow(BackendConnectionState.Connected),
    MutableStateFlow(null), render,
)

public actual fun httpFrontendServices(client: BusinessHttpClient): FrontendApplicationServices =
    FrontendApplicationServices { context ->
        val frontendScope = context.scope
        val observedClient = client.withFailureObserver { error ->
            if (error.businessErrorCode == BusinessErrorCode.UNAUTHENTICATED) context.onAuthExpired(error)
        }
        val oauth = httpOAuthAttemptBusiness(observedClient)
        val global = httpGlobalBusiness(observedClient, oauth)
        val agent = httpAgentBusiness(observedClient, httpAgentPreview(observedClient))
        val domains = context.openFrontendGlobalDomains(global) { target, scope ->
            startHttpOAuth(oauth, target, scope)
        }
        val views = openHttpSessionViews(
            scope = frontendScope,
            global = global,
            agent = agent,
            models = domains.settings.models,
            reportUnhandledError = context.reportUnhandledError,
            environments = domains.settings.environments,
            providerCatalogs = domains.settings.providerCatalogs,
            acpClients = domains.settings.acpClientsOrNull,
            reconnectNotifications = context.rpcReconnectNotifications(),
        )
        context.onClose { views.close() }
        val acpClientsPort = object : NewSessionAcpClientsPort {
            override suspend fun listClientConfigs() =
                global.listAcpClientConfigs().also { domains.settings.updateAcpClients(it) }
            override suspend fun probeClientConfigOptions(clientConfigId: String, cwd: String) =
                global.probeAcpClientConfigOptions(clientConfigId, cwd)
        }
        val draftFactory = DefaultNewSessionViewModelFactory(views, views, domains.settings, frontendScope, acpClientsPort)
        val catalog = domains.sessionGroups(
            open = { id, name, environmentId -> views.openImmediate(id, initialName = name, initialEnvironmentId = environmentId) },
            rename = { id, name -> renameHttpRootSession(global, agent, id, name) },
        )
        FrontendApplicationBinding(
            sessions = views,
            sessionGroups = catalog,
            newSession = draftFactory,
            settings = frontendSettingsFactory(
                settings = domains.settings,
                frontendScope = frontendScope,
                directoryPicker = domains.directoryPicker,
                editSettings = domains.editSettings,
                editAccess = domains.editAccess,
                reportUnhandledError = context.reportUnhandledError,
            ),
            login = domains.login,
            directoryPicker = domains.directoryPicker,
            newLineKey = domains.newLineKey,
            sidebarSettings = domains.sidebarSettings,
            recentEnvironment = domains.recentEnvironment,
            reportFrontendError = global::reportFrontendError,
            schedules = RpcSchedulesCatalog(globalBusinessViewPort(global), catalog, context.rpcReconnectNotifications()),
            subagents = RpcSubagentsSidebar(global::listSubagents, global::unifiedSessionCatalogNonce, context.rpcReconnectNotifications()),
        )
    }

private class RpcSchedulesCatalog(
    private val global: GlobalRpc,
    private val reads: io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupReads,
    private val notifications: RpcReconnectNotifications,
) : SchedulesCatalogPort {
    override suspend fun listAllSchedules() = global.listAllSchedules()
    override fun getSchedulesFlow() = resilientRpcFlow("Schedules", {
        reads.unifiedSessionCatalogNonce().conflate().map { listAllSchedules() }
    }, notifications)
    override suspend fun updateSchedule(scheduleId: Long, trigger: ScheduleTriggerSpec?, description: String?) {
        global.updateSchedule(scheduleId, trigger, description)
    }
    override suspend fun deleteSchedule(scheduleId: Long) {
        global.deleteSchedule(scheduleId)
    }
}

private suspend fun renameHttpRootSession(
    global: GlobalBusiness,
    agent: AgentBusiness,
    rootAgentId: AgentId,
    name: String,
) {
    check(global.isRootAgent(rootAgentId)) { "The original Session no longer exists." }
    agent.keepAgentAlive(rootAgentId)
    agent.renameSession(rootAgentId, name)
}

private fun frontendSettingsFactory(
    settings: RpcGlobalSettings,
    frontendScope: CoroutineScope,
    directoryPicker: (path: String, environmentId: String) -> DirectoryPickerViewModel,
    editSettings: () -> GlobalSettingsViewModel,
    editAccess: () -> AccessSettingsViewModel,
    reportUnhandledError: (Throwable) -> Unit,
): (root: () -> ApplicationViewModel) -> SettingsViewModelFactory = { root ->
    SettingsViewModelFactory { arguments ->
        val source = if (arguments.agent != null) {
            val selected = arguments.agent as? RpcAgentViewModel ?: error("Unknown frontend Agent view.")
            RpcSessionSettingsSource(
                selected, frontendScope, arguments.isAgentPageCurrent,
                canRenameSession = arguments.target?.rootAgent?.value === selected,
            )
        } else when (val target = arguments.target) {
            is RpcSessionView -> RpcSessionSettingsSource(target, frontendScope)
            null -> UnavailableSessionSettingsDataSource
            else -> error("Unknown frontend Session view.")
        }
        val targetEnvId = arguments.agent?.environmentId?.value?.trim()
            ?.takeIf(String::isNotEmpty)
            ?: arguments.target?.environmentId?.value?.trim()
                ?.takeIf(String::isNotEmpty)
            ?: resolveAncestorEnvironmentId(root(), arguments.agent)
        createSettingsViewModel(
            arguments.initialPage,
            editSettings(),
            createSessionSettingsViewModel(
                SessionSettingsDependencies(
                    source = source,
                    providerCatalogs = settings.providerCatalogs,
                    acpClients = settings.acpClients,
                    environments = settings.environments,
                    defaultNewSessionSettings = settings.settings.projectState { it.newSession },
                    createDirectoryPicker = { envId, path -> directoryPicker(path, envId.ifBlank { targetEnvId }) },
                    reportUnhandledError = { error, _ -> reportUnhandledError(error) },
                ),
                frontendScope,
            ),
            RpcNewSessionSettings(settings, frontendScope),
            editAccess(),
        )
    }
}

private fun resolveAncestorEnvironmentId(root: ApplicationViewModel, agent: AgentViewModel?): String {
    val nav = root.navigation.value
    val tabs = nav.builtInTabs
    val tab = tabs.firstOrNull { it.agent.value === agent }
    var ancestor = tab?.let { nav.parentAgentIds[it.agentId] }
    val visited = mutableSetOf<AgentId>()
    var found: String? = null
    while (ancestor != null && visited.add(ancestor) && found == null) {
        found = tabs.firstOrNull { it.agentId == ancestor }
            ?.environmentId?.value?.trim()
            ?.takeIf(String::isNotEmpty)
        ancestor = nav.parentAgentIds[ancestor]
    }
    return found.orEmpty()
}

private fun legacyFrontendServices(connection: FrontendRpcConnection): FrontendApplicationServices =
    FrontendApplicationServices { context ->
        val (cwd, applicationWidth, backendUrl) = Triple(context.workingDirectory, context.applicationWidth, context.backendUrl)
        val frontendScope = context.scope
        val reportUnhandledError = context.reportUnhandledError
        val services = RpcServices(RestoringRpcClient(connection))
        val boundGlobalRpc = { RpcServices(RestoringRpcClient(connection.bindOperation())).global }
        val accessBackendUrl = backendUrl?.let { url ->
            try {
                validateRemoteBackendUrl(url, allowInsecureLoopback = true)
                parseNormalizedBackendEndpoint(url).httpBaseUrl
            } catch (_: IllegalArgumentException) {
                null
            }
        }
        val notifications = context.rpcReconnectNotifications()
        val settings = RpcGlobalSettings.open(services.global, frontendScope, applicationWidth ?: 0, notifications)
        context.onClose { settings.close() }
        val sessionViews = RpcSessionViews(
            scope = frontendScope,
            services = services,
            models = settings.models,
            reportUnhandledError = reportUnhandledError,
            connectionAvailable = { connection.available },
            environments = settings.environments,
            providerCatalogs = settings.providerCatalogs,
            acpClients = settings.acpClients,
        )
        context.onClose { sessionViews.close() }
        connection.onReconnection { client, isConnected ->
            sessionViews.reactivate(RpcServices(RestoringRpcClient(client)), isConnected)
        }
        val draftFactory = DefaultNewSessionViewModelFactory(sessionViews, sessionViews, settings, frontendScope)
        val directoryPicker = { path: String, environmentId: String ->
            val normalizedEnv = environmentId.trim()
            val envDescriptor = settings.environments.value.firstOrNull { it.environmentId.value == normalizedEnv }
            val envLabel = envDescriptor?.displayName?.takeIf(String::isNotBlank)
                ?: envDescriptor?.hostname?.takeIf(String::isNotBlank)
                ?: normalizedEnv.takeIf(String::isNotBlank)
            val deps = object : DirectoryPickerDependencies {
                override val browser = RpcDirectoryPickerBrowser(services.global, path, normalizedEnv)
            }
            createDirectoryPickerViewModel(path, deps, frontendScope, normalizedEnv, envLabel)
        }
        val onlineIds = settings.environments.value.filter { it.status == EnvironmentStatus.Online }
            .mapTo(mutableSetOf()) { it.environmentId.value }
        val recentEnvironment = if (onlineIds.isEmpty()) null else try {
            services.global.listSessionGroupHeads()
                .filter { it.environmentId in onlineIds }
                .maxByOrNull { it.latestUpdatedAt?.toEpochMilliseconds() ?: Long.MIN_VALUE }?.environmentId
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            ApplicationLogger.debug(failure) { "Couldn't read recent session environment; using online inventory." }
            null
        }
        val reads = RpcCatalogReads(frontendScope, services.global, settings.environments, notifications, settings.acpClients)
        FrontendApplicationBinding(
            sessions = sessionViews,
            sessionGroups = RpcApplicationSessionCatalog(services, sessionViews, reads),
            newSession = draftFactory,
            settings = frontendSettingsFactory(
                settings = settings,
                frontendScope = frontendScope,
                directoryPicker = directoryPicker,
                editSettings = { RpcGlobalEditor(settings, services.global, frontendScope, cwd, boundGlobalRpc) },
                editAccess = { createAccessSettingsViewModel(RpcAccessSettingsDataSource(boundGlobalRpc), frontendScope, accessBackendUrl) },
                reportUnhandledError = reportUnhandledError,
            ),
            login = OpenAiLoginViewModelFactory { target ->
                createOpenAiLoginViewModel(
                    dependencies = OpenAiLoginDependencies {
                        startRpcOAuth(boundGlobalRpc(), OAuthTarget.OpenAi(target), frontendScope)
                    },
                    ownerScope = frontendScope,
                )
            },
            directoryPicker = directoryPicker,
            newLineKey = settings.frontend.settings.projectState { it.newLineKey },
            sidebarSettings = createSidebarSettingsViewModel(settings, frontendScope, applicationWidth != null),
            recentEnvironment = recentEnvironment.orEmpty(),
            reportFrontendError = services.global::reportFrontendError,
            schedules = RpcSchedulesCatalog(services.global, reads, notifications),
            subagents = RpcSubagentsSidebar(services.global::listSubagents, services.global::unifiedSessionCatalogNonce, notifications),
        )
    }

private suspend fun <R> assembleFrontendApplication(
    services: FrontendApplicationServices,
    cwd: String,
    applicationWidth: Int?,
    backendUrl: String?,
    connectionState: StateFlow<BackendConnectionState>,
    connectionFailureReason: StateFlow<String?>,
    render: suspend CoroutineScope.(KodexApplication) -> R,
): R = coroutineScope {
    val owner = SupervisorJob(coroutineContext[Job])
    val cleanupActions = mutableListOf<suspend () -> Unit>()
    var application: ApplicationViewModel? = null
    var failure: Throwable? = null
    val authenticationExpired = MutableStateFlow<String?>(null)
    val onAuthExpired: (Throwable) -> Unit = { error ->
        authenticationExpired.compareAndSet(null, error.diagnostic())
    }
    val frontendScope = CoroutineScope(coroutineContext + owner)
    val toasts = FrontendToastHost(frontendScope)
    val unhandledErrors = MutableSharedFlow<String?>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val reportUnhandledError: (Throwable) -> Unit = { error ->
        if (error !is CancellationException) {
            ApplicationLogger.error(error) { "Application operation failed." }
            if (error.businessErrorCode == BusinessErrorCode.UNAUTHENTICATED) onAuthExpired(error)
            else toasts.show(error.diagnostic(), FrontendToastSeverity.Error, key = "operation:${error.diagnosticKey()}")
            unhandledErrors.tryEmit(error.message)
        }
    }
    val supervisedScope = CoroutineScope(frontendScope.coroutineContext + CoroutineExceptionHandler { _, error ->
        reportUnhandledError(error)
    })
    try {
        val binding = services.open(FrontendApplicationContext(
            supervisedScope, cwd, applicationWidth, backendUrl, reportUnhandledError,
            authenticationExpired.asStateFlow(), onAuthExpired,
            onSubscriptionFailure = { name, error ->
                ApplicationLogger.warn(error) { "$name updates interrupted; reconnecting." }
                toasts.show(
                    "$name updates interrupted. Reconnecting automatically.\n${error.diagnostic()}",
                    FrontendToastSeverity.Warning,
                    key = "reconnect:${error.diagnosticKey()}",
                )
            },
            onSubscriptionRecovered = {
                toasts.show("Backend updates resumed.", FrontendToastSeverity.Info)
            },
            registerCleanup = { cleanupActions.add(it) },
        ))
        lateinit var root: ApplicationViewModel
        root = createApplicationViewModel(
            binding.sessions, binding.newSession, binding.settings { root }, binding.login, binding.directoryPicker,
            NewSessionViewModelArguments(cwd, binding.recentEnvironment, backendUrl),
            supervisedScope,
            sessionGroups = binding.sessionGroups,
            schedules = binding.schedules,
            subagents = binding.subagents,
        )
        application = root
        supervisedScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                unhandledErrors.collect { message ->
                    try {
                        if (binding.reportFrontendError(message) == FrontendErrorAdmission.RejectedOverload) {
                            ApplicationLogger.warn { "Frontend error observation was rejected by the backend queue." }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        ApplicationLogger.warn { "Frontend error observation could not be admitted." }
                    }
                }
            }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Throwable) { ApplicationLogger.error(error) { "Notification subscription ended." } }
        }
        val result = KodexApplication(
            root,
            binding.newLineKey,
            binding.sidebarSettings,
            reportUnhandledError,
            connectionState,
            connectionFailureReason,
            authenticationExpired.asStateFlow(),
            toasts,
        )
        render(result)
    } catch (error: Throwable) {
        failure = error
        throw error
    } finally {
        withContext(NonCancellable) {
            val original = failure
            suspend fun cleanup(action: suspend () -> Unit) {
                try { action() } catch (error: Throwable) {
                    if (failure == null) failure = error else failure.addSuppressed(error)
                }
            }
            cleanup { application?.close() }
            cleanupActions.asReversed().forEach { cleanup(it) }
            cleanup { owner.cancelAndJoin() }
            cleanup { application?.shutdown() }
            if (original == null) failure?.let { throw it }
        }
    }
}

private val ApplicationLogger = KotlinLogging.logger {}

private fun Throwable.diagnostic(): String = message?.takeIf(String::isNotBlank) ?: toString()

// Keep the first complete diagnostic visible, but do not use route or per-attempt IDs as outage identity.
private fun Throwable.diagnosticKey(): String {
    businessErrorCode?.let { return it.name }
    if (this is BusinessCallException) {
        val engine = generateSequence(cause) { it.cause }.take(12).lastOrNull()
        return "${failure::class.simpleName}:${engine?.let { it::class.simpleName } ?: detail?.substringBefore('\n')}"
    }
    return diagnostic()
}
