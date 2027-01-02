package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.ChildKind
import io.github.stream29.kodex.agentstorage.contract.InitialWindow
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.app.session.contract.AgentTabRole
import io.github.stream29.kodex.app.sessioncatalog.contract.*
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.frontend.component.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.frontend.component.agent.contract.AgentViewModel
import io.github.stream29.kodex.frontend.component.agent.contract.defaultAgentProviderCatalogState
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.FrontendToastHost
import io.github.stream29.kodex.frontend.component.session.contract.AgentTabRegistry
import io.github.stream29.kodex.frontend.component.session.contract.AgentTabViewModel
import io.github.stream29.kodex.frontend.component.session.contract.PersistedSessionLifecycleState
import io.github.stream29.kodex.frontend.rpc.cache.ContextAxisCachePort
import io.github.stream29.kodex.frontend.rpc.cache.HistorySummaryCachePort
import io.github.stream29.kodex.frontend.rpc.projection.DefaultTabBatchMaxAttempts
import io.github.stream29.kodex.frontend.rpc.projection.StreamReconnectBackoffPolicy
import io.github.stream29.kodex.frontend.rpc.projection.TabBatchOutcome
import io.github.stream29.kodex.frontend.rpc.projection.TabBatchReply
import io.github.stream29.kodex.frontend.rpc.projection.WorkspaceProjectionState
import io.github.stream29.kodex.frontend.rpc.projection.WorkspaceTabBatchLoader
import io.github.stream29.kodex.frontend.rpc.projection.WorkspaceTabScope
import io.github.stream29.kodex.frontend.rpc.projection.WorkspaceTerminalStopReason
import io.github.stream29.kodex.frontend.rpc.projection.toLegacyAgentSummaries
import io.github.stream29.kodex.frontend.rpc.projection.toLegacyAgentSummary
import io.github.stream29.kodex.frontend.rpc.projection.toTabBatchReply
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.AgentSnapshotQuery
import io.github.stream29.kodex.rpc.models.AgentTurnError
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.SessionArchiveReceipt
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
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
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.random.Random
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
    suspend fun resumeAgentAt(agentId: AgentId, confirmedRevertClock: RevertClock?): Unit = resumeAgent(agentId)
    suspend fun renameAgent(agentId: AgentId, name: String)
    suspend fun readTabs(query: TabsQuery): TabsSnapshot
    suspend fun deleteSession(rootAgentId: AgentId): Boolean
    suspend fun openBinding(
        agentId: AgentId,
        scope: CoroutineScope,
        invalidate: (Throwable) -> Unit,
    ): RpcSessionBinding
}

private val defaultUnloadedAcpClients: StateFlow<List<AcpClientConfig>?> = MutableStateFlow<List<AcpClientConfig>?>(null).asStateFlow()

internal fun openHttpSessionViews(
    scope: CoroutineScope,
    global: GlobalBusiness,
    agent: AgentBusiness,
    liveErrors: SharedFlow<AgentTurnError>? = null,
    reportUnhandledError: (Throwable) -> Unit,
    environments: StateFlow<List<EnvironmentDescriptor>>,
    providerCatalogs: StateFlow<List<ProviderCatalogEntry>> = defaultAgentProviderCatalogState(),
    acpClients: StateFlow<List<AcpClientConfig>?> = defaultUnloadedAcpClients,
    reconnectNotifications: RpcReconnectNotifications = RpcReconnectNotifications(),
    toastHost: FrontendToastHost? = null,
    historyCache: HistorySummaryCachePort? = null,
    contextAxisCache: ContextAxisCachePort? = null,
    workspaceProjection: StateFlow<WorkspaceProjectionState>? = null,
    onTabBatchOutcome: ((TabBatchOutcome<TabLookup.Found>) -> Unit)? = null,
): RpcSessionViews = RpcSessionViews.createHttp(
    scope, global, agent, liveErrors, reportUnhandledError, environments, providerCatalogs, acpClients,
    reconnectNotifications, toastHost, historyCache, contextAxisCache, workspaceProjection, onTabBatchOutcome,
)

internal class RpcSessionViews private constructor(
    scope: CoroutineScope,
    private val backend: SessionViewsBackend,
    private val reportUnhandledError: (Throwable) -> Unit,
    private val reconnectNotifications: RpcReconnectNotifications,
    val environments: StateFlow<List<EnvironmentDescriptor>>,
    private val providerCatalogs: StateFlow<List<ProviderCatalogEntry>>,
    private val acpClients: StateFlow<List<AcpClientConfig>?>,
    private val toastHost: FrontendToastHost? = null,
    private val workspaceProjection: StateFlow<WorkspaceProjectionState>? = null,
    private val onTabBatchOutcome: ((TabBatchOutcome<TabLookup.Found>) -> Unit)? = null,
) : AgentTabRegistry, AutoCloseable {
    internal val draftBackend: SessionDraftBackend get() = backend

    internal fun reportDraftFailure(failure: Throwable) = reportUnhandledError(failure)

    internal suspend fun readyBoundSettingsForFirstSubmit(
        agentId: AgentId,
        expectedRevertClock: RevertClock,
    ): KodexAgentSettings? = mutex.withLock {
        val tab = views[agentId]?.takeIf { it.isOpen && it.status.value == SessionViewStatus.Ready } ?: return@withLock null
        val binding = tab.binding.value?.takeIf { tab.isOpenBinding(it) && it.isActive } ?: return@withLock null
        if (binding.coreSync.value != AgentCoreSyncState.Ready) return@withLock null
        val published = binding.publishedCore.value ?: return@withLock null
        val head = binding.head.value
        if (published.head != head || head.revertClock != expectedRevertClock) return@withLock null
        published.core.settings
    }

    internal companion object {
        fun createHttp(
            scope: CoroutineScope,
            global: GlobalBusiness,
            agent: AgentBusiness,
            liveErrors: SharedFlow<AgentTurnError>? = null,
            reportUnhandledError: (Throwable) -> Unit,
            environments: StateFlow<List<EnvironmentDescriptor>>,
            providerCatalogs: StateFlow<List<ProviderCatalogEntry>>,
            acpClients: StateFlow<List<AcpClientConfig>?>,
            reconnectNotifications: RpcReconnectNotifications,
            toastHost: FrontendToastHost? = null,
            historyCache: HistorySummaryCachePort? = null,
            contextAxisCache: ContextAxisCachePort? = null,
            workspaceProjection: StateFlow<WorkspaceProjectionState>? = null,
            onTabBatchOutcome: ((TabBatchOutcome<TabLookup.Found>) -> Unit)? = null,
        ): RpcSessionViews = RpcSessionViews(
            scope = scope,
            backend = object : SessionViewsBackend {
                override suspend fun archiveSession(rootAgentId: AgentId) = global.archiveSession(rootAgentId)
                override suspend fun unarchiveSession(rootAgentId: AgentId) = global.unarchiveSession(rootAgentId)
                override suspend fun resumeAgent(agentId: AgentId) {
                    resumeAgentAt(agentId, confirmedRevertClock = null)
                }
                @OptIn(kotlin.uuid.ExperimentalUuidApi::class)
                override suspend fun resumeAgentAt(agentId: AgentId, confirmedRevertClock: RevertClock?) {
                    // Use unified D/L -> open tab -> unary A67 snapshot (§4.4).
                    val revertClock = confirmedRevertClock
                        ?: workspaceProjection?.value?.agents?.get(agentId)?.durable?.head?.revertClock
                        ?: workspaceProjection?.value?.nonPersonalTargets?.get(agentId)?.projection?.durable?.head?.revertClock
                        ?: agent.snapshot(agentId, AgentSnapshotQuery.Open(InitialWindow.Latest(1))).head.revertClock
                    agent.resume(
                        agentId,
                        TurnControlRequests.AtRevertClock(kotlin.uuid.Uuid.random().toString(), revertClock),
                    )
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
                    liveErrors = liveErrors,
                    scope = scope,
                    agentId = agentId,
                    invalidate = invalidate,
                    reconnectNotifications = reconnectNotifications,
                    historyCache = historyCache,
                    contextAxisCache = contextAxisCache,
                    workspaceProjection = workspaceProjection,
                )
            },
            reportUnhandledError = reportUnhandledError,
            reconnectNotifications = reconnectNotifications,
            environments = environments,
            providerCatalogs = providerCatalogs,
            acpClients = acpClients,
            toastHost = toastHost,
            workspaceProjection = workspaceProjection,
            onTabBatchOutcome = onTabBatchOutcome,
        )

        internal fun createForTest(
            scope: CoroutineScope,
            backend: SessionViewsBackend,
            reportUnhandledError: (Throwable) -> Unit = {},
            reconnectNotifications: RpcReconnectNotifications = RpcReconnectNotifications(),
            environments: StateFlow<List<EnvironmentDescriptor>> = MutableStateFlow(emptyList()),
            providerCatalogs: StateFlow<List<ProviderCatalogEntry>> = defaultAgentProviderCatalogState(),
            acpClients: StateFlow<List<AcpClientConfig>?> = defaultUnloadedAcpClients,
            toastHost: FrontendToastHost? = null,
            workspaceProjection: StateFlow<WorkspaceProjectionState>? = null,
            onTabBatchOutcome: ((TabBatchOutcome<TabLookup.Found>) -> Unit)? = null,
        ): RpcSessionViews = RpcSessionViews(
            scope = scope,
            backend = backend,
            reportUnhandledError = reportUnhandledError,
            reconnectNotifications = reconnectNotifications,
            environments = environments,
            providerCatalogs = providerCatalogs,
            acpClients = acpClients,
            toastHost = toastHost,
            workspaceProjection = workspaceProjection,
            onTabBatchOutcome = onTabBatchOutcome,
        )
    }

    private val owner = SupervisorJob(scope.coroutineContext[Job])
    private val localScope = CoroutineScope(scope.coroutineContext + owner)
    private val mutex = Mutex()
    private val views = mutableMapOf<AgentId, RpcAgentTab>()
    private val closedState = MutableStateFlow(false)
    private var closed: Boolean
        get() = closedState.value
        set(value) { closedState.value = value }

    /**
     * Lightweight read-only fallback map populated solely from open-tab G121 hydration and
     * `AgentSnapshotResult.Open` metadata for cold or non-personal tabs not yet materialized in
     * [workspaceProjection]. Authoritative [workspaceProjection] entries always supersede it and
     * closed/deleted tabs are pruned immediately.
     */
    private val mutableTabFallbackSummaries = MutableStateFlow<Map<AgentId, AgentSummary>>(emptyMap())

    internal val projectedSummaries: StateFlow<Map<AgentId, AgentSummary>> =
        if (workspaceProjection != null) {
            combine(mutableTabFallbackSummaries, workspaceProjection, ::mergeTabFallbackWithWorkspace)
                .distinctUntilChanged()
                .stateIn(
                    scope = localScope,
                    started = SharingStarted.Eagerly,
                    initialValue = mergeTabFallbackWithWorkspace(
                        mutableTabFallbackSummaries.value,
                        workspaceProjection.value,
                    ),
                )
        } else {
            mutableTabFallbackSummaries.asStateFlow()
        }

    private val missingRestores = Channel<List<AgentTabViewModel>>(Channel.UNLIMITED)
    override val initialNotFoundBatches = missingRestores.receiveAsFlow()
    private val hydrationSignals = Channel<Unit>(Channel.CONFLATED)
    private var explicitActiveTabTracking = false
    private val activeTabAgentId = MutableStateFlow<AgentId?>(null)

    internal fun summaryOf(agentId: AgentId): AgentSummary? =
        workspaceProjection?.value?.summaryFor(agentId) ?: mutableTabFallbackSummaries.value[agentId]

    internal fun recordOpenTabSummaries(entries: List<AgentSummary>) {
        if (closed || entries.isEmpty()) return
        mutableTabFallbackSummaries.update { current ->
            val updated = LinkedHashMap<AgentId, AgentSummary>(current.size + entries.size)
            updated.putAll(current)
            for (entry in entries) {
                updated[entry.agentId] = entry
            }
            updated
        }
    }

    /**
     * Tracks foreground tab intent so background personal tabs release idle A52 streams once all
     * pending command barriers settle (§4.4, §6.3).
     */
    internal suspend fun setActiveTab(agentId: AgentId?) {
        mutex.withLock {
            explicitActiveTabTracking = true
            activeTabAgentId.value = agentId
            for ((id, tab) in views) {
                tab.setForeground(id == agentId)
            }
        }
    }

    init {
        localScope.launch {
            hydrationSignals.receiveAsFlow().collect {
                if (closed || reconnectNotifications.isStopped) return@collect
                try {
                    hydratePendingTabs()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (!reconnectNotifications.isStopped) {
                        reportUnhandledError(failure)
                    }
                }
            }
        }
    }

    internal suspend fun admitReady(
        tab: RpcAgentTab,
        binding: RpcSessionBinding,
        agent: AgentViewModel,
        bindingJob: Job,
        failed: CompletableDeferred<Throwable>,
    ): Boolean = mutex.withLock {
        currentCoroutineContext().ensureActive()
        if (views[tab.agentId] !== tab || !tab.isOpen || !tab.isOpenBinding(binding)) return@withLock false
        bindingJob.ensureActive()
        val admitted = !failed.isCompleted && tab.readyLocked(agent)
        if (admitted) tab.hydrated = true
        admitted
    }

    internal suspend fun bindingMissing(tab: RpcAgentTab, reason: Throwable) = mutex.withLock {
        currentCoroutineContext().ensureActive()
        markMissingLocked(tab, reason)
    }

    private fun markMissingLocked(
        tab: RpcAgentTab,
        reason: Throwable = AgentNotFound(),
        onInitialNotFound: (RpcAgentTab) -> Unit = { missingRestores.trySend(listOf(it)) },
    ) {
        if (views[tab.agentId] !== tab || !tab.markMissingLocked(reason)) return
        tab.hydrated = true
        if (tab.closeOnInitialNotFound) onInitialNotFound(tab)
        pruneTabFallbacksLocked()
    }

    private fun pruneTabFallbacksLocked() {
        val current = mutableTabFallbackSummaries.value
        if (current.isEmpty()) return
        val retainedIds = LinkedHashSet<AgentId>(views.size * 2)
        val ws = workspaceProjection?.value
        for ((id, tab) in views) {
            if (!tab.isOpen) continue
            retainedIds.add(id)
            (ws?.summaryFor(id) ?: current[id])?.parentAgentId?.value?.let(retainedIds::add)
        }
        if (retainedIds.size < current.size || current.keys.any { it !in retainedIds }) {
            mutableTabFallbackSummaries.update { map -> map.filterKeys { it in retainedIds } }
        }
    }

    private data class TabBatchItem(
        val entry: TabLookup.Found,
        val parent: TabLookup.Found?,
    )

    // Controlled parallel G121 batch hydration via WorkspaceTabBatchLoader (§5.6, §6.3):
    // - Up to 100 distinct personal IDs per batch, up to 4 concurrent batches.
    // - Independent per-batch commit & retry without blocking G168 or sibling batches.
    // - Batch-local Missing marks only absent targets and NEVER triggers a global deletion barrier.
    private suspend fun hydratePendingTabs() {
        val targets = mutex.withLock {
            currentCoroutineContext().ensureActive()
            if (reconnectNotifications.isStopped || closed) return
            val ws = workspaceProjection?.value
            val pending = LinkedHashMap<AgentId, RpcAgentTab>()
            for ((id, tab) in views) {
                if (!tab.isOpen || tab.activated || tab.hydrated) continue
                if (ws?.summaryFor(id) != null) {
                    tab.hydrated = true
                } else {
                    pending[id] = tab
                }
            }
            pending
        }
        if (targets.isEmpty()) return

        val loader = WorkspaceTabBatchLoader<TabBatchItem>(
            fetchBatch = { batchIds ->
                val snapshot = backend.readTabs(TabsQuery(batchIds))
                currentCoroutineContext().ensureActive()
                val validated = snapshot.toTabBatchReply(batchIds)
                val parentsById = snapshot.parents.associateBy { it.agentId }
                TabBatchReply(
                    found = validated.found.mapValues { (_, entry) ->
                        TabBatchItem(
                            entry = entry,
                            parent = entry.parentAgentId?.let(parentsById::get),
                        )
                    },
                    missingAgentIds = validated.missingAgentIds,
                    cut = validated.cut,
                )
            },
            maxBatchSize = ProjectionCoverageBudgets.MAX_TABS_BATCH_SIZE,
            maxConcurrency = ProjectionCoverageBudgets.DEFAULT_TABS_CONCURRENCY,
            maxAttemptsPerBatch = DefaultTabBatchMaxAttempts,
            backoffPolicy = StreamReconnectBackoffPolicy(),
            shouldStop = { reconnectNotifications.isStopped || closedState.value },
            stopSignals = flow {
                reconnectNotifications.awaitStop()
                emit(Unit)
            },
            onlineWakeups = reconnectNotifications.onlineWakeups,
            onBatchCompleted = { outcome ->
                when (outcome) {
                    is TabBatchOutcome.Succeeded -> {
                        // G121 Missing is strictly tab-local and must never trigger a global deletion barrier (§6.3).
                        check(!outcome.triggersGlobalDeletionBarrier)
                        onTabBatchOutcome?.invoke(
                            TabBatchOutcome.Succeeded(
                                batchIndex = outcome.batchIndex,
                                requestedIds = outcome.requestedIds,
                                found = outcome.found.mapValues { it.value.entry },
                                missingAgentIds = outcome.missingAgentIds,
                                cut = outcome.cut,
                                attempts = outcome.attempts,
                            ),
                        )
                        mutex.withLock {
                            currentCoroutineContext().ensureActive()
                            val validTabs = outcome.requestedIds.mapNotNull { id ->
                                val tab = targets[id] ?: return@mapNotNull null
                                tab.takeIf { views[id] === tab && tab.isOpen && !tab.activated }
                            }
                            if (validTabs.isEmpty()) return@withLock
                            val foundItems = validTabs.mapNotNull { outcome.found[it.agentId] }
                            val neededParents = foundItems.mapNotNullTo(mutableSetOf()) { it.entry.parentAgentId }
                            val parents = foundItems
                                .mapNotNull { it.parent }
                                .distinctBy { it.agentId }
                                .filter { it.agentId in neededParents && it.agentId !in targets }
                            recordOpenTabSummaries((parents + foundItems.map { it.entry }).map { it.summary() })
                            val missing = mutableListOf<AgentTabViewModel>()
                            try {
                                for (tab in validTabs) {
                                    tab.hydrated = true
                                    if (tab.agentId in outcome.missingAgentIds || tab.agentId !in outcome.found) {
                                        markMissingLocked(tab) { missing.add(it) }
                                    }
                                }
                            } finally {
                                if (missing.isNotEmpty()) missingRestores.trySend(missing)
                                pruneTabFallbacksLocked()
                            }
                        }
                    }
                    is TabBatchOutcome.Failed -> {
                        onTabBatchOutcome?.invoke(outcome)
                        when (outcome.terminalReason) {
                            WorkspaceTerminalStopReason.Unauthenticated -> {
                                reconnectNotifications.onAuthExpired(outcome.failure)
                            }
                            WorkspaceTerminalStopReason.UpgradeRequired,
                            WorkspaceTerminalStopReason.Closed,
                            -> Unit
                            WorkspaceTerminalStopReason.Forbidden,
                            WorkspaceTerminalStopReason.TargetUnavailable,
                            WorkspaceTerminalStopReason.ProtocolRejected,
                            null,
                            -> {
                                mutex.withLock {
                                    for (id in outcome.requestedIds) {
                                        val tab = targets[id] ?: continue
                                        if (views[id] === tab && tab.isOpen) {
                                            tab.hydrated = true
                                        }
                                    }
                                }
                                if (!reconnectNotifications.isStopped) {
                                    reportUnhandledError(outcome.failure)
                                }
                            }
                        }
                    }
                }
            },
        )

        val report = loader.loadBatches(targets.keys.toList())
        val terminal = report.terminalStop
        if (terminal != null && terminal.reason == WorkspaceTerminalStopReason.UpgradeRequired) {
            reportUnhandledError(
                terminal.cause ?: IllegalStateException(terminal.detail ?: "Upgrade required during G121 readTabs."),
            )
        }
    }

    private suspend fun <T> admitTabs(action: (MutableList<RpcAgentTab>) -> T): T = mutex.withLock {
        check(!closed)
        owner.ensureActive()
        val created = mutableListOf<RpcAgentTab>()
        try {
            action(created)
        } catch (failure: Throwable) {
            try {
                releaseAllLocked(created)
            } catch (cleanup: Throwable) {
                combineFailure(failure, cleanup)
            }
            throw failure
        }
    }

    private fun acquireLocked(
        agentId: AgentId, restored: Boolean, created: MutableList<RpcAgentTab>,
    ): RpcAgentTab = views.getOrPut(agentId) {
        val initialForeground = !explicitActiveTabTracking || activeTabAgentId.value == agentId
        RpcAgentTab(
            agentId = agentId,
            backend = backend,
            scope = localScope,
            environments = environments,
            providerCatalog = providerCatalogs,
            acpClients = acpClients,
            reportUnhandledError = reportUnhandledError,
            reconnectNotifications = reconnectNotifications,
            registry = this,
            restored = restored,
            toastHost = toastHost,
            initialForeground = initialForeground,
        ).also { created += it }
    }

    override suspend fun acquire(
        agentId: AgentId, activate: Boolean,
    ): RpcAgentTab = admitTabs { created ->
        val tab = acquireLocked(agentId, restored = !activate, created = created)
        if (activate) {
            tab.retry()
            tab.activate()
        } else if (!tab.activated && !tab.hydrated && tab.isOpen) {
            if (workspaceProjection?.value?.summaryFor(agentId) != null) {
                tab.hydrated = true
            } else {
                hydrationSignals.trySend(Unit)
            }
        }
        tab
    }

    override suspend fun acquireRestored(agentIds: List<AgentId>): List<AgentTabViewModel> {
        if (agentIds.isEmpty()) return emptyList()
        val caller = currentCoroutineContext()
        return admitTabs { created ->
            caller.ensureActive()
            val tabs = agentIds.distinct().map { acquireLocked(it, restored = true, created = created) }
            caller.ensureActive()
            val ws = workspaceProjection?.value
            var needsHydration = false
            for (tab in tabs) {
                if (tab.activated || tab.hydrated || !tab.isOpen) continue
                if (ws?.summaryFor(tab.agentId) != null) {
                    tab.hydrated = true
                } else {
                    needsHydration = true
                }
            }
            if (needsHydration) hydrationSignals.trySend(Unit)
            tabs
        }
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
                pruneTabFallbacksLocked()
            } catch (error: Throwable) {
                primary = combineFailure(primary, error)
            }
            primary?.let { throw it }
        }
    }

    override suspend fun releaseAll(targets: List<AgentTabViewModel>) {
        if (targets.isEmpty()) return
        mutex.withLock { releaseAllLocked(targets) }
    }

    private fun releaseAllLocked(targets: List<AgentTabViewModel>) {
        val removed = mutableListOf<RpcAgentTab>()
        for (target in targets) {
            val current = views[target.agentId] ?: continue
            if (current !== target) continue
            views.remove(target.agentId)
            removed += current
        }
        if (removed.isEmpty()) return
        var primary: Throwable? = null
        for (tab in removed) {
            try {
                tab.close()
            } catch (error: Throwable) {
                primary = combineFailure(primary, error)
            }
        }
        try {
            pruneTabFallbacksLocked()
        } catch (error: Throwable) {
            primary = combineFailure(primary, error)
        }
        primary?.let { throw it }
    }

    override suspend fun renameAgent(agentId: AgentId, name: String) {
        val trimmed = name.trim()
        require(trimmed.isNotEmpty()) { "Agent name must not be blank." }
        backend.renameAgent(agentId, trimmed)
    }

    override suspend fun archiveSession(rootAgentId: AgentId) =
        confirmLifecycle(rootAgentId, backend::archiveSession)

    override suspend fun unarchiveSession(rootAgentId: AgentId) =
        confirmLifecycle(rootAgentId, backend::unarchiveSession)

    private suspend fun confirmLifecycle(rootAgentId: AgentId, command: suspend (AgentId) -> SessionArchiveReceipt) {
        val receipt = command(rootAgentId)
        currentCoroutineContext().ensureActive()
        check(receipt.rootAgentId == rootAgentId) { "Archive receipt for a different session" }
    }

    override suspend fun resumeAgent(agentId: AgentId) {
        val knownRevertClock = workspaceProjection?.value?.agents?.get(agentId)?.durable?.head?.revertClock
            ?: workspaceProjection?.value?.nonPersonalTargets?.get(agentId)?.projection?.durable?.head?.revertClock
            ?: mutex.withLock {
                val tab = views[agentId]?.takeIf { it.isOpen && it.status.value == SessionViewStatus.Ready }
                val binding = tab?.binding?.value?.takeIf { tab.isOpenBinding(it) && it.isActive }
                binding?.publishedCore?.value?.head?.revertClock ?: binding?.head?.value?.revertClock
            }
        backend.resumeAgentAt(agentId, knownRevertClock)
    }

    override suspend fun delete(rootAgentId: AgentId): Boolean =
        backend.deleteSession(rootAgentId).also { deleted ->
            if (deleted) withContext(NonCancellable) {
                mutex.withLock {
                    val affected = views.values.filter { tab ->
                        tab.agentId == rootAgentId || summaryOf(tab.agentId)?.rootAgentId == rootAgentId
                    }
                    affected.forEach { markMissingLocked(it) }
                    mutableTabFallbackSummaries.update { map ->
                        map.filterValues { it.agentId != rootAgentId && it.rootAgentId != rootAgentId }
                    }
                    pruneTabFallbacksLocked()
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
            for (tab in current) {
                try {
                    tab.close()
                } catch (error: Throwable) {
                    primary = combineFailure(primary, error)
                }
            }
            mutableTabFallbackSummaries.value = emptyMap()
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

    override fun close() {
        hydrationSignals.close()
        missingRestores.close()
        owner.cancel()
    }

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
    private val registry: RpcSessionViews,
    private val restored: Boolean,
    private val toastHost: FrontendToastHost? = null,
    initialForeground: Boolean = true,
    internal val tabScope: WorkspaceTabScope = WorkspaceTabScope.Personal,
) : AgentTabViewModel {
    private val mutableForeground = MutableStateFlow(initialForeground)
    internal val foreground: StateFlow<Boolean> = mutableForeground.asStateFlow()
    internal var hydrated: Boolean = false
    private val started = MutableStateFlow(false)
    override val activated get() = started.value
    internal val closeOnInitialNotFound get() = restored && !initiallyReady.value
    internal val summary: AgentSummary? get() = registry.summaryOf(agentId)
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

    private val coordinator = MutableStateFlow<Job?>(null)
    internal val isOpen: Boolean get() = owner.isActive && status.value.let {
        it != SessionViewStatus.Missing && it != SessionViewStatus.Closed
    }

    private fun transitionWhileOpen(next: SessionViewStatus): Boolean {
        while (owner.isActive) {
            val previous = mutableStatus.value
            if (previous == SessionViewStatus.Missing || previous == SessionViewStatus.Closed) return false
            if (mutableStatus.compareAndSet(previous, next)) return true
        }
        return false
    }

    internal fun readyLocked(agent: AgentViewModel): Boolean {
        if (!owner.isActive || mutableStatus.value != SessionViewStatus.Loading) return false
        mutableAgent.value = agent
        if (!mutableStatus.compareAndSet(SessionViewStatus.Loading, SessionViewStatus.Ready)) {
            if (mutableAgent.compareAndSet(agent, null)) agent.close()
            return false
        }
        initiallyReady.value = true
        return true
    }

    internal fun markMissingLocked(reason: Throwable): Boolean {
        if (!isOpen) return false
        missingState = lifecycleStatus(SessionViewStatus.Missing, summary?.role == AgentTabRole.Root, agentId, reason)
        if (!transitionWhileOpen(SessionViewStatus.Missing)) {
            missingState = null
            return false
        }
        coordinator.value?.cancel()
        return true
    }

    init {
        owner.invokeOnCompletion {
            var primary: Throwable? = null
            fun step(action: () -> Unit) {
                try {
                    action()
                } catch (error: Throwable) {
                    primary = combineFailure(primary, error)
                }
            }
            step { mutableBinding.value = null }
            step { mutableAgent.getAndUpdate { null }?.close() }
            step { mutableStatus.value = SessionViewStatus.Closed }
            primary?.let { throw it }
        }
    }

    override fun activate() {
        if (!isOpen || !started.compareAndSet(false, true)) return
        val job = localScope.launch(start = CoroutineStart.LAZY) {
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
        coordinator.value = job
        if (isOpen) job.start() else job.cancel()
    }

    internal fun setForeground(isForeground: Boolean) {
        mutableForeground.value = isForeground
        binding.value?.setForeground(isForeground)
    }

    internal val isInitiallyReady: Boolean get() = initiallyReady.value && owner.isActive

    override fun retry() {
        if (status.value is SessionViewStatus.Failed && owner.isActive) retrySignal.trySend(Unit)
    }

    internal suspend fun renameAgent(name: String): Unit =
        registry.renameAgent(agentId, name)

    private suspend fun openBinding(scope: CoroutineScope, failed: CompletableDeferred<Throwable>): RpcSessionBinding {
        val next = backend.openBinding(agentId, scope, invalidate = { failed.complete(it) })
        currentCoroutineContext().ensureActive()
        next.setForeground(mutableForeground.value)
        val open = next.initialOpen.metadata
        check(open.selected.agentId == agentId)
        registry.recordOpenTabSummaries(
            listOfNotNull(
                open.parent?.takeIf { it.agentId == open.selected.parentAgentId }?.summary(),
                open.selected.summary(open.selectedSessionLifecycle),
            ),
        )
        next.summaryName = registry.projectedSummaries.projectState { it[agentId].displayTitleOrFallback(agentId) }
        return next
    }

    private suspend fun coordinate(outage: RpcOutage) {
        val backoff = SessionRecoveryBackoff { Random.nextDouble(0.8, 1.2) }
        while (true) {
            currentCoroutineContext().ensureActive()
            if (reconnectNotifications.upgradeQuiesced.value) awaitCancellation()
            if (!transitionWhileOpen(SessionViewStatus.Loading)) return
            val failed = CompletableDeferred<Throwable>()
            val bindingJob = Job(owner)
            val handler = CoroutineExceptionHandler { _, error -> failed.complete(error) }
            val bindingScope = CoroutineScope(localScope.coroutineContext + bindingJob + handler)
            bindingJob.invokeOnCompletion { cause -> if (cause != null) failed.complete(cause) }
            var failure: Throwable? = null
            var unadmittedAgent: AgentViewModel? = null
            try {
                val next = openBinding(bindingScope, failed)
                owner.ensureActive()
                bindingJob.ensureActive()
                if (failed.isCompleted) throw failed.await()
                mutableBinding.value = next
                next.setForeground(mutableForeground.value)
                val nextAgent = createRpcAgentViewModel(
                    next,
                    bindingScope,
                    reportUnhandledError,
                    registry.projectedSummaries.projectState { it[agentId]?.environmentId.orEmpty() },
                    environments,
                    providerCatalog = providerCatalog,
                    acpClients = acpClients,
                    toastHost = toastHost,
                )
                unadmittedAgent = nextAgent
                owner.ensureActive()
                if (registry.admitReady(this, next, nextAgent, bindingJob, failed)) {
                    unadmittedAgent = null
                    backoff.reset()
                    outage.recovered()
                } else {
                    unadmittedAgent = null
                    nextAgent.close()
                    if (!failed.isCompleted) return
                }
                failure = failed.await()
            } catch (error: Throwable) {
                currentCoroutineContext().ensureActive()
                failure = if (failed.isCompleted) failed.await() else error
            } finally {
                withContext(NonCancellable) {
                    mutableBinding.value = null
                    unadmittedAgent?.close()
                    unadmittedAgent = null
                    mutableAgent.getAndUpdate { null }?.close()
                    bindingJob.cancelAndJoin()
                }
            }
            currentCoroutineContext().ensureActive()
            if (!isOpen) return
            val reason = requireNotNull(failure).remoteReason()
            if (reconnectNotifications.upgradeQuiesced.value) {
                outage.recovered()
                awaitCancellation()
            }
            if (reason.isRetryableRpcRead() && !reconnectNotifications.isStopped) {
                if (!transitionWhileOpen(SessionViewStatus.Loading)) return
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
                    registry.bindingMissing(this, reason)
                    return
                }
                else -> {
                    if (reason.hasBusinessErrorCode(BusinessErrorCode.UNAUTHENTICATED)) reconnectNotifications.onAuthExpired(reason)
                    if (reason.hasBusinessErrorCode(BusinessErrorCode.UPGRADE_REQUIRED)) {
                        reportUnhandledError(reason)
                        if (reconnectNotifications.upgradeQuiesced.value) awaitCancellation()
                    }
                    if (!transitionWhileOpen(SessionViewStatus.Failed(reason))) return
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

private fun WorkspaceProjectionState.summaryFor(agentId: AgentId): AgentSummary? =
    agents[agentId]?.toLegacyAgentSummary(environments)
        ?: nonPersonalTargets[agentId]?.projection?.toLegacyAgentSummary(environments)

private fun mergeTabFallbackWithWorkspace(
    fallbacks: Map<AgentId, AgentSummary>,
    state: WorkspaceProjectionState,
): Map<AgentId, AgentSummary> {
    val projected = state.toLegacyAgentSummaries()
    if (fallbacks.isEmpty()) return projected
    if (projected.isEmpty()) return fallbacks
    val merged = LinkedHashMap<AgentId, AgentSummary>(fallbacks.size + projected.size)
    merged.putAll(fallbacks)
    // Authoritative normalized workspace store entries always supersede tab-local fallbacks.
    merged.putAll(projected)
    return merged
}
