@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.contract.ChildKind
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.agent.contract.defaultAgentProviderCatalogState
import io.github.stream29.kodex.app.application.contract.createTrailingRefreshScheduler
import io.github.stream29.kodex.app.application.contract.TrailingRefreshScheduler
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.session.contract.AgentParentAnchor
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionLifecycleState
import io.github.stream29.kodex.app.session.contract.AgentTabRegistry
import io.github.stream29.kodex.app.session.contract.AgentTabRole
import io.github.stream29.kodex.app.sessioncatalog.contract.TabLookup
import io.github.stream29.kodex.app.sessioncatalog.contract.TabsQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.TabsSnapshot
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.AgentTurnError
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

/** The first turn is independent of the tab's Open response and live subscriptions. */
internal interface SessionDraftBackend {
    suspend fun validateDirectory(query: DirectoryQuery): DirectoryValidationResult
    suspend fun spawnSession(request: SessionSpawnRequest): SessionSpawnResult
    suspend fun admitFirstSubmit(agentId: AgentId, request: TurnControlRequests.Submit): TurnControlAccepted
}

internal interface SessionViewsBackend : SessionDraftBackend {
    suspend fun archiveSession(rootAgentId: AgentId)
    suspend fun unarchiveSession(rootAgentId: AgentId)
    suspend fun resumeAgent(agentId: AgentId)
    suspend fun readTabs(query: TabsQuery): TabsSnapshot
    suspend fun completeAgent(agentId: AgentId, outcome: AgentCompletionOutcome)
    suspend fun deleteSession(rootAgentId: AgentId): Boolean
    suspend fun openBinding(
        agentId: AgentId,
        scope: CoroutineScope,
        onSessionRenamed: () -> Unit,
        invalidate: (Throwable) -> Unit,
    ): RpcSessionBinding
}

private val defaultUnloadedAcpClients: StateFlow<List<AcpClientConfig>?> = MutableStateFlow<List<AcpClientConfig>?>(null).asStateFlow()

internal fun openHttpSessionViews(
    scope: CoroutineScope,
    global: GlobalBusiness,
    agent: AgentBusiness,
    client: BusinessHttpClient,
    liveErrors: SharedFlow<AgentTurnError>? = null,
    models: StateFlow<List<ModelInfo>>,
    reportUnhandledError: (Throwable) -> Unit,
    environments: StateFlow<List<EnvironmentDescriptor>>,
    providerCatalogs: StateFlow<List<ProviderCatalogEntry>> = defaultAgentProviderCatalogState(),
    acpClients: StateFlow<List<AcpClientConfig>?> = defaultUnloadedAcpClients,
    reconnectNotifications: RpcReconnectNotifications = RpcReconnectNotifications(),
    catalogChanges: SharedFlow<Long>? = null,
): RpcSessionViews = RpcSessionViews.createHttp(
    scope, global, agent, client, liveErrors, models, reportUnhandledError, environments, providerCatalogs, acpClients,
    reconnectNotifications, catalogChanges,
)

public actual class RpcSessionViews private constructor(
    scope: CoroutineScope,
    private val backend: SessionViewsBackend,
    private val models: StateFlow<List<ModelInfo>>,
    private val reportUnhandledError: (Throwable) -> Unit,
    private val reconnectNotifications: RpcReconnectNotifications,
    public actual val environments: StateFlow<List<EnvironmentDescriptor>>,
    private val providerCatalogs: StateFlow<List<ProviderCatalogEntry>>,
    private val acpClients: StateFlow<List<AcpClientConfig>?>,
    catalogSource: (CoroutineScope) -> SharedFlow<Long>,
) : AgentTabRegistry, AutoCloseable {
    internal val draftBackend: SessionDraftBackend get() = backend

    internal fun reportDraftFailure(failure: Throwable) = reportUnhandledError(failure)

    internal companion object {
        fun createHttp(
            scope: CoroutineScope,
            global: GlobalBusiness,
            agent: AgentBusiness,
            client: BusinessHttpClient,
            liveErrors: SharedFlow<AgentTurnError>? = null,
            models: StateFlow<List<ModelInfo>>,
            reportUnhandledError: (Throwable) -> Unit,
            environments: StateFlow<List<EnvironmentDescriptor>>,
            providerCatalogs: StateFlow<List<ProviderCatalogEntry>>,
            acpClients: StateFlow<List<AcpClientConfig>?>,
            reconnectNotifications: RpcReconnectNotifications,
            catalogChanges: SharedFlow<Long>?,
        ): RpcSessionViews = RpcSessionViews(
            scope = scope,
            backend = object : SessionViewsBackend {
                override suspend fun archiveSession(rootAgentId: AgentId) { global.archiveSession(rootAgentId) }
                override suspend fun unarchiveSession(rootAgentId: AgentId) { global.unarchiveSession(rootAgentId) }
                @OptIn(kotlin.uuid.ExperimentalUuidApi::class)
                override suspend fun resumeAgent(agentId: AgentId) {
                    val head = agent.observeHead(agentId).first()
                    agent.resume(agentId, TurnControlRequests.AtEpoch(kotlin.uuid.Uuid.random().toString(), head.revertClock))
                }
                override suspend fun readTabs(query: TabsQuery) = global.readTabs(query)
                override suspend fun completeAgent(agentId: AgentId, outcome: AgentCompletionOutcome) {
                    agent.completeAgent(agentId, BusinessRequests.CompleteAgent(outcome = outcome))
                }
                override suspend fun deleteSession(rootAgentId: AgentId): Boolean = global.deleteSession(rootAgentId)
                override suspend fun validateDirectory(query: DirectoryQuery): DirectoryValidationResult =
                    global.validateDirectory(query)
                override suspend fun spawnSession(request: SessionSpawnRequest) = global.spawnSession(request)
                override suspend fun admitFirstSubmit(agentId: AgentId, request: TurnControlRequests.Submit) =
                    agent.submit(agentId, request)
                override suspend fun openBinding(
                    agentId: AgentId,
                    scope: CoroutineScope,
                    onSessionRenamed: () -> Unit,
                    invalidate: (Throwable) -> Unit,
                ): RpcSessionBinding = RpcSessionBinding.createFromHttp(
                    global = global,
                    runtime = agent,
                    client = client,
                    liveErrors = liveErrors,
                    scope = scope,
                    agentId = agentId,
                    onSessionRenamed = onSessionRenamed,
                    invalidate = invalidate,
                    reconnectNotifications = reconnectNotifications,
                )
            },
            models = models,
            reportUnhandledError = reportUnhandledError,
            reconnectNotifications = reconnectNotifications,
            environments = environments,
            providerCatalogs = providerCatalogs,
            acpClients = acpClients,
            catalogSource = { catalogChanges ?: sharedCatalogChanges(it, global, reconnectNotifications) },
        )

        internal fun createForTest(
            scope: CoroutineScope,
            backend: SessionViewsBackend,
            catalogChanges: SharedFlow<Long>,
            models: StateFlow<List<ModelInfo>> = MutableStateFlow(emptyList()),
            reportUnhandledError: (Throwable) -> Unit = {},
            reconnectNotifications: RpcReconnectNotifications = RpcReconnectNotifications(),
            environments: StateFlow<List<EnvironmentDescriptor>> = MutableStateFlow(emptyList()),
            providerCatalogs: StateFlow<List<ProviderCatalogEntry>> = defaultAgentProviderCatalogState(),
            acpClients: StateFlow<List<AcpClientConfig>?> = defaultUnloadedAcpClients,
        ): RpcSessionViews = RpcSessionViews(
            scope = scope,
            backend = backend,
            models = models,
            reportUnhandledError = reportUnhandledError,
            reconnectNotifications = reconnectNotifications,
            environments = environments,
            providerCatalogs = providerCatalogs,
            acpClients = acpClients,
            catalogSource = { catalogChanges },
        )
    }
    private val owner = SupervisorJob(scope.coroutineContext[Job])
    private val localScope = CoroutineScope(scope.coroutineContext + owner)
    private val catalogChanges = catalogSource(localScope)
    private val mutex = Mutex()
    private val views = mutableMapOf<AgentId, RpcAgentTab>()
    private var closed = false

    actual override suspend fun open(rootAgentId: AgentId): RpcAgentTab = openReady(rootAgentId, rootOnly = true)

    actual override suspend fun openAgent(agentId: AgentId): RpcAgentTab = openReady(agentId, rootOnly = false)

    private suspend fun openReady(agentId: AgentId, rootOnly: Boolean): RpcAgentTab {
        val tab = acquire(agentId, retain = false, rootOnly = rootOnly)
        tab.start()
        try {
            tab.awaitReady()
            if (rootOnly && tab.role.value != AgentTabRole.Root) throw SessionNotFound()
        } catch (failure: Throwable) {
            // Cancelling a waiter must not withdraw another caller's pending or published tab.
            withContext(NonCancellable) {
                val removed = mutex.withLock {
                    val terminal = tab.status.value is SessionViewStatus.Missing || tab.status.value is SessionViewStatus.Failed
                    val wrongRole = rootOnly && failure is SessionNotFound && !tab.acceptsChild
                    if (views[agentId] === tab && !tab.retained && (terminal || wrongRole)) views.remove(agentId) else null
                }
                removed?.shutdown()
            }
            throw if (rootOnly && failure is AgentNotFound) SessionNotFound(failure) else failure
        }
        return tab
    }

    actual override suspend fun dormant(agentId: AgentId): RpcAgentTab = acquire(agentId, retain = true)

    actual override suspend fun openImmediate(agentId: AgentId): RpcAgentTab =
        openImmediate(agentId, initialName = null)

    /** Catalog rows can seed the display while the exact identity is still resolving. */
    internal suspend fun openImmediate(
        agentId: AgentId,
        initialName: String?,
        initialEnvironmentId: String? = null,
        initialSessionLifecycle: SessionLifecycle? = null,
        initialHasError: Boolean = false,
    ): RpcAgentTab = acquire(
        agentId, true, initialName, initialEnvironmentId, initialSessionLifecycle, initialHasError,
    ).also { it.retry(); it.start() }

    private suspend fun acquire(
        agentId: AgentId,
        retain: Boolean,
        initialName: String? = null,
        initialEnvironmentId: String? = null,
        initialSessionLifecycle: SessionLifecycle? = null,
        initialHasError: Boolean = false,
        rootOnly: Boolean = false,
    ): RpcAgentTab = mutex.withLock {
        check(!closed)
        owner.ensureActive()
        if (views[agentId]?.status?.value == SessionViewStatus.Closed) views.remove(agentId)
        val tab = views.getOrPut(agentId) {
            RpcAgentTab(
                agentId, backend, localScope, environments, models, providerCatalogs, acpClients,
                reportUnhandledError, reconnectNotifications, initialName, initialEnvironmentId,
                initialSessionLifecycle, initialHasError, catalogChanges,
            )
        }
        if (!rootOnly) tab.acceptsChild = true
        if (retain) tab.retain()
        tab
    }

    actual override suspend fun refreshDormant(tabs: List<AgentTabViewModel>): List<AgentTabViewModel> {
        val missing = mutableListOf<RpcAgentTab>()
        val batch = Any()
        val requested = mutex.withLock {
            owner.ensureActive()
            tabs.filterIsInstance<RpcAgentTab>().filter {
                views[it.agentId] === it && it.claimDormant(batch)
            }.distinctBy { it.agentId }
        }
        for (group in requested.chunked(32)) {
            val backoff = SessionRecoveryBackoff { Random.nextDouble(0.8, 1.2) }
            while (true) {
                owner.ensureActive()
                val pending = group.filter { it.isDormant(batch) }
                if (pending.isEmpty()) break
                val lookup = try {
                    backend.lookup(pending.map { it.agentId })
                } catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (failure.businessErrorCode == BusinessErrorCode.UNAUTHENTICATED) {
                        reconnectNotifications.onAuthExpired(failure)
                    }
                    if (!failure.isRetryableRpcRead() || reconnectNotifications.authenticationExpired.value != null) throw failure
                    reconnectNotifications.waitForRetry(backoff.next())
                    if (reconnectNotifications.authenticationExpired.value != null) throw failure
                    continue
                }
                currentCoroutineContext().ensureActive()
                mutex.withLock {
                    owner.ensureActive()
                    for (tab in pending) {
                        if (views[tab.agentId] !== tab || !tab.isDormant(batch)) continue
                        when (val row = lookup.getValue(tab.agentId)) {
                            is TabLookup.NotFound -> missing += tab
                            is TabLookup.Found -> {
                                val name = row.parentAgentId?.let { parent ->
                                    (lookup[parent] as? TabLookup.Found)?.name ?: views[parent]?.name?.value
                                }
                                tab.publishDormant(batch, row, name)
                            }
                        }
                    }
                }
                break
            }
        }
        return missing.filter { it.isDormant(batch) }
    }

    actual override suspend fun releaseAgent(target: AgentTabViewModel) {
        require(target is RpcAgentTab)
        release(target)
    }

    public actual suspend fun release(view: RpcAgentTab): Unit {
        mutex.withLock {
            if (views[view.agentId] !== view) return
            views.remove(view.agentId)
            view.close()
        }
        view.join()
    }

    /** Also cancels a tab that is still initializing and has not returned a view to its caller. */
    actual override suspend fun release(rootAgentId: AgentId): Unit {
        val view = mutex.withLock { views.remove(rootAgentId)?.also { it.close() } }
        view?.join()
    }

    actual override suspend fun archiveSession(rootAgentId: AgentId): Unit = backend.archiveSession(rootAgentId)
    actual override suspend fun unarchiveSession(rootAgentId: AgentId): Unit = backend.unarchiveSession(rootAgentId)
    actual override suspend fun resumeAgent(agentId: AgentId): Unit = backend.resumeAgent(agentId)
    actual override suspend fun completeAgent(agentId: AgentId, outcome: AgentCompletionOutcome): Unit =
        backend.completeAgent(agentId, outcome)
    actual override suspend fun delete(rootAgentId: AgentId): Boolean =
        backend.deleteSession(rootAgentId).also { if (it) release(rootAgentId) }

    actual override suspend fun shutdown(): Unit {
        currentCoroutineContext().ensureActive()
        val snapshot = mutex.withLock {
            closed = true
            views.values.toList().also {
                views.clear()
                it.forEach(RpcAgentTab::close)
            }
        }
        close()
        withContext(NonCancellable) {
            snapshot.forEach { it.join() }
            join()
        }
    }

    actual override fun close() { owner.cancel() }
    public actual suspend fun join(): Unit = owner.join()
}

private suspend fun SessionViewsBackend.lookup(ids: List<AgentId>): Map<AgentId, TabLookup> {
    val rows = readTabs(TabsQuery(ids)).entries
    val byId = rows.associateBy { it.agentId }
    check(rows.size == ids.size && byId.keys == ids.toSet()) { "Incomplete tab metadata response." }
    return byId
}

/** One atomic claim prevents a late batch response from racing the first activation. */
private data class TabMetadata(
    val started: Boolean = false,
    val batch: Any? = null,
    val row: TabLookup.Found? = null,
    val parentName: String? = null,
    val running: Boolean = false,
    val environmentId: String = "",
)

public actual class RpcAgentTab internal constructor(
    actual override val agentId: AgentId,
    private val backend: SessionViewsBackend,
    scope: CoroutineScope,
    private val environments: StateFlow<List<EnvironmentDescriptor>>,
    actual override val models: StateFlow<List<ModelInfo>>,
    actual override val providerCatalog: StateFlow<List<ProviderCatalogEntry>>,
    private val acpClients: StateFlow<List<AcpClientConfig>?>,
    private val reportUnhandledError: (Throwable) -> Unit,
    private val reconnectNotifications: RpcReconnectNotifications,
    private val initialName: String? = null,
    initialEnvironmentId: String? = null,
    private val initialSessionLifecycle: SessionLifecycle? = null,
    private val initialHasError: Boolean = false,
    private val catalogChanges: SharedFlow<Long>,
    private val metadataRefreshWindow: Duration = DefaultTabMetadataRefreshWindow,
) : AgentTabViewModel {
    private val activeState = MutableStateFlow(true)
    private val metadata = MutableStateFlow(TabMetadata(environmentId = initialEnvironmentId?.trim().orEmpty()))
    actual override val role: StateFlow<AgentTabRole> = metadata.projectState {
        val row = it.row
        val parent = row?.parentAgentId
        when {
            row == null -> AgentTabRole.Resolving
            parent != null -> AgentTabRole.Subagent(parent, row.rootAgentId)
            row.rootAgentId == agentId -> AgentTabRole.Root
            else -> AgentTabRole.Resolving
        }
    }
    actual override val running: StateFlow<Boolean> = metadata.projectState { it.running }
    actual override val parentNameFlow: StateFlow<String?> = metadata.projectState { it.parentName }
    actual override val sessionLifecycle: StateFlow<SessionLifecycle?> = metadata.projectState {
        if (it.row == null) initialSessionLifecycle else it.row.lifecycle
    }
    actual override val completion: StateFlow<AgentStateValue.Completed?> = metadata.projectState { it.row?.state?.completion }
    actual override val hasError: StateFlow<Boolean> = metadata.projectState { it.row?.hasError ?: initialHasError }
    private val owner = SupervisorJob(scope.coroutineContext[Job])
    private val localScope = CoroutineScope(scope.coroutineContext + owner)
    private val initial = MutableStateFlow(CompletableDeferred<Unit>())
    private val retrySignal = Channel<Unit>(Channel.CONFLATED)
    private var missingReason: Throwable? = null
    private val mutableBinding = MutableStateFlow<RpcSessionBinding?>(null)
    private val mutableStatus = MutableStateFlow<SessionViewStatus>(SessionViewStatus.Loading)
    public actual val binding: StateFlow<RpcSessionBinding?> = mutableBinding.asStateFlow()
    public actual val status: StateFlow<SessionViewStatus> = mutableStatus.asStateFlow()
    private val mutableAgent = MutableStateFlow<AgentViewModel?>(null)
    actual override val agent: StateFlow<AgentViewModel?> = mutableAgent.asStateFlow()
    actual override val environmentId: StateFlow<String> = metadata.projectState { it.environmentId }
    // Recovery can withdraw the binding before publishing the replacement. Keep the child name and settings visible.
    private val mutableSettings = MutableStateFlow(
        KodexAgentSettings(
            cwd = AgentCwd(initialEnvironmentId?.takeIf(String::isNotBlank) ?: "unresolved", "."),
            runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("placeholder", OpenAiModelId("placeholder"))),
        ),
    )
    actual override val settings: StateFlow<KodexAgentSettings> = mutableSettings.asStateFlow()
    actual override val name: StateFlow<String> = metadata.projectState {
        val row = it.row
        (if (row == null) initialName else row.name)?.takeIf(String::isNotBlank)
            ?: if (row?.rootAgentId == agentId) "Session $agentId" else "Agent #$agentId"
    }
    actual override val lifecycle: StateFlow<PersistedSessionLifecycleState> =
        status.projectState { lifecycleStatus(it, role.value == AgentTabRole.Root, agentId, missingReason) }

    private val keepOnFailure = MutableStateFlow(false)
    // Registry mutex only: a failed root-only lookup cannot release a concurrent exact-Agent open.
    internal var acceptsChild: Boolean = false
    internal val retained: Boolean get() = keepOnFailure.value
    internal fun retain() { keepOnFailure.value = true }

    internal fun claimDormant(batch: Any): Boolean {
        metadata.update { if (it.started) it else it.copy(batch = batch) }
        return isDormant(batch)
    }

    internal fun isDormant(batch: Any): Boolean = owner.isActive && metadata.value.batch === batch

    internal fun publishDormant(batch: Any, row: TabLookup.Found, parent: String?) {
        metadata.update {
            if (it.batch !== batch) it else it.copy(
                row = row, parentName = parent, running = row.running, environmentId = row.cwd.environmentId,
            )
        }
    }

    init {
        owner.invokeOnCompletion {
            mutableBinding.value = null
            mutableAgent.value?.close()
            mutableAgent.value = null
            mutableStatus.value = SessionViewStatus.Closed
            initial.value.cancel()
        }
    }

    internal fun start() {
        while (true) {
            val previous = metadata.value
            if (previous.started || !owner.isActive) return
            if (metadata.compareAndSet(previous, previous.copy(started = true, batch = null))) break
        }
        localScope.launch {
            val outage = RpcOutage(this, reconnectNotifications)
            try {
                coordinate(outage)
            } finally {
                outage.close()
                mutableBinding.value = null
                mutableAgent.value?.close()
                mutableAgent.value = null
                if (!owner.isActive) mutableStatus.value = SessionViewStatus.Closed
                initial.value.cancel()
            }
        }
    }

    private val isInitiallyReady: Boolean get() = initial.value.let { it.isCompleted && !it.isCancelled } && owner.isActive

    internal suspend fun awaitReady() { initial.value.await(); owner.ensureActive() }

    actual override fun setActive(active: Boolean) {
        activeState.value = active
        if (active) start()
    }

    actual override fun retry() {
        if (status.value is SessionViewStatus.Failed && owner.isActive) retrySignal.trySend(Unit)
    }

    private fun publishOpen(next: RpcSessionBinding) {
        val open = next.initialOpen.metadata
        val selected = open.selected
        check(selected.agentId == agentId) { "Open returned a different Agent." }
        val row = TabLookup.Found(
            selected.agentId, selected.rootAgentId, selected.parentAgentId, selected.name, selected.cwd,
            open.selectedSessionLifecycle, selected.state,
        )
        metadata.update {
            it.copy(
                row = row, parentName = open.parent?.takeIf { parent -> parent.agentId == row.parentAgentId }?.name,
                running = next.running.value, environmentId = next.settings.value.cwd.environmentId,
            )
        }
    }

    private suspend fun refreshMetadata(target: RpcSessionBinding) {
        val before = metadata.value.row
        val rows = backend.lookup(listOfNotNull(agentId, before?.parentAgentId))
        val row = rows.getValue(agentId) as? TabLookup.Found ?: throw AgentNotFound()
        val parent = row.parentAgentId?.let { (rows[it] as? TabLookup.Found)?.name }
        currentCoroutineContext().ensureActive()
        if (isOpenBinding(target)) metadata.update { current ->
            // A head received during the lookup supersedes the batch's execution position.
            val latest = current.row
            val refreshed = if (latest != null && latest.state != before?.state) row.copy(state = latest.state) else row
            current.copy(row = refreshed, parentName = parent)
        }
    }

    private suspend fun coordinate(outage: RpcOutage) {
        val backoff = SessionRecoveryBackoff { Random.nextDouble(0.8, 1.2) }
        while (true) {
            currentCoroutineContext().ensureActive()
            mutableStatus.value = SessionViewStatus.Loading
            val failed = CompletableDeferred<Throwable>()
            val bindingJob = Job(owner)
            val handler = CoroutineExceptionHandler { _, error -> failed.complete(error) }
            val bindingScope = CoroutineScope(localScope.coroutineContext + bindingJob + handler)
            // Open owns the first read slot. A live catalog frame during Open belongs to the trailing window.
            val opened = CompletableDeferred<RpcSessionBinding>()
            val published = CompletableDeferred<Unit>()
            val metadataBackoff = SessionRecoveryBackoff { Random.nextDouble(0.8, 1.2) }
            lateinit var metadataScheduler: TrailingRefreshScheduler
            metadataScheduler = createTrailingRefreshScheduler(
                scope = bindingScope,
                window = metadataRefreshWindow,
                initialActive = false,
                initialDirty = true,
            ) {
                if (!opened.isCompleted) {
                    try {
                        bindingScope.launch(start = CoroutineStart.UNDISPATCHED) {
                            var replay = catalogChanges.replayCache.lastOrNull()
                            catalogChanges.collect { nonce ->
                                if (nonce != replay) metadataScheduler.requestRefresh()
                                replay = null
                            }
                        }
                        opened.complete(backend.openBinding(
                            agentId, bindingScope,
                            onSessionRenamed = { metadataScheduler.requestImmediateRefresh() },
                            invalidate = { failed.complete(it) },
                        ))
                        published.await()
                    } catch (error: Throwable) {
                        opened.completeExceptionally(error)
                    }
                    return@createTrailingRefreshScheduler
                }
                try {
                    if (!bindingJob.isActive || !owner.isActive || failed.isCompleted) return@createTrailingRefreshScheduler
                    val target = binding.value ?: return@createTrailingRefreshScheduler
                    refreshMetadata(target)
                    metadataBackoff.reset()
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    val reason = error.remoteReason()
                    // A transient refresh failure never withdraws an already valid binding.
                    if (reason is AgentNotFound || reason is SessionNotFound) {
                        failed.complete(reason)
                        bindingJob.cancel()
                    } else if (reason.businessErrorCode == BusinessErrorCode.UNAUTHENTICATED) {
                        reconnectNotifications.onAuthExpired(reason)
                    } else if (!reason.isRetryableRpcRead()) {
                        reportUnhandledError(reason)
                    } else {
                        reconnectNotifications.waitForRetry(metadataBackoff.next())
                        if (reconnectNotifications.authenticationExpired.value == null) metadataScheduler.requestRefresh()
                    }
                }
            }
            bindingJob.invokeOnCompletion { cause ->
                if (cause != null) {
                    opened.completeExceptionally(cause)
                    failed.complete(cause)
                }
            }
            var failure: Throwable? = null
            try {
                metadataScheduler.setActive(true)
                val next = opened.await()
                owner.ensureActive()
                bindingJob.ensureActive()
                if (failed.isCompleted) throw failed.await()
                publishOpen(next)
                bindingScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    next.settings.collect { settings ->
                        mutableSettings.value = settings
                        metadata.update { it.copy(environmentId = settings.cwd.environmentId) }
                    }
                }
                bindingScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    next.running.collect { running -> metadata.update { it.copy(running = running) } }
                }
                bindingScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    next.state.collect { snapshot ->
                        metadata.update { current -> current.copy(row = current.row?.copy(state = snapshot.value)) }
                    }
                }
                mutableBinding.value = next
                val nextAgent = createRpcAgentViewModel(
                    next,
                    bindingScope,
                    reportUnhandledError,
                    environmentId,
                    environments,
                    providerCatalog = providerCatalog,
                    acpClients = acpClients,
                )
                owner.ensureActive()
                mutableAgent.value = nextAgent
                mutableStatus.value = SessionViewStatus.Ready
                backoff.reset()
                outage.recovered()
                initial.value.complete(Unit)
                bindingScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    activeState.collect { metadataScheduler.setActive(it) }
                }
                published.complete(Unit)
                failure = failed.await()
            } catch (error: Throwable) {
                currentCoroutineContext().ensureActive()
                failure = if (failed.isCompleted) failed.await() else error
            } finally {
                withContext(NonCancellable) {
                    metadataScheduler.close()
                    mutableBinding.value = null
                    mutableAgent.value?.close()
                    mutableAgent.value = null
                    bindingJob.cancelAndJoin()
                }
            }
            val reason = requireNotNull(failure).remoteReason()
            if ((retained || isInitiallyReady) && reason.isRetryableRpcRead() &&
                reconnectNotifications.authenticationExpired.value == null
            ) {
                mutableStatus.value = SessionViewStatus.Loading
                outage.interrupted("Open Agent #${agentId.value}", reason)
                reconnectNotifications.waitForRetry(backoff.next())
                if (reconnectNotifications.authenticationExpired.value == null) continue
            }
            outage.recovered()
            when (reason) {
                is AgentNotFound, is SessionNotFound -> {
                    missingReason = reason
                    mutableStatus.value = SessionViewStatus.Missing
                    initial.value.completeExceptionally(reason)
                    awaitCancellation()
                }
                else -> {
                    if (reason.businessErrorCode == BusinessErrorCode.UNAUTHENTICATED) reconnectNotifications.onAuthExpired(reason)
                    mutableStatus.value = SessionViewStatus.Failed(reason)
                    if (isInitiallyReady || reason.businessErrorCode == BusinessErrorCode.UPGRADE_REQUIRED) reportUnhandledError(reason)
                    initial.value.completeExceptionally(reason)
                    retrySignal.receive()
                    initial.value = CompletableDeferred()
                    backoff.reset()
                }
            }
        }
    }

    internal fun isOpenBinding(target: RpcSessionBinding): Boolean = owner.isActive && binding.value === target

    @OptIn(ExperimentalCoroutinesApi::class)
    actual override fun observeCompletionAnchor(childAgentId: AgentId): Flow<Boolean> =
        binding.flatMapLatest { captured -> flow {
            emit(false)
            if (captured != null) {
                emitAll(captured.projection.observeSubagentCompletionAnchor(childAgentId) { isOpenBinding(captured) })
            }
        } }

    actual override suspend fun locateChildEvent(
        source: AgentViewModel, childAgentId: AgentId, anchor: AgentParentAnchor, isCurrent: () -> Boolean,
    ) {
        val captured = (source as? RpcAgentViewModel)?.binding ?: return
        fun stillCurrent() = isCurrent() && isOpenBinding(captured) && agent.value === source
        if (!stillCurrent()) return
        val type = when (anchor) {
            AgentParentAnchor.Creation -> ChildKind.Creation
            AgentParentAnchor.Completion -> ChildKind.Completion
        }
        currentCoroutineContext().ensureActive()
        source.history.requestScrollToChild(childAgentId, type, captured.head.value.revertClock.value, ::stillCurrent)
    }

    public actual fun current(): RpcSessionBinding {
        owner.ensureActive()
        check(status.value == SessionViewStatus.Ready) { "Agent view is not ready: ${status.value}" }
        return requireNotNull(binding.value).also { it.ensureActive() }
    }

    actual override fun close() {
        owner.cancel()
        mutableStatus.value = SessionViewStatus.Closed
        mutableBinding.value = null
        mutableAgent.value?.close()
        mutableAgent.value = null
    }

    private fun currentAgent(): AgentViewModel {
        val activeBinding = current()
        return requireNotNull(agent.value).also { check(it.settings === activeBinding.settings) }
    }

    actual override suspend fun readCreatedAt(): Instant? = current().readCreatedAt()
    actual override suspend fun readUpdatedAt(): Instant? = current().readUpdatedAt()

    actual override suspend fun rename(name: String) {
        val trimmed = name.trim()
        require(trimmed.isNotEmpty()) { "Session name must not be blank." }
        val target = current()
        check(role.value == AgentTabRole.Root && isOpenBinding(target)) { "Only the current root session can be renamed." }
        target.renameSession(trimmed)
    }
    actual override suspend fun updateModel(model: OpenAiModelId): Unit = currentAgent().updateModel(model)
    actual override suspend fun updateWorkingDirectory(workingDirectory: String): Unit =
        currentAgent().updateWorkingDirectory(workingDirectory)
    actual override suspend fun updateReasoningEffort(reasoningEffort: ReasoningEffort): Unit =
        currentAgent().updateReasoningEffort(reasoningEffort)
    actual override suspend fun updateServiceTier(serviceTier: ServiceTier): Unit =
        currentAgent().updateServiceTier(serviceTier)
    actual override suspend fun updateModelConfiguration(
        model: OpenAiModelId,
        reasoningEffort: ReasoningEffort,
        serviceTier: ServiceTier,
    ): Unit = currentAgent().updateModelConfiguration(model, reasoningEffort, serviceTier)
    actual override suspend fun updateModelConfiguration(
        providerId: String?,
        model: OpenAiModelId,
        reasoningEffort: ReasoningEffort,
        serviceTier: ServiceTier,
    ): Unit = currentAgent().updateModelConfiguration(providerId, model, reasoningEffort, serviceTier)

    actual override suspend fun shutdown() {
        close()
        join()
    }

    public actual suspend fun join(): Unit = owner.join()
}

private val DefaultTabMetadataRefreshWindow: Duration = 300.milliseconds

private fun lifecycleStatus(
    status: SessionViewStatus, isRoot: Boolean, agentId: AgentId, missingReason: Throwable?,
): PersistedSessionLifecycleState =
    when (status) {
        SessionViewStatus.Loading -> PersistedSessionLifecycleState.Loading
        SessionViewStatus.Ready -> PersistedSessionLifecycleState.Open
        SessionViewStatus.Missing -> {
            val title = "${if (isRoot) "Session" else "Agent"} #${agentId.value} no longer exists."
            PersistedSessionLifecycleState.Failed(missingReason?.businessDetailOr(title) ?: title, notFound = true)
        }
        is SessionViewStatus.Failed -> PersistedSessionLifecycleState.Failed(
            status.cause.businessDetailOr("Agent #${agentId.value} view failed."), retryable = true,
        )
        SessionViewStatus.Closed -> PersistedSessionLifecycleState.Closed
    }

private fun Throwable.remoteReason(): Throwable {
    var value = this
    while (value is CancellationException && value.cause != null && value.cause !== value) {
        value = requireNotNull(value.cause)
    }
    return value.toKnownSessionRejectionOrNull() ?: value
}
