package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.contract.ObservableKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.ControlQueueSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.app.agent.contract.AgentShellSessionsLoadState
import io.github.stream29.kodex.app.agent.contract.ResponseTpsSample
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.client.http.httpCachedAgentStorage
import io.github.stream29.kodex.rpc.client.rpcStateIn
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRequest
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.seconds

public actual suspend fun CoroutineScope.bindHttpAgentRuntime(
    agentId: AgentId, runtime: AgentBusiness, onOwnerInvalid: (Throwable) -> Unit,
): HttpAgentRuntimeBinding = bindHttpRuntimeInternal(agentId, runtime, onOwnerInvalid, withPreview = false)

public actual suspend fun CoroutineScope.bindHttpAgentRuntimeWithPreview(
    agentId: AgentId, runtime: AgentBusiness, onOwnerInvalid: (Throwable) -> Unit,
): HttpAgentRuntimeBinding = bindHttpRuntimeInternal(agentId, runtime, onOwnerInvalid, withPreview = true)

internal class HttpSessionBootstrap(
    val binding: HttpAgentRuntimeBinding,
    val core: BuiltInSessionCore,
    val workspace: AgentCwd,
    val pendingAskUser: StateFlow<AskUserEntry?>,
    val settings: StateFlow<KodexAgentSettings>,
    val tokenCount: StateFlow<LlmRequestMeta?>,
    val latestResponseTpsSample: StateFlow<ResponseTpsSample?>,
    val terminals: StateFlow<Map<Int, EnvironmentTerminalSummary>>,
    val terminalsLoadState: StateFlow<AgentShellSessionsLoadState>,
)

internal suspend fun CoroutineScope.bindHttpSessionBootstrap(
    agentId: AgentId,
    global: GlobalBusiness,
    runtime: AgentBusiness,
    afterActivation: suspend () -> Unit,
    onOwnerInvalid: (Throwable) -> Unit,
    reconnectNotifications: RpcReconnectNotifications,
): HttpSessionBootstrap {
    coroutineContext.job.ensureActive()
    val job = Job(coroutineContext.job)
    val binding = CoroutineScope(coroutineContext + job)
    try {
        // Round 1: single activation A03, followed by periodic renewal every 20 seconds.
        runtime.keepAgentAlive(agentId)
        val core = BuiltInSessionCore(binding, agentId, runtime, onOwnerInvalid, notifications = reconnectNotifications)
        // Auxiliary terminals load (G64/G71): runs in background after activation, never blocks core ready
        // and never fails the tab; keeps Loading/Failed state so unknown data is never rendered as empty.
        val terminals = MutableStateFlow<Map<Int, EnvironmentTerminalSummary>>(emptyMap())
        val terminalsLoadState = MutableStateFlow<AgentShellSessionsLoadState>(AgentShellSessionsLoadState.Loading)
        binding.launch {
            try {
                val initial = global.listEnvironmentTerminals(agentId = agentId).toAgentTerminalMap()
                terminals.value = initial
                terminalsLoadState.value = AgentShellSessionsLoadState.Ready
                global.listEnvironmentTerminalsFlow(agentId = agentId).collect { list ->
                    terminals.value = list.toAgentTerminalMap()
                    terminalsLoadState.value = AgentShellSessionsLoadState.Ready
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                currentCoroutineContext().ensureActive()
                terminalsLoadState.value = AgentShellSessionsLoadState.Failed(
                    failure.businessDetailOr("Could not load terminal sessions."),
                )
            }
        }
        // Round 2 + Round 3: independent core reads & unarchive overlap; history-dependent reads start
        // immediately once cacheNonce + latestIndex resolve.
        val result = coroutineScope {
            val unarchiveDeferred = async { afterActivation() }
            val workspaceDeferred = async { runtime.getWorkspace(agentId) }
            // Wait for unarchive receipt confirmation and all core reads before marking ready.
            unarchiveDeferred.await()
            val initial = core.awaitInitial()
            val boundAgent = HttpBoundAgent(
                agentId = agentId,
                storage = initial.storage,
                running = core.running,
                controls = core.controls,
                previewState = initial.output,
                owner = job,
                runtime = runtime,
                onOwnerInvalid = {},
            )
            HttpSessionBootstrap(
                binding = boundAgent,
                core = core,
                workspace = workspaceDeferred.await(),
                pendingAskUser = core.pendingAskUser,
                settings = core.settings,
                tokenCount = initial.tokenCount,
                latestResponseTpsSample = initial.latestResponseTpsSample,
                terminals = terminals.asStateFlow(),
                terminalsLoadState = terminalsLoadState.asStateFlow(),
            )
        }
        job.ensureActive()
        core.opened()
        return result
    } catch (failure: Throwable) {
        try {
            withContext(NonCancellable) { withTimeout(10.seconds) { job.cancelAndJoin() } }
        } catch (cleanup: Throwable) {
            if (cleanup !== failure) failure.addSuppressed(cleanup)
        }
        throw failure
    }
}

private suspend fun CoroutineScope.bindHttpRuntimeInternal(
    agentId: AgentId,
    runtime: AgentBusiness,
    onOwnerInvalid: (Throwable) -> Unit,
    withPreview: Boolean,
): HttpAgentRuntimeBinding {
    coroutineContext.job.ensureActive()
    val job = SupervisorJob(coroutineContext.job)
    val binding = CoroutineScope(coroutineContext + job + CoroutineExceptionHandler { _, failure ->
        // Invalidate only this binding; its dependent projections cannot be used after it fails.
        job.cancel()
        onOwnerInvalid(failure)
    })
    try {
        runtime.keepAgentAlive(agentId)
        binding.launch {
            while (true) {
                delay(20.seconds)
                runtime.keepAgentAlive(agentId)
            }
        }
        val bound = coroutineScope {
            val historyDeferred = async { binding.httpCachedAgentStorage(agentId, runtime) }
            val runningDeferred = async {
                binding.rpcStateIn({ runtime.getRunningTurn(agentId) }, { runtime.getRunningTurnFlow(agentId).required() })
            }
            val controlsDeferred = async {
                binding.rpcStateIn(
                    { runtime.observeControls(agentId).first() },
                    { runtime.observeControls(agentId).required() },
                )
            }
            val previewDeferred = if (withPreview) {
                async {
                    val initialSnapshot = runtime.getState(agentId)
                    binding.openHttpOutput(agentId, runtime, initialSnapshot, onStateFailure = onOwnerInvalid)
                }
            } else {
                null
            }
            HttpBoundAgent(
                agentId,
                historyDeferred.await(),
                runningDeferred.await(),
                controlsDeferred.await(),
                previewDeferred?.await(),
                job,
                runtime,
                onOwnerInvalid,
            )
        }
        job.ensureActive()
        return bound
    } catch (failure: Throwable) {
        try {
            withContext(NonCancellable) { withTimeout(10.seconds) { job.cancelAndJoin() } }
        } catch (cleanup: Throwable) {
            if (cleanup !== failure) failure.addSuppressed(cleanup)
        }
        throw failure
    }
}

private fun ControlQueueSnapshot.pendingSteerProjection() =
    commands.filterIsInstance<TurnControl.Steer>().flatMap(TurnControl.Steer::events)

private fun <T> Flow<T>.required(): Flow<T> = onCompletion { cause ->
    if (cause == null) error("Required Agent observation ended")
}

private class HttpBoundAgent(
    override val agentId: AgentId,
    override val storage: ObservableKodexAgentStorage,
    override val running: StateFlow<Boolean>,
    override val controls: StateFlow<ControlQueueSnapshot>,
    override val previewState: HttpOutput?,
    private val owner: Job,
    private val runtime: AgentBusiness,
    private val onOwnerInvalid: (Throwable) -> Unit,
) : HttpAgentRuntimeBinding {
    override val pendingSteer: StateFlow<List<AgentCommit.Steerable>> =
        controls.projectState(ControlQueueSnapshot::pendingSteerProjection)

    override fun close() {
        previewState?.close()
        owner.cancel()
    }

    private suspend fun <T> wait(call: suspend () -> T): T = coroutineScope {
        val request = coroutineContext.job
        val link = owner.invokeOnCompletion { request.cancel() }
        try {
            owner.ensureActive()
            call().also { owner.ensureActive() }
        } catch (failure: BusinessCallException) {
            val code = (failure.failure as? BusinessCallFailure.Reported)?.error?.code
            if (owner.isActive && (code == BusinessErrorCode.AGENT_NOT_FOUND || code == BusinessErrorCode.AGENT_NOT_ACTIVE)) {
                onOwnerInvalid(failure)
            }
            throw failure
        } finally {
            link.dispose()
        }
    }

    override suspend fun submit(content: List<ContentItem>, expectedInvocationId: String?) =
        wait { runtime.submit(agentId, content, expectedInvocationId) }
    override suspend fun resume() = wait { runtime.resume(agentId) }
    override suspend fun requestResume() = wait { runtime.requestResume(agentId) }
    override suspend fun stop() = wait { runtime.cancelRunningTurn(agentId) }
    override suspend fun forcedCompact() = wait { runtime.forcedCompact(agentId) }
    override suspend fun clearPending() = wait { runtime.clearPending(agentId) }
    override suspend fun submitAskUserAnswer(askId: AskId, response: RequestUserInputResponse) =
        wait { runtime.submitAskUserAnswer(agentId, askId, response) }
    override suspend fun compareAndSetSettings(expect: KodexAgentSettings, update: KodexAgentSettings) =
        wait { runtime.compareAndSetSettings(agentId, expect, update) }
    override suspend fun reconfigureExecution(request: ReconfigureAgentExecutionRequest) =
        wait { runtime.reconfigureAgentExecution(agentId, request) }
    override suspend fun renameSession(name: String) =
        wait { runtime.renameSession(agentId, name) }
    override suspend fun getAcpConfigOptions(): List<AcpConfigOption> =
        wait { runtime.getAcpConfigOptions(agentId) }
    override fun getAcpConfigOptionsFlow(): Flow<List<AcpConfigOption>> =
        runtime.getAcpConfigOptionsFlow(agentId)
    override suspend fun setAcpConfigOption(configId: String, value: String): List<AcpConfigOption> =
        wait { runtime.setAcpConfigOption(agentId, configId, value) }
    override suspend fun revertHistory(untilExclusive: Int, selectedCacheNonce: Long) =
        wait { runtime.revertHistory(agentId, untilExclusive, selectedCacheNonce) }
}
