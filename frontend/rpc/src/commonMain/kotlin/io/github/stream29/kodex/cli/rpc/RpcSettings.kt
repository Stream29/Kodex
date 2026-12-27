@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.rpc

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.app.mcpsettings.McpWriteFailureTarget
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SidebarWidthRequests
import io.github.stream29.kodex.frontend.component.sessioncatalog.viewmodel.contract.createTrailingRefreshScheduler
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.SettingsOperationFailure
import io.github.stream29.kodex.app.settings.contract.SharedPreferencesOperationFeedback
import io.github.stream29.kodex.app.settings.contract.toSettingsOperationFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SettingsScope
import io.github.stream29.kodex.cli.settings.ToolWindowSide
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.eventing.state.SuspendMutableStateFlow
import io.github.stream29.kodex.eventing.state.asSuspendMutableStateFlow
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.SharedSettingsSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

public actual class RpcGlobalSettings private constructor(
    private val rpc: GlobalBusiness,
    private val mutableSharedSnapshots: MutableStateFlow<SharedSettingsSnapshot>,
    private val runtime: StateFlow<RuntimeSettings>,
    public actual val providerCatalogs: StateFlow<List<ProviderCatalogEntry>>,
    public actual val mcp: StateFlow<List<McpManagedServerState>>,
    public actual val environments: StateFlow<List<EnvironmentDescriptor>>,
    private val widths: MutableStateFlow<SidebarWidthRequests>,
    private val localScope: CoroutineScope,
    private val owner: Job,
    private val notifications: RpcReconnectNotifications = RpcReconnectNotifications(),
    private val onUnhandledOperationFailure: ((Throwable) -> Unit)? = null,
) : AutoCloseable {
    internal val sharedSnapshots = mutableSharedSnapshots.asStateFlow()

    internal fun publishSharedSettings(snapshot: SharedSettingsSnapshot): SharedSettingsSnapshot {
        if (!owner.isActive) return snapshot
        return mutableSharedSnapshots.updateAndGet { mergeSharedSettings(it, snapshot) }
    }

    internal val newSessionDefaults: StateFlow<KodexNewSessionSettings> =
        runtime.projectState { it.newSession }

    public actual val settings: SuspendMutableStateFlow<BackendSettings> by lazy {
        runtime
            .map { it.backend }
            .stateIn(localScope, SharingStarted.Eagerly, runtime.value.backend)
            .asSuspendMutableStateFlow(::compareAndSetBackendSettings)
    }

    private suspend fun compareAndSetBackendSettings(
        expect: BackendSettings,
        update: BackendSettings,
    ): Boolean {
        owner.ensureActive()
        val snapshot = sharedSnapshots.value
        val entries = providerCatalogs.value
        if (RuntimeSettings(snapshot, entries).backend != expect) return false
        if (expect == update) return true
        val receipt = rpc.compareAndSetUserSettings(snapshot.userSettingsEdit(expect, update, entries)) ?: return false
        publishSharedSettings(receipt)
        return true
    }

    /**
     * One editing intent keeps its target's initial value. Only false is retried; a lost response,
     * cancellation, or expired owner is never interpreted as permission to replay a write.
     */
    internal suspend fun <F> editField(
        select: (KodexNewSessionSettings) -> F,
        replace: (KodexNewSessionSettings) -> KodexNewSessionSettings,
        checkOwner: () -> Unit = {},
    ): Boolean {
        val initial = select(newSessionDefaults.value)
        while (true) {
            currentCoroutineContext().ensureActive()
            checkOwner()
            ensureActive()
            val frame = runtime.value
            if (select(frame.newSession) != initial) return false
            val expect = frame.backend
            if (compareAndSetBackendSettings(expect, expect.copy(newSession = replace(expect.newSession)))) return true
            delay(50)
        }
    }
    public actual val providers: StateFlow<List<ProviderSummary>> =
        providerCatalogs.projectState { entries -> entries.map { it.provider } }

    private data class AcpClientsSnapshot(
        val epoch: Long = 0L,
        val floorEpoch: Long = 0L,
        val draftEpoch: Long = 0L,
        val clients: List<AcpClientConfig>? = null,
        val draftClients: List<AcpClientConfig>? = null,
        val probedOptionEpochs: Map<String, Long> = emptyMap(),
    )

    private val mutableAcpClientsState = MutableStateFlow(AcpClientsSnapshot())
    /** Null until ACP client configs have been loaded at least once. */
    internal val acpClientsOrNull: StateFlow<List<AcpClientConfig>?> =
        mutableAcpClientsState.projectState { it.clients }
    internal val acpClients: StateFlow<List<AcpClientConfig>> = acpClientsOrNull.projectState { it.orEmpty() }
    internal val draftAcpClientsOrNull: StateFlow<List<AcpClientConfig>?> =
        mutableAcpClientsState.projectState { it.draftClients }

    private fun nextAcpClientsEpoch(): Long {
        var claimed = 0L
        mutableAcpClientsState.update { state ->
            claimed = state.epoch + 1L
            state.copy(epoch = claimed)
        }
        return claimed
    }

    private fun settleAcpClientsListSuccess(
        readEpoch: Long,
        fetched: List<AcpClientConfig>,
        forDraft: Boolean,
    ) {
        mutableAcpClientsState.update { state ->
            if (readEpoch > state.floorEpoch) {
                val (mergedGlobal, remainingProbeEpochs) = mergeGlobalWithProtectedProbes(
                    currentGlobal = state.clients,
                    fetched = fetched,
                    probedOptionEpochs = state.probedOptionEpochs,
                    readEpoch = readEpoch,
                )
                if (readEpoch > state.draftEpoch) {
                    state.copy(
                        floorEpoch = readEpoch,
                        draftEpoch = readEpoch,
                        clients = mergedGlobal,
                        draftClients = fetched,
                        probedOptionEpochs = remainingProbeEpochs,
                    )
                } else {
                    state.copy(
                        floorEpoch = readEpoch,
                        clients = mergedGlobal,
                        probedOptionEpochs = remainingProbeEpochs,
                    )
                }
            } else if (forDraft && readEpoch > state.draftEpoch) {
                state.copy(
                    draftEpoch = readEpoch,
                    draftClients = state.draftClients ?: emptyList(),
                )
            } else {
                state
            }
        }
    }

    private fun settleDraftAcpClientsFailure(readEpoch: Long) {
        mutableAcpClientsState.update { state ->
            if (readEpoch > state.draftEpoch) {
                state.copy(draftEpoch = readEpoch, draftClients = emptyList())
            } else {
                state
            }
        }
    }

    internal fun applySavedAcpClient(saved: AcpClientConfig) {
        mutableAcpClientsState.update { state ->
            val nextEpoch = state.epoch + 1L
            val current = state.clients.orEmpty()
            val updated = (current.filterNot { it.id == saved.id } + saved)
                .sortedWith(compareBy<AcpClientConfig> { it.name }.thenBy { it.id })
            state.copy(
                epoch = nextEpoch,
                floorEpoch = nextEpoch,
                clients = updated,
                probedOptionEpochs = emptyMap(),
            )
        }
    }

    internal fun applyDeletedAcpClient(clientId: String) {
        mutableAcpClientsState.update { state ->
            val nextEpoch = state.epoch + 1L
            state.copy(
                epoch = nextEpoch,
                floorEpoch = nextEpoch,
                clients = state.clients?.filterNot { it.id == clientId },
                draftClients = state.draftClients?.filterNot { it.id == clientId },
                probedOptionEpochs = emptyMap(),
            )
        }
    }

    internal fun applyProbedAcpClient(probed: AcpClientConfig) {
        mutableAcpClientsState.update { state ->
            val current = state.clients ?: return@update state
            val index = current.indexOfFirst { it.id == probed.id }
            if (index < 0) return@update state
            val existing = current[index]
            if (!existing.sameLaunchIdentity(probed)) return@update state
            val nextEpoch = state.epoch + 1L
            val updated = current.toMutableList().apply {
                set(index, existing.copy(cachedConfigOptions = probed.cachedConfigOptions))
            }
            state.copy(
                epoch = nextEpoch,
                clients = updated,
                probedOptionEpochs = state.probedOptionEpochs + (probed.id to nextEpoch),
            )
        }
    }

    internal suspend fun listAcpClientConfigs(
        rpc: GlobalBusiness,
        forDraft: Boolean = false,
    ): List<AcpClientConfig> {
        val readEpoch = nextAcpClientsEpoch()
        val clients = try {
            rpc.listAcpClientConfigs()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (forDraft && currentCoroutineContext().isActive && owner.isActive) {
                settleDraftAcpClientsFailure(readEpoch)
            }
            throw failure
        }
        currentCoroutineContext().ensureActive()
        if (owner.isActive) {
            settleAcpClientsListSuccess(readEpoch, clients, forDraft = forDraft)
        }
        return clients
    }

    internal fun refreshAcpClientsAsync(rpc: GlobalBusiness) {
        if (!owner.isActive) return
        val readEpoch = nextAcpClientsEpoch()
        localScope.launch {
            try {
                val clients = rpc.listAcpClientConfigs()
                currentCoroutineContext().ensureActive()
                if (owner.isActive) {
                    settleAcpClientsListSuccess(readEpoch, clients, forDraft = false)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                reportOperationFailure("Could not refresh ACP clients", failure, visible = false)
            }
        }
    }

    private fun startAcpClientAutoRefresh(
        rpc: GlobalBusiness,
        notifications: RpcReconnectNotifications,
        backoffJitter: () -> Double,
    ) {
        if (notifications.isStopped || !owner.isActive) return
        val autoRefreshJob = Job(owner)
        val autoRefreshScope = CoroutineScope(localScope.coroutineContext + autoRefreshJob)
        val scheduler = createTrailingRefreshScheduler(
            scope = autoRefreshScope,
            window = Duration.ZERO,
            initialActive = true,
            initialDirty = false,
        ) {
            val backoff = SessionRecoveryBackoff(1.seconds, jitter = backoffJitter)
            while (!notifications.isStopped && owner.isActive) {
                try {
                    val readEpoch = nextAcpClientsEpoch()
                    val clients = rpc.listAcpClientConfigs()
                    currentCoroutineContext().ensureActive()
                    if (owner.isActive && !notifications.isStopped) {
                        settleAcpClientsListSuccess(readEpoch, clients, forDraft = false)
                    }
                    break
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (notifications.upgradeQuiesced.value || failure.hasBusinessErrorCode(BusinessErrorCode.UPGRADE_REQUIRED)) {
                        break
                    }
                    if (failure.hasBusinessErrorCode(BusinessErrorCode.UNAUTHENTICATED)) {
                        notifications.onAuthExpired(failure)
                        break
                    }
                    reportOperationFailure("Could not load ACP clients", failure, visible = false)
                    if (!failure.isRetryableRpcRead() || notifications.isStopped) break
                    notifications.waitForRetry(backoff.next())
                }
            }
        }
        autoRefreshScope.launch(start = CoroutineStart.UNDISPATCHED) {
            environments
                .map(::projectAcpRefreshTopology)
                .distinctUntilChanged()
                .collect { scheduler.requestRefresh() }
        }
        localScope.launch(start = CoroutineStart.UNDISPATCHED) {
            notifications.awaitStop()
            scheduler.close()
            autoRefreshJob.cancel()
        }
    }

    internal val requestedSidebarWidths = widths.asStateFlow()
    public actual val sidebarWidths: StateFlow<Pair<Int, Int>> =
        requestedSidebarWidths.projectState { it.left.roundToInt() to it.right.roundToInt() }
    private data class SharedFailureOrigin(
        val adapter: Any,
        val scope: SettingsScope,
    )

    private class OperationFailureSlot(
        val epoch: Long = 0L,
        val failure: SettingsOperationFailure? = null,
        val sharedOrigin: SharedFailureOrigin? = null,
    )

    private val mutableFailureSlot = MutableStateFlow(OperationFailureSlot())
    internal val operationFailure: StateFlow<SettingsOperationFailure?> =
        mutableFailureSlot.projectState { it.failure }

    internal fun sharedFailureScope(adapter: Any): StateFlow<SettingsScope?> =
        mutableFailureSlot.projectState { slot ->
            slot.sharedOrigin?.takeIf { it.adapter === adapter && slot.failure != null }?.scope
        }

    internal fun captureSharedFailureReporter(
        adapter: Any,
        scope: SettingsScope?,
        isVisible: (SettingsScope) -> Boolean,
        resolveVisibleScope: () -> SettingsScope?,
        showConflictToast: (String) -> Unit,
    ): SharedPreferencesOperationFeedback {
        val capturedSlot = mutableFailureSlot.value
        val clearScope = if (scope != null) scope.takeIf(isVisible) else resolveVisibleScope()
        val publishScope = scope?.takeIf(isVisible)
        val publishOrigin = publishScope?.let { SharedFailureOrigin(adapter, it) }
        return object : SharedPreferencesOperationFeedback {
            override fun accepted() {
                val targetScope = clearScope ?: return
                val currentOrigin = capturedSlot.sharedOrigin
                if (capturedSlot.failure == null || currentOrigin == null ||
                    currentOrigin.adapter !== adapter || currentOrigin.scope != targetScope
                ) {
                    return
                }
                if (!isVisible(targetScope)) return
                mutableFailureSlot.compareAndSet(
                    capturedSlot,
                    OperationFailureSlot(epoch = capturedSlot.epoch),
                )
            }

            override fun failed(operation: String, error: Throwable?) {
                if (error is CancellationException) return
                if (error != null && (
                        error.hasBusinessErrorCode(BusinessErrorCode.UPGRADE_REQUIRED) ||
                            error.hasBusinessErrorCode(BusinessErrorCode.UNAUTHENTICATED)
                    )
                ) {
                    forwardStoppedOrUnhandled(error)
                    return
                }
                if (notifications.isStopped) {
                    if (error != null) forwardStoppedOrUnhandled(error)
                    return
                }
                val failure = error?.toSettingsOperationFailure(operation)
                    ?: SettingsOperationFailure(operation = operation, message = SharedConflictReviewMessage)
                var published = false
                if (publishScope != null && publishOrigin != null) {
                    val next = OperationFailureSlot(
                        epoch = capturedSlot.epoch,
                        failure = failure,
                        sharedOrigin = publishOrigin,
                    )
                    while (true) {
                        val current = mutableFailureSlot.value
                        if (current.epoch != capturedSlot.epoch || current.failure != null || !isVisible(publishScope)) {
                            break
                        }
                        if (mutableFailureSlot.compareAndSet(current, next)) {
                            published = true
                            break
                        }
                    }
                }
                if (published) {
                    if (error != null) SettingsOperationLogger.error(error) { failure.displayText() }
                    else SettingsOperationLogger.warn { failure.displayText() }
                } else if (error != null) {
                    val fallback = onUnhandledOperationFailure
                    if (fallback != null) {
                        fallback(error)
                    } else {
                        SettingsOperationLogger.error(error) { failure.displayText() }
                    }
                } else {
                    SettingsOperationLogger.warn { failure.displayText() }
                    showConflictToast("$operation. $SharedConflictReviewMessage")
                }
            }
        }
    }

    private fun forwardStoppedOrUnhandled(error: Throwable) {
        val fallback = onUnhandledOperationFailure
        if (fallback != null) {
            fallback(error)
        } else if (error.hasBusinessErrorCode(BusinessErrorCode.UNAUTHENTICATED)) {
            notifications.onAuthExpired(error)
        }
    }

    public actual fun ensureActive(): Unit = owner.ensureActive()

    internal fun captureMcpWriteFailure(operation: String): (Throwable, McpWriteFailureTarget) -> Unit {
        val epoch = mutableFailureSlot.value.epoch
        return { error, target ->
            reportMcpWriteFailure(operation, error) { failure ->
                when (target) {
                    is McpWriteFailureTarget.Inline -> target.publish(failure.displayText())
                    McpWriteFailureTarget.Banner -> {
                        val current = mutableFailureSlot.value
                        current.epoch == epoch && current.failure == null && current.sharedOrigin == null &&
                            mutableFailureSlot.compareAndSet(current, OperationFailureSlot(epoch, failure))
                    }
                    McpWriteFailureTarget.Application -> false
                }
            }
        }
    }

    internal fun reportUnhandledMcpWrite(error: Throwable) {
        reportMcpWriteFailure("MCP settings write failed", error) { false }
    }

    // Also called from a receipt completion handler. A throwing host must not stop the worker
    // or trigger another delivery after a possibly successful publication.
    private inline fun reportMcpWriteFailure(
        operation: String,
        error: Throwable,
        publish: (SettingsOperationFailure) -> Boolean,
    ) {
        if (error is CancellationException) return
        try {
            if (notifications.isStopped || error.hasBusinessErrorCode(BusinessErrorCode.UNAUTHENTICATED) ||
                error.hasBusinessErrorCode(BusinessErrorCode.UPGRADE_REQUIRED)
            ) {
                forwardStoppedOrUnhandled(error)
                return
            }
            val failure = error.toSettingsOperationFailure(operation)
            val fallback = onUnhandledOperationFailure
            if (publish(failure) || fallback == null) {
                SettingsOperationLogger.error(error) { failure.displayText() }
            } else {
                fallback(error)
            }
        } catch (reportError: Throwable) {
            runCatching {
                SettingsOperationLogger.error(reportError) {
                    "Could not report ${error.toSettingsOperationFailure(operation).displayText()}"
                }
            }
        }
    }

    internal fun reportOperationFailure(
        operation: String,
        error: Throwable,
        visible: Boolean = true,
        fallbackToUnhandled: Boolean = false,
    ) {
        if (error is CancellationException) return
        if (notifications.upgradeQuiesced.value || error.hasBusinessErrorCode(BusinessErrorCode.UPGRADE_REQUIRED)) return
        if (visible) {
            val failure = error.toSettingsOperationFailure(operation)
            SettingsOperationLogger.error(error) { failure.displayText() }
            mutableFailureSlot.update { OperationFailureSlot(epoch = it.epoch, failure = failure, sharedOrigin = null) }
        } else if (fallbackToUnhandled) {
            val fallback = onUnhandledOperationFailure
            if (fallback != null) {
                fallback(error)
            } else {
                val failure = error.toSettingsOperationFailure(operation)
                SettingsOperationLogger.error(error) { failure.displayText() }
            }
        } else {
            val failure = error.toSettingsOperationFailure(operation)
            SettingsOperationLogger.error(error) { failure.displayText() }
        }
    }

    internal fun dismissOperationFailure() {
        mutableFailureSlot.update { OperationFailureSlot(epoch = it.epoch + 1L) }
    }

    public actual fun resizeSidebars(left: Int, right: Int) {
        ensureActive()
        require(left >= 0 && right >= 0)
        widths.value = SidebarWidthRequests(left.toDouble(), right.toDouble())
    }

    internal fun resizeSidebars(left: Double, right: Double) {
        ensureActive()
        require(left.isFinite() && left >= 0 && right.isFinite() && right >= 0)
        widths.value = SidebarWidthRequests(left, right)
    }

    internal fun resizeSidebar(side: ToolWindowSide, columns: Double) {
        ensureActive()
        require(columns.isFinite() && columns >= 0)
        widths.update {
            when (side) {
                ToolWindowSide.Left -> it.copy(left = columns)
                ToolWindowSide.Right -> it.copy(right = columns)
            }
        }
    }

    public actual override fun close() { owner.cancel() }
    internal suspend fun join(): Unit = owner.join()

    public actual companion object {
        public actual suspend fun open(
            rpc: GlobalBusiness,
            scope: CoroutineScope,
            applicationWidth: Int,
        ): RpcGlobalSettings = open(rpc, scope, applicationWidth, RpcReconnectNotifications())

        internal suspend fun open(
            rpc: GlobalBusiness,
            scope: CoroutineScope,
            applicationWidth: Int,
            notifications: RpcReconnectNotifications,
            onUnhandledOperationFailure: ((Throwable) -> Unit)? = null,
            acpRefreshJitter: () -> Double = { Random.nextDouble(0.8, 1.2) },
        ): RpcGlobalSettings = coroutineScope {
            require(applicationWidth >= 0)
            val owner = SupervisorJob(scope.coroutineContext[Job])
            val local = CoroutineScope(scope.coroutineContext + owner)
            try {
                val settings = async {
                    local.resilientRpcStateIn("Settings", rpc::getSharedSettingsFlow, notifications, ::mergeSharedSettings)
                }
                val providerCatalogs = async { local.resilientRpcStateIn(
                    "Provider catalogs",
                    rpc::getProviderCatalogsFlow,
                    notifications,
                ) }
                val mcp = async { local.resilientRpcStateIn("MCP servers", rpc::getMcpServersFlow, notifications) }
                val environmentReads = async { local.resilientRpcStateIn("Environments", rpc::getEnvironmentsFlow, notifications) }
                // A stream can cancel independently while another has not produced its first value.
                awaitAll(settings, providerCatalogs, mcp, environmentReads)
                val initialWidth = (applicationWidth / 4).toDouble()
                val widths = MutableStateFlow(SidebarWidthRequests(initialWidth, initialWidth))
                val environments = environmentReads.await().asStateFlow()
                val snapshots = settings.await()
                val catalogs = providerCatalogs.await().asStateFlow()
                val runtime = combine(snapshots, catalogs, ::RuntimeSettings)
                    .stateIn(local, SharingStarted.Eagerly, RuntimeSettings(snapshots.value, catalogs.value))
                RpcGlobalSettings(
                    rpc = rpc,
                    mutableSharedSnapshots = snapshots,
                    runtime = runtime,
                    providerCatalogs = catalogs,
                    mcp = mcp.await().asStateFlow(),
                    environments = environments,
                    widths = widths,
                    localScope = local,
                    owner = owner,
                    notifications = notifications,
                    onUnhandledOperationFailure = onUnhandledOperationFailure,
                ).also { instance ->
                    instance.startAcpClientAutoRefresh(rpc, notifications, acpRefreshJitter)
                }
            } catch (error: Throwable) {
                owner.cancel()
                throw error
            }
        }
    }
}

private fun AcpClientConfig.sameLaunchIdentity(other: AcpClientConfig): Boolean =
    id == other.id &&
        environmentId == other.environmentId &&
        command == other.command &&
        args == other.args

private fun mergeGlobalWithProtectedProbes(
    currentGlobal: List<AcpClientConfig>?,
    fetched: List<AcpClientConfig>,
    probedOptionEpochs: Map<String, Long>,
    readEpoch: Long,
): Pair<List<AcpClientConfig>, Map<String, Long>> {
    if (probedOptionEpochs.isEmpty() || currentGlobal == null) return fetched to emptyMap()
    var existingById: Map<String, AcpClientConfig>? = null
    var merged: MutableList<AcpClientConfig>? = null
    var retained: MutableMap<String, Long>? = null
    for (index in fetched.indices) {
        val candidate = fetched[index]
        val probeEpoch = probedOptionEpochs[candidate.id] ?: continue
        if (probeEpoch <= readEpoch) continue
        val byId = existingById ?: currentGlobal.associateBy { it.id }.also { existingById = it }
        val existing = byId[candidate.id] ?: continue
        if (!existing.sameLaunchIdentity(candidate)) continue
        val retainedMap = retained ?: mutableMapOf<String, Long>().also { retained = it }
        retainedMap[candidate.id] = probeEpoch
        if (candidate.cachedConfigOptions != existing.cachedConfigOptions) {
            val list = merged ?: fetched.toMutableList().also { merged = it }
            list[index] = candidate.copy(cachedConfigOptions = existing.cachedConfigOptions)
        }
    }
    return (merged ?: fetched) to (retained ?: emptyMap())
}

internal fun projectAcpRefreshTopology(
    environments: List<EnvironmentDescriptor>,
): Map<EnvironmentId, Pair<EnvironmentStatus, ConnectionGeneration?>> =
    environments.associate { it.environmentId to (it.status to it.connectionGeneration) }

private const val SharedConflictReviewMessage = "Review the latest values and try again."
private val SettingsOperationLogger = KotlinLogging.logger {}
