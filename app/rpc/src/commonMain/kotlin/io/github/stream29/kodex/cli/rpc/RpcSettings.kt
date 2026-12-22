@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.rpc

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.app.application.contract.SidebarWidthRequests
import io.github.stream29.kodex.app.application.contract.createTrailingRefreshScheduler
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.models
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.SettingsOperationFailure
import io.github.stream29.kodex.app.settings.contract.toSettingsOperationFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.settings.ToolWindowSide
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.rpc.client.asSuspendMutableStateFlow
import io.github.stream29.kodex.rpc.contract.SuspendMutableStateFlow
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.BackendSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * One editing intent keeps its target's initial value. Only false is retried; a lost response,
 * cancellation, or expired owner is never interpreted as permission to replay a write.
 */
internal suspend fun <T, F> SuspendMutableStateFlow<T>.editField(
    initial: F,
    select: (T) -> F,
    replace: (T) -> T,
    checkOwner: () -> Unit = {},
): Boolean {
    while (true) {
        currentCoroutineContext().ensureActive()
        checkOwner()
        val expect = value
        if (select(expect) != initial) return false
        if (compareAndSet(expect, replace(expect))) return true
        delay(50)
    }
}

public actual class RpcGlobalSettings private constructor(
    public actual val settings: SuspendMutableStateFlow<BackendSettings>,
    public actual val providers: StateFlow<List<ProviderSummary>>,
    public actual val providerCatalogs: StateFlow<List<ProviderCatalogEntry>>,
    public actual val mcp: StateFlow<List<McpManagedServerState>>,
    public actual val environments: StateFlow<List<EnvironmentDescriptor>>,
    private val widths: MutableStateFlow<SidebarWidthRequests>,
    private val localScope: CoroutineScope,
    private val owner: Job,
    private val notifications: RpcReconnectNotifications = RpcReconnectNotifications(),
    private val onUnhandledOperationFailure: ((Throwable) -> Unit)? = null,
) : AutoCloseable {
    public actual val models: StateFlow<List<ModelInfo>> = providerCatalogs.projectState { catalogs ->
        catalogs
            .filter { ProviderCapability.Llm in it.provider.capabilities }
            .flatMap { it.models }
            .distinctBy { it.slug }
    }
    private data class AcpClientsSnapshot(
        val epoch: Long = 0L,
        val clients: List<AcpClientConfig>? = null,
    )

    private val mutableAcpClientsState = MutableStateFlow(AcpClientsSnapshot())
    /** Null until ACP client configs have been loaded at least once. */
    internal val acpClientsOrNull: StateFlow<List<AcpClientConfig>?> =
        mutableAcpClientsState.projectState { it.clients }
    internal val acpClients: StateFlow<List<AcpClientConfig>> = acpClientsOrNull.projectState { it.orEmpty() }

    internal fun beginAcpClientsRefresh(): Long {
        var claimed = 0L
        mutableAcpClientsState.update { state ->
            claimed = state.epoch + 1L
            state.copy(epoch = claimed)
        }
        return claimed
    }

    internal fun publishAcpClientsList(expectedEpoch: Long, clients: List<AcpClientConfig>): Boolean {
        var applied = false
        mutableAcpClientsState.update { state ->
            if (state.epoch != expectedEpoch) {
                applied = false
                state
            } else {
                applied = true
                state.copy(clients = clients)
            }
        }
        return applied
    }

    internal fun applySavedAcpClient(saved: AcpClientConfig) {
        mutableAcpClientsState.update { state ->
            val current = state.clients.orEmpty()
            val updated = (current.filterNot { it.id == saved.id } + saved)
                .sortedWith(compareBy<AcpClientConfig> { it.name }.thenBy { it.id })
            AcpClientsSnapshot(epoch = state.epoch + 1L, clients = updated)
        }
    }

    internal fun applyDeletedAcpClient(clientId: String) {
        mutableAcpClientsState.update { state ->
            AcpClientsSnapshot(
                epoch = state.epoch + 1L,
                clients = state.clients?.filterNot { it.id == clientId },
            )
        }
    }

    internal fun applyProbedAcpClient(probed: AcpClientConfig) {
        mutableAcpClientsState.update { state ->
            val current = state.clients ?: return@update state
            val index = current.indexOfFirst { it.id == probed.id }
            if (index < 0) return@update state
            val existing = current[index]
            if (existing.environmentId != probed.environmentId ||
                existing.command != probed.command ||
                existing.args != probed.args
            ) {
                return@update state
            }
            val updated = current.toMutableList().apply {
                set(index, existing.copy(cachedConfigOptions = probed.cachedConfigOptions))
            }
            AcpClientsSnapshot(epoch = state.epoch + 1L, clients = updated)
        }
    }

    internal suspend fun listAcpClientConfigs(rpc: GlobalBusiness): List<AcpClientConfig> {
        val epoch = beginAcpClientsRefresh()
        val clients = rpc.listAcpClientConfigs()
        if (owner.isActive) publishAcpClientsList(epoch, clients)
        return clients
    }

    internal fun refreshAcpClientsAsync(rpc: GlobalBusiness) {
        if (!owner.isActive) return
        val epoch = beginAcpClientsRefresh()
        localScope.launch {
            try {
                val clients = rpc.listAcpClientConfigs()
                if (owner.isActive) publishAcpClientsList(epoch, clients)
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
                    val epoch = beginAcpClientsRefresh()
                    val clients = rpc.listAcpClientConfigs()
                    currentCoroutineContext().ensureActive()
                    if (owner.isActive && !notifications.isStopped) {
                        publishAcpClientsList(epoch, clients)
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
    public actual val sidebarWidths: StateFlow<Pair<Int, Int>> = WholeColumnWidths(requestedSidebarWidths)
    private val mutableOperationFailure = MutableStateFlow<SettingsOperationFailure?>(null)
    internal val operationFailure: StateFlow<SettingsOperationFailure?> = mutableOperationFailure.asStateFlow()
    private var failureEpoch = 0L
    internal fun captureFailureReporter(
        operation: String = "Settings operation failed",
        isVisible: () -> Boolean = { true },
    ): (Throwable) -> Unit {
        val epoch = failureEpoch
        return { error ->
            val showInBanner = epoch == failureEpoch && isVisible()
            reportOperationFailure(
                operation = operation,
                error = error,
                visible = showInBanner,
                fallbackToUnhandled = !showInBanner,
            )
        }
    }
    public actual fun ensureActive(): Unit = owner.ensureActive()
    internal fun reportOperationFailure(error: Throwable) =
        reportOperationFailure("Settings operation failed", error)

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
            mutableOperationFailure.value = failure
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
        failureEpoch++
        mutableOperationFailure.value = null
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
                val settings = async { local.resilientRpcStateIn("Settings", rpc::getSettingsFlow, notifications) }
                val providers = async { local.resilientRpcStateIn("Providers", rpc::getProvidersFlow, notifications) }
                val providerCatalogs = async { local.resilientRpcStateIn(
                    "Provider catalogs",
                    rpc::getProviderCatalogsFlow,
                    notifications,
                ) }
                val mcp = async { local.resilientRpcStateIn("MCP servers", rpc::getMcpServersFlow, notifications) }
                val environmentReads = async { local.resilientRpcStateIn("Environments", rpc::getEnvironmentsFlow, notifications) }
                // A stream can cancel independently while another has not produced its first value.
                awaitAll(settings, providers, providerCatalogs, mcp, environmentReads)
                val initialWidth = (applicationWidth / 4).toDouble()
                val widths = MutableStateFlow(SidebarWidthRequests(initialWidth, initialWidth))
                val environments = environmentReads.await()
                RpcGlobalSettings(
                    settings = settings.await().asSuspendMutableStateFlow { expect, update ->
                        owner.ensureActive()
                        rpc.compareAndSetSettings(expect, update)
                    },
                    providers = providers.await(),
                    providerCatalogs = providerCatalogs.await(),
                    mcp = mcp.await(),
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

// A live projection keeps the existing integer API synchronous, without a second writable state
// or a coroutine's worth of lag between the two views of the same local request.
@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
private class WholeColumnWidths(private val source: StateFlow<SidebarWidthRequests>) : StateFlow<Pair<Int, Int>> {
    private fun SidebarWidthRequests.project() = left.roundToInt() to right.roundToInt()
    override val value get() = source.value.project()
    override val replayCache get() = listOf(value)
    override suspend fun collect(collector: FlowCollector<Pair<Int, Int>>): Nothing {
        source.map { it.project() }.distinctUntilChanged().collect(collector)
        error("Sidebar width state cannot complete")
    }
}

internal fun projectAcpRefreshTopology(
    environments: List<EnvironmentDescriptor>,
): Map<EnvironmentId, Pair<EnvironmentStatus, ConnectionGeneration?>> =
    environments.associate { it.environmentId to (it.status to it.connectionGeneration) }

private val SettingsOperationLogger = KotlinLogging.logger {}
