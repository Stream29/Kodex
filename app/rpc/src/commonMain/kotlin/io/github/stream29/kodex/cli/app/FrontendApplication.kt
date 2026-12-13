@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.app

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.agent.contract.AgentTimelineControlRejected
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.application.contract.*
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerViewModel
import io.github.stream29.kodex.app.schedules.SchedulesCatalogPort
import io.github.stream29.kodex.app.session.contract.NewSessionViewModelArguments
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.app.settings.createSessionSettingsViewModel
import io.github.stream29.kodex.app.settings.createSettingsViewModel
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.newsession.DefaultNewSessionViewModelFactory
import io.github.stream29.kodex.cli.newsession.NewSessionAcpClientsPort
import io.github.stream29.kodex.cli.rpc.*
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.client.http.httpAgentBusiness
import io.github.stream29.kodex.rpc.client.http.httpAgentPreview
import io.github.stream29.kodex.rpc.client.http.httpGlobalBusiness
import io.github.stream29.kodex.rpc.client.http.httpOAuthAttemptBusiness
import io.github.stream29.kodex.rpc.client.http.httpStatelessAgentBusiness
import io.github.stream29.kodex.rpc.client.http.withFailureObserver
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes
import io.github.stream29.kodex.rpc.models.FrontendErrorAdmission
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.*

public actual suspend fun <R> withFrontendApplication(
    services: FrontendApplicationServices,
    workingDirectory: String,
    applicationWidth: Int?,
    backendUrl: String?,
    render: suspend CoroutineScope.(KodexApplication) -> R,
): R = assembleFrontendApplication(services, workingDirectory, applicationWidth, backendUrl, render)

@OptIn(ExperimentalCoroutinesApi::class)
public actual fun httpFrontendServices(
    client: BusinessHttpClient,
    workspaceFiles: ((GlobalBusiness) -> WorkspaceFilesPort)?,
): FrontendApplicationServices = httpFrontendServices(client, kotlinx.coroutines.flow.emptyFlow(), workspaceFiles)

public actual fun Throwable.isRetryableFrontendReadFailure(): Boolean =
    isRetryableRpcRead()

@OptIn(ExperimentalCoroutinesApi::class)
public actual fun httpFrontendServices(
    client: BusinessHttpClient,
    onlineWakeups: kotlinx.coroutines.flow.Flow<Unit>,
    workspaceFiles: ((GlobalBusiness) -> WorkspaceFilesPort)?,
): FrontendApplicationServices =
    FrontendApplicationServices { context ->
        context.onlineWakeups = onlineWakeups
        val frontendScope = context.scope
        val observedClient = client.withFailureObserver { error ->
            if (error.businessErrorCode == BusinessErrorCode.UNAUTHENTICATED) context.onAuthExpired(error)
        }
        val oauth = httpOAuthAttemptBusiness(observedClient)
        val global = httpGlobalBusiness(observedClient, oauth)
        val agent = httpAgentBusiness(observedClient, httpAgentPreview(observedClient))
        val stateless = httpStatelessAgentBusiness(observedClient)
        val turnErrors = TurnErrorSubscription { agentId, onReady ->
            stateless.observeTurnErrors(agentId).onStart { onReady() }
        }
        val domains = context.openFrontendGlobalDomains(global) { target, scope ->
            startHttpOAuth(oauth, target, scope)
        }
        val views = openHttpSessionViews(
            scope = frontendScope,
            global = global,
            agent = agent,
            client = observedClient,
            turnErrors = turnErrors,
            models = domains.settings.models,
            reportUnhandledError = context.reportUnhandledError,
            environments = domains.settings.environments,
            providerCatalogs = domains.settings.providerCatalogs,
            acpClients = domains.settings.acpClientsOrNull,
            reconnectNotifications = context.rpcReconnectNotifications(),
            catalogChanges = domains.catalogChanges,
        )
        context.onClose { views.close() }
        val acpClientsPort = object : NewSessionAcpClientsPort {
            override suspend fun listClientConfigs() =
                global.listAcpClientConfigs().also { domains.settings.updateAcpClients(it) }
            override suspend fun probeClientConfigOptions(clientConfigId: String, cwd: String) =
                global.probeAcpClientConfigOptions(clientConfigId, cwd)
            override fun reportFailure(failure: Throwable) = context.reportUnhandledError(failure)
        }
        val draftFactory = DefaultNewSessionViewModelFactory(views, views, domains.settings, frontendScope, acpClientsPort)
        val catalog = domains.sessionGroups(
            open = { id, name, environmentId, completionStatus, lifecycle, hasError ->
                views.openImmediate(
                    id,
                    initialName = name,
                    initialEnvironmentId = environmentId,
                    initialCompletionStatus = completionStatus,
                    initialSessionLifecycle = lifecycle,
                    initialHasError = hasError,
                )
            },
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
            schedules = RpcSchedulesCatalog(global, frontendScope, context.rpcReconnectNotifications()),
            subagents = RpcSubagentsSidebar(
                global::listSubagents, catalog::unifiedSessionCatalogNonce, context.rpcReconnectNotifications(), catalog.environments,
            ),
            turnErrors = { tab ->
                tab.agent.flatMapLatest { (it as? RpcAgentViewModel)?.binding?.turnErrors ?: emptyFlow() }
            },
            workspaceFilesPort = workspaceFiles?.invoke(global),
        )
    }

@OptIn(ExperimentalCoroutinesApi::class)
private class RpcSchedulesCatalog(
    private val global: GlobalBusiness,
    scope: CoroutineScope,
    private val notifications: RpcReconnectNotifications,
) : SchedulesCatalogPort {
    private val route = GlobalBusinessRoutes.getSchedulesFlow
    private val stream = "Schedules (${route.id} ${route.pathTemplate})"
    private val outage = RpcOutage(scope, notifications)

    override suspend fun listAllSchedules() = global.listAllSchedules()
    override fun getSchedulesFlow() = notifications.authenticationExpired.transformLatest { expired ->
        if (expired != null) {
            outage.recovered()
            awaitCancellation()
        }
        emitAll(global.getSchedulesFlow().onCompletion { failure ->
            if (failure == null) {
                throw BusinessCallException(BusinessCallFailure.Transient, route.id, "$stream subscription ended unexpectedly (EOF).")
            }
        })
    }.catch { failure ->
        throw IllegalStateException("$stream interrupted: ${failure.frontendDiagnostic()}", failure)
    }
    override fun onSubscriptionInterrupted(failure: Throwable): Boolean {
        val reason = failure.cause ?: failure
        if (reason.businessErrorCode == BusinessErrorCode.UNAUTHENTICATED) notifications.onAuthExpired(reason)
        if (notifications.authenticationExpired.value != null || !reason.isRetryableRpcRead()) return false
        outage.interrupted(stream, reason)
        return true
    }
    override fun onSubscriptionRecovered() = outage.recovered()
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
                sessionNameFlow = (arguments.target as? RpcSessionView)?.takeIf { it.rootAgent.value === selected }?.name,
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

private suspend fun <R> assembleFrontendApplication(
    services: FrontendApplicationServices,
    cwd: String,
    applicationWidth: Int?,
    backendUrl: String?,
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
            else if (error !is AgentTimelineControlRejected) {
                val detail = error.diagnostic()
                toasts.show(detail, FrontendToastSeverity.Error, key = "operation:$detail")
            }
            // Typed live rejections are presented by ApplicationViewModel's exact-Agent observer.
            if (error !is AgentTimelineControlRejected) unhandledErrors.tryEmit(error.diagnostic())
        }
    }
    val outages = RpcOutages()
    val supervisedScope = CoroutineScope(frontendScope.coroutineContext + outages + CoroutineExceptionHandler { _, error ->
        reportUnhandledError(error)
    })
    supervisedScope.launch {
        outages.incidents.collect { incidents ->
            val message = incidents.values.takeIf { it.isNotEmpty() }?.joinToString(
                separator = "\n\n",
                prefix = "Backend updates interrupted. Reconnecting automatically.\n",
            ) { incident ->
                val stream = incident.stream
                val error = incident.failure
                val route = error.findBusinessCall()?.routeId?.let(diagnosticRoutes::get)
                val heading = if (route != null && route.pathTemplate !in stream) {
                    "$stream (${route.id} ${route.pathTemplate})"
                } else stream
                "$heading\n${error.diagnostic()}"
            }
            toasts.updatePersistent("rpc-stream-outage", message, FrontendToastSeverity.Warning)
        }
    }
    try {
        val binding = services.open(FrontendApplicationContext(
            supervisedScope, cwd, applicationWidth, backendUrl, reportUnhandledError,
            authenticationExpired.asStateFlow(), onAuthExpired,
            onSubscriptionFailure = { name, error ->
                ApplicationLogger.warn(error) { "$name updates interrupted; reconnecting." }
            },
            onSubscriptionRecovered = {},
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
            turnErrors = binding.turnErrors,
            toastHost = toasts,
            workspaceFilesPort = binding.workspaceFilesPort,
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

private fun Throwable.diagnostic(): String =
    if (this !is BusinessCallException && cause == null && suppressedExceptions.isEmpty()) message?.takeIf(String::isNotBlank) ?: toString()
    else frontendDiagnostic()

private val diagnosticRoutes =
    (GlobalBusinessRoutes.all + AgentBusinessRoutes.all + StatelessAgentRoutes.routes).associateBy { it.id }
