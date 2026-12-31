@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.app

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.app.schedules.SchedulesCatalogPort
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SubagentReads
import io.github.stream29.kodex.frontend.component.agent.contract.AgentTimelineControlRejected
import io.github.stream29.kodex.frontend.component.agent.contract.AgentViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.sessioncatalog.viewmodel.contract.*
import io.github.stream29.kodex.app.session.contract.AgentTabRole
import io.github.stream29.kodex.app.sessioncatalog.contract.role
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.NewSessionViewModelArguments
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.frontend.component.settings.viewmodel.settings.createSessionSettingsViewModel
import io.github.stream29.kodex.frontend.component.settings.viewmodel.settings.createSettingsViewModel
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.frontend.rpc.cache.FrontendWorkspaceCache
import io.github.stream29.kodex.frontend.rpc.cache.WorkspaceCacheRuntime
import io.github.stream29.kodex.frontend.rpc.cache.openWorkspaceCacheRuntime
import io.github.stream29.kodex.frontend.rpc.newsession.DefaultNewSessionViewModelFactory
import io.github.stream29.kodex.frontend.component.application.viewmodel.newsession.ObservableNewSessionAcpClientsPort
import io.github.stream29.kodex.cli.rpc.*
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.client.http.httpAgentBusiness
import io.github.stream29.kodex.rpc.client.http.httpAuthBusiness
import io.github.stream29.kodex.cli.settings.SettingsNavState
import io.github.stream29.kodex.frontend.component.session.contract.AgentTabViewModel
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.rpc.client.http.httpGlobalBusiness
import io.github.stream29.kodex.rpc.client.http.withFailureObserver
import io.github.stream29.kodex.rpc.contract.http.AuthRoutes
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.AccessPasswordChangeResult
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.*

public actual suspend fun <R> withFrontendApplication(
    services: FrontendApplicationServices,
    workingDirectory: String,
    applicationWidth: Int?,
    backendUrl: String?,
    initialSidebarSeed: SidebarLocalSeed?,
    initialWorkspaceSeed: WorkspaceLocalSeed?,
    onUpgradeRequired: ((Throwable) -> Boolean)?,
    render: suspend CoroutineScope.(KodexApplication) -> R,
): R = assembleFrontendApplication(
    services,
    workingDirectory,
    applicationWidth,
    backendUrl,
    initialSidebarSeed,
    initialWorkspaceSeed,
    onUpgradeRequired,
    render,
)

@OptIn(ExperimentalCoroutinesApi::class)
public actual fun httpFrontendServices(
    client: BusinessHttpClient,
    environmentFiles: ((GlobalBusiness, (BusinessCallException) -> Unit) -> EnvironmentFilesPort)?,
): FrontendApplicationServices = httpFrontendServices(client, kotlinx.coroutines.flow.emptyFlow(), environmentFiles)

public actual fun Throwable.isRetryableFrontendReadFailure(): Boolean =
    isRetryableRpcRead()

@OptIn(ExperimentalCoroutinesApi::class)
public actual fun httpFrontendServices(
    client: BusinessHttpClient,
    onlineWakeups: kotlinx.coroutines.flow.Flow<Unit>,
    environmentFiles: ((GlobalBusiness, (BusinessCallException) -> Unit) -> EnvironmentFilesPort)?,
    validateSession: (io.github.stream29.kodex.rpc.models.AuthSession) -> Unit,
    runPasswordChange: (suspend (UserContext, suspend () -> AccessPasswordChangeResult) -> AccessPasswordChangeResult)?,
    refreshProfileRole: Boolean,
    cache: FrontendWorkspaceCache?,
): FrontendApplicationServices =
    FrontendApplicationServices { context ->
        context.onlineWakeups = onlineWakeups
        val frontendScope = context.scope
        var workspaceCache: WorkspaceCacheRuntime? = null
        val observer: (BusinessCallException) -> Unit = { error ->
            when {
                error.hasBusinessErrorCode(BusinessErrorCode.UNAUTHENTICATED) -> {
                    workspaceCache?.triggerAuthExpiredRevocation()
                    context.onAuthExpired(error)
                }
                error.hasBusinessErrorCode(BusinessErrorCode.UPGRADE_REQUIRED) -> context.reportUnhandledError(error)
            }
        }
        val observedClient = client.withFailureObserver(observer)
        val session = httpAuthBusiness(observedClient).session()
        validateSession(session)
        check(session.authenticated) { "Sign in to open this workspace." }
        val identity = MutableStateFlow(SettingsIdentity(
            userId = checkNotNull(session.userId),
            username = checkNotNull(session.username),
            email = session.email,
            displayName = checkNotNull(session.displayName),
            tenantId = checkNotNull(session.tenantId),
            tenantName = checkNotNull(session.tenantName),
            role = checkNotNull(session.role),
        ))
        if (cache != null) {
            val runtimeCache = openWorkspaceCacheRuntime(
                cache = cache,
                contextBackendUrl = context.backendUrl,
                session = session,
                workspaceScope = frontendScope,
            )
            if (runtimeCache != null) {
                workspaceCache = runtimeCache
                // Registered before downstream bindings so reverse-order teardown runs this last
                // (after tabs close), awaiting any in-flight 401 clear and closing an owned store.
                context.onClose { runtimeCache.finishTeardown() }
                cache.onBound(runtimeCache.handle)
                if (context.authenticationExpired.value != null) {
                    runtimeCache.triggerAuthExpiredRevocation()
                } else {
                    frontendScope.launch(start = CoroutineStart.UNDISPATCHED) {
                        context.authenticationExpired.first { it != null }
                        runtimeCache.triggerAuthExpiredRevocation()
                    }
                }
            }
        }
        suspend fun readProfileRole(caller: UserContext): UserContext {
            val read = currentCoroutineContext()
            val notifications = context.rpcReconnectNotifications()
            fun eligible(current: SettingsIdentity): Boolean =
                read.isActive && !notifications.isStopped && UserContext(current.userId, current.tenantId, current.role) == caller

            fun requireCurrent(current: SettingsIdentity) {
                if (eligible(current)) return
                read.ensureActive()
                if (notifications.isStopped) throw CancellationException("Workspace stopped.")
                error("The workspace identity changed while checking the role. Reopen Profile to check again.")
            }

            requireCurrent(identity.value)
            val latest = try {
                observedClient.unary(AuthRoutes.session, Unit, Unit, mayRetry = { eligible(identity.value) })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                read.ensureActive()
                if (notifications.isStopped) throw CancellationException("Workspace stopped.")
                throw failure
            }
            requireCurrent(identity.value)
            if (!latest.authenticated) {
                workspaceCache?.revokeForAuthOrSubjectChange()
                error("The session is no longer signed in.")
            }
            if (latest.backendInstanceId != session.backendInstanceId ||
                latest.userId != session.userId || latest.tenantId != session.tenantId ||
                latest.userId != caller.userId || latest.tenantId != caller.tenantId
            ) {
                workspaceCache?.revokeForAuthOrSubjectChange()
                error("The session no longer matches this workspace.")
            }
            val role = checkNotNull(latest.role)
            if (identity.value.role != role) {
                workspaceCache?.revokeForRoleChange(role)
            }
            val accepted = identity.updateAndGet { current ->
                requireCurrent(current)
                if (current.role == role) current else current.copy(role = role)
            }
            return UserContext(accepted.userId, accepted.tenantId, accepted.role)
        }
        val global = httpGlobalBusiness(observedClient, session)
        val agent = httpAgentBusiness(observedClient, session)
        val liveErrors = resilientRpcFlow("Turn errors", global::turnErrors, context.rpcReconnectNotifications())
            .buffer(16, BufferOverflow.DROP_OLDEST)
            .shareIn(frontendScope, SharingStarted.Eagerly, replay = 0)
        val passwordChangeRunner: (suspend (suspend () -> AccessPasswordChangeResult) -> AccessPasswordChangeResult)? =
            runPasswordChange?.let { execute ->
                { call ->
                    val current = identity.value
                    execute(UserContext(current.userId, current.tenantId, current.role), call)
                }
            }
        val domains = context.openFrontendGlobalDomains(
            global = global,
            onAccountEmailStatus = { caller, status ->
                identity.update { current ->
                    if (UserContext(current.userId, current.tenantId, current.role) == caller) {
                        current.copy(email = status?.email)
                    } else current
                }
            },
            runPasswordChange = passwordChangeRunner,
        ) { target, scope, resourceScope ->
            startHttpOAuth(global, target, scope, resourceScope)
        }
        val views = openHttpSessionViews(
            scope = frontendScope,
            global = global,
            agent = agent,
            liveErrors = liveErrors,
            reportUnhandledError = context.reportUnhandledError,
            environments = domains.settings.environments,
            providerCatalogs = domains.settings.providerCatalogs,
            acpClients = domains.settings.acpClientsOrNull,
            reconnectNotifications = context.rpcReconnectNotifications(),
            catalogChanges = domains.catalogChanges,
            tabInvalidations = domains.tabInvalidations,
            tabReadiness = domains.catalogInvalidations?.let { it::currentReadiness },
            toastHost = context.toastHost,
            historyCache = workspaceCache?.historyCache,
            contextAxisCache = workspaceCache?.contextAxisCache,
        )
        context.onClose { views.close() }
        // Registered after views.close() so reverse-order teardown detaches the local cache handle
        // first, immediately blocking late writebacks while closing tabs.
        workspaceCache?.let { runtimeCache ->
            context.onClose { runtimeCache.detach() }
        }
        val acpClientsPort = object : ObservableNewSessionAcpClientsPort {
            override val clientConfigs = domains.settings.draftAcpClientsOrNull
            override suspend fun listClientConfigs() = domains.settings.listAcpClientConfigs(global, forDraft = true)
            override suspend fun probeClientConfigOptions(clientConfigId: String, cwd: String) =
                global.probeAcpClientConfigOptions(clientConfigId, cwd).also { probed ->
                    domains.settings.applyProbedAcpClient(probed)
                }
            override fun reportFailure(failure: Throwable) = context.reportUnhandledError(failure)
        }
        val draftFactory = DefaultNewSessionViewModelFactory(views, views, domains.settings, frontendScope, acpClientsPort)
        FrontendApplicationBinding(
            sessions = views,
            sessionGroups = domains.sessionGroups,
            summaries = views.summaries,
            newSession = draftFactory,
            settings = frontendSettingsFactory(
                principal = identity,
                rpc = global,
                settings = domains.settings,
                frontendScope = frontendScope,
                governance = createGovernance(
                    frontendScope, global, domains.settings, identity, context.rpcReconnectNotifications(),
                ),
                editSettings = domains.editSettings,
                editAccess = domains.editAccess,
                reportUnhandledError = context.reportUnhandledError,
                readProfileRole = if (refreshProfileRole) ::readProfileRole else null,
            ),
            login = domains.login,
            directoryPicker = domains.directoryPicker,
            newLineKey = domains.newLineKey,
            sidebarSettings = domains.sidebarSettings,
            recentEnvironment = domains.recentEnvironment,
            reportFrontendError = global::reportFrontendError,
            schedules = SchedulesCatalogPort(
                domains.catalogChanges, global::listAllSchedules,
                update = { id, edit -> global.updateSchedule(id, edit.trigger, edit.description, edit.message, edit.enabled) },
                delete = { global.deleteSchedule(it) },
                invalidations = domains.catalogInvalidations,
            ),
            subagents = SubagentReads(
                domains.catalogChanges,
                domains.sessionGroups.environments,
                invalidations = domains.catalogInvalidations,
            ) { id, query ->
                try {
                    global.listSubagents(id, query)
                } catch (failure: Exception) {
                    if (failure.businessErrorCode == BusinessErrorCode.UNAUTHENTICATED) context.rpcReconnectNotifications().onAuthExpired(failure)
                    throw failure
                }
            },
            turnErrors = liveErrors,
            environmentFilesPort = environmentFiles?.invoke(global, observer),
            recentDirectories = domains.recentDirectories,
        )
    }

private fun frontendSettingsFactory(
    principal: MutableStateFlow<SettingsIdentity>,
    rpc: GlobalBusiness,
    settings: RpcGlobalSettings,
    frontendScope: CoroutineScope,
    governance: () -> GovernanceViewModel,
    editSettings: () -> GlobalSettingsViewModel,
    editAccess: () -> AccessSettingsViewModel,
    reportUnhandledError: (Throwable) -> Unit,
    readProfileRole: (suspend (UserContext) -> UserContext)?,
): (root: () -> ApplicationViewModel) -> SettingsViewModelFactory = { root ->
    object : SettingsViewModelFactory {
        override val identity = principal.asStateFlow()
        override fun create(initialPage: SettingsNavState): SettingsViewModel = createSettingsViewModel(
            initialPage, identity, editSettings(), governance(),
            createSharedPreferences(frontendScope, rpc, settings, identity, root), editAccess(), frontendScope,
            readProfileRole = readProfileRole,
        )

        override fun createSessionEditor(
            tab: AgentTabViewModel, agent: AgentViewModel, isCurrent: () -> Boolean,
        ): SessionSettingsViewModel {
            val target = tab as RpcAgentTab
            val source = when {
                target.agent.value !== agent -> UnavailableSessionSettingsDataSource
                target.summary?.role == AgentTabRole.Root ->
                    RpcSessionSettingsSource(target, target.current(), frontendScope, isCurrent)
                else -> RpcSessionSettingsSource(agent as RpcAgentViewModel, frontendScope, isCurrent)
            }
            return createSessionSettingsViewModel(
                SessionSettingsDependencies(
                    source = source,
                    reportUnhandledError = { error, _ -> reportUnhandledError(error) },
                ),
                frontendScope,
            )
        }
    }
}

private suspend fun <R> assembleFrontendApplication(
    services: FrontendApplicationServices,
    cwd: String,
    applicationWidth: Int?,
    backendUrl: String?,
    initialSidebarSeed: SidebarLocalSeed?,
    initialWorkspaceSeed: WorkspaceLocalSeed?,
    onUpgradeRequired: ((Throwable) -> Boolean)?,
    render: suspend CoroutineScope.(KodexApplication) -> R,
): R = coroutineScope {
    val owner = SupervisorJob(coroutineContext[Job])
    val cleanupActions = mutableListOf<suspend () -> Unit>()
    val application = MutableStateFlow<ApplicationViewModel?>(null)
    var failure: Throwable? = null
    val authenticationExpired = MutableStateFlow<String?>(null)
    val upgradeQuiesced = MutableStateFlow(false)
    val onAuthExpired: (Throwable) -> Unit = { error ->
        authenticationExpired.compareAndSet(null, error.diagnostic())
    }
    val frontendScope = CoroutineScope(coroutineContext + owner)
    val toasts = FrontendToastHost(frontendScope)
    val unhandledErrors = MutableSharedFlow<String?>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    fun handleFailure(error: Throwable, archiveAndClose: Boolean) {
        if (error.hasBusinessErrorCode(BusinessErrorCode.UPGRADE_REQUIRED)) {
            if (upgradeQuiesced.value || onUpgradeRequired?.invoke(error) == true) {
                upgradeQuiesced.value = true
            } else {
                // Fail the shared owner once, including during bootstrap. Both hosts unwind before prompting.
                owner.completeExceptionally(error)
            }
        } else if (error.hasBusinessErrorCode(BusinessErrorCode.UNAUTHENTICATED)) {
            onAuthExpired(error)
        } else if (error !is CancellationException && authenticationExpired.value == null && !upgradeQuiesced.value && owner.isActive) {
            ApplicationLogger.error(error) { "Application operation failed." }
            if (error !is AgentTimelineControlRejected) {
                val diagnostic = error.operationDiagnostic(archiveAndClose)
                val detail = diagnostic.detail
                val key = diagnostic.rpcKey
                if (key == null) toasts.show(detail, FrontendToastSeverity.Error, key = "operation:$detail")
                else toasts.showOperationError(detail, key)
                unhandledErrors.tryEmit(detail)
            }
        }
    }
    val reportUnhandledError = object : (Throwable) -> Unit, ArchiveAndCloseFailureReporter {
        override fun invoke(error: Throwable) = handleFailure(error, archiveAndClose = false)
        override fun reportArchiveAndCloseFailure(error: Throwable) = handleFailure(error, archiveAndClose = true)
    }
    val supervisedScope = CoroutineScope(frontendScope.coroutineContext + CoroutineExceptionHandler { _, error ->
        reportUnhandledError(error)
    })
    try {
        val context = FrontendApplicationContext(
            scope = supervisedScope,
            workingDirectory = cwd,
            applicationWidth = applicationWidth,
            backendUrl = backendUrl,
            initialSidebarSeed = initialSidebarSeed,
            initialWorkspaceSeed = initialWorkspaceSeed,
            reportUnhandledError = reportUnhandledError,
            authenticationExpired = authenticationExpired.asStateFlow(),
            onAuthExpired = onAuthExpired,
            onSubscriptionFailure = { name, error ->
                ApplicationLogger.warn(error) { "$name updates interrupted; reconnecting." }
            },
            onSubscriptionRecovered = {},
            registerCleanup = { cleanupActions.add(it) },
            application = application.asStateFlow(),
        ).apply {
            this.upgradeQuiesced = upgradeQuiesced.asStateFlow()
            this.toastHost = toasts
        }
        val binding = services.open(context)
        lateinit var root: ApplicationViewModel
        root = createApplicationViewModel(
            binding.sessions, binding.newSession, binding.settings { root }, binding.login, binding.directoryPicker,
            NewSessionViewModelArguments(cwd, binding.recentEnvironment, backendUrl),
            supervisedScope,
            summaryStore = binding.summaries,
            sessionGroups = binding.sessionGroups,
            schedules = binding.schedules,
            subagents = binding.subagents,
            turnErrors = binding.turnErrors,
            toastHost = toasts,
            environmentFilesPort = binding.environmentFilesPort,
            recentDirectories = binding.recentDirectories,
            initialWorkspaceSeed = initialWorkspaceSeed,
        )
        application.value = root
        supervisedScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                unhandledErrors.collect { message ->
                    try {
                        binding.reportFrontendError(message)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        when (val callFailure = failure.findBusinessCall()?.failure) {
                            is BusinessCallFailure.Reported -> ApplicationLogger.warn {
                                "Frontend error report rejected (${callFailure.error.code}, effect=${callFailure.error.effect}): ${failure.frontendDiagnostic()}"
                            }
                            BusinessCallFailure.Unconfirmed -> ApplicationLogger.warn {
                                "Frontend error report outcome unconfirmed (not replayed): ${failure.frontendDiagnostic()}"
                            }
                            BusinessCallFailure.NotSent -> ApplicationLogger.warn {
                                "Frontend error report not sent: ${failure.frontendDiagnostic()}"
                            }
                            BusinessCallFailure.Transient, null -> ApplicationLogger.warn {
                                "Could not report the frontend error: ${failure.frontendDiagnostic()}"
                            }
                        }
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
            val currentRoot = application.getAndUpdate { null }
            val original = failure
            suspend fun cleanup(action: suspend () -> Unit) {
                try { action() } catch (error: Throwable) {
                    if (failure == null) failure = error else failure.addSuppressed(error)
                }
            }
            cleanup { currentRoot?.close() }
            cleanupActions.asReversed().forEach { cleanup(it) }
            cleanup { owner.cancelAndJoin() }
            cleanup { currentRoot?.shutdown() }
            if (original == null) failure?.let { throw it }
        }
    }
}

private val ApplicationLogger = KotlinLogging.logger {}

private fun Throwable.diagnostic(): String =
    if (this !is BusinessCallException && cause == null && suppressedExceptions.isEmpty()) message?.takeIf(String::isNotBlank) ?: toString()
    else frontendDiagnostic()
