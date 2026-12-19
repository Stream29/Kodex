package io.github.stream29.kodex.cli.rpc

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
import io.github.stream29.kodex.app.sessioncatalog.contract.*
import io.github.stream29.kodex.rpc.models.SessionArchiveReceipt
import kotlinx.coroutines.flow.combine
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

/** The first turn is independent of the tab's Open response and live subscriptions. */
internal interface SessionDraftBackend {
    suspend fun validateEnvironmentDirectory(environmentId: String, query: DirectoryQuery): DirectoryValidationResult
    suspend fun spawnSession(request: SessionSpawnRequest): SessionSpawnResult
    suspend fun admitFirstSubmit(agentId: AgentId, request: TurnControlRequests.Submit): TurnControlAccepted
}

internal interface SessionViewsBackend : SessionDraftBackend {
    suspend fun archiveSession(rootAgentId: AgentId): SessionArchiveReceipt
    suspend fun unarchiveSession(rootAgentId: AgentId): SessionArchiveReceipt
    suspend fun resumeAgent(agentId: AgentId)
    suspend fun readTabs(query: TabsQuery): TabsSnapshot
    suspend fun deleteSession(rootAgentId: AgentId): Boolean
    suspend fun openBinding(
        agentId: AgentId,
        scope: CoroutineScope,
        onAgentRenamed: (String) -> Unit,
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

internal class RpcSessionViews private constructor(
    scope: CoroutineScope,
    private val backend: SessionViewsBackend,
    private val models: StateFlow<List<ModelInfo>>,
    private val reportUnhandledError: (Throwable) -> Unit,
    private val reconnectNotifications: RpcReconnectNotifications,
    val environments: StateFlow<List<EnvironmentDescriptor>>,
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
                override suspend fun archiveSession(rootAgentId: AgentId) = global.archiveSession(rootAgentId)
                override suspend fun unarchiveSession(rootAgentId: AgentId) = global.unarchiveSession(rootAgentId)
                @OptIn(kotlin.uuid.ExperimentalUuidApi::class)
                override suspend fun resumeAgent(agentId: AgentId) {
                    val head = agent.observeHead(agentId).first()
                    agent.resume(agentId, TurnControlRequests.AtEpoch(kotlin.uuid.Uuid.random().toString(), head.revertClock))
                }
                override suspend fun readTabs(query: TabsQuery) = global.readTabs(query)
                override suspend fun deleteSession(rootAgentId: AgentId): Boolean = global.deleteSession(rootAgentId)
                override suspend fun validateEnvironmentDirectory(environmentId: String, query: DirectoryQuery): DirectoryValidationResult =
                    global.validateEnvironmentDirectory(environmentId, query)
                override suspend fun spawnSession(request: SessionSpawnRequest) = global.spawnSession(request)
                override suspend fun admitFirstSubmit(agentId: AgentId, request: TurnControlRequests.Submit) =
                    agent.submit(agentId, request)
                override suspend fun openBinding(
                    agentId: AgentId,
                    scope: CoroutineScope,
                    onAgentRenamed: (String) -> Unit,
                    invalidate: (Throwable) -> Unit,
                ): RpcSessionBinding = RpcSessionBinding.createFromHttp(
                    global = global,
                    runtime = agent,
                    client = client,
                    liveErrors = liveErrors,
                    scope = scope,
                    agentId = agentId,
                    onAgentRenamed = onAgentRenamed,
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
    internal val summaries = createAgentSummaryStore()
    private val requested = MutableStateFlow<List<RpcAgentTab>?>(null)
    private val tabReads = observeQuery<List<RpcAgentTab>, Unit>(
        localScope, requested, catalogChanges, 300.milliseconds,
        onFailure = { tabs, failure ->
            tabs.forEach { it.firstLookup.completeExceptionally(failure) }
            reportUnhandledError(failure)
        },
    ) { tabs, _, _ -> readTabs(tabs) }

    private fun updateQuery() {
        requested.value = views.values.filter { it.status.value != SessionViewStatus.Missing &&
            it.status.value != SessionViewStatus.Closed }.ifEmpty { null }
    }

    private suspend fun readTabs(tabs: List<RpcAgentTab>) {
        val absent = mutableSetOf<AgentId>()
        val explicit = tabs.mapTo(mutableSetOf()) { it.agentId }
        for (chunk in tabs.chunked(32)) {
            val backoff = SessionRecoveryBackoff { Random.nextDouble(0.8, 1.2) }
            while (true) {
                val ids = chunk.map { it.agentId }
                val read = summaries.beginRead()
                try {
                    val snapshot = backend.readTabs(TabsQuery(ids))
                    currentCoroutineContext().ensureActive()
                    check(snapshot.entries.map { it.agentId } == ids) { "Incomplete or unordered tab response" }
                    mutex.withLock {
                        currentCoroutineContext().ensureActive()
                        if (chunk.any { views[it.agentId] !== it }) return
                        val rows = snapshot.entries
                        absent += rows.filterIsInstance<TabLookup.NotFound>().map { it.agentId }
                        val parents = snapshot.parents.filter { it.agentId !in explicit }
                        val accepted = read.commit((parents + rows.filterIsInstance<TabLookup.Found>()).map { it.summary() }, missing = absent)
                        for (tab in chunk) {
                            if (tab.agentId !in accepted) tab.markMissing(notify = false)
                            tab.firstLookup.complete(Unit)
                        }
                    }
                    break
                } catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (failure.businessErrorCode == BusinessErrorCode.UNAUTHENTICATED) reconnectNotifications.onAuthExpired(failure)
                    if (!failure.isRetryableRpcRead() || reconnectNotifications.authenticationExpired.value != null) throw failure
                } finally { read.close() }
                reconnectNotifications.waitForRetry(backoff.next())
                check(reconnectNotifications.authenticationExpired.value == null) { "Authentication expired" }
            }
        }
        mutex.withLock { updateQuery() }
    }

    override suspend fun open(rootAgentId: AgentId): RpcAgentTab = openReady(rootAgentId, rootOnly = true)

    override suspend fun openAgent(agentId: AgentId): RpcAgentTab = openReady(agentId, rootOnly = false)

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
                    if (views[agentId] === tab && !tab.retained && (terminal || wrongRole)) views.remove(agentId)?.also { it.close(); updateQuery() } else null
                }
                removed?.shutdown()
            }
            throw if (rootOnly && failure is AgentNotFound) SessionNotFound(failure) else failure
        }
        return tab
    }

    override suspend fun dormant(agentId: AgentId): RpcAgentTab = acquire(agentId, retain = true)

    override suspend fun openImmediate(agentId: AgentId): RpcAgentTab =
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
                initialSessionLifecycle, initialHasError, summaries,
                onMissing = { localScope.launch { mutex.withLock { updateQuery() } } },
            )
        }
        updateQuery()
        if (!rootOnly) tab.acceptsChild = true
        if (retain) tab.retain()
        tab
    }

    override suspend fun refreshDormant(tabs: List<AgentTabViewModel>): List<AgentTabViewModel> {
        val handles = tabs.filterIsInstance<RpcAgentTab>()
        handles.forEach { it.firstLookup.await() }
        return mutex.withLock {
            handles.filter { views[it.agentId] === it && !it.started.value && it.status.value == SessionViewStatus.Missing }
        }
    }

    override suspend fun releaseAgent(target: AgentTabViewModel) {
        require(target is RpcAgentTab)
        release(target)
    }

    suspend fun release(view: RpcAgentTab): Unit {
        mutex.withLock {
            if (views[view.agentId] !== view) return
            views.remove(view.agentId)
            view.close()
            updateQuery()
        }
        view.join()
    }

    /** Also cancels a tab that is still initializing and has not returned a view to its caller. */
    override suspend fun release(rootAgentId: AgentId): Unit {
        val view = mutex.withLock { views.remove(rootAgentId)?.also { it.close(); updateQuery() } }
        view?.join()
    }

    override suspend fun archiveSession(rootAgentId: AgentId) {
        val receipt = backend.archiveSession(rootAgentId)
        summaries.lifecycle(receipt.rootAgentId, receipt.lifecycle)
    }
    override suspend fun unarchiveSession(rootAgentId: AgentId) {
        val receipt = backend.unarchiveSession(rootAgentId)
        summaries.lifecycle(receipt.rootAgentId, receipt.lifecycle)
    }
    override suspend fun resumeAgent(agentId: AgentId): Unit = backend.resumeAgent(agentId)
    override suspend fun delete(rootAgentId: AgentId): Boolean =
        backend.deleteSession(rootAgentId).also { deleted ->
            if (deleted) withContext(NonCancellable) {
                mutex.withLock {
                    summaries.deleteRoot(rootAgentId).forEach { id -> views[id]?.markMissing() }
                    updateQuery()
                }
                release(rootAgentId)
            }
        }

    override suspend fun shutdown(): Unit {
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

    override fun close() { owner.cancel() }
    suspend fun join(): Unit = owner.join()
}

internal class RpcAgentTab internal constructor(
    override val agentId: AgentId,
    private val backend: SessionViewsBackend,
    scope: CoroutineScope,
    private val environments: StateFlow<List<EnvironmentDescriptor>>,
    override val models: StateFlow<List<ModelInfo>>,
    override val providerCatalog: StateFlow<List<ProviderCatalogEntry>>,
    private val acpClients: StateFlow<List<AcpClientConfig>?>,
    private val reportUnhandledError: (Throwable) -> Unit,
    private val reconnectNotifications: RpcReconnectNotifications,
    initialName: String?,
    initialEnvironmentId: String?,
    initialSessionLifecycle: SessionLifecycle?,
    initialHasError: Boolean,
    private val store: AgentSummaryStore,
    private val onMissing: () -> Unit,
) : AgentTabViewModel {
    internal val started = MutableStateFlow(false)
    internal val firstLookup = CompletableDeferred<Unit>()
    private val seed = AgentSummary(agentId, name = initialName?.let { Known(it) },
        environmentId = initialEnvironmentId, lifecycle = initialSessionLifecycle?.let { Known(it) },
        hasError = initialHasError.takeIf { it })
    private val summary = store.summaries.projectState { it[agentId] ?: seed }
    override val role = summary.projectState { it.role }
    override val running = summary.projectState { it.running == true }
    override val parentNameFlow = store.summaries.projectState { table ->
        table[agentId]?.parentAgentId?.value?.let { table[it]?.name?.value }
    }
    override val sessionLifecycle = summary.projectState { it.lifecycle?.value }
    override val completion = summary.projectState { it.durablePosition?.completion }
    override val hasError = summary.projectState { it.hasError == true }
    private val owner = SupervisorJob(scope.coroutineContext[Job])
    private val localScope = CoroutineScope(scope.coroutineContext + owner)
    private val initial = MutableStateFlow(CompletableDeferred<Unit>())
    private val retrySignal = Channel<Unit>(Channel.CONFLATED)
    private var missingState: PersistedSessionLifecycleState? = null
    private val mutableBinding = MutableStateFlow<RpcSessionBinding?>(null)
    private val mutableStatus = MutableStateFlow<SessionViewStatus>(SessionViewStatus.Loading)
    val binding: StateFlow<RpcSessionBinding?> = mutableBinding.asStateFlow()
    val status: StateFlow<SessionViewStatus> = mutableStatus.asStateFlow()
    private val mutableAgent = MutableStateFlow<AgentViewModel?>(null)
    override val agent: StateFlow<AgentViewModel?> = mutableAgent.asStateFlow()
    override val environmentId = summary.projectState { it.environmentId.orEmpty() }
    override val name = summary.projectState { it.displayTitle() }
    private val placeholder = KodexAgentSettings(
        cwd = AgentCwd(initialEnvironmentId?.takeIf(String::isNotBlank) ?: "unresolved", "."),
        runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("placeholder", OpenAiModelId("placeholder"))),
    )
    override val settings = binding.projectBindingSettings(placeholder)
    override val lifecycle: StateFlow<PersistedSessionLifecycleState> =
        status.projectState {
            if (it == SessionViewStatus.Missing) checkNotNull(missingState)
            else lifecycleStatus(it, role.value == AgentTabRole.Root, agentId, null)
        }

    private val keepOnFailure = MutableStateFlow(false)
    // Registry mutex only: a failed root-only lookup cannot release a concurrent exact-Agent open.
    internal var acceptsChild: Boolean = false
    internal val retained: Boolean get() = keepOnFailure.value
    internal fun retain() { keepOnFailure.value = true }

    private var coordinator: Job? = null
    internal fun markMissing(reason: Throwable = AgentNotFound(), notify: Boolean = true) {
        if (!owner.isActive || status.value == SessionViewStatus.Missing) return
        missingState = lifecycleStatus(SessionViewStatus.Missing, role.value == AgentTabRole.Root, agentId, reason)
        store.missing(this)
        mutableStatus.value = SessionViewStatus.Missing
        initial.value.completeExceptionally(reason)
        firstLookup.complete(Unit)
        coordinator?.cancel()
        if (notify) onMissing()
    }

    init {
        store.openTab(this, seed)
        owner.invokeOnCompletion {
            store.closeTab(this)
            firstLookup.complete(Unit)
            mutableBinding.value = null
            mutableAgent.value?.close()
            mutableAgent.value = null
            mutableStatus.value = SessionViewStatus.Closed
            initial.value.cancel()
        }
    }

    internal fun start() {
        if (!owner.isActive || status.value == SessionViewStatus.Missing || !started.compareAndSet(false, true)) return
        coordinator = localScope.launch {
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

    override fun setActive(active: Boolean) {
        if (active) start()
    }

    override fun retry() {
        if (status.value is SessionViewStatus.Failed && owner.isActive) retrySignal.trySend(Unit)
    }

    private suspend fun openBinding(scope: CoroutineScope, failed: CompletableDeferred<Throwable>): RpcSessionBinding {
        val read = store.beginRead()
        try {
            val next = backend.openBinding(agentId, scope,
                onAgentRenamed = { store.rename(agentId, it) }, invalidate = { failed.complete(it) })
            currentCoroutineContext().ensureActive()
            val open = next.initialOpen.metadata
            check(open.selected.agentId == agentId)
            val accepted = read.commit(listOfNotNull(
                open.parent?.takeIf { it.agentId == open.selected.parentAgentId }?.summary(),
                open.selected.summary(open.selectedSessionLifecycle),
            ))
            if (agentId !in accepted) throw AgentNotFound()
            next.summaryName = name
            store.bind(this, next)
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                combine(next.observedRunning, next.publishedCore) { running, snapshot ->
                    val core = checkNotNull(snapshot).core
                    val provider = core.settings.runner.providerConfig
                    AgentSummary(agentId, cwd = Known(core.settings.cwd), running = running,
                        runnerKind = provider.runnerKind(), clientConfigId = Known((provider as? AgentProviderConfig.Acp)?.clientConfigId),
                        durablePosition = core.state.value.durablePosition, updatedAt = Known(core.updatedAt),
                        hasPendingAsk = core.ask?.entries?.any { it.isPending })
                }.collect { store.live(this@RpcAgentTab, next, it) }
            }
            return next
        } finally { read.close() }
    }

    private suspend fun coordinate(outage: RpcOutage) {
        val backoff = SessionRecoveryBackoff { Random.nextDouble(0.8, 1.2) }
        while (true) {
            currentCoroutineContext().ensureActive()
            if (status.value == SessionViewStatus.Missing) return
            mutableStatus.value = SessionViewStatus.Loading
            val failed = CompletableDeferred<Throwable>()
            val bindingJob = Job(owner)
            val handler = CoroutineExceptionHandler { _, error -> failed.complete(error) }
            val bindingScope = CoroutineScope(localScope.coroutineContext + bindingJob + handler)
            bindingJob.invokeOnCompletion { cause -> if (cause != null) failed.complete(cause) }
            var failure: Throwable? = null
            try {
                val next = openBinding(bindingScope, failed)
                owner.ensureActive()
                bindingJob.ensureActive()
                if (failed.isCompleted) throw failed.await()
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
                currentCoroutineContext().ensureActive()
                if (!mutableStatus.compareAndSet(SessionViewStatus.Loading, SessionViewStatus.Ready)) return
                backoff.reset()
                outage.recovered()
                initial.value.complete(Unit)
                failure = failed.await()
            } catch (error: Throwable) {
                currentCoroutineContext().ensureActive()
                failure = if (failed.isCompleted) failed.await() else error
            } finally {
                withContext(NonCancellable) {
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
                    markMissing(reason)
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
    override fun observeCompletionAnchor(childAgentId: AgentId): Flow<Boolean> =
        binding.flatMapLatest { captured -> flow {
            emit(false)
            if (captured != null) {
                emitAll(captured.projection.observeSubagentCompletionAnchor(childAgentId) { isOpenBinding(captured) })
            }
        } }

    override suspend fun locateChildEvent(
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

    fun current(): RpcSessionBinding {
        owner.ensureActive()
        check(status.value == SessionViewStatus.Ready) { "Agent view is not ready: ${status.value}" }
        return requireNotNull(binding.value).also { it.ensureActive() }
    }

    override fun close() {
        store.closeTab(this)
        firstLookup.complete(Unit)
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

    override suspend fun readCreatedAt(): Instant? = current().readCreatedAt()
    override suspend fun readUpdatedAt(): Instant? = current().readUpdatedAt()

    override suspend fun rename(name: String) {
        val trimmed = name.trim()
        require(trimmed.isNotEmpty()) { "Agent name must not be blank." }
        val target = current()
        check(isOpenBinding(target)) { "Only the current Agent can be renamed." }
        target.renameAgent(trimmed)
    }
    override suspend fun updateModel(model: OpenAiModelId): Unit = currentAgent().updateModel(model)
    override suspend fun updateWorkingDirectory(workingDirectory: String): Unit =
        currentAgent().updateWorkingDirectory(workingDirectory)
    override suspend fun updateReasoningEffort(reasoningEffort: ReasoningEffort): Unit =
        currentAgent().updateReasoningEffort(reasoningEffort)
    override suspend fun updateServiceTier(serviceTier: ServiceTier): Unit =
        currentAgent().updateServiceTier(serviceTier)
    override suspend fun updateModelConfiguration(
        model: OpenAiModelId,
        reasoningEffort: ReasoningEffort,
        serviceTier: ServiceTier,
    ): Unit = currentAgent().updateModelConfiguration(model, reasoningEffort, serviceTier)
    override suspend fun updateModelConfiguration(
        providerId: String?,
        model: OpenAiModelId,
        reasoningEffort: ReasoningEffort,
        serviceTier: ServiceTier,
    ): Unit = currentAgent().updateModelConfiguration(providerId, model, reasoningEffort, serviceTier)

    override suspend fun shutdown() {
        close()
        join()
    }

    suspend fun join(): Unit = owner.join()
}

@OptIn(ExperimentalCoroutinesApi::class, kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi::class,
    kotlinx.coroutines.InternalCoroutinesApi::class)
private fun StateFlow<RpcSessionBinding?>.projectBindingSettings(placeholder: KodexAgentSettings): StateFlow<KodexAgentSettings> {
    val source = this
    return object : StateFlow<KodexAgentSettings> {
        override val value get() = source.value?.settings?.value ?: placeholder
        override val replayCache get() = listOf(value)
        override suspend fun collect(collector: kotlinx.coroutines.flow.FlowCollector<KodexAgentSettings>): Nothing {
            source.flatMapLatest { it?.settings ?: kotlinx.coroutines.flow.flowOf(placeholder) }.collect(collector)
            awaitCancellation()
        }
    }
}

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
