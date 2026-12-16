@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.agent.contract.defaultAgentProviderCatalogState
import io.github.stream29.kodex.app.application.contract.createTrailingRefreshScheduler
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.session.contract.AgentParentAnchor
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionLifecycleState
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModelRegistry
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.models.AgentTurnError
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.SubagentsQuery
import io.github.stream29.kodex.rpc.models.SubagentsSnapshot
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
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

internal interface SessionViewsBackend {
    suspend fun archiveSession(rootAgentId: AgentId)
    suspend fun unarchiveSession(rootAgentId: AgentId)
    suspend fun reopenAgent(agentId: AgentId)
    suspend fun isRootAgent(agentId: AgentId): Boolean
    suspend fun readMetadata(agentId: AgentId): SubagentsSnapshot
    suspend fun completeAgent(agentId: AgentId, outcome: AgentCompletionOutcome)
    suspend fun deleteSession(rootAgentId: AgentId): Boolean
    suspend fun validateDirectory(query: DirectoryQuery): DirectoryValidationResult
    suspend fun spawnSession(request: SessionSpawnRequest): SessionSpawnResult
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
    catalogChanges: Flow<Long>? = null,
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
    catalogChanges: Flow<Long>,
) : PersistedSessionViewModelRegistry, AutoCloseable {
    internal suspend fun validateDirectory(query: DirectoryQuery): DirectoryValidationResult =
        backend.validateDirectory(query)

    internal fun reportDraftFailure(failure: Throwable) = reportUnhandledError(failure)

    internal suspend fun spawnSession(request: SessionSpawnRequest): AgentId =
        when (val result = backend.spawnSession(request)) {
            is SessionSpawnResult.Created -> result.rootAgentId
            is SessionSpawnResult.Rejected -> error("Could not create the session: ${result.reason}.")
        }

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
            catalogChanges: Flow<Long>?,
        ): RpcSessionViews = RpcSessionViews(
            scope = scope,
            backend = object : SessionViewsBackend {
                override suspend fun archiveSession(rootAgentId: AgentId) { global.archiveSession(rootAgentId) }
                override suspend fun unarchiveSession(rootAgentId: AgentId) { global.unarchiveSession(rootAgentId) }
                override suspend fun reopenAgent(agentId: AgentId) { agent.reopenAgent(agentId) }
                override suspend fun isRootAgent(agentId: AgentId): Boolean = global.isRootAgent(agentId)
                override suspend fun readMetadata(agentId: AgentId) =
                    global.listSubagents(agentId, SubagentsQuery(metadataOnly = true))
                override suspend fun completeAgent(agentId: AgentId, outcome: AgentCompletionOutcome) {
                    agent.completeAgent(agentId, BusinessRequests.CompleteAgent(outcome = outcome))
                }
                override suspend fun deleteSession(rootAgentId: AgentId): Boolean = global.deleteSession(rootAgentId)
                override suspend fun validateDirectory(query: DirectoryQuery): DirectoryValidationResult =
                    global.validateDirectory(query)
                override suspend fun spawnSession(request: SessionSpawnRequest) = global.spawnSession(request)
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
            catalogChanges = catalogChanges ?: resilientRpcFlow(
                "Session catalog", global::unifiedSessionCatalogNonce, reconnectNotifications,
                route = GlobalBusinessRoutes.unifiedSessionCatalogNonce,
            ),
        )

        internal fun createForTest(
            scope: CoroutineScope,
            backend: SessionViewsBackend,
            catalogChanges: Flow<Long>,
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
            catalogChanges = catalogChanges,
        )
    }
    private val owner = SupervisorJob(scope.coroutineContext[Job])
    private val localScope = CoroutineScope(scope.coroutineContext + owner)
    private val sharedCatalogChanges = if (catalogChanges is SharedFlow<Long>) catalogChanges else catalogChanges.shareIn(
        localScope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), replay = 1,
    )
    private val mutex = Mutex()
    private val views = mutableMapOf<AgentId, RpcSessionView>()
    private val standalone = mutableMapOf<AgentId, RpcAgentTab>()
    private var closed = false

    actual override suspend fun open(rootAgentId: AgentId): RpcSessionView =
        openRoot(rootAgentId)

    /**
     * Returns or creates the tab handle immediately in [SessionViewStatus.Loading] without awaiting HTTP.
     * Re-clicking an in-flight or open Session reuses the exact same handle and open task.
     */
    internal suspend fun openImmediate(
        rootAgentId: AgentId,
        initialName: String? = null,
        initialEnvironmentId: String? = null,
        initialSessionLifecycle: SessionLifecycle? = null,
        initialHasError: Boolean = false,
    ): RpcSessionView {
        return mutex.withLock {
            check(!closed)
            owner.ensureActive()
            val current = views[rootAgentId]
            if (current != null) {
                current.tab.retry()
                return@withLock current
            }
            views.getOrPut(rootAgentId) {
                RpcSessionView(
                    rootAgentId,
                    models,
                    providerCatalogs,
                    newTab(
                        isRoot = true,
                        agentId = rootAgentId,
                        initialName = initialName,
                        initialEnvironmentId = initialEnvironmentId,
                        initialSessionLifecycle = initialSessionLifecycle,
                        initialHasError = initialHasError,
                        retryInitialOpen = true,
                    ),
                )
            }
        }
    }

    private suspend fun openRoot(rootAgentId: AgentId): RpcSessionView {
        val view = mutex.withLock {
            check(!closed)
            owner.ensureActive()
            views.getOrPut(rootAgentId) {
                RpcSessionView(rootAgentId, models, providerCatalogs, newTab(isRoot = true, agentId = rootAgentId))
            }
        }
        try {
            view.awaitReady()
        } catch (error: Throwable) {
            // A terminal failure before the first Ready result must not poison future opens.
            // A cancelled caller alone is not grounds to discard a still-initializing shared view.
            if (!view.tab.retainFailedInitialOpen && (view.status.value is SessionViewStatus.Missing || view.status.value is SessionViewStatus.Failed)) {
                withContext(NonCancellable) {
                    mutex.withLock {
                        if (views[rootAgentId] === view &&
                            (view.status.value is SessionViewStatus.Missing || view.status.value is SessionViewStatus.Failed)
                        ) {
                            view.close()
                            view.join()
                            views.remove(rootAgentId)
                        }
                    }
                }
            }
            throw error
        }
        return view
    }

    actual override suspend fun openAgent(agentId: AgentId): AgentTabViewModel {
        mutex.withLock {
            check(!closed)
            owner.ensureActive()
            views[agentId]
        }?.let { it.awaitReady(); return it }
        // O(1) root check without pulling the full session catalog or activating runtimes.
        if (backend.isRootAgent(agentId)) return openRoot(agentId)
        mutex.withLock { standalone[agentId] }?.let { existing ->
            existing.awaitReady()
            return existing
        }
        val metadata = backend.readMetadata(agentId)
        val tab = mutex.withLock {
            check(!closed)
            owner.ensureActive()
            standalone.getOrPut(agentId) { newTab(isRoot = false, agentId = agentId, metadata = metadata) }
        }
        try {
            tab.awaitReady()
            return tab
        } catch (error: Throwable) {
            if (tab.status.value is SessionViewStatus.Missing || tab.status.value is SessionViewStatus.Failed) {
                withContext(NonCancellable) { releaseAgent(tab) }
            }
            throw error
        }
    }

    private fun newTab(
        isRoot: Boolean,
        agentId: AgentId,
        initialName: String? = null,
        initialEnvironmentId: String? = null,
        initialSessionLifecycle: SessionLifecycle? = null,
        initialHasError: Boolean = false,
        retryInitialOpen: Boolean = false,
        metadata: SubagentsSnapshot? = null,
    ) = RpcAgentTab(
        isRoot = isRoot,
        agentId = agentId,
        backend = backend,
        scope = localScope,
        environments = environments,
        providerCatalogs = providerCatalogs,
        acpClients = acpClients,
        reportUnhandledError = reportUnhandledError,
        reconnectNotifications = reconnectNotifications,
        retainFailedInitialOpen = retryInitialOpen,
        initialName = initialName,
        initialEnvironmentId = initialEnvironmentId,
        catalogChanges = sharedCatalogChanges,
        initialSessionLifecycle = initialSessionLifecycle,
        initialHasError = initialHasError,
        metadata = metadata,
    )

    actual override suspend fun releaseAgent(target: AgentTabViewModel) {
        when (target) {
            is RpcSessionView -> release(target)
            is RpcAgentTab -> {
                mutex.withLock {
                    if (standalone[target.agentId] === target) standalone.remove(target.agentId)
                    target.close()
                }
                target.join()
            }
            else -> error("Unknown Agent page.")
        }
    }

    public actual suspend fun release(view: RpcSessionView): Unit {
        mutex.withLock {
            if (views[view.rootAgentId] === view) views.remove(view.rootAgentId)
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
    actual override suspend fun reopenAgent(agentId: AgentId): Unit = backend.reopenAgent(agentId)
    actual override suspend fun completeAgent(agentId: AgentId, outcome: AgentCompletionOutcome): Unit =
        backend.completeAgent(agentId, outcome)
    actual override suspend fun delete(rootAgentId: AgentId): Boolean =
        backend.deleteSession(rootAgentId).also { if (it) release(rootAgentId) }

    actual override suspend fun shutdown(): Unit {
        currentCoroutineContext().ensureActive()
        val snapshot = mutex.withLock {
            closed = true
            (views.values.map { it.tab } + standalone.values).also {
                views.clear()
                standalone.clear()
                it.forEach(RpcAgentTab::close)
            }
        }
        close()
        withContext(NonCancellable) {
            snapshot.forEach { it.join() }
            join()
        }
    }

    /** Compatibility entry point until the Application reconnect hook is removed. */

    actual override fun close() { owner.cancel() }
    public actual suspend fun join(): Unit = owner.join()
}

/** Exactly one Agent binding lifecycle. Only a root tab has Session management capability. */
internal class RpcAgentTab(
    private val isRoot: Boolean,
    override val agentId: AgentId,
    private val backend: SessionViewsBackend,
    scope: CoroutineScope,
    private val environments: StateFlow<List<EnvironmentDescriptor>>,
    private val providerCatalogs: StateFlow<List<ProviderCatalogEntry>>,
    private val acpClients: StateFlow<List<AcpClientConfig>?>,
    private val reportUnhandledError: (Throwable) -> Unit,
    private val reconnectNotifications: RpcReconnectNotifications,
    val retainFailedInitialOpen: Boolean,
    initialName: String? = null,
    initialEnvironmentId: String? = null,
    initialSessionLifecycle: SessionLifecycle? = null,
    initialHasError: Boolean = false,
    private val catalogChanges: Flow<Long>,
    metadata: SubagentsSnapshot? = null,
    private val metadataRefreshWindow: Duration = DefaultTabMetadataRefreshWindow,
) : AgentTabViewModel, io.github.stream29.kodex.app.application.contract.SubagentTabAncestry {
    private val activeState = MutableStateFlow(true)
    override val parentAgentId = metadata?.parent?.agentId
    override val rootAgentId = metadata?.parent?.rootAgentId
    private val mutableParentName = MutableStateFlow(metadata?.parent?.name)
    override val parentNameFlow = mutableParentName.asStateFlow()
    override val parentName: String? get() = parentNameFlow.value
    private val mutableSessionLifecycle = MutableStateFlow<SessionLifecycle?>(
        if (isRoot) metadata?.selectedSessionLifecycle ?: initialSessionLifecycle else null,
    )
    override val sessionLifecycle: StateFlow<SessionLifecycle?> = mutableSessionLifecycle.asStateFlow()
    private val mutableCompletionStatus = MutableStateFlow<AgentCompletionOutcome?>(
        if (isRoot) null else metadata?.selected?.completionStatus,
    )
    override val completionStatus: StateFlow<AgentCompletionOutcome?> = mutableCompletionStatus.asStateFlow()
    private val mutableHasError = MutableStateFlow(metadata?.selected?.hasError ?: initialHasError)
    override val hasError = mutableHasError.asStateFlow()
    private val owner = SupervisorJob(scope.coroutineContext[Job])
    private val localScope = CoroutineScope(scope.coroutineContext + owner)
    private val initial = MutableStateFlow(CompletableDeferred<Unit>())
    private val retrySignal = Channel<Unit>(Channel.CONFLATED)
    private var missingReason: Throwable? = null
    private val mutableBinding = MutableStateFlow<RpcSessionBinding?>(null)
    private val mutableStatus = MutableStateFlow<SessionViewStatus>(SessionViewStatus.Loading)
    val binding: StateFlow<RpcSessionBinding?> = mutableBinding.asStateFlow()
    val status: StateFlow<SessionViewStatus> = mutableStatus.asStateFlow()
    private val mutableAgent = MutableStateFlow<AgentViewModel?>(null)
    override val agent: StateFlow<AgentViewModel?> = mutableAgent.asStateFlow()
    private val mutableEnvironmentId = MutableStateFlow(initialEnvironmentId?.trim().orEmpty())
    override val environmentId: StateFlow<String> = mutableEnvironmentId.asStateFlow()
    // Recovery can withdraw the binding before publishing the replacement. Keep the child name and settings visible.
    private val mutableSettings = MutableStateFlow(
        KodexAgentSettings(
            cwd = AgentCwd(initialEnvironmentId?.takeIf(String::isNotBlank) ?: "unresolved", "."),
            runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("placeholder", OpenAiModelId("placeholder"))),
        ),
    )
    val settings: StateFlow<KodexAgentSettings> = mutableSettings.asStateFlow()
    private val mutableSessionName = MutableStateFlow(initialName)
    override val name: StateFlow<String> = if (isRoot) {
        mutableSessionName.projectState { it?.takeIf(String::isNotBlank) ?: "Session $agentId" }
    } else {
        settings.projectState { it.name.ifBlank { "Agent #$agentId" } }
    }
    override val lifecycle: StateFlow<PersistedSessionLifecycleState> =
        status.projectState { lifecycleStatus(it, isRoot = isRoot, agentId = agentId, missingReason = missingReason) }

    init {
        owner.invokeOnCompletion {
            mutableBinding.value = null
            mutableAgent.value?.close()
            mutableAgent.value = null
            mutableStatus.value = SessionViewStatus.Closed
            initial.value.cancel()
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

    val isInitiallyReady: Boolean get() = initial.value.let { it.isCompleted && !it.isCancelled } && owner.isActive

    suspend fun awaitReady() { initial.value.await(); owner.ensureActive() }

    override fun setActive(active: Boolean) {
        activeState.value = active
    }

    override fun retry() {
        if (status.value is SessionViewStatus.Failed && owner.isActive) retrySignal.trySend(Unit)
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
            val metadataScheduler = createTrailingRefreshScheduler(
                scope = bindingScope,
                window = metadataRefreshWindow,
                initialActive = activeState.value,
                initialDirty = true,
            ) {
                try {
                    if (!bindingJob.isActive || !owner.isActive || failed.isCompleted) return@createTrailingRefreshScheduler
                    val loaded = backend.readMetadata(agentId)
                    currentCoroutineContext().ensureActive()
                    if (!bindingJob.isActive || !owner.isActive || failed.isCompleted) return@createTrailingRefreshScheduler
                    if (isRoot && loaded.selected?.parentAgentId != null) throw SessionNotFound()
                    if (isRoot) mutableSessionName.value = loaded.selected?.name
                    mutableSessionLifecycle.value = if (isRoot) loaded.selectedSessionLifecycle else null
                    mutableCompletionStatus.value = if (isRoot) null else loaded.selected?.completionStatus
                    mutableHasError.value = loaded.selected?.hasError == true
                    mutableParentName.value = loaded.parent?.name
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    val reason = error.remoteReason()
                    if (reason is AgentNotFound || reason is SessionNotFound) {
                        failed.complete(reason)
                        bindingJob.cancel()
                    }
                    // A metadata read failure retains the last observation until the next signal.
                }
            }
            bindingJob.invokeOnCompletion { cause ->
                if (cause != null) failed.complete(cause)
            }
            var failure: Throwable? = null
            try {
                bindingScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    activeState.collect { metadataScheduler.setActive(it) }
                }
                bindingScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    catalogChanges.collect { metadataScheduler.requestRefresh() }
                }
                val next = withContext(bindingScope.coroutineContext) {
                    backend.openBinding(
                        agentId, bindingScope,
                        onSessionRenamed = { metadataScheduler.requestImmediateRefresh() },
                        invalidate = { failed.complete(it) },
                    )
                }
                owner.ensureActive()
                bindingJob.ensureActive()
                if (failed.isCompleted) throw failed.await()
                mutableEnvironmentId.value = next.settings.value.cwd.environmentId
                mutableSettings.value = next.settings.value
                bindingScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    next.settings.collect {
                        mutableSettings.value = it
                        mutableEnvironmentId.value = it.cwd.environmentId
                    }
                }
                mutableBinding.value = next
                val nextAgent = createRpcAgentViewModel(
                    next,
                    bindingScope,
                    reportUnhandledError,
                    mutableEnvironmentId,
                    environments,
                    providerCatalog = providerCatalogs,
                    acpClients = acpClients,
                )
                owner.ensureActive()
                mutableAgent.value = nextAgent
                mutableStatus.value = SessionViewStatus.Ready
                backoff.reset()
                outage.recovered()
                initial.value.complete(Unit)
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
            if ((retainFailedInitialOpen || isInitiallyReady) && reason.isRetryableRpcRead() &&
                reconnectNotifications.authenticationExpired.value == null
            ) {
                mutableStatus.value = SessionViewStatus.Loading
                outage.interrupted("Open Agent #${agentId.value}", reason)
                reconnectNotifications.waitForRetry(backoff.next())
                continue
            }
            outage.recovered()
            when (reason) {
                is AgentNotFound, is SessionNotFound -> {
                    missingReason = reason
                    mutableStatus.value = SessionViewStatus.Missing
                    initial.value.completeExceptionally(
                        if (isRoot && reason is AgentNotFound) SessionNotFound(reason) else reason,
                    )
                    awaitCancellation()
                }
                else -> {
                    if (reason.businessErrorCode == BusinessErrorCode.UNAUTHENTICATED) reconnectNotifications.onAuthExpired(reason)
                    mutableStatus.value = SessionViewStatus.Failed(reason)
                    if (isInitiallyReady) reportUnhandledError(reason)
                    initial.value.completeExceptionally(reason)
                    retrySignal.receive()
                    initial.value = CompletableDeferred()
                    backoff.reset()
                }
            }
        }
    }

    fun isOpenBinding(target: RpcSessionBinding): Boolean = owner.isActive && binding.value === target

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun observeCompletionAnchor(childAgentId: AgentId): Flow<Boolean> =
        binding.flatMapLatest { captured -> flow {
            emit(false)
            if (captured != null) {
                emitAll(captured.storage.observeSubagentCompletionAnchor(captured.head, childAgentId) { isOpenBinding(captured) })
            }
        } }

    override suspend fun locateChildEvent(
        source: AgentViewModel, childAgentId: AgentId, anchor: AgentParentAnchor, isCurrent: () -> Boolean,
    ) {
        val captured = (source as? RpcAgentViewModel)?.binding ?: return
        fun stillCurrent() = isCurrent() && isOpenBinding(captured) && agent.value === source
        if (!stillCurrent()) return
        val type = when (anchor) {
            AgentParentAnchor.Creation -> AgentCommitType.EventSubagentCreated
            AgentParentAnchor.Completion -> AgentCommitType.EventSubagentCompleted
        }
        val found = findSubagentReturnAnchor(captured.storage, captured.head, childAgentId, type, isBound = ::stillCurrent)
            as? SubagentReturnAnchorResult.Found ?: return
        currentCoroutineContext().ensureActive()
        if (stillCurrent() && captured.head.value.revertClock == found.revertClock) {
            source.history.requestScrollToAnchor(found.index, found.revertClock.value, ::stillCurrent)
        }
    }

    fun current(): RpcSessionBinding {
        owner.ensureActive()
        check(status.value == SessionViewStatus.Ready) { "Agent view is not ready: ${status.value}" }
        return requireNotNull(binding.value).also { it.ensureActive() }
    }

    override suspend fun readCreatedAt(): Instant? = current().readCreatedAt()
    override suspend fun readUpdatedAt(): Instant? = current().readUpdatedAt()

    override fun close() {
        owner.cancel()
        mutableStatus.value = SessionViewStatus.Closed
        mutableBinding.value = null
        mutableAgent.value?.close()
        mutableAgent.value = null
    }

    suspend fun join(): Unit = owner.join()
}

public actual class RpcSessionView internal constructor(
    actual override val agentId: AgentId,
    actual override val models: StateFlow<List<ModelInfo>>,
    actual override val providerCatalog: StateFlow<List<ProviderCatalogEntry>>,
    internal val tab: RpcAgentTab,
) : PersistedSessionViewModel, AgentTabViewModel by tab {
    public actual val binding: StateFlow<RpcSessionBinding?> = tab.binding
    public actual val status: StateFlow<SessionViewStatus> = tab.status
    actual override val rootAgent: StateFlow<AgentViewModel?> = tab.agent
    actual override val settings: StateFlow<KodexAgentSettings> = tab.settings
    actual override val environmentId: StateFlow<String> = tab.environmentId
    actual override val name: StateFlow<String> = tab.name
    actual override val lifecycle: StateFlow<PersistedSessionLifecycleState> = tab.lifecycle
    actual override val sessionLifecycle: StateFlow<SessionLifecycle?> = tab.sessionLifecycle
    actual override val hasError: StateFlow<Boolean> = tab.hasError
    actual override val parentNameFlow: StateFlow<String?> = tab.parentNameFlow
    actual override val agent: StateFlow<AgentViewModel?> get() = rootAgent

    internal suspend fun awaitReady(): Unit = tab.awaitReady()
    public actual fun current(): RpcSessionBinding = tab.current()

    private fun currentAgent(): AgentViewModel {
        val activeBinding = current()
        return requireNotNull(rootAgent.value).also { check(it.settings === activeBinding.settings) }
    }

    actual override suspend fun readCreatedAt(): Instant? = current().readCreatedAt()
    actual override suspend fun readUpdatedAt(): Instant? = current().readUpdatedAt()

    actual override suspend fun rename(name: String) {
        val trimmed = name.trim()
        require(trimmed.isNotEmpty()) { "Session name must not be blank." }
        current().renameSession(trimmed)
    }
    actual override suspend fun updateModel(model: OpenAiModelId): Unit = currentAgent().updateModel(model)
    actual override suspend fun updateWorkingDirectory(workingDirectory: String): Unit =
        currentAgent().updateWorkingDirectory(workingDirectory)
    actual override suspend fun updateReasoningEffort(reasoningEffort: ReasoningEffort): Unit =
        currentAgent().updateReasoningEffort(reasoningEffort)
    actual override suspend fun updateServiceTier(serviceTier: ServiceTier): Unit =
        currentAgent().updateServiceTier(serviceTier)
    actual override suspend fun updateRequestUserInputMode(mode: RequestUserInputMode): Unit =
        currentAgent().updateRequestUserInputMode(mode)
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

    actual override fun close(): Unit = tab.close()

    public actual suspend fun join(): Unit = tab.join()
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
            PersistedSessionLifecycleState.Failed(missingReason?.businessDetailOr(title) ?: title)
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
