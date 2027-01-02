@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.app

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.app.schedules.ProjectedScheduleAgent
import io.github.stream29.kodex.app.schedules.SchedulesCatalogMutations
import io.github.stream29.kodex.app.schedules.SchedulesCatalogViewModel
import io.github.stream29.kodex.app.schedules.SchedulesWorkspaceProjection
import io.github.stream29.kodex.app.schedules.createProjectedSchedulesCatalogViewModel
import io.github.stream29.kodex.app.session.contract.AgentTabRole
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentRead
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateTargetBinding
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateWireInput
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentSummaryStore
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogReadQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.DeletionBarrierTarget
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableSortKey
import io.github.stream29.kodex.app.sessioncatalog.contract.PersonalQueryKey
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectedCatalogCommands
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectedSessionCatalogActions
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionResyncReason
import io.github.stream29.kodex.app.sessioncatalog.contract.RootLifecycleFilter
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupsViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.app.sessioncatalog.contract.TasksCatalogViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceCatalogProjectionSnapshot
import io.github.stream29.kodex.app.sessioncatalog.contract.createProjectedSessionGroupsViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.createProjectedTasksCatalogViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.role
import io.github.stream29.kodex.app.settings.contract.AccessSettingsViewModel
import io.github.stream29.kodex.app.settings.contract.GlobalSettingsViewModel
import io.github.stream29.kodex.app.settings.contract.GovernanceViewModel
import io.github.stream29.kodex.app.settings.contract.SessionSettingsDependencies
import io.github.stream29.kodex.app.settings.contract.SessionSettingsViewModel
import io.github.stream29.kodex.app.settings.contract.SettingsIdentity
import io.github.stream29.kodex.app.settings.contract.SettingsViewModel
import io.github.stream29.kodex.app.settings.contract.SettingsViewModelFactory
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.rpc.RpcAgentTab
import io.github.stream29.kodex.cli.rpc.RpcAgentViewModel
import io.github.stream29.kodex.cli.rpc.RpcCatalogPaginationClient
import io.github.stream29.kodex.cli.rpc.RpcGlobalSettings
import io.github.stream29.kodex.cli.rpc.RpcReconnectNotifications
import io.github.stream29.kodex.cli.rpc.RpcSessionSettingsSource
import io.github.stream29.kodex.cli.rpc.RpcSessionViews
import io.github.stream29.kodex.cli.rpc.UnavailableSessionSettingsDataSource
import io.github.stream29.kodex.cli.rpc.businessErrorCode
import io.github.stream29.kodex.cli.rpc.createGovernance
import io.github.stream29.kodex.cli.rpc.createSharedPreferences
import io.github.stream29.kodex.cli.rpc.findBusinessCall
import io.github.stream29.kodex.cli.rpc.frontendDiagnostic
import io.github.stream29.kodex.cli.rpc.hasBusinessErrorCode
import io.github.stream29.kodex.cli.rpc.isRetryableRpcRead
import io.github.stream29.kodex.cli.rpc.openHttpSessionViews
import io.github.stream29.kodex.cli.rpc.operationDiagnostic
import io.github.stream29.kodex.cli.rpc.resilientRpcFlow
import io.github.stream29.kodex.cli.rpc.rpcReconnectNotifications
import io.github.stream29.kodex.cli.rpc.startHttpOAuth
import io.github.stream29.kodex.cli.settings.SettingsNavState
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.frontend.component.agent.contract.AgentTimelineControlRejected
import io.github.stream29.kodex.frontend.component.agent.contract.AgentViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ArchiveAndCloseFailureReporter
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentFilesPort
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.FrontendToastHost
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.FrontendToastSeverity
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ManagerAgentObservationEvent
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ManagerObservationTermination
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ManagerSubagentsSource
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.NewSessionViewModelArguments
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.PersonalSubagentsHistorySlice
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.PersonalSubagentsProjectionSource
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.PersonalSubagentsWorkspaceProjection
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ProjectedSubagentEntity
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SidebarLocalSeed
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SubagentsObservationMode
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SubagentsSidebarState
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SubagentsSidebarViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.createProjectedSubagentsSidebarViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.newsession.ObservableNewSessionAcpClientsPort
import io.github.stream29.kodex.frontend.component.session.contract.AgentTabRegistry
import io.github.stream29.kodex.frontend.component.session.contract.AgentTabViewModel
import io.github.stream29.kodex.frontend.component.settings.viewmodel.settings.createSessionSettingsViewModel
import io.github.stream29.kodex.frontend.component.settings.viewmodel.settings.createSettingsViewModel
import io.github.stream29.kodex.frontend.rpc.cache.FrontendWorkspaceCache
import io.github.stream29.kodex.frontend.rpc.cache.WorkspaceCacheRuntime
import io.github.stream29.kodex.frontend.rpc.cache.openWorkspaceCacheRuntime
import io.github.stream29.kodex.frontend.rpc.newsession.DefaultNewSessionViewModelFactory
import io.github.stream29.kodex.frontend.rpc.projection.TabBatchOutcome
import io.github.stream29.kodex.frontend.rpc.projection.WorkspaceConnectionPhase
import io.github.stream29.kodex.frontend.rpc.projection.WorkspaceProjectionAction
import io.github.stream29.kodex.frontend.rpc.projection.WorkspaceProjectionState
import io.github.stream29.kodex.frontend.rpc.projection.WorkspaceProjectionStore
import io.github.stream29.kodex.frontend.rpc.projection.WorkspaceQueryPartitionCoverage
import io.github.stream29.kodex.frontend.rpc.projection.WorkspaceTabScope
import io.github.stream29.kodex.frontend.rpc.projection.WorkspaceTerminalStopReason
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.client.http.httpAgentBusiness
import io.github.stream29.kodex.rpc.client.http.httpAuthBusiness
import io.github.stream29.kodex.rpc.client.http.httpGlobalBusiness
import io.github.stream29.kodex.rpc.client.http.withFailureObserver
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.AuthRoutes
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.AccessPasswordChangeResult
import io.github.stream29.kodex.rpc.models.AuthSession
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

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
): FrontendApplicationServices = httpFrontendServices(client, emptyFlow(), environmentFiles)

public actual fun Throwable.isRetryableFrontendReadFailure(): Boolean =
    isRetryableRpcRead()

@OptIn(ExperimentalCoroutinesApi::class)
public actual fun httpFrontendServices(
    client: BusinessHttpClient,
    onlineWakeups: Flow<Unit>,
    environmentFiles: ((GlobalBusiness, (BusinessCallException) -> Unit) -> EnvironmentFilesPort)?,
    validateSession: (AuthSession) -> Unit,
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
        val identity = MutableStateFlow(
            SettingsIdentity(
                userId = checkNotNull(session.userId),
                username = checkNotNull(session.username),
                email = session.email,
                displayName = checkNotNull(session.displayName),
                tenantId = checkNotNull(session.tenantId),
                tenantName = checkNotNull(session.tenantName),
                role = checkNotNull(session.role),
            ),
        )
        if (cache != null) {
            val runtimeCache = openWorkspaceCacheRuntime(
                cache = cache,
                contextBackendUrl = context.backendUrl,
                session = session,
                workspaceScope = frontendScope,
            )
            if (runtimeCache != null) {
                workspaceCache = runtimeCache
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
        val notifications = context.rpcReconnectNotifications()
        val liveErrors = resilientRpcFlow("Turn errors", global::turnErrors, notifications)
            .buffer(16, BufferOverflow.DROP_OLDEST)
            .shareIn(frontendScope, SharingStarted.Eagerly, replay = 0)

        // Single normalized WorkspaceProjectionStore per workspace driving the SOLE G168 stream (§6.1–§6.4, U15/U19).
        val workspaceOwner = ProjectionOwner(
            tenantId = identity.value.tenantId,
            ownerUserId = identity.value.userId,
        )
        val acpResourceInvalidations = MutableSharedFlow<Unit>(
            extraBufferCapacity = 1,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
        val workspaceStore = WorkspaceProjectionStore(
            parentScope = frontendScope,
            initialOwner = workspaceOwner,
            openWorkspaceStream = global::workspaceStateChanges,
            openNonPersonalStateStream = agent::observeAgentState,
            // BuiltInSessionCore owns the single A52 SSE stream per open personal tab; avoid duplicate A52 connections.
            openPersonalDetailStream = null,
            stopSignals = flow {
                notifications.awaitStop()
                emit(Unit)
            },
            onlineWakeups = onlineWakeups,
            onWorkspaceTerminalStop = { stop ->
                val cause = stop.cause
                when (stop.reason) {
                    WorkspaceTerminalStopReason.Unauthenticated -> {
                        if (cause != null) context.onAuthExpired(cause)
                    }
                    WorkspaceTerminalStopReason.UpgradeRequired -> {
                        if (cause != null) context.reportUnhandledError(cause)
                    }
                    WorkspaceTerminalStopReason.Closed,
                    WorkspaceTerminalStopReason.Forbidden,
                    WorkspaceTerminalStopReason.TargetUnavailable,
                    WorkspaceTerminalStopReason.ProtocolRejected,
                    -> Unit
                }
            },
            onAcpResourceRefreshRequired = {
                acpResourceInvalidations.tryEmit(Unit)
            },
        )
        context.onClose { workspaceStore.closeAndJoin() }
        workspaceStore.startWorkspaceStream()

        val passwordChangeRunner: (suspend (suspend () -> AccessPasswordChangeResult) -> AccessPasswordChangeResult)? =
            runPasswordChange?.let { execute ->
                { call ->
                    val current = identity.value
                    execute(UserContext(current.userId, current.tenantId, current.role), call)
                }
            }
        val domains = context.openFrontendGlobalDomainsWithWorkspace(
            global = global,
            acpResourceInvalidations = acpResourceInvalidations,
            onAccountEmailStatus = { caller, status ->
                identity.update { current ->
                    if (UserContext(current.userId, current.tenantId, current.role) == caller) {
                        current.copy(email = status?.email)
                    } else {
                        current
                    }
                }
            },
            runPasswordChange = passwordChangeRunner,
        ) { target, scope, resourceScope ->
            startHttpOAuth(global, target, scope, resourceScope)
        }

        // Feed orthogonal G36 environment reachability and ACP catalog snapshots into the single workspace store.
        frontendScope.launch(start = CoroutineStart.UNDISPATCHED) {
            domains.settings.environments.collect { descriptors ->
                workspaceStore.applyEnvironmentsBaseline(descriptors)
            }
        }
        frontendScope.launch(start = CoroutineStart.UNDISPATCHED) {
            domains.settings.acpClientsOrNull.collect { clients ->
                if (clients != null) {
                    workspaceStore.applyAcpResourcesSnapshot(clients)
                }
            }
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
            reconnectNotifications = notifications,
            toastHost = context.toastHost,
            historyCache = workspaceCache?.historyCache,
            contextAxisCache = workspaceCache?.contextAxisCache,
            workspaceProjection = workspaceStore.state,
            onTabBatchOutcome = { outcome ->
                // Forward tab-local Missing / Failed outcomes to the store without creating any global deletion barrier (§6.3).
                val mappedOutcome: TabBatchOutcome<AgentRead>? = when (outcome) {
                    is TabBatchOutcome.Failed -> outcome
                    is TabBatchOutcome.Succeeded -> {
                        if (outcome.missingAgentIds.isEmpty()) {
                            null
                        } else {
                            TabBatchOutcome.Succeeded(
                                batchIndex = outcome.batchIndex,
                                requestedIds = outcome.requestedIds,
                                found = emptyMap(),
                                missingAgentIds = outcome.missingAgentIds,
                                cut = outcome.cut,
                                attempts = outcome.attempts,
                            )
                        }
                    }
                }
                if (mappedOutcome != null) {
                    frontendScope.launch {
                        workspaceStore.dispatch(WorkspaceProjectionAction.ApplyTabBatchOutcome(mappedOutcome))
                    }
                }
            },
        )
        context.onClose { views.close() }
        workspaceCache?.let { runtimeCache ->
            context.onClose { runtimeCache.detach() }
        }

        val pagination = RpcCatalogPaginationClient(global)
        val workspaceHost = WorkspaceApplicationHost(
            scope = frontendScope,
            store = workspaceStore,
            views = views,
            pagination = pagination,
            agent = agent,
            notifications = notifications,
            environments = domains.settings.environments,
            reportUnhandledError = context.reportUnhandledError,
            onAuthExpired = context.onAuthExpired,
        )
        WorkspaceHostRegistry.register(context, workspaceHost)
        context.onClose {
            WorkspaceHostRegistry.unregister(context)
            workspaceHost.close()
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
            sessions = workspaceHost.tabRegistry,
            summaries = workspaceHost.summaryStore,
            newSession = draftFactory,
            settings = frontendSettingsFactory(
                principal = identity,
                rpc = global,
                settings = domains.settings,
                frontendScope = frontendScope,
                governance = createGovernance(
                    frontendScope, global, domains.settings, identity, notifications,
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
            turnErrors = liveErrors,
            environmentFilesPort = environmentFiles?.invoke(global, observer),
            recentDirectories = domains.recentDirectories,
        )
    }

private object WorkspaceHostRegistry {
    private val lock = SynchronizedObject()
    private val hosts = LinkedHashMap<FrontendApplicationContext, WorkspaceApplicationHost>()

    fun register(context: FrontendApplicationContext, host: WorkspaceApplicationHost) {
        synchronized(lock) { hosts[context] = host }
    }

    fun get(context: FrontendApplicationContext): WorkspaceApplicationHost? =
        synchronized(lock) { hosts[context] }

    fun unregister(context: FrontendApplicationContext) {
        synchronized(lock) { hosts.remove(context) }
    }
}

private class WorkspaceApplicationHost(
    private val scope: CoroutineScope,
    val store: WorkspaceProjectionStore,
    val views: RpcSessionViews,
    val pagination: RpcCatalogPaginationClient,
    val agent: AgentBusiness,
    private val notifications: RpcReconnectNotifications,
    val environments: StateFlow<List<EnvironmentDescriptor>>,
    val reportUnhandledError: (Throwable) -> Unit,
    val onAuthExpired: (Throwable) -> Unit,
) : AutoCloseable {
    private val foregroundMutex = Mutex()
    private var currentPersonalForeground: AgentId? = null

    /**
     * Single read-only [AgentSummaryStore] view backed by [WorkspaceProjectionStore] and
     * open-tab hydration fallbacks so `ApplicationViewModelImpl`, Web, and TUI all observe
     * one immutable `StateFlow<Map<AgentId, AgentSummary>>` without duplicate writable copies.
     */
    val summaryStore: WorkspaceSummaryStoreView = WorkspaceSummaryStoreView(
        summaries = views.projectedSummaries,
        parentScope = scope,
    )

    /**
     * Tab registry decorator mirroring open/closed tabs and confirmed root deletions into
     * [WorkspaceProjectionStore] so open tabs stay protected from cold-entity GC and deletions
     * install §6.4 barriers immediately.
     */
    val tabRegistry: AgentTabRegistry = WorkspaceAwareTabRegistry(
        delegate = views,
        host = this,
    )

    val catalogSnapshots: StateFlow<WorkspaceCatalogProjectionSnapshot> = store.catalogProjectionStateFlow()

    val schedulesProjection: StateFlow<SchedulesWorkspaceProjection> = store.state
        .map { it.toSchedulesWorkspaceProjection() }
        .distinctUntilChanged()
        .stateIn(
            scope = scope,
            started = SharingStarted.Eagerly,
            initialValue = store.snapshot().toSchedulesWorkspaceProjection(),
        )

    val personalSubagentsProjection: StateFlow<PersonalSubagentsWorkspaceProjection> = store.state
        .map { it.toPersonalSubagentsWorkspaceProjection() }
        .distinctUntilChanged()
        .stateIn(
            scope = scope,
            started = SharingStarted.Eagerly,
            initialValue = store.snapshot().toPersonalSubagentsWorkspaceProjection(),
        )

    val catalogCommands: ProjectedCatalogCommands = object : ProjectedCatalogCommands {
        override suspend fun requestSessionGroupsPage(
            filter: RootLifecycleFilter,
            environmentId: String?,
            afterKey: DurableSortKey.SessionGroupHeadKey?,
            limit: Int,
        ) {
            if (notifications.isStopped) return
            runCatalogRead { pagination.readCatalog(CatalogReadQuery.GroupsOnly) }
        }

        override suspend fun requestSessionGroupPage(
            cwd: AgentCwd,
            filter: RootLifecycleFilter,
            afterKey: DurableSortKey.UpdatedAtDescAgentKey?,
            limit: Int,
        ) {
            if (notifications.isStopped) return
            runCatalogRead {
                pagination.readCatalog(
                    CatalogReadQuery.GroupPage(
                        UnifiedSessionGroupQuery(
                            environmentId = cwd.environmentId,
                            cwd = cwd.path,
                            includeArchived = filter.includeArchived,
                            includeScheduled = filter.includeScheduled,
                            limit = limit,
                        ),
                    ),
                )
            }
        }

        override suspend fun requestTasksBucketPage(
            bucket: TaskSessionStatus,
            filter: RootLifecycleFilter,
            environmentId: String?,
            afterKey: DurableSortKey.UpdatedAtDescAgentKey?,
            limit: Int,
        ) {
            if (notifications.isStopped) return
            runCatalogRead {
                pagination.listTaskSessions(
                    UnifiedTasksQuery(
                        includeArchived = filter.includeArchived,
                        includeScheduled = filter.includeScheduled,
                        idleLimit = if (bucket == TaskSessionStatus.Idle) limit else null,
                    ),
                )
            }
        }

        override suspend fun refreshCatalog() {
            store.requestWorkspaceResync(
                reason = ProjectionResyncReason.ReplayUnavailable,
                detail = "Explicit catalog refresh requested.",
            )
        }
    }

    private suspend fun runCatalogRead(block: suspend () -> Unit) {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (failure.businessErrorCode == BusinessErrorCode.UNAUTHENTICATED) onAuthExpired(failure)
            throw failure
        }
    }

    val schedulesMutations: SchedulesCatalogMutations = SchedulesCatalogMutations(
        update = { scheduleId, edit ->
            pagination.updateSchedule(scheduleId, edit.trigger, edit.description, edit.message, edit.enabled)
        },
        delete = { scheduleId ->
            pagination.deleteSchedule(scheduleId)
        },
        refresh = {
            scope.launch {
                store.requestWorkspaceResync(
                    reason = ProjectionResyncReason.ReplayUnavailable,
                    detail = "Explicit schedules refresh requested.",
                )
            }
        },
    )

    val personalSubagentsSource: PersonalSubagentsProjectionSource = PersonalSubagentsProjectionSource(
        projection = personalSubagentsProjection,
        onDemandChanged = { _, _ -> },
        onRetry = { _, _ ->
            scope.launch {
                store.requestWorkspaceResync(
                    reason = ProjectionResyncReason.ReplayUnavailable,
                    detail = "Explicit personal subagents retry requested.",
                )
            }
        },
    )

    val managerSubagentsSource: ManagerSubagentsSource = ManagerSubagentsSource(
        environments = environments,
        observeTarget = { binding -> observeManagerTargetA72(binding) },
        readSnapshot = { id, query ->
            try {
                pagination.listSubagents(id, query).also { snapshot ->
                    store.applyManagerSubagentsSnapshot(id, snapshot)
                }
            } catch (failure: Exception) {
                if (failure.businessErrorCode == BusinessErrorCode.UNAUTHENTICATED) onAuthExpired(failure)
                throw failure
            }
        },
        expectedIdentity = { id ->
            store.snapshot().nonPersonalTargets[id]?.projection?.identity
        },
    )

    fun subagentModeForTab(tab: AgentTabViewModel): SubagentsObservationMode =
        if (tabScopeFor(tab.agentId) == WorkspaceTabScope.NonPersonal) {
            SubagentsObservationMode.Manager
        } else {
            SubagentsObservationMode.Personal
        }

    fun tabScopeFor(agentId: AgentId): WorkspaceTabScope {
        val snap = store.snapshot()
        return if (agentId in snap.nonPersonalTargets && agentId !in snap.agents) {
            WorkspaceTabScope.NonPersonal
        } else {
            WorkspaceTabScope.Personal
        }
    }

    suspend fun onTabOpened(agentId: AgentId) {
        val tabId = workspaceTabId(agentId)
        if (tabId in store.snapshot().tabs) return
        val scopeKind = tabScopeFor(agentId)
        val expectedIdentity = if (scopeKind == WorkspaceTabScope.NonPersonal) {
            store.snapshot().nonPersonalTargets[agentId]?.projection?.identity
        } else {
            null
        }
        store.openTab(
            tabId = tabId,
            agentId = agentId,
            scope = scopeKind,
            makeActive = false,
            expectedIdentity = expectedIdentity,
        )
    }

    suspend fun onTabClosed(agentId: AgentId) {
        store.closeTab(workspaceTabId(agentId))
    }

    /**
     * Synchronizes foreground tab focus to both [RpcSessionViews] (so idle background personal tabs
     * drop A52 streams while unsettled command barriers remain active) and [WorkspaceProjectionStore].
     */
    suspend fun onActiveTabChanged(activeAgentId: AgentId?) {
        views.setActiveTab(activeAgentId)
        foregroundMutex.withLock {
            if (activeAgentId != null) {
                onTabOpened(activeAgentId)
                store.selectActiveTab(workspaceTabId(activeAgentId))
            } else {
                store.selectActiveTab(null)
            }
            val previous = currentPersonalForeground
            val nextPersonal = activeAgentId?.takeIf { tabScopeFor(it) == WorkspaceTabScope.Personal }
            if (previous == nextPersonal) return@withLock
            if (previous != null) {
                store.setPersonalDetailForeground(previous, isForeground = false)
            }
            if (nextPersonal != null) {
                store.setPersonalDetailForeground(nextPersonal, isForeground = true)
            }
            currentPersonalForeground = nextPersonal
        }
    }

    override fun close() {
        summaryStore.close()
    }

    private fun observeManagerTargetA72(
        binding: AgentStateTargetBinding,
    ): Flow<ManagerAgentObservationEvent> = flow {
        try {
            agent.observeAgentState(binding.targetAgentId).collect { frame ->
                emit(ManagerAgentObservationEvent.Wire(AgentStateWireInput.Frame(frame)))
            }
            emit(ManagerAgentObservationEvent.Wire(AgentStateWireInput.EndOfStream))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            when (failure.businessErrorCode) {
                BusinessErrorCode.UNAUTHENTICATED -> {
                    onAuthExpired(failure)
                    emit(ManagerAgentObservationEvent.Terminated(ManagerObservationTermination.CallerChanged, failure.message))
                }
                BusinessErrorCode.FORBIDDEN,
                BusinessErrorCode.FORBIDDEN_SCOPE,
                -> {
                    emit(ManagerAgentObservationEvent.Terminated(ManagerObservationTermination.TargetRevoked, failure.message))
                }
                BusinessErrorCode.AGENT_NOT_FOUND,
                BusinessErrorCode.SESSION_NOT_FOUND,
                BusinessErrorCode.NOT_FOUND,
                -> {
                    emit(ManagerAgentObservationEvent.Terminated(ManagerObservationTermination.TargetDeleted, failure.message))
                }
                BusinessErrorCode.UPGRADE_REQUIRED -> {
                    reportUnhandledError(failure)
                    emit(ManagerAgentObservationEvent.Terminated(ManagerObservationTermination.TargetRevoked, failure.message))
                }
                else -> {
                    emit(ManagerAgentObservationEvent.Disconnected(failure.message, failure))
                }
            }
        }
    }
}

private fun workspaceTabId(agentId: AgentId): String = "tab:${agentId.value}"

private class WorkspaceAwareTabRegistry(
    private val delegate: RpcSessionViews,
    private val host: WorkspaceApplicationHost,
) : AgentTabRegistry by delegate {
    override suspend fun acquire(agentId: AgentId, activate: Boolean): AgentTabViewModel =
        delegate.acquire(agentId, activate).also {
            withContext(NonCancellable) { host.onTabOpened(it.agentId) }
        }

    override suspend fun acquireRestored(agentIds: List<AgentId>): List<AgentTabViewModel> =
        delegate.acquireRestored(agentIds).also { tabs ->
            withContext(NonCancellable) {
                for (tab in tabs) host.onTabOpened(tab.agentId)
            }
        }

    override suspend fun release(target: AgentTabViewModel) {
        try {
            delegate.release(target)
        } finally {
            withContext(NonCancellable) { host.onTabClosed(target.agentId) }
        }
    }

    override suspend fun releaseAll(targets: List<AgentTabViewModel>) {
        try {
            delegate.releaseAll(targets)
        } finally {
            withContext(NonCancellable) {
                for (target in targets) host.onTabClosed(target.agentId)
            }
        }
    }

    override suspend fun delete(rootAgentId: AgentId): Boolean =
        delegate.delete(rootAgentId).also { deleted ->
            if (deleted) {
                withContext(NonCancellable) {
                    host.store.confirmLocalDeletion(DeletionBarrierTarget.Tree(rootAgentId))
                }
            }
        }
}

private class WorkspaceSummaryStoreView(
    override val summaries: StateFlow<Map<AgentId, AgentSummary>>,
    parentScope: CoroutineScope,
) : AgentSummaryStore, AutoCloseable {
    private val ownerJob = SupervisorJob(parentScope.coroutineContext[Job])
    private val viewScope = CoroutineScope(parentScope.coroutineContext.minusKey(Job) + ownerJob)
    private val closed = MutableStateFlow(false)
    private val observerLock = SynchronizedObject()
    private val summaryObservers = LinkedHashSet<(Map<AgentId, AgentSummary>) -> Unit>()

    init {
        viewScope.launch(start = CoroutineStart.UNDISPATCHED) {
            var lastNotified: Map<AgentId, AgentSummary>? = null
            summaries.collect { snapshot ->
                if (snapshot === lastNotified) return@collect
                lastNotified = snapshot
                val currentObservers = synchronized(observerLock) { summaryObservers.toList() }
                for (observer in currentObservers) {
                    try {
                        observer(snapshot)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Throwable) {
                        ApplicationLogger.error(failure) { "Unified summary observer failed." }
                    }
                }
            }
        }
    }

    override fun subscribe(observer: (Map<AgentId, AgentSummary>) -> Unit): AutoCloseable {
        val current = summaries.value
        // Replay synchronously before registration per AgentSummaryStore.subscribe contract.
        observer(current)
        synchronized(observerLock) {
            if (!closed.value) {
                summaryObservers.add(observer)
            }
        }
        return AutoCloseable {
            synchronized(observerLock) { summaryObservers.remove(observer) }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(expect = false, update = true)) return
        synchronized(observerLock) { summaryObservers.clear() }
        ownerJob.cancel()
    }
}

/**
 * Single top-level projection wrapper over [ApplicationViewModel] uniting Tasks, Sessions,
 * Schedules, Subagents, foreground A52 tab demand, and read-only `summaries` under one
 * [WorkspaceProjectionStore] without modifying legacy `ApplicationViewModelImpl` (§6.1–§6.4, U19).
 */
private class ProjectedApplicationViewModel(
    private val delegate: ApplicationViewModel,
    private val host: WorkspaceApplicationHost,
    parentScope: CoroutineScope,
    initialWorkspaceSeed: WorkspaceLocalSeed?,
) : ApplicationViewModel by delegate {
    private val ownerJob = SupervisorJob(parentScope.coroutineContext[Job])
    private val projectedScope = CoroutineScope(parentScope.coroutineContext.minusKey(Job) + ownerJob)
    private val closed = MutableStateFlow(false)

    private val selectedTabFlow: StateFlow<AgentTabViewModel?> = delegate.navigation
        .map { it.selectedTab }
        .distinctUntilChanged()
        .stateIn(
            scope = projectedScope,
            started = SharingStarted.Eagerly,
            initialValue = delegate.navigation.value.selectedTab,
        )

    private val projectedActions = object : ProjectedSessionCatalogActions {
        override suspend fun open(rootAgentId: AgentId) {
            delegate.openSession(rootAgentId)
        }

        override suspend fun rename(rootAgentId: AgentId) {
            val ownerTab = delegate.navigation.value.tabs.firstOrNull {
                it.agentId == rootAgentId && it.agent.value != null
            }
            delegate.openRename(rootAgentId, ownerTab)
        }

        override suspend fun requestDelete(rootAgentId: AgentId) {
            delegate.openDelete(rootAgentId, null)
        }

        override suspend fun setArchived(rootAgentId: AgentId, archived: Boolean) {
            if (archived) {
                host.views.archiveSession(rootAgentId)
            } else {
                host.views.unarchiveSession(rootAgentId)
            }
        }

        override suspend fun requestNewSession(environmentId: String?, cwd: String?) {
            delegate.openNewSession(environmentId, cwd)
        }
    }

    private val lazySessionCatalog = lazy {
        if (closed.value) {
            null
        } else {
            createProjectedSessionGroupsViewModel(
                scope = projectedScope,
                snapshots = host.catalogSnapshots,
                actions = projectedActions,
                commands = host.catalogCommands,
                initialFolds = initialWorkspaceSeed?.sessionCatalogFolds,
            )
        }
    }

    private val lazyTasksCatalog = lazy {
        if (closed.value) {
            null
        } else {
            createProjectedTasksCatalogViewModel(
                scope = projectedScope,
                snapshots = host.catalogSnapshots,
                actions = projectedActions,
                commands = host.catalogCommands,
                initialFolds = initialWorkspaceSeed?.tasksCatalogFolds,
            )
        }
    }

    private val lazySchedulesCatalog = lazy {
        if (closed.value) {
            null
        } else {
            createProjectedSchedulesCatalogViewModel(
                scope = projectedScope,
                projection = host.schedulesProjection,
                mutations = host.schedulesMutations,
                actions = projectedActions,
                initialFolds = initialWorkspaceSeed?.schedulesCatalogFolds,
            )
        }
    }

    override val sessionCatalog: SessionGroupsViewModel?
        get() = lazySessionCatalog.value

    override val tasksCatalog: TasksCatalogViewModel?
        get() = lazyTasksCatalog.value

    override val schedulesCatalog: SchedulesCatalogViewModel?
        get() = lazySchedulesCatalog.value

    override val subagentsSidebar: SubagentsSidebarViewModel = createProjectedSubagentsSidebarViewModel(
        scope = projectedScope,
        selectedTab = selectedTabFlow,
        personalSource = host.personalSubagentsSource,
        managerSource = host.managerSubagentsSource,
        modeForTab = host::subagentModeForTab,
        resumeAgent = { target -> host.views.resumeAgent(target) },
        navigate = { source, target, _, valid ->
            if (closed.value || delegate.navigation.value.selectedTab !== source || !valid()) {
                false
            } else {
                delegate.openSession(target)
                delegate.navigation.value.selectedTab?.agentId == target
            }
        },
    )

    init {
        projectedScope.launch(start = CoroutineStart.UNDISPATCHED) {
            delegate.navigation
                .map { it.selectedTab?.agentId }
                .distinctUntilChanged()
                .collect { activeAgentId ->
                    host.onActiveTabChanged(activeAgentId)
                }
        }
    }

    override fun close() {
        closeProjectedChildren()
        delegate.close()
    }

    override suspend fun shutdown() {
        closeProjectedChildren()
        ownerJob.cancelAndJoin()
        delegate.shutdown()
    }

    private fun closeProjectedChildren() {
        if (!closed.compareAndSet(expect = false, update = true)) return
        subagentsSidebar.setVisible(false)
        if (lazySessionCatalog.isInitialized()) lazySessionCatalog.value?.close()
        if (lazyTasksCatalog.isInitialized()) lazyTasksCatalog.value?.close()
        if (lazySchedulesCatalog.isInitialized()) lazySchedulesCatalog.value?.close()
        ownerJob.cancel()
    }
}

private fun WorkspaceProjectionState.toSchedulesWorkspaceProjection(): SchedulesWorkspaceProjection {
    val projectedAgents = LinkedHashMap<AgentId, ProjectedScheduleAgent>(agents.size)
    for ((id, record) in agents) {
        projectedAgents[id] = ProjectedScheduleAgent(
            durable = record.durable,
            projection = record.projection,
        )
    }
    val orderedIds = (queryCoverage[PersonalQueryKey.Schedules()] as? WorkspaceQueryPartitionCoverage.Schedules)
        ?.coverage
        ?.ids
    val loading = connection.confirmedCursor == null &&
        schedules.isEmpty() &&
        agents.isEmpty() &&
        connection.terminalStop == null
    return SchedulesWorkspaceProjection(
        schedules = schedules,
        agents = projectedAgents,
        environments = if (environments.hasBaseline) environments.descriptors.values.toList() else emptyList(),
        scheduleEnvironments = durableAggregates.scheduleEnvironmentsById,
        orderedScheduleIds = orderedIds,
        aggregatesAligned = durableAggregates.aligned,
        loading = loading,
        loadError = connection.terminalStop?.let { it.detail ?: it.cause?.message },
    )
}

private fun WorkspaceProjectionState.toPersonalSubagentsWorkspaceProjection(): PersonalSubagentsWorkspaceProjection {
    val projectedAgents = LinkedHashMap<AgentId, ProjectedSubagentEntity>(agents.size)
    for ((id, record) in agents) {
        projectedAgents[id] = ProjectedSubagentEntity(
            durable = record.durable,
            projection = record.projection,
        )
    }
    val historyByParent = LinkedHashMap<AgentId, PersonalSubagentsHistorySlice>()
    for ((_, part) in queryCoverage) {
        if (part is WorkspaceQueryPartitionCoverage.SubagentsHistory) {
            historyByParent[part.queryKey.parentAgentId] = PersonalSubagentsHistorySlice(
                loadedChildIds = part.coverage.ids,
                hasMore = part.coverage.pageInfo.hasMore,
            )
        }
    }
    val deletedIds = deletionBarriers.keys.mapTo(LinkedHashSet(deletionBarriers.size)) { target ->
        when (target) {
            is DeletionBarrierTarget.Agent -> target.agentId
            is DeletionBarrierTarget.Tree -> target.rootAgentId
        }
    }
    val failure = connection.terminalStop?.let { stop ->
        SubagentsSidebarState.Failed(
            message = stop.detail ?: stop.cause?.message ?: "Workspace projection stopped (${stop.reason}).",
            cause = stop.cause,
        )
    }
    return PersonalSubagentsWorkspaceProjection(
        agents = projectedAgents,
        activeAgents = activeProjections(),
        environments = if (environments.hasBaseline) environments.descriptors.values.toList() else emptyList(),
        subagentParents = durableAggregates.subagentParentsById,
        historyByParent = historyByParent,
        deletedAgentIds = deletedIds,
        aggregatesAligned = durableAggregates.aligned,
        connected = connection.phase == WorkspaceConnectionPhase.Live,
        loading = connection.confirmedCursor == null && agents.isEmpty() && failure == null,
        failure = failure,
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
        val workspaceHost = WorkspaceHostRegistry.get(context)
        lateinit var root: ApplicationViewModel
        val baseRoot = createApplicationViewModel(
            sessions = binding.sessions,
            newSessionFactory = binding.newSession,
            settingsFactory = binding.settings { root },
            loginFactory = binding.login,
            createDirectoryPicker = binding.directoryPicker,
            newSessionArguments = NewSessionViewModelArguments(cwd, binding.recentEnvironment, backendUrl),
            ownerScope = supervisedScope,
            summaryStore = binding.summaries,
            turnErrors = binding.turnErrors,
            toastHost = toasts,
            environmentFilesPort = binding.environmentFilesPort,
            recentDirectories = binding.recentDirectories,
            initialWorkspaceSeed = initialWorkspaceSeed,
        )
        root = if (workspaceHost != null) {
            ProjectedApplicationViewModel(
                delegate = baseRoot,
                host = workspaceHost,
                parentScope = supervisedScope,
                initialWorkspaceSeed = initialWorkspaceSeed,
            )
        } else {
            baseRoot
        }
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
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                ApplicationLogger.error(error) { "Notification subscription ended." }
            }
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
                try {
                    action()
                } catch (error: Throwable) {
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
    if (this !is BusinessCallException && cause == null && suppressedExceptions.isEmpty()) {
        message?.takeIf(String::isNotBlank) ?: toString()
    } else {
        frontendDiagnostic()
    }
