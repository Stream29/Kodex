@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.rpc

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.app.application.contract.SidebarWidthRequests
import io.github.stream29.kodex.app.settings.contract.CloudOpenAiCredentialSummary
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationState
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.cli.settings.ToolWindowSide
import io.github.stream29.kodex.rpc.client.asSuspendMutableStateFlow
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.contract.SuspendMutableStateFlow
import io.github.stream29.kodex.rpc.models.BackendSettings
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
    public actual val models: StateFlow<List<ModelInfo>>,
    public actual val credentials: StateFlow<List<CloudOpenAiCredentialSummary>>,
    public actual val authentication: StateFlow<SettingsAuthenticationState>,
    public actual val usage: StateFlow<SettingsAccountUsageState>,
    public actual val mcp: StateFlow<List<McpManagedServerState>>,
    public actual val environments: StateFlow<List<EnvironmentDescriptor>>,
    internal val frontend: RpcFrontendSettings,
    private val widths: MutableStateFlow<SidebarWidthRequests>,
    private val owner: Job,
) : AutoCloseable {
    internal val requestedSidebarWidths = widths.asStateFlow()
    public actual val sidebarWidths: StateFlow<Pair<Int, Int>> = WholeColumnWidths(requestedSidebarWidths)
    private val mutableOperationFailure = MutableStateFlow(false)
    internal val operationFailure: StateFlow<Boolean> = mutableOperationFailure.asStateFlow()
    public actual fun ensureActive(): Unit = owner.ensureActive()
    internal fun reportOperationFailure(error: Throwable) {
        SettingsOperationLogger.error { "A Settings operation failed (${error::class.simpleName ?: "unknown"})." }
        mutableOperationFailure.value = true
    }
    internal fun dismissOperationFailure() { mutableOperationFailure.value = false }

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
            rpc: GlobalRpc,
            scope: CoroutineScope,
            applicationWidth: Int,
        ): RpcGlobalSettings = open(rpc, scope, applicationWidth, RpcReconnectNotifications())

        internal suspend fun open(
            rpc: GlobalRpc,
            scope: CoroutineScope,
            applicationWidth: Int,
            notifications: RpcReconnectNotifications,
        ): RpcGlobalSettings {
            require(applicationWidth >= 0)
            val owner = SupervisorJob(scope.coroutineContext[Job])
            val local = CoroutineScope(scope.coroutineContext + owner)
            try {
                val settings = local.resilientRpcStateIn("Settings", rpc::getSettings, rpc::getSettingsFlow, notifications)
                val models = local.resilientRpcStateIn("Models", rpc::getModels, rpc::getModelsFlow, notifications)
                val credentials = local.resilientRpcStateIn("Credentials", rpc::listOpenAiCredentials, rpc::getOpenAiCredentialsFlow, notifications)
                val auth = local.resilientRpcStateIn("OpenAI authentication", rpc::getAuthentication, rpc::getAuthenticationFlow, notifications)
                val usage = local.resilientRpcStateIn("Account usage", rpc::getAccountUsage, rpc::getAccountUsageFlow, notifications)
                val mcp = local.resilientRpcStateIn("MCP servers", rpc::getMcpServers, rpc::getMcpServersFlow, notifications)
                val environments = local.resilientRpcStateIn("Environments", rpc::getEnvironments, rpc::getEnvironmentsFlow, notifications)
                val frontend = RpcFrontendSettings.open(rpc, local, notifications)
                val initialWidth = (applicationWidth / 4).toDouble()
                val widths = MutableStateFlow(SidebarWidthRequests(initialWidth, initialWidth))
                return RpcGlobalSettings(
                    settings.asSuspendMutableStateFlow { expect, update ->
                        owner.ensureActive()
                        rpc.compareAndSetSettings(expect, update)
                    }, models, credentials, auth, usage, mcp, environments, frontend, widths, owner,
                )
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
