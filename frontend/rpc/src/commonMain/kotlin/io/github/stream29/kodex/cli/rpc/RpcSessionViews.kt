package io.github.stream29.kodex.cli.rpc


import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.ChildKind
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.frontend.component.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.frontend.component.agent.contract.AgentViewModel
import io.github.stream29.kodex.frontend.component.agent.contract.defaultAgentProviderCatalogState
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.FrontendToastHost
import io.github.stream29.kodex.frontend.component.sessioncatalog.viewmodel.contract.TrailingRefreshScheduler
import io.github.stream29.kodex.frontend.component.sessioncatalog.viewmodel.contract.createTrailingRefreshScheduler
import io.github.stream29.kodex.app.sessioncatalog.contract.*
import io.github.stream29.kodex.rpc.models.SessionArchiveReceipt
import kotlinx.coroutines.flow.combine
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.frontend.component.session.contract.AgentTabViewModel
import io.github.stream29.kodex.frontend.component.session.contract.PersistedSessionLifecycleState
import io.github.stream29.kodex.frontend.component.session.contract.AgentTabRegistry
import io.github.stream29.kodex.app.session.contract.AgentTabRole
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.frontend.rpc.cache.ContextAxisCachePort
import io.github.stream29.kodex.frontend.rpc.cache.HistorySummaryCachePort
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.AgentSnapshotResult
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
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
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
    catalogChanges: SharedFlow<Long>? = null,
    tabInvalidations: Flow<Pair<CatalogInvalidation, Long?>>? = null,
    tabReadiness: (() -> Pair<Long, Boolean>)? = null,
    toastHost: FrontendToastHost? = null,
    historyCache: HistorySummaryCachePort? = null,
    contextAxisCache: ContextAxisCachePort? = null,
): RpcSessionViews = RpcSessionViews.createHttp(
    scope, global, agent, liveErrors, reportUnhandledError, environments, providerCatalogs, acpClients,
    reconnectNotifications, catalogChanges, tabInvalidations, tabReadiness, toastHost, historyCache,
    contextAxisCache,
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
    private val tabInvalidations: Flow<Pair<CatalogInvalidation, Long?>>? = null,
    private val tabReadiness: (() -> Pair<Long, Boolean>)? = null,
    private val toastHost: FrontendToastHost? = null,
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
            catalogChanges: SharedFlow<Long>?,
            tabInvalidations: Flow<Pair<CatalogInvalidation, Long?>>? = null,
            tabReadiness: (() -> Pair<Long, Boolean>)? = null,
            toastHost: FrontendToastHost? = null,
            historyCache: HistorySummaryCachePort? = null,
            contextAxisCache: ContextAxisCachePort? = null,
        ): RpcSessionViews = RpcSessionViews(
            scope = scope,
            backend = object : SessionViewsBackend {
                override suspend fun archiveSession(rootAgentId: AgentId) = global.archiveSession(rootAgentId)
                override suspend fun unarchiveSession(rootAgentId: AgentId) = global.unarchiveSession(rootAgentId)
                @OptIn(kotlin.uuid.ExperimentalUuidApi::class)
                override suspend fun resumeAgent(agentId: AgentId) {
                    val head = agent.observeHead(agentId).first()
                    agent.resume(agentId, TurnControlRequests.AtRevertClock(kotlin.uuid.Uuid.random().toString(), head.revertClock))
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
                )
            },
            reportUnhandledError = reportUnhandledError,
            reconnectNotifications = reconnectNotifications,
            environments = environments,
            providerCatalogs = providerCatalogs,
            acpClients = acpClients,
            catalogSource = {
                catalogChanges ?: if (tabInvalidations != null) kotlinx.coroutines.flow.MutableSharedFlow<Long>()
                else sharedCatalogChanges(it, global, reconnectNotifications)
            },
            tabInvalidations = tabInvalidations,
            tabReadiness = tabReadiness,
            toastHost = toastHost,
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
            toastHost: FrontendToastHost? = null,
        ): RpcSessionViews = RpcSessionViews(
            scope = scope,
            backend = backend,
            reportUnhandledError = reportUnhandledError,
            reconnectNotifications = reconnectNotifications,
            environments = environments,
            providerCatalogs = providerCatalogs,
            acpClients = acpClients,
            catalogSource = { catalogChanges },
            toastHost = toastHost,
        )
    }
    private val owner = SupervisorJob(scope.coroutineContext[Job])
    private val localScope = CoroutineScope(scope.coroutineContext + owner)
    private val catalogChanges = catalogSource(localScope)
    private val mutex = Mutex()
    private val views = mutableMapOf<AgentId, RpcAgentTab>()
    private var closed = false
    @OptIn(DelicateCoroutinesApi::class)
    internal val summaries = createAgentSummaryStore { failure ->
        localScope.launch(Dispatchers.Default, start = CoroutineStart.ATOMIC) {
            try {
                KotlinLogging.logger {}.error(failure) { "Agent summary observer failed" }
            } catch (loggingFailure: Throwable) {
                combineFailure(failure, loggingFailure)
            }
        }
    }
    private val missingRestores = Channel<List<AgentTabViewModel>>(Channel.UNLIMITED)
    override val initialNotFoundBatches = missingRestores.receiveAsFlow()
    private val hasOpenTabs = MutableStateFlow(false)
    private var lastRevision: Long? = null
    private var scopedConnectionGen: Long = 0L
    private var scopedReady: Boolean = false
    private var activeScheduler: TrailingRefreshScheduler? = null
    private var forceAll = false

    init {
        localScope.launch {
            hasOpenTabs.collectLatest { active ->
                if (!active) return@collectLatest
                coroutineScope {
                    // Only this scheduler's serial callbacks share targets. Null means unconditional.
                    var followUp = emptyMap<RpcAgentTab, RpcAgentTab?>()
                    lateinit var scheduler: TrailingRefreshScheduler
                    scheduler = createTrailingRefreshScheduler(
                        scope = this,
                        window = 300.milliseconds,
                        initialActive = true,
                        initialDirty = false,
                    ) { followUp = refreshTabs(scheduler, followUp) }
                    try {
                        val scoped = tabInvalidations
                        mutex.withLock {
                            activeScheduler = scheduler
                            if (scoped != null) {
                                val (gen, ready) = tabReadiness?.invoke() ?: (0L to false)
                                scopedConnectionGen = maxOf(scopedConnectionGen, gen)
                                scopedReady = ready
                            }
                            forceAll = !reconnectNotifications.isStopped && views.values.any { !it.activated && it.isOpen }
                            val revision = if (scoped == null) latestRevisionLocked() else null
                            if (forceAll) scheduler.requestImmediateRefresh()
                            else if (scoped == null) requestPendingLocked(revision)
                            else if (views.values.any { tabNeedsScopedRefreshLocked(it) }) scheduler.requestRefresh()
                        }
                        if (scoped != null) {
                            scoped.collect { (event, readyGen) ->
                                mutex.withLock { handleScopedTabEventLocked(event, readyGen) }
                            }
                        } else {
                            catalogChanges.collect { received ->
                                mutex.withLock { requestPendingLocked(latestRevisionLocked(received)) }
                            }
                        }
                    } finally {
                        withContext(NonCancellable) {
                            mutex.withLock {
                                if (activeScheduler === scheduler) {
                                    activeScheduler = null
                                    forceAll = false
                                }
                            }
                            scheduler.close()
                        }
                    }
                }
            }
        }
    }

    private fun tabNeedsScopedRefreshLocked(tab: RpcAgentTab): Boolean =
        refreshableLocked(tab) && (tab.dirtySeq > tab.coveredSeq || (scopedReady && tab.readBeforeReady))

    private fun handleScopedTabEventLocked(event: CatalogInvalidation, readyGen: Long?) {
        if (reconnectNotifications.isStopped) return
        val table = summaries.summaries.value
        var hitAny = false
        when (event) {
            CatalogInvalidation.Ready -> {
                val gen = readyGen ?: return
                val wasReady = scopedReady
                val prevGen = scopedConnectionGen
                scopedConnectionGen = maxOf(scopedConnectionGen, gen)
                scopedReady = true
                val reconnected = wasReady && gen > prevGen || prevGen >= 1L && gen > prevGen
                for (tab in views.values) {
                    if (!refreshableLocked(tab)) continue
                    if (tab.readBeforeReady || (tab.coveredGen >= 0L && tab.coveredGen < scopedConnectionGen) || reconnected) {
                        tab.dirtySeq++
                        hitAny = true
                    }
                }
            }
            CatalogInvalidation.Calibrate, CatalogInvalidation.ResyncAll -> {
                for (tab in views.values) {
                    if (!refreshableLocked(tab)) continue
                    tab.dirtySeq++
                    tab.pendingUnknown = UnknownParentTabTracker.Empty
                    hitAny = true
                }
            }
            is CatalogInvalidation.Changed -> {
                if (event.tabAgentIds.isEmpty()) return
                for (tab in views.values) {
                    if (!refreshableLocked(tab)) continue
                    val parentField = table[tab.agentId]?.parentAgentId
                    when {
                        tab.agentId in event.tabAgentIds -> {
                            tab.dirtySeq++
                            if (parentField != null) tab.pendingUnknown = UnknownParentTabTracker.Empty
                            hitAny = true
                        }
                        parentField != null -> {
                            tab.pendingUnknown = UnknownParentTabTracker.Empty
                            if (parentField.value != null && parentField.value in event.tabAgentIds) {
                                tab.dirtySeq++
                                hitAny = true
                            }
                        }
                        else -> {
                            tab.pendingUnknown = tab.pendingUnknown.record(event.tabAgentIds)
                            if (tab.pendingUnknown.overflow) {
                                tab.dirtySeq++
                                hitAny = true
                            }
                        }
                    }
                }
            }
        }
        if (hitAny) activeScheduler?.requestRefresh()
    }

    // Replay can advance before collection catches up, then expire between subscriptions.
    private fun latestRevisionLocked(received: Long? = null): Long? {
        val revision = catalogChanges.replayCache.lastOrNull() ?: received
        if (revision != null) lastRevision = revision
        return lastRevision
    }

    private fun requestPendingLocked(revision: Long?, tabs: Collection<RpcAgentTab> = views.values) {
        if (reconnectNotifications.isStopped) return
        if (tabInvalidations != null) {
            if (tabs.any(::tabNeedsScopedRefreshLocked)) activeScheduler?.requestRefresh()
            return
        }
        if (revision == null) return
        if (tabs.any { it.handledRevision != revision && refreshableLocked(it) }) activeScheduler?.requestRefresh()
    }

    private fun requestImmediateLocked() {
        val scheduler = activeScheduler ?: return
        if (reconnectNotifications.isStopped) return
        forceAll = true
        scheduler.requestImmediateRefresh()
    }

    private class TabCandidate(val tab: RpcAgentTab) {
        var delivered = false
    }

    private fun departedLocked(tab: RpcAgentTab): Boolean = views[tab.agentId] !== tab && !tab.wasMissing

    private suspend fun refreshTabs(
        scheduler: TrailingRefreshScheduler,
        followUp: Map<RpcAgentTab, RpcAgentTab?>,
    ): Map<RpcAgentTab, RpcAgentTab?> {
        val explicit = mutableMapOf<AgentId, TabCandidate>()
        val heldBy = mutableMapOf<RpcAgentTab, AgentId>()
        mutex.withLock {
            if (activeScheduler !== scheduler || reconnectNotifications.isStopped) return emptyMap()
            val forced = forceAll
            forceAll = false
            val scoped = tabInvalidations != null
            val revision = if (scoped) null else latestRevisionLocked()
            for (tab in views.values) {
                if (!refreshableLocked(tab)) continue
                val parent = followUp[tab]
                val requested = if (parent == null) tab in followUp else departedLocked(parent)
                val behind = if (scoped) tabNeedsScopedRefreshLocked(tab) else revision != null && tab.handledRevision != revision
                if (forced || requested || behind) {
                    explicit[tab.agentId] = TabCandidate(tab)
                }
            }
            if (explicit.isEmpty()) return emptyMap()
            val table = summaries.summaries.value
            for (tab in views.values) {
                val parent = table[tab.agentId]?.parentAgentId?.value ?: continue
                if (parent in explicit) heldBy[tab] = parent
            }
        }
        val completed = try {
            readTabs(explicit, heldBy)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            reportUnhandledError(failure)
            false
        }
        return mutex.withLock {
            updateQuery()
            if (!completed || activeScheduler !== scheduler || reconnectNotifications.isStopped) return emptyMap()
            val targets = followUpLocked(explicit, heldBy)
            if (targets.containsValue(null)) scheduler.requestImmediateRefresh()
            else if (targets.isNotEmpty() || (tabInvalidations != null && views.values.any(::tabNeedsScopedRefreshLocked))) {
                scheduler.requestRefresh()
            }
            targets
        }
    }

    private fun followUpLocked(
        explicit: Map<AgentId, TabCandidate>,
        heldBy: Map<RpcAgentTab, AgentId>,
    ): Map<RpcAgentTab, RpcAgentTab?> {
        val scoped = tabInvalidations != null
        val revision = if (scoped) null else latestRevisionLocked()
        val table = summaries.summaries.value
        // Any surviving child that held the parent before it left keeps the shared slot for all siblings.
        val retained = mutableSetOf<AgentId>()
        for ((child, parent) in heldBy) {
            if (views[child.agentId] === child && table[child.agentId]?.parentAgentId?.value == parent) {
                retained += parent
            }
        }
        val targets = mutableMapOf<RpcAgentTab, RpcAgentTab?>()
        for (tab in views.values) {
            if (!refreshableLocked(tab)) continue
            val original = explicit[tab.agentId]?.tab
            if (original != null && departedLocked(original)) {
                targets[tab] = null
                continue
            }
            val parentId = table[tab.agentId]?.parentAgentId?.value ?: continue
            val parent = explicit[parentId] ?: continue
            val behind = if (scoped) tabNeedsScopedRefreshLocked(parent.tab) else revision != null && parent.tab.handledRevision != revision
            val tabCurrent = if (scoped) !tabNeedsScopedRefreshLocked(tab) else tab.handledRevision == revision
            if (departedLocked(parent.tab)) {
                if (!parent.delivered || behind || parentId !in retained) targets[tab] = null
            } else if (behind && tabCurrent && refreshableLocked(parent.tab)) {
                // Normally only the parent needs the new frame. Recheck its ownership at next admission.
                targets[tab] = parent.tab
            }
        }
        return targets
    }

    private fun refreshableLocked(tab: RpcAgentTab): Boolean {
        val status = tab.status.value
        return views[tab.agentId] === tab && tab.isOpen &&
            !(tab.activated && !tab.isInitiallyReady && status == SessionViewStatus.Loading)
    }

    private fun checkUnknownParentLocked(tab: RpcAgentTab) {
        if (tabInvalidations == null || tab.pendingUnknown.isEmpty) return
        val parentField = summaries.summaries.value[tab.agentId]?.parentAgentId
        val hit = tab.pendingUnknown.matchesResolvedParent(
            resolvedParentKnown = parentField != null,
            resolvedParentAgentId = parentField?.value,
        )
        if (parentField != null) tab.pendingUnknown = UnknownParentTabTracker.Empty
        if (hit) {
            tab.dirtySeq++
            activeScheduler?.requestRefresh()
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
        val firstReady = !tab.isInitiallyReady
        bindingJob.ensureActive()
        val admitted = !failed.isCompleted && tab.readyLocked(agent)
        if (admitted && firstReady) {
            if (tabInvalidations != null && !scopedReady) tab.readBeforeReady = true
            checkUnknownParentLocked(tab)
            requestPendingLocked(if (tabInvalidations == null) latestRevisionLocked() else null, listOf(tab))
        }
        admitted
    }

    internal suspend fun bindingFailedBeforeReady(tab: RpcAgentTab) = mutex.withLock {
        currentCoroutineContext().ensureActive()
        checkUnknownParentLocked(tab)
        requestPendingLocked(if (tabInvalidations == null) latestRevisionLocked() else null, listOf(tab))
    }

    internal suspend fun bindingMissing(tab: RpcAgentTab, reason: Throwable) = mutex.withLock {
        currentCoroutineContext().ensureActive()
        markMissingLocked(tab, reason)
    }

    private fun markMissingLocked(
        tab: RpcAgentTab,
        reason: Throwable = AgentNotFound(),
        notify: Boolean = true,
        onInitialNotFound: (RpcAgentTab) -> Unit = { missingRestores.trySend(listOf(it)) },
    ) {
        if (views[tab.agentId] !== tab || !tab.markMissingLocked(reason)) return
        if (tab.closeOnInitialNotFound) onInitialNotFound(tab)
        if (notify) updateQuery()
    }

    private fun updateQuery() {
        hasOpenTabs.value = views.values.any {
            it.status.value != SessionViewStatus.Missing && it.status.value != SessionViewStatus.Closed
        }
    }

    // A stopped round must still publish earlier missing tabs, but must not schedule a replacement read.
    private suspend fun readTabs(
        explicit: Map<AgentId, TabCandidate>,
        heldBy: MutableMap<RpcAgentTab, AgentId>,
    ): Boolean {
        val scoped = tabInvalidations != null
        for (chunk in explicit.values.chunked(32)) {
            val backoff = SessionRecoveryBackoff { Random.nextDouble(0.8, 1.2) }
            while (true) {
                val (sent, attemptedRevision, attemptedMeta) = mutex.withLock {
                    currentCoroutineContext().ensureActive()
                    if (reconnectNotifications.isStopped) return false
                    val chosen = chunk.mapNotNull { it.tab.takeIf(::refreshableLocked) }
                    val rev = if (scoped) null else latestRevisionLocked()
                    val meta = if (scoped) chosen.associateWith { Triple(it.dirtySeq, scopedConnectionGen, scopedReady) } else emptyMap()
                    Triple(chosen, rev, meta)
                }
                if (sent.isEmpty()) break
                val ids = sent.map { it.agentId }
                val read = summaries.beginRead()
                try {
                    val snapshot = backend.readTabs(TabsQuery(ids))
                    currentCoroutineContext().ensureActive()
                    check(snapshot.entries.map { it.agentId } == ids) { "Incomplete or unordered tab response" }
                    mutex.withLock {
                        currentCoroutineContext().ensureActive()
                        val valid = sent.zip(snapshot.entries).filter { (tab, _) ->
                            views[tab.agentId] === tab && tab.isOpen
                        }
                        if (valid.isEmpty()) return@withLock
                        val rows = valid.map { it.second }
                        val absent = rows.filterIsInstance<TabLookup.NotFound>().mapTo(mutableSetOf()) { it.agentId }
                        val found = rows.filterIsInstance<TabLookup.Found>()
                        val needed = found.mapNotNullTo(mutableSetOf()) { it.parentAgentId }
                        val parents = snapshot.parents.filter { it.agentId in needed && it.agentId !in explicit }
                        val accepted = read.commit((parents + found).map { it.summary() }, missing = absent)
                        val missing = mutableListOf<AgentTabViewModel>()
                        try {
                            for ((tab, row) in valid) {
                                if (scoped) {
                                    val (sentSeq, sentGen, sentReady) = attemptedMeta.getValue(tab)
                                    if (!sentReady) {
                                        tab.readBeforeReady = true
                                    } else if (sentGen == scopedConnectionGen) {
                                        tab.coveredSeq = maxOf(tab.coveredSeq, sentSeq)
                                        tab.coveredGen = maxOf(tab.coveredGen, sentGen)
                                        tab.readBeforeReady = false
                                    }
                                    if (row is TabLookup.Found) {
                                        checkUnknownParentLocked(tab)
                                    }
                                } else if (attemptedRevision != null) {
                                    tab.handledRevision = attemptedRevision
                                }
                                if (tab.agentId !in accepted) {
                                    markMissingLocked(tab, notify = false) { missing.add(it) }
                                } else if (row is TabLookup.Found) {
                                    explicit.getValue(tab.agentId).delivered = true
                                    val parentId = row.parentAgentId ?: continue
                                    val parent = explicit[parentId] ?: continue
                                    if (views[parentId] === parent.tab) heldBy[tab] = parentId
                                }
                            }
                        } finally {
                            if (missing.isNotEmpty()) missingRestores.trySend(missing)
                        }
                    }
                    break
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (reconnectNotifications.upgradeQuiesced.value) return false
                    if (failure.hasBusinessErrorCode(BusinessErrorCode.UNAUTHENTICATED)) {
                        reconnectNotifications.onAuthExpired(failure)
                        return false
                    }
                    if (failure.hasBusinessErrorCode(BusinessErrorCode.UPGRADE_REQUIRED)) throw failure
                    if (reconnectNotifications.isStopped) return false
                    if (!failure.isRetryableRpcRead()) {
                        mutex.withLock {
                            currentCoroutineContext().ensureActive()
                            if (reconnectNotifications.isStopped) return false
                            for (tab in sent) {
                                if (views[tab.agentId] !== tab || !tab.isOpen) continue
                                if (scoped) {
                                    val (sentSeq, sentGen, sentReady) = attemptedMeta.getValue(tab)
                                    if (sentReady && sentGen == scopedConnectionGen) {
                                        tab.coveredSeq = maxOf(tab.coveredSeq, sentSeq)
                                        tab.coveredGen = maxOf(tab.coveredGen, sentGen)
                                    }
                                } else if (attemptedRevision != null) {
                                    tab.handledRevision = attemptedRevision
                                }
                            }
                        }
                        reportUnhandledError(failure)
                        break
                    }
                } finally { read.close() }
                reconnectNotifications.waitForRetry(backoff.next())
            }
        }
        return true
    }

    private suspend fun <T> admitTabs(action: (MutableList<RpcAgentTab>) -> T): T = mutex.withLock {
        check(!closed)
        owner.ensureActive()
        val created = mutableListOf<RpcAgentTab>()
        try {
            val result = action(created)
            updateQuery()
            result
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
        RpcAgentTab(
            agentId, backend, localScope, environments, providerCatalogs, acpClients,
            reportUnhandledError, reconnectNotifications, summaries, registry = this, restored = restored,
            handledRevision = latestRevisionLocked(),
            toastHost = toastHost,
        ).also { created += it }
    }

    override suspend fun acquire(
        agentId: AgentId, activate: Boolean,
    ): RpcAgentTab = admitTabs { created ->
        val tab = acquireLocked(agentId, restored = !activate, created = created)
        if (created.isNotEmpty()) {
            summaries.openTab(tab, AgentSummary(agentId))
            // Parent cancellation can run the tab's completion callback before registration.
            owner.ensureActive()
        }
        if (activate) {
            tab.retry()
            tab.activate()
        } else if (!tab.activated && tab.isOpen) {
            requestImmediateLocked()
        }
        tab
    }

    override suspend fun acquireRestored(agentIds: List<AgentId>): List<AgentTabViewModel> {
        if (agentIds.isEmpty()) return emptyList()
        val caller = currentCoroutineContext()
        return admitTabs { created ->
            caller.ensureActive()
            val tabs = agentIds.distinct().map { acquireLocked(it, restored = true, created = created) }
            val entries = created.map { it to AgentSummary(it.agentId) }
            caller.ensureActive()
            if (entries.isNotEmpty()) {
                summaries.openTabs(entries)
                owner.ensureActive()
            }
            if (tabs.any { !it.activated && it.isOpen }) requestImmediateLocked()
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
                updateQuery()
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

    override suspend fun renameAgent(agentId: AgentId, name: String) {
        val trimmed = name.trim()
        require(trimmed.isNotEmpty()) { "Agent name must not be blank." }
        summaries.beginRead().use { read ->
            val root = summaries.summaries.value[agentId]?.rootAgentId
            backend.renameAgent(agentId, trimmed)
            currentCoroutineContext().ensureActive()
            read.rename(agentId, trimmed, root)?.let { launchRepair(agentId, it) }
        }
    }

    override suspend fun archiveSession(rootAgentId: AgentId) =
        confirmLifecycle(rootAgentId, backend::archiveSession)

    override suspend fun unarchiveSession(rootAgentId: AgentId) =
        confirmLifecycle(rootAgentId, backend::unarchiveSession)

    private suspend fun confirmLifecycle(rootAgentId: AgentId, command: suspend (AgentId) -> SessionArchiveReceipt) {
        summaries.beginRead().use { read ->
            val receipt = command(rootAgentId)
            currentCoroutineContext().ensureActive()
            check(receipt.rootAgentId == rootAgentId) { "Archive receipt for a different session" }
            read.lifecycle(rootAgentId, receipt.lifecycle)?.let { launchRepair(rootAgentId, it) }
        }
    }

    private fun launchRepair(id: AgentId, ticket: SummaryRepair) {
        val job = try {
            localScope.launch { repairSummary(id, ticket) }
        } catch (failure: Throwable) {
            ticket.close()
            if (failure !is Exception) throw failure
            if (!reconnectNotifications.isStopped) reportUnhandledError(failure)
            return
        }
        // Also covers cancellation before the body ever starts.
        job.invokeOnCompletion { ticket.close() }
    }

    private suspend fun repairSummary(id: AgentId, ticket: SummaryRepair) {
        currentCoroutineContext().ensureActive()
        if (reconnectNotifications.isStopped) return
        val entry = try {
            val entries = backend.readTabs(TabsQuery(listOf(id))).entries
            check(entries.size == 1 && entries.single().agentId == id) { "Invalid summary repair response for $id" }
            entries.single()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            if (reconnectNotifications.isStopped) return
            if (failure.hasBusinessErrorCode(BusinessErrorCode.UNAUTHENTICATED)) {
                reconnectNotifications.onAuthExpired(failure)
            } else reportUnhandledError(failure)
            return
        }
        currentCoroutineContext().ensureActive()
        if (reconnectNotifications.isStopped || entry !is TabLookup.Found) return
        // Observer failures belong to publication, not the transport's read error path.
        if (!ticket.accept(entry) && !reconnectNotifications.isStopped) {
            reportUnhandledError(IllegalStateException("Malformed summary repair entry for $id"))
        }
    }

    override suspend fun resumeAgent(agentId: AgentId): Unit = backend.resumeAgent(agentId)
    override suspend fun delete(rootAgentId: AgentId): Boolean =
        backend.deleteSession(rootAgentId).also { deleted ->
            if (deleted) withContext(NonCancellable) {
                mutex.withLock {
                    summaries.deleteRoot(rootAgentId).forEach { id -> views[id]?.let { markMissingLocked(it, notify = false) } }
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
    private val registry: RpcSessionViews,
    private val restored: Boolean,
    internal var handledRevision: Long?,
    private val toastHost: FrontendToastHost? = null,
) : AgentTabViewModel {
    internal var dirtySeq: Long = 0L
    internal var coveredSeq: Long = 0L
    internal var coveredGen: Long = -1L
    internal var readBeforeReady: Boolean = false
    internal var pendingUnknown: UnknownParentTabTracker = UnknownParentTabTracker.Empty
    private val started = MutableStateFlow(false)
    override val activated get() = started.value
    internal val closeOnInitialNotFound get() = restored && !initiallyReady.value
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
        store.missing(this)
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
            step { store.closeTab(this) }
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

    internal val isInitiallyReady: Boolean get() = initiallyReady.value && owner.isActive

    override fun retry() {
        if (status.value is SessionViewStatus.Failed && owner.isActive) retrySignal.trySend(Unit)
    }

    internal suspend fun renameAgent(name: String): Unit =
        registry.renameAgent(agentId, name)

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
            next.summaryName = store.summaries.projectState { it[agentId].displayTitleOrFallback(agentId) }
            store.bind(this, next)
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                var previous: AgentSummary? = null
                combine(
                    next.observedRunning,
                    next.publishedCore.map { snapshot ->
                        val core = checkNotNull(snapshot).core
                        val runner = core.settings.runner
                        AgentSummary(
                            agentId,
                            cwd = Known(core.settings.cwd),
                            runnerKind = runner.providerConfig.runnerKind(),
                            clientConfigId = Known((runner as? AgentRunnerSettings.Acp)?.providerConfig?.value?.clientConfigId),
                            durablePosition = core.state.value.durablePosition,
                            // Open already committed its timestamp on the original read ticket.
                            updatedAt = if (snapshot is AgentSnapshotResult.Core) Known(core.updatedAt) else null,
                            hasPendingAsk = if (open.selected.parentAgentId == null) core.pendingAsk != null else null,
                        )
                    },
                ) { running, durable ->
                    // A running-only emission reuses the projection; a new Core can be equal by value.
                    if (durable === previous) {
                        running?.let { AgentSummary(agentId, running = it) }
                    } else {
                        previous = durable
                        durable.copy(running = running)
                    }
                }.collect { fields ->
                    if (fields != null) store.live(this@RpcAgentTab, next, fields)
                }
            }
            return next
        } finally { read.close() }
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
                val nextAgent = createRpcAgentViewModel(
                    next,
                    bindingScope,
                    reportUnhandledError,
                    store.summaries.projectState { it[agentId]?.environmentId.orEmpty() },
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
                    if (!isInitiallyReady) registry.bindingFailedBeforeReady(this)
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
