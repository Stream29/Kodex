@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.rpc

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.app.application.contract.SidebarWidthRequests
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.SettingsOperationFailure
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.formatBusinessCallFailureMessage
import io.github.stream29.kodex.cli.settings.ToolWindowSide
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.rpc.client.asSuspendMutableStateFlow
import io.github.stream29.kodex.rpc.contract.SuspendMutableStateFlow
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.BackendSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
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
    internal val frontend: RpcFrontendSettings,
    private val widths: MutableStateFlow<SidebarWidthRequests>,
    private val localScope: CoroutineScope,
    private val owner: Job,
) : AutoCloseable {
    public actual val models: StateFlow<List<ModelInfo>> = providerCatalogs.projectState { catalogs ->
        catalogs
            .filter { ProviderCapability.Llm in it.provider.capabilities }
            .flatMap { it.models }
            .distinctBy { it.slug }
    }
    private val mutableAcpClients = MutableStateFlow<List<AcpClientConfig>?>(null)
    /** Null until ACP client configs have been loaded at least once. */
    internal val acpClientsOrNull: StateFlow<List<AcpClientConfig>?> = mutableAcpClients.asStateFlow()
    internal val acpClients: StateFlow<List<AcpClientConfig>> = acpClientsOrNull.projectState { it.orEmpty() }

    internal fun updateAcpClients(clients: List<AcpClientConfig>) {
        mutableAcpClients.value = clients
    }

    internal fun refreshAcpClientsAsync(rpc: GlobalBusiness) {
        if (!owner.isActive) return
        localScope.launch {
            try {
                mutableAcpClients.value = rpc.listAcpClientConfigs()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                reportOperationFailure("Could not refresh ACP clients", failure)
            }
        }
    }

    internal val requestedSidebarWidths = widths.asStateFlow()
    public actual val sidebarWidths: StateFlow<Pair<Int, Int>> = WholeColumnWidths(requestedSidebarWidths)
    private val mutableOperationFailure = MutableStateFlow<SettingsOperationFailure?>(null)
    internal val operationFailure: StateFlow<SettingsOperationFailure?> = mutableOperationFailure.asStateFlow()
    // Existing child indicators are projections of this one application-owned failure.
    internal val hasOperationFailure: StateFlow<Boolean> = operationFailure.projectState { it != null }
    public actual fun ensureActive(): Unit = owner.ensureActive()
    internal fun reportOperationFailure(error: Throwable) =
        reportOperationFailure("Settings operation failed", error)

    internal fun reportOperationFailure(operation: String, error: Throwable) {
        if (error is CancellationException) return
        val business = error.findBusinessCall()
        val reported = business?.reportedError
        val failure = SettingsOperationFailure(
            operation = operation,
            message = if (business != null && business === error) {
                business.detail?.takeIf(String::isNotBlank) ?: formatBusinessCallFailureMessage(business.failure)
                    .takeIf { reported == null }.orEmpty().ifBlank { "The backend rejected the request." }
            } else error.message?.takeIf(String::isNotBlank) ?: error.toString(),
            route = business?.routeId,
            httpStatus = reported?.code?.status,
            errorCode = reported?.code?.name,
            requestId = reported?.requestId?.takeIf(String::isNotBlank),
            details = reported?.details?.toString(),
            cause = error.cause?.frontendDiagnostic(),
        )
        SettingsOperationLogger.error { failure.displayText() }
        mutableOperationFailure.value = failure
    }
    internal fun dismissOperationFailure() { mutableOperationFailure.value = null }

    public actual fun resizeSidebars(left: Int, right: Int) {
        ensureActive()
        require(left >= 0 && right >= 0)
        widths.value = SidebarWidthRequests(left.toDouble(), right.toDouble())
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
        ): RpcGlobalSettings {
            require(applicationWidth >= 0)
            val owner = SupervisorJob(scope.coroutineContext[Job])
            val local = CoroutineScope(scope.coroutineContext + owner)
            try {
                val settings = local.resilientRpcStateIn("Settings", rpc::getSettings, rpc::getSettingsFlow, notifications)
                val providers = local.resilientRpcStateIn("Providers", rpc::listProviders, rpc::getProvidersFlow, notifications)
                val providerCatalogs = local.resilientRpcStateIn(
                    "Provider catalogs",
                    rpc::getProviderCatalogs,
                    rpc::getProviderCatalogsFlow,
                    notifications,
                )
                val mcp = local.resilientRpcStateIn("MCP servers", rpc::getMcpServers, rpc::getMcpServersFlow, notifications)
                val environments = local.resilientRpcStateIn("Environments", rpc::getEnvironments, rpc::getEnvironmentsFlow, notifications)
                val frontend = RpcFrontendSettings.open(rpc, local, notifications)
                val initialWidth = (applicationWidth / 4).toDouble()
                val widths = MutableStateFlow(SidebarWidthRequests(initialWidth, initialWidth))
                return RpcGlobalSettings(
                    settings = settings.asSuspendMutableStateFlow { expect, update ->
                        owner.ensureActive()
                        rpc.compareAndSetSettings(expect, update)
                    },
                    providers = providers,
                    providerCatalogs = providerCatalogs,
                    mcp = mcp,
                    environments = environments,
                    frontend = frontend,
                    widths = widths,
                    localScope = local,
                    owner = owner,
                ).also { instance ->
                    local.launch {
                        environments.collect {
                            try {
                                instance.updateAcpClients(rpc.listAcpClientConfigs())
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                instance.reportOperationFailure("Could not load ACP clients", failure)
                            }
                        }
                    }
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

private val SettingsOperationLogger = KotlinLogging.logger {}
