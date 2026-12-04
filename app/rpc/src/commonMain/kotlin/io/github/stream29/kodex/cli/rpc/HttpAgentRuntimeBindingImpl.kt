package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.ObservableKodexAgentStorage
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.client.http.httpCachedAgentStorage
import io.github.stream29.kodex.rpc.client.rpcStateIn
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.models.ShellSessionState
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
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
        val history = binding.httpCachedAgentStorage(agentId, runtime)
        val running = binding.rpcStateIn({ runtime.getRunningTurn(agentId) }, { runtime.getRunningTurnFlow(agentId).required() })
        val pending = binding.rpcStateIn({ runtime.getPendingSteer(agentId) }, { runtime.getPendingSteerFlow(agentId).required() })
        val shell = binding.rpcStateIn({ runtime.getShellSessions(agentId) }, { runtime.getShellSessionsFlow(agentId).required() })
        val preview = if (withPreview) {
            val initialSnapshot = runtime.getState(agentId)
            binding.openHttpOutput(agentId, runtime, initialSnapshot, onStateFailure = onOwnerInvalid)
        } else {
            null
        }
        job.ensureActive()
        return HttpBoundAgent(agentId, history, running, pending, shell, preview, job, runtime, onOwnerInvalid)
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
    override val shellSessions: StateFlow<Map<Int, ShellSessionState>>,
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
    override suspend fun readShellSessionOutput(id: Int, offset: ULong, limit: UInt, registrationNonce: String) =
        wait { runtime.readShellSessionOutput(agentId, id, offset, limit, registrationNonce) }
    override suspend fun writeShellSessionStdin(id: Int, chars: String, closeInput: Boolean) =
        wait { runtime.writeShellSessionStdin(agentId, id, chars, closeInput) }
    override suspend fun closeShellSession(id: Int, registrationNonce: String) =
        wait { runtime.closeShellSession(agentId, id, registrationNonce) }
}
