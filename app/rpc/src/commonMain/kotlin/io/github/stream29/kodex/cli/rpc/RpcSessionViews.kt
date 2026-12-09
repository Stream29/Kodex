@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.agent.contract.AgentWorkspaceSyncState
import io.github.stream29.kodex.app.agent.contract.defaultAgentProviderCatalogState
import io.github.stream29.kodex.app.agent.contract.defaultAgentWorkspaceSyncState
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.session.contract.AgentParentAnchor
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionLifecycleState
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModelRegistry
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.local.BackendConnectionLost
import io.github.stream29.kodex.rpc.models.AgentWorkspaceSnapshot
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import io.github.stream29.kodex.utils.rpcexception.SessionNotActive
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import io.github.stream29.kodex.utils.rpcexception.AgentNotActive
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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlin.time.Instant

internal interface SessionViewsBackend {
    suspend fun unarchiveSession(rootAgentId: AgentId)
    suspend fun isRootAgent(agentId: AgentId): Boolean
    suspend fun archiveSession(rootAgentId: AgentId)
    suspend fun deleteSession(rootAgentId: AgentId): Boolean
    suspend fun getSessionEnvironmentId(agentId: AgentId): String
    fun getSessionGroupsNonceFlow(): Flow<Long>
    suspend fun validateDirectory(query: DirectoryQuery): DirectoryValidationResult
    suspend fun createSession(
        cwd: String,
        environmentId: String,
        providerId: String? = null,
        acpClientConfigId: String? = null,
        acpConfigOverrides: Map<String, String> = emptyMap(),
    ): AgentId
    suspend fun openBinding(
        agentId: AgentId,
        scope: CoroutineScope,
        connectionAvailable: () -> Boolean,
        afterActivation: suspend () -> Unit,
        invalidate: (Throwable) -> Unit,
    ): RpcSessionBinding
}

private val defaultUnloadedAcpClients: StateFlow<List<AcpClientConfig>?> = MutableStateFlow<List<AcpClientConfig>?>(null).asStateFlow()

internal fun openHttpSessionViews(
    scope: CoroutineScope,
    global: GlobalBusiness,
    agent: AgentBusiness,
    models: StateFlow<List<ModelInfo>>,
    reportUnhandledError: (Throwable) -> Unit,
    environments: StateFlow<List<EnvironmentDescriptor>>,
    providerCatalogs: StateFlow<List<ProviderCatalogEntry>> = defaultAgentProviderCatalogState(),
    acpClients: StateFlow<List<AcpClientConfig>?> = defaultUnloadedAcpClients,
    reconnectNotifications: RpcReconnectNotifications = RpcReconnectNotifications(),
): RpcSessionViews = RpcSessionViews.createHttp(
    scope, global, agent, models, reportUnhandledError, environments, providerCatalogs, acpClients, reconnectNotifications,
)

public actual class RpcSessionViews private constructor(
    scope: CoroutineScope,
    private val backend: SessionViewsBackend,
    private val legacyServices: RpcServices?,
    private val models: StateFlow<List<ModelInfo>>,
    private val reportUnhandledError: (Throwable) -> Unit,
    private val connectionAvailable: () -> Boolean,
    public actual val environments: StateFlow<List<EnvironmentDescriptor>>,
    private val providerCatalogs: StateFlow<List<ProviderCatalogEntry>>,
    private val acpClients: StateFlow<List<AcpClientConfig>?>,
) : PersistedSessionViewModelRegistry, AutoCloseable {
    public actual constructor(
        scope: CoroutineScope,
        services: RpcServices,
        models: StateFlow<List<ModelInfo>>,
        reportUnhandledError: (Throwable) -> Unit,
        connectionAvailable: () -> Boolean,
        environments: StateFlow<List<EnvironmentDescriptor>>,
        providerCatalogs: StateFlow<List<ProviderCatalogEntry>>,
        acpClients: StateFlow<List<AcpClientConfig>>?,
    ) : this(
        scope = scope,
        backend = legacySessionViewsBackend(services),
        legacyServices = services,
        models = models,
        reportUnhandledError = reportUnhandledError,
        connectionAvailable = connectionAvailable,
        environments = environments,
        providerCatalogs = providerCatalogs,
        acpClients = acpClients?.projectState { it } ?: defaultUnloadedAcpClients,
    )

    public actual val services: RpcServices
        get() = requireNotNull(legacyServices) { "HTTP session views do not expose legacy RpcServices." }

    internal suspend fun validateDirectory(query: DirectoryQuery): DirectoryValidationResult =
        backend.validateDirectory(query)

    internal suspend fun createSession(
        cwd: String,
        environmentId: String,
        providerId: String? = null,
        acpClientConfigId: String? = null,
        acpConfigOverrides: Map<String, String> = emptyMap(),
    ): AgentId = backend.createSession(cwd, environmentId, providerId, acpClientConfigId, acpConfigOverrides)

    internal companion object {
        fun createHttp(
            scope: CoroutineScope,
            global: GlobalBusiness,
            agent: AgentBusiness,
            models: StateFlow<List<ModelInfo>>,
            reportUnhandledError: (Throwable) -> Unit,
            environments: StateFlow<List<EnvironmentDescriptor>>,
            providerCatalogs: StateFlow<List<ProviderCatalogEntry>>,
            acpClients: StateFlow<List<AcpClientConfig>?>,
            reconnectNotifications: RpcReconnectNotifications,
        ): RpcSessionViews = RpcSessionViews(
            scope = scope,
            backend = object : SessionViewsBackend {
                override suspend fun unarchiveSession(rootAgentId: AgentId) = global.unarchiveSession(rootAgentId)
                override suspend fun isRootAgent(agentId: AgentId): Boolean = global.isRootAgent(agentId)
                override suspend fun archiveSession(rootAgentId: AgentId) = global.archiveSession(rootAgentId)
                override suspend fun deleteSession(rootAgentId: AgentId): Boolean = global.deleteSession(rootAgentId)
                override suspend fun getSessionEnvironmentId(agentId: AgentId): String =
                    global.getSessionEnvironmentId(agentId)
                override fun getSessionGroupsNonceFlow(): Flow<Long> = global.getSessionGroupsNonceFlow()
                override suspend fun validateDirectory(query: DirectoryQuery): DirectoryValidationResult =
                    global.validateDirectory(query)
                override suspend fun createSession(
                    cwd: String,
                    environmentId: String,
                    providerId: String?,
                    acpClientConfigId: String?,
                    acpConfigOverrides: Map<String, String>,
                ): AgentId = global.createSession(cwd, environmentId, providerId, acpClientConfigId, acpConfigOverrides)
                override suspend fun openBinding(
                    agentId: AgentId,
                    scope: CoroutineScope,
                    connectionAvailable: () -> Boolean,
                    afterActivation: suspend () -> Unit,
                    invalidate: (Throwable) -> Unit,
                ): RpcSessionBinding = RpcSessionBinding.createFromHttp(
                    global = global,
                    runtime = agent,
                    scope = scope,
                    agentId = agentId,
                    afterActivation = afterActivation,
                    invalidate = invalidate,
                    reconnectNotifications = reconnectNotifications,
                )
            },
            legacyServices = null,
            models = models,
            reportUnhandledError = reportUnhandledError,
            connectionAvailable = { true },
            environments = environments,
            providerCatalogs = providerCatalogs,
            acpClients = acpClients,
        )
    }
    private val owner = SupervisorJob(scope.coroutineContext[Job])
    private val localScope = CoroutineScope(scope.coroutineContext + owner)
    private val mutex = Mutex()
    private val views = mutableMapOf<AgentId, RpcSessionView>()
    private val standalone = mutableMapOf<AgentId, RpcAgentTab>()
    private var closed = false

    actual override suspend fun open(rootAgentId: AgentId): RpcSessionView =
        openRoot(rootAgentId, unarchive = true)

    internal suspend fun openCatalogEntry(
        rootAgentId: AgentId,
        initialName: String? = null,
        initialEnvironmentId: String? = null,
    ): RpcSessionView = openImmediate(rootAgentId, initialName, initialEnvironmentId)

    /**
     * Returns or creates the tab handle immediately in [SessionViewStatus.Loading] without awaiting HTTP.
     * Re-clicking an in-flight or open Session reuses the exact same handle and open task.
     */
    internal suspend fun openImmediate(
        rootAgentId: AgentId,
        initialName: String? = null,
        initialEnvironmentId: String? = null,
    ): RpcSessionView {
        val (view, needsPostReadyUnarchive) = mutex.withLock {
            check(!closed)
            owner.ensureActive()
            val current = views.getOrPut(rootAgentId) {
                RpcSessionView(
                    rootAgentId,
                    models,
                    providerCatalogs,
                    newTab(
                        isRoot = true,
                        agentId = rootAgentId,
                        unarchive = true,
                        initialName = initialName,
                        initialEnvironmentId = initialEnvironmentId,
                    ),
                )
            }
            val alreadyReadyOrNoInitialUnarchive = current.isInitiallyReady || !current.tab.unarchivesOnFirstOpen
            current to alreadyReadyOrNoInitialUnarchive
        }
        if (needsPostReadyUnarchive && view.status.value == SessionViewStatus.Ready) {
            view.tab.requestUnarchive()
        }
        return view
    }

    private suspend fun openRoot(rootAgentId: AgentId, unarchive: Boolean): RpcSessionView {
        val (view, alreadyReady) = mutex.withLock {
            check(!closed)
            owner.ensureActive()
            val current = views.getOrPut(rootAgentId) {
                RpcSessionView(rootAgentId, models, providerCatalogs, newTab(isRoot = true, agentId = rootAgentId, unarchive = unarchive))
            }
            current to current.isInitiallyReady
        }
        try {
            view.awaitReady()
        } catch (error: Throwable) {
            // A terminal failure before the first Ready result must not poison future opens.
            // A cancelled caller alone is not grounds to discard a still-initializing shared view.
            if (view.status.value is SessionViewStatus.Missing || view.status.value is SessionViewStatus.Failed) {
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
        // A direct Agent open may have created a root handle without unarchiving it.
        if (unarchive && (alreadyReady || !view.tab.unarchivesOnFirstOpen)) backend.unarchiveSession(rootAgentId)
        return view
    }

    actual override suspend fun openAgent(agentId: AgentId): AgentTabViewModel {
        mutex.withLock {
            check(!closed)
            owner.ensureActive()
            views[agentId]
        }?.let { it.awaitReady(); return it }
        // O(1) root check without pulling the full session catalog or activating runtimes.
        if (backend.isRootAgent(agentId)) return openRoot(agentId, unarchive = false)
        val tab = mutex.withLock {
            check(!closed)
            owner.ensureActive()
            standalone.getOrPut(agentId) { newTab(isRoot = false, agentId = agentId, unarchive = false) }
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
        unarchive: Boolean,
        initialName: String? = null,
        initialEnvironmentId: String? = null,
    ) = RpcAgentTab(
        isRoot = isRoot,
        agentId = agentId,
        unarchivesOnFirstOpen = unarchive,
        backend = backend,
        scope = localScope,
        models = models,
        environments = environments,
        providerCatalogs = providerCatalogs,
        acpClients = acpClients,
        reportUnhandledError = reportUnhandledError,
        connectionAvailable = connectionAvailable,
        initialName = initialName,
        initialEnvironmentId = initialEnvironmentId,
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

    actual override suspend fun archive(rootAgentId: AgentId): Unit = backend.archiveSession(rootAgentId)
    actual override suspend fun unarchive(rootAgentId: AgentId): Unit = backend.unarchiveSession(rootAgentId)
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

    /** Reconnect activates still-open frontend tabs before publishing the new connection. */
    public actual suspend fun reactivate(replacement: RpcServices, isConnected: () -> Boolean): Unit {
        val targets = mutex.withLock {
            owner.ensureActive()
            (views.values.map { it.tab } + standalone.values).mapNotNull { tab ->
                tab.binding.value?.takeIf { tab.isInitiallyReady }?.let { tab to it }
            }
        }
        targets.forEach { (view, binding) ->
            if (!view.isOpenBinding(binding)) return@forEach
            try { replacement.runtime.keepAgentAlive(binding.agentId) }
            catch (failure: Throwable) {
                currentCoroutineContext().ensureActive()
                if (!isConnected()) throw failure
                // A business failure belongs to that exact binding, not another tab or Agent.
                binding.failRecovery(failure)
            }
        }
    }

    actual override fun close() { owner.cancel() }
    public actual suspend fun join(): Unit = owner.join()
}

/** Exactly one Agent binding lifecycle. Only a root tab has Session management capability. */
internal class RpcAgentTab(
    private val isRoot: Boolean,
    override val agentId: AgentId,
    val unarchivesOnFirstOpen: Boolean,
    private val backend: SessionViewsBackend,
    scope: CoroutineScope,
    private val models: StateFlow<List<ModelInfo>>,
    private val environments: StateFlow<List<EnvironmentDescriptor>>,
    private val providerCatalogs: StateFlow<List<ProviderCatalogEntry>>,
    private val acpClients: StateFlow<List<AcpClientConfig>?>,
    private val reportUnhandledError: (Throwable) -> Unit,
    private val connectionAvailable: () -> Boolean,
    initialName: String? = null,
    initialEnvironmentId: String? = null,
) : AgentTabViewModel {
    private val owner = SupervisorJob(scope.coroutineContext[Job])
    private val localScope = CoroutineScope(scope.coroutineContext + owner)
    private val initial = CompletableDeferred<Unit>()
    private var unarchived: Boolean = false
    private val mutableBinding = MutableStateFlow<RpcSessionBinding?>(null)
    private val mutableStatus = MutableStateFlow<SessionViewStatus>(SessionViewStatus.Loading)
    val binding: StateFlow<RpcSessionBinding?> = mutableBinding.asStateFlow()
    val status: StateFlow<SessionViewStatus> = mutableStatus.asStateFlow()
    private val mutableAgent = MutableStateFlow<AgentViewModel?>(null)
    override val agent: StateFlow<AgentViewModel?> = mutableAgent.asStateFlow()
    private val mutableEnvironmentId = MutableStateFlow(initialEnvironmentId?.trim().orEmpty())
    override val environmentId: StateFlow<String> = mutableEnvironmentId.asStateFlow()
    // Last-known read cache: recovery can withdraw the Agent/binding before publishing
    // the replacement. It must not blank the tab name or become a writable second truth.
    private val mutableSettings = MutableStateFlow(
        KodexAgentSettings(
            environmentId = initialEnvironmentId?.trim().orEmpty(),
            cwd = ".",
            name = initialName.orEmpty(),
            runner = AgentRunnerSettings.Responses(model = OpenAiModelId("placeholder")),
        ),
    )
    val settings: StateFlow<KodexAgentSettings> = mutableSettings.asStateFlow()
    override val name: StateFlow<String> = settings.projectState {
        it.name.ifBlank { "Agent #$agentId" }
    }
    override val lifecycle: StateFlow<PersistedSessionLifecycleState> =
        status.projectState { lifecycleStatus(it, isRoot = isRoot) }

    init {
        owner.invokeOnCompletion {
            mutableBinding.value = null
            mutableAgent.value?.close()
            mutableAgent.value = null
            mutableStatus.value = SessionViewStatus.Closed
            initial.cancel()
        }
        localScope.launch {
            try {
                coordinate()
            } finally {
                mutableBinding.value = null
                mutableAgent.value?.close()
                mutableAgent.value = null
                if (!owner.isActive) mutableStatus.value = SessionViewStatus.Closed
                initial.cancel()
            }
        }
    }

    val isInitiallyReady: Boolean get() = initial.isCompleted && !initial.isCancelled && owner.isActive

    suspend fun awaitReady() { initial.await(); owner.ensureActive() }

    /** Re-unarchives an already-open root Session asynchronously without blocking selection. */
    fun requestUnarchive() {
        if (!isRoot || !owner.isActive) return
        localScope.launch {
            try {
                backend.unarchiveSession(agentId)
                unarchived = true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (owner.isActive) reportUnhandledError(failure)
            }
        }
    }

    private suspend fun coordinate() {
        while (true) {
            currentCoroutineContext().ensureActive()
            mutableStatus.value = SessionViewStatus.Loading
            val failed = CompletableDeferred<Throwable>()
            val bindingJob = Job(owner)
            val handler = CoroutineExceptionHandler { _, error -> failed.complete(error) }
            val bindingScope = CoroutineScope(localScope.coroutineContext + bindingJob + handler)
            bindingJob.invokeOnCompletion { cause ->
                if (cause != null) failed.complete(cause)
            }
            var failure: Throwable? = null
            try {
                val next = withContext(bindingScope.coroutineContext) {
                    openBinding(agentId, bindingScope, failed) {
                        if (isRoot && unarchivesOnFirstOpen && !unarchived) {
                            backend.unarchiveSession(agentId)
                            unarchived = true
                        }
                    }
                }
                owner.ensureActive()
                bindingJob.ensureActive()
                val initialWorkspace = next.initialWorkspace ?: if (next.hasWorkspaceApi) next.getWorkspace() else null
                val resolvedEnv = initialWorkspace?.environmentId?.trim() ?: try {
                    backend.getSessionEnvironmentId(agentId).trim()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    mutableEnvironmentId.value
                }
                mutableEnvironmentId.value = resolvedEnv
                mutableSettings.value = next.settings.value
                bindingScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    next.settings.collect { mutableSettings.value = it }
                }
                mutableBinding.value = next
                val workspaceSyncCoordinator = if (next.hasWorkspaceApi) {
                    WorkspaceSyncCoordinator(
                        parentScope = bindingScope,
                        getWorkspace = next::getWorkspace,
                        openGroupChangesFlow = backend::getSessionGroupsNonceFlow,
                        latestIndex = next.latestIndex,
                        isCurrentBinding = { isOpenBinding(next) },
                        onTerminalFailure = { terminal -> failed.complete(terminal) },
                    )
                } else {
                    null
                }
                val nextAgent = createRpcAgentViewModel(
                    next,
                    bindingScope,
                    models,
                    reportUnhandledError,
                    mutableEnvironmentId,
                    environments,
                    providerCatalog = providerCatalogs,
                    acpClients = acpClients,
                    initialWorkspace = initialWorkspace,
                    onWorkspaceUpdated = { updated ->
                        if (isOpenBinding(next)) {
                            mutableEnvironmentId.value = updated.environmentId.trim()
                        }
                    },
                    workspaceSyncState = workspaceSyncCoordinator?.syncState ?: defaultAgentWorkspaceSyncState(),
                    onRetryWorkspaceSync = { workspaceSyncCoordinator?.retryWorkspaceSync() },
                    onWorkspaceReadSuccess = { workspaceSyncCoordinator?.reportExternalWorkspaceReadSuccess() },
                    onWorkspaceReadFailure = { error, startedGeneration ->
                        workspaceSyncCoordinator?.reportExternalWorkspaceReadFailure(error, startedGeneration)
                    },
                )
                if (workspaceSyncCoordinator != null) {
                    workspaceSyncCoordinator.start(nextAgent)
                } else {
                    bindingScope.launch {
                        // Directory settings and the root binding are stored separately. In particular,
                        // a move to the same path on another daemon need not change the settings value.
                        backend.getSessionGroupsNonceFlow().drop(1).collect {
                            mutableEnvironmentId.value = backend.getSessionEnvironmentId(agentId).trim()
                        }
                    }
                }
                owner.ensureActive()
                mutableAgent.value = nextAgent
                mutableStatus.value = SessionViewStatus.Ready
                initial.complete(Unit)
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
            when (val reason = requireNotNull(failure).remoteReason()) {
                is AgentNotActive, is SessionNotActive -> delay(50)
                is BackendConnectionLost -> {
                    mutableStatus.value = SessionViewStatus.Loading
                    do { delay(50) } while (!connectionAvailable())
                }
                is AgentNotFound, is SessionNotFound -> {
                    mutableStatus.value = SessionViewStatus.Missing
                    initial.completeExceptionally(if (isRoot && reason is AgentNotFound) SessionNotFound() else reason)
                    awaitCancellation()
                }
                else -> {
                    mutableStatus.value = SessionViewStatus.Failed(reason)
                    if (isInitiallyReady) reportUnhandledError(reason)
                    initial.completeExceptionally(reason)
                    awaitCancellation()
                }
            }
        }
    }

    /** Root and child use the same binding, renewal cadence, and connection admission. */
    private suspend fun openBinding(
        agentId: AgentId, scope: CoroutineScope, failed: CompletableDeferred<Throwable>,
        afterActivation: suspend () -> Unit = {},
    ): RpcSessionBinding = backend.openBinding(agentId, scope, connectionAvailable, afterActivation) { failed.complete(it) }

    fun isOpenBinding(target: RpcSessionBinding): Boolean = owner.isActive && binding.value === target

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun observeCompletionAnchor(childAgentId: AgentId): Flow<Boolean> =
        binding.flatMapLatest { captured -> flow {
            emit(false)
            if (captured != null) {
                emitAll(captured.storage.observeSubagentCompletionAnchor(childAgentId) { isOpenBinding(captured) })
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
        val found = findSubagentReturnAnchor(captured.storage, childAgentId, type, isBound = ::stillCurrent)
            as? SubagentReturnAnchorResult.Found ?: return
        currentCoroutineContext().ensureActive()
        if (stillCurrent() && captured.storage.cacheNonce.value == found.cacheNonce) {
            source.history.requestScrollToAnchor(found.index, found.cacheNonce, ::stillCurrent)
        }
    }

    fun current(): RpcSessionBinding {
        owner.ensureActive()
        check(status.value == SessionViewStatus.Ready) { "Agent view is not ready: ${status.value}" }
        return requireNotNull(binding.value).also { it.ensureActive() }
    }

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
    actual override val agent: StateFlow<AgentViewModel?> get() = rootAgent

    internal val isInitiallyReady: Boolean get() = tab.isInitiallyReady
    internal suspend fun awaitReady(): Unit = tab.awaitReady()
    public actual fun current(): RpcSessionBinding = tab.current()

    private fun currentAgent(): AgentViewModel {
        val activeBinding = current()
        return requireNotNull(rootAgent.value).also { check(it.settings === activeBinding.settings) }
    }

    actual override suspend fun readCreatedAt(): Instant? = current().readCreatedAt()
    actual override suspend fun readUpdatedAt(): Instant? = current().readUpdatedAt()

    actual override suspend fun rename(name: String): Unit = currentAgent().rename(name.trim())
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

private fun lifecycleStatus(status: SessionViewStatus, isRoot: Boolean): PersistedSessionLifecycleState =
    when (status) {
        SessionViewStatus.Loading -> PersistedSessionLifecycleState.Loading
        SessionViewStatus.Ready -> PersistedSessionLifecycleState.Open
        SessionViewStatus.Missing -> PersistedSessionLifecycleState.Failed(if (isRoot) "Session no longer exists." else "Agent no longer exists.")
        is SessionViewStatus.Failed -> PersistedSessionLifecycleState.Failed(status.cause.businessDetailOr("Agent view failed."))
        SessionViewStatus.Closed -> PersistedSessionLifecycleState.Closed
    }

private fun Throwable.remoteReason(): Throwable {
    var value = this
    while (value is CancellationException && value.cause != null && value.cause !== value) {
        value = requireNotNull(value.cause)
    }
    return value.toKnownSessionRejectionOrNull() ?: value
}

/**
 * Per-tab coordinator isolating background workspace reads (`A35`) and per-tab group-change
 * notifications (`G39`) inside the active binding's lifetime without tearing down the tab on
 * transient or auxiliary failures.
 */
private class WorkspaceSyncCoordinator(
    parentScope: CoroutineScope,
    private val getWorkspace: suspend () -> AgentWorkspaceSnapshot,
    private val openGroupChangesFlow: () -> Flow<Long>,
    private val latestIndex: StateFlow<Int>,
    private val isCurrentBinding: () -> Boolean,
    private val onTerminalFailure: (Throwable) -> Unit,
) {
    private sealed interface G39State {
        data class Active(val subscriptionId: Long) : G39State
        data class Reopening(val subscriptionId: Long, val recoveryEpoch: Long) : G39State
        data class Stopped(val failure: AgentWorkspaceSyncState.Unsynced) : G39State
    }

    private val coordinatorJob = SupervisorJob(parentScope.coroutineContext[Job])
    private val coordinatorScope = CoroutineScope(
        parentScope.coroutineContext.minusKey(CoroutineExceptionHandler) +
            coordinatorJob +
            CoroutineExceptionHandler { _, _ -> },
    )
    private val stateMutex = Mutex()
    private val mutableSyncState = MutableStateFlow<AgentWorkspaceSyncState>(AgentWorkspaceSyncState.Synced)
    val syncState: StateFlow<AgentWorkspaceSyncState> = mutableSyncState.asStateFlow()

    private lateinit var targetAgent: RpcAgentViewModel
    private var g39State: G39State = G39State.Active(subscriptionId = 1L)
    private var nextG39SubscriptionId: Long = 1L

    private var a35Failure: AgentWorkspaceSyncState.Unsynced? = null
    private var a35Job: Job? = null
    private var a35RefreshPending: Boolean = false
    private var manualRecoveryInFlight: Boolean = false
    private var recoveryEpoch: Long = 0L
    private var a35StartedForRecoveryEpoch: Long = 0L

    fun start(agent: RpcAgentViewModel) {
        targetAgent = agent
        launchG39Collector(subscriptionId = 1L, isResubscribe = false, start = CoroutineStart.DEFAULT)
        coordinatorScope.launch {
            latestIndex.drop(1).collect {
                onChangeNotification()
            }
        }
    }

    fun retryWorkspaceSync() {
        if (!coordinatorJob.isActive || !isCurrentBinding()) return
        coordinatorScope.launch(start = CoroutineStart.UNDISPATCHED) {
            handleManualRetry()
        }
    }

    suspend fun reportExternalWorkspaceReadSuccess() {
        stateMutex.withLock {
            if (!coordinatorJob.isActive) return
            a35Failure = null
            publishSyncStateLocked()
        }
    }

    suspend fun reportExternalWorkspaceReadFailure(error: Throwable, startedGeneration: Long) {
        val fatal = classifyFatalWorkspaceReadFailure(error)
        if (fatal != null) {
            onTerminalFailure(fatal)
            return
        }
        val currentGeneration = targetAgent.currentWorkspaceGeneration()
        stateMutex.withLock {
            if (!coordinatorJob.isActive) return
            if (currentGeneration == startedGeneration) {
                a35Failure = error.toWorkspaceSyncUnsynced("Workspace refresh failed")
                publishSyncStateLocked()
            }
        }
    }

    private suspend fun handleManualRetry() {
        var g39SubIdToLaunch: Long? = null
        var a35ToStart: Job? = null
        stateMutex.withLock {
            if (!coordinatorJob.isActive || !isCurrentBinding()) return
            if (manualRecoveryInFlight) return
            manualRecoveryInFlight = true
            recoveryEpoch += 1L
            val epoch = recoveryEpoch
            if (g39State is G39State.Stopped) {
                nextG39SubscriptionId += 1L
                val subId = nextG39SubscriptionId
                g39State = G39State.Reopening(subId, epoch)
                g39SubIdToLaunch = subId
            }
            if (a35Job == null) {
                val created = createLazyA35Job()
                a35Job = created
                a35ToStart = created
            }
            a35StartedForRecoveryEpoch = epoch
            publishSyncStateLocked()
        }
        g39SubIdToLaunch?.let { subId ->
            launchG39Collector(subscriptionId = subId, isResubscribe = true, start = CoroutineStart.UNDISPATCHED)
        }
        a35ToStart?.start()
    }

    private fun launchG39Collector(
        subscriptionId: Long,
        isResubscribe: Boolean,
        start: CoroutineStart,
    ): Job = coordinatorScope.launch(start = start) {
        var receivedFirstFrame = false
        try {
            openGroupChangesFlow().collect {
                currentCoroutineContext().ensureActive()
                if (!receivedFirstFrame) {
                    receivedFirstFrame = true
                    if (isResubscribe) {
                        onG39ResubscribeFirstFrame(subscriptionId)
                    }
                } else {
                    onChangeNotification()
                }
            }
            currentCoroutineContext().ensureActive()
            onG39Stopped(
                subscriptionId = subscriptionId,
                failure = AgentWorkspaceSyncState.Unsynced(detail = "Workspace change notifications stopped."),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            onG39Stopped(
                subscriptionId = subscriptionId,
                failure = failure.toWorkspaceSyncUnsynced("Workspace change notifications stopped"),
            )
        }
    }

    private suspend fun onG39ResubscribeFirstFrame(subscriptionId: Long) {
        var jobToStart: Job? = null
        stateMutex.withLock {
            val current = g39State as? G39State.Reopening ?: return
            if (current.subscriptionId != subscriptionId) return
            g39State = G39State.Active(subscriptionId)
            val alreadyCoveredByRecovery = a35StartedForRecoveryEpoch == current.recoveryEpoch
            if (a35Job == null && !alreadyCoveredByRecovery) {
                val created = createLazyA35Job()
                a35Job = created
                jobToStart = created
            }
            maybeFinishManualRecoveryLocked()
            publishSyncStateLocked()
        }
        jobToStart?.start()
    }

    private suspend fun onG39Stopped(
        subscriptionId: Long,
        failure: AgentWorkspaceSyncState.Unsynced,
    ) {
        stateMutex.withLock {
            val currentId = when (val state = g39State) {
                is G39State.Active -> state.subscriptionId
                is G39State.Reopening -> state.subscriptionId
                is G39State.Stopped -> return
            }
            if (currentId != subscriptionId) return
            g39State = G39State.Stopped(failure)
            maybeFinishManualRecoveryLocked()
            publishSyncStateLocked()
        }
    }

    private suspend fun onChangeNotification() {
        var jobToStart: Job? = null
        stateMutex.withLock {
            if (!coordinatorJob.isActive || !isCurrentBinding()) return
            if (a35Job != null) {
                a35RefreshPending = true
            } else {
                val created = createLazyA35Job()
                a35Job = created
                jobToStart = created
            }
        }
        jobToStart?.start()
    }

    private fun createLazyA35Job(): Job =
        coordinatorScope.launch(start = CoroutineStart.LAZY) {
            try {
                while (true) {
                    currentCoroutineContext().ensureActive()
                    if (!isCurrentBinding()) break
                    val startedGeneration = targetAgent.currentWorkspaceGeneration()
                    try {
                        val refreshed = getWorkspace()
                        currentCoroutineContext().ensureActive()
                        if (!isCurrentBinding()) break
                        targetAgent.applyWorkspaceReadIfCurrent(refreshed, startedGeneration)
                        val shouldContinue = stateMutex.withLock {
                            a35Failure = null
                            if (a35RefreshPending) {
                                a35RefreshPending = false
                                true
                            } else {
                                a35Job = null
                                maybeFinishManualRecoveryLocked()
                                publishSyncStateLocked()
                                false
                            }
                        }
                        if (!shouldContinue) break
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        currentCoroutineContext().ensureActive()
                        val fatal = classifyFatalWorkspaceReadFailure(error)
                        if (fatal != null) {
                            stateMutex.withLock {
                                a35RefreshPending = false
                                a35Job = null
                                manualRecoveryInFlight = false
                            }
                            onTerminalFailure(fatal)
                            break
                        }
                        val currentGeneration = targetAgent.currentWorkspaceGeneration()
                        val shouldContinue = stateMutex.withLock {
                            if (currentGeneration == startedGeneration) {
                                a35Failure = error.toWorkspaceSyncUnsynced("Workspace refresh failed")
                            }
                            if (a35RefreshPending) {
                                a35RefreshPending = false
                                true
                            } else {
                                a35Job = null
                                maybeFinishManualRecoveryLocked()
                                publishSyncStateLocked()
                                false
                            }
                        }
                        if (!shouldContinue) break
                    }
                }
            } finally {
                if (coordinatorJob.isActive) {
                    withContext(NonCancellable) {
                        stateMutex.withLock {
                            if (a35Job === currentCoroutineContext()[Job]) {
                                a35Job = null
                                a35RefreshPending = false
                                maybeFinishManualRecoveryLocked()
                                publishSyncStateLocked()
                            }
                        }
                    }
                }
            }
        }

    private fun maybeFinishManualRecoveryLocked() {
        if (manualRecoveryInFlight && g39State !is G39State.Reopening && a35Job == null && !a35RefreshPending) {
            manualRecoveryInFlight = false
        }
    }

    private fun publishSyncStateLocked() {
        if (manualRecoveryInFlight) {
            mutableSyncState.value = AgentWorkspaceSyncState.Refreshing
            return
        }
        val failure = a35Failure ?: (g39State as? G39State.Stopped)?.failure
        mutableSyncState.value = failure ?: AgentWorkspaceSyncState.Synced
    }
}

private fun classifyFatalWorkspaceReadFailure(error: Throwable): Throwable? {
    if (error is AgentNotFound || error is SessionNotFound || error is AgentNotActive || error is SessionNotActive) {
        return error
    }
    val reported = (error as? BusinessCallException)?.failure as? BusinessCallFailure.Reported ?: return null
    return when (reported.error.code) {
        BusinessErrorCode.AGENT_NOT_FOUND -> AgentNotFound()
        BusinessErrorCode.SESSION_NOT_FOUND -> SessionNotFound()
        BusinessErrorCode.AGENT_NOT_ACTIVE -> AgentNotActive()
        BusinessErrorCode.UNAUTHENTICATED,
        BusinessErrorCode.FORBIDDEN,
        -> error
        else -> null
    }
}

private fun Throwable.toWorkspaceSyncUnsynced(fallbackPrefix: String): AgentWorkspaceSyncState.Unsynced {
    val callFailure = (this as? BusinessCallException)?.failure
    return when (callFailure) {
        is BusinessCallFailure.Reported -> {
            val code = callFailure.error.code.name
            val requestId = callFailure.error.requestId.trim().takeIf(String::isNotBlank)
            val label = code.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() }
            val detail = buildString {
                append(fallbackPrefix)
                append(" (")
                append(label)
                if (requestId != null) {
                    append(", request ")
                    append(requestId)
                }
                append(").")
            }
            AgentWorkspaceSyncState.Unsynced(
                detail = detail,
                errorCode = code,
                requestId = requestId,
            )
        }
        BusinessCallFailure.Unconfirmed -> AgentWorkspaceSyncState.Unsynced(
            detail = "$fallbackPrefix (Unconfirmed).",
            errorCode = "UNCONFIRMED",
            requestId = null,
        )
        BusinessCallFailure.NotSent -> AgentWorkspaceSyncState.Unsynced(
            detail = "$fallbackPrefix (Not sent).",
            errorCode = "NOT_SENT",
            requestId = null,
        )
        BusinessCallFailure.Transient -> AgentWorkspaceSyncState.Unsynced(
            detail = "$fallbackPrefix (Transient).",
            errorCode = "TRANSIENT",
            requestId = null,
        )
        null -> AgentWorkspaceSyncState.Unsynced(
            detail = "$fallbackPrefix.",
            errorCode = null,
            requestId = null,
        )
    }
}

private fun legacySessionViewsBackend(services: RpcServices): SessionViewsBackend = object : SessionViewsBackend {
    override suspend fun unarchiveSession(rootAgentId: AgentId) = services.global.unarchiveSession(rootAgentId)
    override suspend fun isRootAgent(agentId: AgentId): Boolean = services.global.isRootAgent(agentId)
    override suspend fun archiveSession(rootAgentId: AgentId) = services.global.archiveSession(rootAgentId)
    override suspend fun deleteSession(rootAgentId: AgentId): Boolean = services.global.deleteSession(rootAgentId)
    override suspend fun getSessionEnvironmentId(agentId: AgentId): String =
        services.global.getSessionEnvironmentId(agentId)
    override fun getSessionGroupsNonceFlow(): Flow<Long> = services.global.getSessionGroupsNonceFlow()
    override suspend fun validateDirectory(query: DirectoryQuery): DirectoryValidationResult =
        services.global.validateDirectory(query)
    override suspend fun createSession(
        cwd: String,
        environmentId: String,
        providerId: String?,
        acpClientConfigId: String?,
        acpConfigOverrides: Map<String, String>,
    ): AgentId = services.global.createSession(cwd, environmentId, providerId, acpClientConfigId, acpConfigOverrides)
    override suspend fun openBinding(
        agentId: AgentId,
        scope: CoroutineScope,
        connectionAvailable: () -> Boolean,
        afterActivation: suspend () -> Unit,
        invalidate: (Throwable) -> Unit,
    ): RpcSessionBinding {
        services.runtime.keepAgentAlive(agentId)
        scope.launch {
            while (true) {
                delay(20_000)
                if (connectionAvailable()) {
                    try { services.runtime.keepAgentAlive(agentId) }
                    catch (failure: Throwable) {
                        currentCoroutineContext().ensureActive()
                        if (connectionAvailable()) throw failure
                    }
                }
            }
        }
        return coroutineScope {
            val unarchiveDeferred = async { afterActivation() }
            val bindingDeferred = async { RpcSessionBinding.create(services, scope, agentId = agentId, invalidate = invalidate) }
            unarchiveDeferred.await()
            bindingDeferred.await()
        }
    }
}
