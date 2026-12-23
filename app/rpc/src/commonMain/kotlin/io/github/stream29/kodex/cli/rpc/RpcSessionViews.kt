package io.github.stream29.kodex.cli.rpc


import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.contract.ChildKind
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.agent.contract.defaultAgentProviderCatalogState
import io.github.stream29.kodex.app.application.contract.TrailingRefreshScheduler
import io.github.stream29.kodex.app.application.contract.createTrailingRefreshScheduler
import io.github.stream29.kodex.app.sessioncatalog.contract.*
import io.github.stream29.kodex.rpc.models.SessionArchiveReceipt
import kotlinx.coroutines.flow.combine
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionLifecycleState
import io.github.stream29.kodex.app.session.contract.AgentTabRegistry
import io.github.stream29.kodex.app.session.contract.AgentTabRole
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.AgentTurnError
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.transformLatest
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
    suspend fun admitFirstSubmit(agentId: AgentId, request: TurnControlRequests.Submit)
}

internal interface SessionViewsBackend : SessionDraftBackend {
    suspend fun archiveSession(rootAgentId: AgentId): SessionArchiveReceipt
    suspend fun unarchiveSession(rootAgentId: AgentId): SessionArchiveReceipt
    suspend fun resumeAgent(agentId: AgentId)
    suspend fun renameAgent(agentId: AgentId, name: String)
    suspend fun readTabs(query: TabsQuery): TabsSnapshot
    suspend fun deleteSession(rootAgentId: AgentId): Boolean
    suspend fun openBinding(
        agentId: AgentId,
        scope: CoroutineScope,
        invalidate: (Throwable) -> Unit,
    ): RpcSessionBinding
}

private suspend fun SessionViewsBackend.renameAndConfirm(
    store: AgentSummaryStore,
    agentId: AgentId,
    name: String,
) {
    val trimmed = name.trim()
    require(trimmed.isNotEmpty()) { "Agent name must not be blank." }
    renameAgent(agentId, trimmed)
    store.rename(agentId, trimmed)
}

private val defaultUnloadedAcpClients: StateFlow<List<AcpClientConfig>?> = MutableStateFlow<List<AcpClientConfig>?>(null).asStateFlow()

internal fun openHttpSessionViews(
    scope: CoroutineScope,
    global: GlobalBusiness,
    agent: AgentBusiness,
    client: BusinessHttpClient,
    liveErrors: SharedFlow<AgentTurnError>? = null,
    reportUnhandledError: (Throwable) -> Unit,
    environments: StateFlow<List<EnvironmentDescriptor>>,
    providerCatalogs: StateFlow<List<ProviderCatalogEntry>> = defaultAgentProviderCatalogState(),
    acpClients: StateFlow<List<AcpClientConfig>?> = defaultUnloadedAcpClients,
    reconnectNotifications: RpcReconnectNotifications = RpcReconnectNotifications(),
    catalogChanges: SharedFlow<Long>? = null,
): RpcSessionViews = RpcSessionViews.createHttp(
    scope, global, agent, client, liveErrors, reportUnhandledError, environments, providerCatalogs, acpClients,
    reconnectNotifications, catalogChanges,
)

internal class RpcSessionViews private constructor(
    scope: CoroutineScope,
    private val backend: SessionViewsBackend,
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
                override suspend fun renameAgent(agentId: AgentId, name: String) { agent.renameAgent(agentId, name) }
                override suspend fun readTabs(query: TabsQuery) = global.readTabs(query)
                override suspend fun deleteSession(rootAgentId: AgentId): Boolean = global.deleteSession(rootAgentId)
                override suspend fun validateEnvironmentDirectory(environmentId: String, query: DirectoryQuery): DirectoryValidationResult =
                    global.validateEnvironmentDirectory(environmentId, query)
                override suspend fun spawnSession(request: SessionSpawnRequest) = global.spawnSession(request)
                override suspend fun admitFirstSubmit(agentId: AgentId, request: TurnControlRequests.Submit) {
                    agent.submit(agentId, request)
                }
                override suspend fun openBinding(
                    agentId: AgentId,
                    scope: CoroutineScope,
                    invalidate: (Throwable) -> Unit,
                ): RpcSessionBinding = RpcSessionBinding.createFromHttp(
                    global = global,
                    runtime = agent,
                    client = client,
                    liveErrors = liveErrors,
                    scope = scope,
                    agentId = agentId,
                    invalidate = invalidate,
                    reconnectNotifications = reconnectNotifications,
                )
            },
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
            reportUnhandledError: (Throwable) -> Unit = {},
            reconnectNotifications: RpcReconnectNotifications = RpcReconnectNotifications(),
            environments: StateFlow<List<EnvironmentDescriptor>> = MutableStateFlow(emptyList()),
            providerCatalogs: StateFlow<List<ProviderCatalogEntry>> = defaultAgentProviderCatalogState(),
            acpClients: StateFlow<List<AcpClientConfig>?> = defaultUnloadedAcpClients,
        ): RpcSessionViews = RpcSessionViews(
            scope = scope,
            backend = backend,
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
    private val missingRestores = Channel<AgentTabViewModel>(Channel.UNLIMITED)
    override val initialNotFound = missingRestores.receiveAsFlow()
    private val hasOpenTabs = MutableStateFlow(false)
    private val unactivatedDemand = MutableStateFlow(0L)

    init {
        localScope.launch {
            var handledUnactivated = 0L
            hasOpenTabs.collectLatest { active ->
                if (!active) return@collectLatest
                var lastRevision = catalogChanges.replayCache.lastOrNull()
                coroutineScope {
                    lateinit var scheduler: TrailingRefreshScheduler
                    scheduler = createTrailingRefreshScheduler(
                        scope = this,
                        window = 300.milliseconds,
                        initialActive = true,
                        initialDirty = false,
                    ) {
                        val tabs = mutex.withLock { refreshableTabsLocked() }
                        if (tabs.isEmpty()) return@createTrailingRefreshScheduler
                        try {
                            readTabs(tabs)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            currentCoroutineContext().ensureActive()
                            reportUnhandledError(failure)
                            return@createTrailingRefreshScheduler
                        }
                        val stale = mutex.withLock {
                            tabs.any { views[it.agentId] !== it && !it.wasMissing } && refreshableTabsLocked().isNotEmpty()
                        }
                        if (stale) scheduler.requestImmediateRefresh()
                    }
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        catalogChanges.collect { revision ->
                            if (revision != lastRevision) {
                                lastRevision = revision
                                scheduler.requestRefresh()
                            }
                        }
                    }
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        unactivatedDemand.collect { seq ->
                            if (seq != handledUnactivated) {
                                handledUnactivated = seq
                                val hasUnactivated = mutex.withLock {
                                    views.values.any {
                                        !it.activated &&
                                            it.status.value != SessionViewStatus.Missing &&
                                            it.status.value != SessionViewStatus.Closed
                                    }
                                }
                                if (hasUnactivated) scheduler.requestImmediateRefresh()
                            }
                        }
                    }
                    try {
                        awaitCancellation()
                    } finally {
                        scheduler.close()
                    }
                }
            }
        }
    }

    private fun refreshableTabsLocked(): List<RpcAgentTab> = views.values.filter { tab ->
        val status = tab.status.value
        status != SessionViewStatus.Missing &&
            status != SessionViewStatus.Closed &&
            !(tab.activated && !tab.isInitiallyReady && status == SessionViewStatus.Loading)
    }

    private fun updateQuery() {
        hasOpenTabs.value = views.values.any {
            it.status.value != SessionViewStatus.Missing && it.status.value != SessionViewStatus.Closed
        }
    }

    private suspend fun readTabs(tabs: List<RpcAgentTab>) {
        val absent = mutableSetOf<AgentId>()
        val explicit = tabs.mapTo(mutableSetOf()) { it.agentId }
        for (chunk in tabs.chunked(32)) {
            val backoff = SessionRecoveryBackoff { Random.nextDouble(0.8, 1.2) }
            while (true) {
                if (reconnectNotifications.upgradeQuiesced.value) return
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
                        }
                    }
                    break
                } catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (reconnectNotifications.upgradeQuiesced.value) return
                    if (failure.hasBusinessErrorCode(BusinessErrorCode.UNAUTHENTICATED)) reconnectNotifications.onAuthExpired(failure)
                    if (!failure.isRetryableRpcRead() || reconnectNotifications.isStopped) throw failure
                } finally { read.close() }
                reconnectNotifications.waitForRetry(backoff.next())
                if (reconnectNotifications.upgradeQuiesced.value) return
                check(!reconnectNotifications.isStopped) { "Authentication expired" }
            }
        }
        mutex.withLock { updateQuery() }
    }

    override suspend fun acquire(
        agentId: AgentId, activate: Boolean,
    ): RpcAgentTab = mutex.withLock {
        check(!closed)
        owner.ensureActive()
        val tab = views.getOrPut(agentId) {
            RpcAgentTab(
                agentId, backend, localScope, environments, providerCatalogs, acpClients,
                reportUnhandledError, reconnectNotifications, summaries, closeOnInitialNotFound = !activate,
                onMissing = { target, refresh ->
                    if (target.closeOnInitialNotFound) missingRestores.trySend(target)
                    if (refresh) localScope.launch { mutex.withLock { updateQuery() } }
                },
            )
        }
        if (activate) {
            tab.retry()
            tab.activate()
        } else if (!tab.activated) {
            unactivatedDemand.value += 1
        }
        updateQuery()
        tab
    }

    override suspend fun release(target: AgentTabViewModel) {
        mutex.withLock {
            if (views[target.agentId] !== target) return@withLock
            views.remove(target.agentId)
            var primary: Throwable? = null
            try {
                target.close()
            } catch (error: Throwable) {
                primary = combineFailure(primary, error)
            }
            try {
                updateQuery()
            } catch (error: Throwable) {
                primary = combineFailure(primary, error)
            }
            primary?.let { throw it }
        }
    }

    override suspend fun releaseAll(targets: List<AgentTabViewModel>) {
        if (targets.isEmpty()) return
        mutex.withLock {
            val removed = mutableListOf<RpcAgentTab>()
            for (target in targets) {
                val current = views[target.agentId] ?: continue
                if (current !== target) continue
                views.remove(target.agentId)
                removed += current
            }
            if (removed.isEmpty()) return@withLock
            var primary: Throwable? = null
            try {
                summaries.closeTabs(removed)
            } catch (error: Throwable) {
                primary = combineFailure(primary, error)
            }
            for (tab in removed) {
                try {
                    tab.close()
                } catch (error: Throwable) {
                    primary = combineFailure(primary, error)
                }
            }
            try {
                updateQuery()
            } catch (error: Throwable) {
                primary = combineFailure(primary, error)
            }
            primary?.let { throw it }
        }
    }

    override suspend fun renameAgent(agentId: AgentId, name: String): Unit =
        backend.renameAndConfirm(summaries, agentId, name)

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
                    summaries.deleteRoot(rootAgentId).forEach { id -> views[id]?.markMissing(notify = false) }
                    updateQuery()
                }
            }
        }

    override suspend fun shutdown(): Unit {
        currentCoroutineContext().ensureActive()
        var primary: Throwable? = null
        val snapshot = mutex.withLock {
            closed = true
            val current = views.values.toList()
            views.clear()
            try {
                summaries.closeTabs(current)
            } catch (error: Throwable) {
                primary = combineFailure(primary, error)
            }
            for (tab in current) {
                try {
                    tab.close()
                } catch (error: Throwable) {
                    primary = combineFailure(primary, error)
                }
            }
            try {
                updateQuery()
            } catch (error: Throwable) {
                primary = combineFailure(primary, error)
            }
            current
        }
        try {
            close()
        } catch (error: Throwable) {
            primary = combineFailure(primary, error)
        }
        withContext(NonCancellable) {
            for (tab in snapshot) {
                try {
                    tab.join()
                } catch (error: Throwable) {
                    primary = combineFailure(primary, error)
                }
            }
            try {
                join()
            } catch (error: Throwable) {
                primary = combineFailure(primary, error)
            }
        }
        primary?.let { throw it }
    }

    override fun close() { missingRestores.close(); owner.cancel() }
    suspend fun join(): Unit = owner.join()
}

internal class RpcAgentTab internal constructor(
    override val agentId: AgentId,
    private val backend: SessionViewsBackend,
    scope: CoroutineScope,
    private val environments: StateFlow<List<EnvironmentDescriptor>>,
    private val providerCatalog: StateFlow<List<ProviderCatalogEntry>>,
    private val acpClients: StateFlow<List<AcpClientConfig>?>,
    private val reportUnhandledError: (Throwable) -> Unit,
    private val reconnectNotifications: RpcReconnectNotifications,
    private val store: AgentSummaryStore,
    closeOnInitialNotFound: Boolean,
    private val onMissing: (RpcAgentTab, Boolean) -> Unit,
) : AgentTabViewModel {
    private val started = MutableStateFlow(false)
    override val activated get() = started.value
    private val restoring = MutableStateFlow(closeOnInitialNotFound)
    internal val closeOnInitialNotFound get() = restoring.value
    internal val summary get() = store.summaries.value[agentId]
    private val owner = SupervisorJob(scope.coroutineContext[Job])
    private val localScope = CoroutineScope(scope.coroutineContext + owner)
    private val initiallyReady = MutableStateFlow(false)
    private val retrySignal = Channel<Unit>(Channel.CONFLATED)
    private var missingState: PersistedSessionLifecycleState? = null
    internal val wasMissing: Boolean get() = missingState != null
    private val mutableBinding = MutableStateFlow<RpcSessionBinding?>(null)
    private val mutableStatus = MutableStateFlow<SessionViewStatus>(SessionViewStatus.Loading)
    val binding: StateFlow<RpcSessionBinding?> = mutableBinding.asStateFlow()
    val status: StateFlow<SessionViewStatus> = mutableStatus.asStateFlow()
    private val mutableAgent = MutableStateFlow<AgentViewModel?>(null)
    override val agent: StateFlow<AgentViewModel?> = mutableAgent.asStateFlow()
    override val lifecycle: StateFlow<PersistedSessionLifecycleState> =
        status.projectState {
            if (it == SessionViewStatus.Missing) checkNotNull(missingState)
            else lifecycleStatus(it, summary?.role == AgentTabRole.Root, agentId, null)
        }

    private var coordinator: Job? = null
    internal fun markMissing(reason: Throwable = AgentNotFound(), notify: Boolean = true) {
        if (!owner.isActive || status.value == SessionViewStatus.Missing) return
        missingState = lifecycleStatus(SessionViewStatus.Missing, summary?.role == AgentTabRole.Root, agentId, reason)
        store.missing(this)
        mutableStatus.value = SessionViewStatus.Missing
        coordinator?.cancel()
        onMissing(this, notify)
    }

    init {
        store.openTab(this, AgentSummary(agentId))
        owner.invokeOnCompletion {
            var primary: Throwable? = null
            fun step(action: () -> Unit) {
                try {
                    action()
                } catch (error: Throwable) {
                    primary = combineFailure(primary, error)
                }
            }
            step { store.closeTab(this) }
            step { mutableBinding.value = null }
            step { mutableAgent.getAndUpdate { null }?.close() }
            step { mutableStatus.value = SessionViewStatus.Closed }
            primary?.let { throw it }
        }
    }

    override fun activate() {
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
            }
        }
    }

    internal val isInitiallyReady: Boolean get() = initiallyReady.value && owner.isActive

    override fun retry() {
        if (status.value is SessionViewStatus.Failed && owner.isActive) retrySignal.trySend(Unit)
    }

    internal suspend fun renameAgent(name: String): Unit =
        backend.renameAndConfirm(store, agentId, name)

    private suspend fun openBinding(scope: CoroutineScope, failed: CompletableDeferred<Throwable>): RpcSessionBinding {
        val read = store.beginRead()
        try {
            val next = backend.openBinding(agentId, scope, invalidate = { failed.complete(it) })
            currentCoroutineContext().ensureActive()
            val open = next.initialOpen.metadata
            check(open.selected.agentId == agentId)
            val accepted = read.commit(listOfNotNull(
                open.parent?.takeIf { it.agentId == open.selected.parentAgentId }?.summary(),
                open.selected.summary(open.selectedSessionLifecycle),
            ))
            if (agentId !in accepted) throw AgentNotFound()
            next.summaryName = store.summaries.projectState { (it[agentId] ?: AgentSummary(agentId)).displayTitle() }
            store.bind(this, next)
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                combine(
                    next.observedRunning,
                    next.publishedCore.map { snapshot ->
                        val core = checkNotNull(snapshot).core
                        val provider = core.settings.runner.providerConfig
                        AgentSummary(
                            agentId,
                            cwd = Known(core.settings.cwd),
                            runnerKind = provider.runnerKind(),
                            clientConfigId = Known((provider as? AgentProviderConfig.Acp)?.clientConfigId),
                            durablePosition = core.state.value.durablePosition,
                            updatedAt = Known(core.updatedAt),
                            hasPendingAsk = core.pendingAsk != null,
                        )
                    },
                ) { running, durable -> durable.copy(running = running) }
                    .collect { store.live(this@RpcAgentTab, next, it) }
            }
            return next
        } finally { read.close() }
    }

    private suspend fun coordinate(outage: RpcOutage) {
        val backoff = SessionRecoveryBackoff { Random.nextDouble(0.8, 1.2) }
        while (true) {
            currentCoroutineContext().ensureActive()
            if (reconnectNotifications.upgradeQuiesced.value) awaitCancellation()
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
                    store.summaries.projectState { it[agentId]?.environmentId.orEmpty() },
                    environments,
                    providerCatalog = providerCatalog,
                    acpClients = acpClients,
                )
                owner.ensureActive()
                mutableAgent.value = nextAgent
                currentCoroutineContext().ensureActive()
                if (!mutableStatus.compareAndSet(SessionViewStatus.Loading, SessionViewStatus.Ready)) return
                restoring.value = false
                backoff.reset()
                outage.recovered()
                initiallyReady.value = true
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
            if (reconnectNotifications.upgradeQuiesced.value) {
                outage.recovered()
                awaitCancellation()
            }
            if (reason.isRetryableRpcRead() && !reconnectNotifications.isStopped) {
                mutableStatus.value = SessionViewStatus.Loading
                outage.interrupted("Open Agent #${agentId.value}", reason)
                reconnectNotifications.waitForRetry(backoff.next())
                if (reconnectNotifications.upgradeQuiesced.value) {
                    outage.recovered()
                    awaitCancellation()
                }
                if (!reconnectNotifications.isStopped) continue
            }
            outage.recovered()
            when (reason) {
                is AgentNotFound, is SessionNotFound -> {
                    markMissing(reason)
                    awaitCancellation()
                }
                else -> {
                    if (reason.hasBusinessErrorCode(BusinessErrorCode.UNAUTHENTICATED)) reconnectNotifications.onAuthExpired(reason)
                    if (reason.hasBusinessErrorCode(BusinessErrorCode.UPGRADE_REQUIRED)) {
                        reportUnhandledError(reason)
                        if (reconnectNotifications.upgradeQuiesced.value) awaitCancellation()
                    }
                    mutableStatus.value = SessionViewStatus.Failed(reason)
                    if (isInitiallyReady && !reason.hasBusinessErrorCode(BusinessErrorCode.UPGRADE_REQUIRED)) {
                        reportUnhandledError(reason)
                    }
                    retrySignal.receive()
                    backoff.reset()
                }
            }
        }
    }

    internal fun isOpenBinding(target: RpcSessionBinding): Boolean = owner.isActive && binding.value === target

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun observeCompletionAnchor(childAgentId: AgentId): Flow<Boolean> =
        combine(
            binding,
            reconnectNotifications.authenticationExpired,
            reconnectNotifications.upgradeQuiesced,
        ) { captured, expired, quiesced ->
            captured?.takeIf { expired == null && !quiesced }
        }.distinctUntilChanged { old, new -> old === new }
            .flatMapLatest { captured ->
                if (captured == null) flowOf(null)
                else captured.head.map { CompletionAnchorTarget(captured, it.revertClock) }
            }.distinctUntilChanged()
            .transformLatest<CompletionAnchorTarget?, CompletionAnchorTarget?> { target ->
                emit(null)
                if (target != null) {
                    val found = target.binding.projection.observeSubagentCompletionAnchor(
                        childAgentId = childAgentId,
                        targetClock = target.revertClock,
                        recoveryEpoch = target.binding.recoveryEpoch,
                        isBound = { isOpenBinding(target.binding) && !reconnectNotifications.isStopped },
                    ).firstOrNull { it } ?: false
                    if (found) emit(target)
                }
            }.map { hit ->
                hit != null &&
                    isOpenBinding(hit.binding) &&
                    hit.binding.head.value.revertClock == hit.revertClock &&
                    !reconnectNotifications.isStopped
            }.distinctUntilChanged()

    override suspend fun locateChildEvent(
        source: AgentViewModel, childAgentId: AgentId, anchor: ChildKind, isCurrent: () -> Boolean,
    ) {
        val captured = (source as? RpcAgentViewModel)?.binding ?: return
        fun stillCurrent() = isCurrent() && isOpenBinding(captured) && agent.value === source
        if (!stillCurrent()) return
        currentCoroutineContext().ensureActive()
        source.history.requestScrollToChild(childAgentId, anchor, captured.head.value.revertClock.value, ::stillCurrent)
    }

    fun current(): RpcSessionBinding {
        owner.ensureActive()
        check(status.value == SessionViewStatus.Ready) { "Agent view is not ready: ${status.value}" }
        return requireNotNull(binding.value).also { it.ensureActive() }
    }

    override fun close() {
        var primary: Throwable? = null
        fun step(action: () -> Unit) {
            try {
                action()
            } catch (error: Throwable) {
                primary = combineFailure(primary, error)
            }
        }
        step { store.closeTab(this) }
        step { owner.cancel() }
        step { mutableStatus.value = SessionViewStatus.Closed }
        step { mutableBinding.value = null }
        step { mutableAgent.getAndUpdate { null }?.close() }
        primary?.let { throw it }
    }

    override suspend fun readCreatedAt(): Instant? = current().readCreatedAt()
    override suspend fun readUpdatedAt(): Instant? = current().readUpdatedAt()

    override suspend fun shutdown() {
        var primary: Throwable? = null
        try {
            close()
        } catch (error: Throwable) {
            primary = combineFailure(primary, error)
        }
        try {
            join()
        } catch (error: Throwable) {
            primary = combineFailure(primary, error)
        }
        primary?.let { throw it }
    }

    suspend fun join(): Unit = owner.join()
}

private class CompletionAnchorTarget(
    val binding: RpcSessionBinding,
    val revertClock: RevertClock,
) {
    override fun equals(other: Any?): Boolean =
        other is CompletionAnchorTarget && binding === other.binding && revertClock == other.revertClock

    override fun hashCode(): Int = 31 * binding.hashCode() + revertClock.hashCode()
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

private fun combineFailure(primary: Throwable?, error: Throwable): Throwable {
    if (primary == null) return error
    if (primary !== error) primary.addSuppressed(error)
    return primary
}
