package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.contract.ObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getLlmRequestMetaAtOrNull
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.app.agent.contract.AgentShellSessionsLoadState
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.client.http.httpCachedAgentStorage
import io.github.stream29.kodex.rpc.client.rpcStateIn
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.AgentWorkspaceSnapshot
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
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
    val workspace: AgentWorkspaceSnapshot,
    val pendingAskUser: StateFlow<AskUserEntry?>,
    val settings: StateFlow<KodexAgentSettings>,
    val tokenCount: StateFlow<LlmRequestMeta?>,
    val terminals: StateFlow<Map<Int, EnvironmentTerminalSummary>>,
    val terminalsLoadState: StateFlow<AgentShellSessionsLoadState>,
)

private class StorageBootstrapBundle(
    val storage: ObservableKodexAgentStorage,
    val pendingAskUser: StateFlow<AskUserEntry?>,
    val settings: StateFlow<KodexAgentSettings>,
    val tokenCount: StateFlow<LlmRequestMeta?>,
)

internal suspend fun CoroutineScope.bindHttpSessionBootstrap(
    agentId: AgentId,
    global: GlobalBusiness,
    runtime: AgentBusiness,
    afterActivation: suspend () -> Unit,
    onOwnerInvalid: (Throwable) -> Unit,
): HttpSessionBootstrap {
    coroutineContext.job.ensureActive()
    val job = Job(coroutineContext.job)
    val binding = CoroutineScope(coroutineContext + job)
    try {
        // Round 1: single activation A03, followed by periodic renewal every 20 seconds.
        runtime.keepAgentAlive(agentId)
        binding.launch {
            while (true) {
                delay(20.seconds)
                runtime.keepAgentAlive(agentId)
            }
        }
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
            val runningDeferred = async {
                binding.rpcStateIn({ runtime.getRunningTurn(agentId) }, { runtime.getRunningTurnFlow(agentId).required() })
            }
            val pendingDeferred = async {
                binding.rpcStateIn({ runtime.getPendingSteer(agentId) }, { runtime.getPendingSteerFlow(agentId).required() })
            }
            val previewDeferred = async {
                val initialSnapshot = runtime.getState(agentId)
                binding.openHttpOutput(agentId, runtime, initialSnapshot, onStateFailure = onOwnerInvalid)
            }
            val workspaceDeferred = async { runtime.getWorkspace(agentId) }
            val storageBundleDeferred = async {
                val storage = binding.httpCachedAgentStorage(agentId, runtime)
                // Auxiliary token count load (A10): non-blocking and failure-isolated.
                val tokenCount = binding.auxiliaryVisibleValue(storage) { position ->
                    if (position >= 0) storage.getLlmRequestMetaAtOrNull(position) else null
                }
                coroutineScope {
                    val pendingAskDeferred = async {
                        binding.visibleValue(storage) { position ->
                            if (position >= 0) {
                                storage.getAskUsersAt(position)
                                    .filter { it.answer == null }
                                    .minByOrNull { it.askId }
                            } else {
                                null
                            }
                        }
                    }
                    val settingsDeferred = async {
                        binding.visibleValue(storage) { position -> storage.getSettingsAt(position) }
                    }
                    StorageBootstrapBundle(
                        storage = storage,
                        pendingAskUser = pendingAskDeferred.await(),
                        settings = settingsDeferred.await(),
                        tokenCount = tokenCount,
                    )
                }
            }
            // Wait for unarchive receipt confirmation and all core reads before marking ready.
            unarchiveDeferred.await()
            val bundle = storageBundleDeferred.await()
            val boundAgent = HttpBoundAgent(
                agentId = agentId,
                storage = bundle.storage,
                running = runningDeferred.await(),
                pendingSteer = pendingDeferred.await(),
                previewState = previewDeferred.await(),
                owner = job,
                runtime = runtime,
                onOwnerInvalid = onOwnerInvalid,
            )
            HttpSessionBootstrap(
                binding = boundAgent,
                workspace = workspaceDeferred.await(),
                pendingAskUser = bundle.pendingAskUser,
                settings = bundle.settings,
                tokenCount = bundle.tokenCount,
                terminals = terminals.asStateFlow(),
                terminalsLoadState = terminalsLoadState.asStateFlow(),
            )
        }
        job.ensureActive()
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
    val job = Job(coroutineContext.job)
    val binding = CoroutineScope(coroutineContext + job)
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
            val pendingDeferred = async {
                binding.rpcStateIn({ runtime.getPendingSteer(agentId) }, { runtime.getPendingSteerFlow(agentId).required() })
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
                pendingDeferred.await(),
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

private fun <T> Flow<T>.required(): Flow<T> = onCompletion { cause ->
    if (cause == null) error("Required Agent observation ended")
}

private class HttpBoundAgent(
    override val agentId: AgentId,
    override val storage: ObservableKodexAgentStorage,
    override val running: StateFlow<Boolean>,
    override val pendingSteer: StateFlow<List<AgentCommit.Steerable>>,
    override val previewState: HttpOutput?,
    private val owner: Job,
    private val runtime: AgentBusiness,
    private val onOwnerInvalid: (Throwable) -> Unit,
) : HttpAgentRuntimeBinding {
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
    override suspend fun revertHistory(untilExclusive: Int, selectedCacheNonce: Long) =
        wait { runtime.revertHistory(agentId, untilExclusive, selectedCacheNonce) }
}
