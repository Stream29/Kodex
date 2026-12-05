@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.contract.ObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrBefore
import io.github.stream29.kodex.agentstorage.contract.getLlmRequestMetaAtOrNull
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.client.asSuspendMutableStateFlow
import io.github.stream29.kodex.rpc.client.rpcCachedAgentStorage
import io.github.stream29.kodex.rpc.client.rpcStateIn
import io.github.stream29.kodex.rpc.contract.SuspendMutableStateFlow
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.AgentWorkspaceRejection
import io.github.stream29.kodex.rpc.models.AgentWorkspaceSnapshot
import io.github.stream29.kodex.rpc.models.AgentWorkspaceUpdateResult
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalStatus
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import io.github.stream29.kodex.utils.rpcexception.SessionNotActive
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import io.github.stream29.kodex.utils.rpcexception.ShellSessionNotRegistered
import io.github.stream29.kodex.utils.rpcexception.AgentNotActive
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.launch
import kotlin.time.Instant

internal interface SessionBindingActions {
    suspend fun submit(content: List<ContentItem>)
    suspend fun resume()
    suspend fun stop()
    suspend fun forcedCompact(): Int
    suspend fun clearPending(): Int
    suspend fun submitAskUserAnswer(askId: AskId, response: RequestUserInputResponse)
    suspend fun readEnvironmentTerminalOutput(ref: EnvironmentTerminalRef, offset: ULong, limit: UInt): StdoutSlice
    suspend fun killEnvironmentTerminal(ref: EnvironmentTerminalRef)
    suspend fun revertHistory(untilExclusive: Int, selectedCacheNonce: Long)
    suspend fun forkHistory(untilExclusive: Int, selectedCacheNonce: Long): AgentId
    val supportsWorkspaceApi: Boolean get() = false
    suspend fun getWorkspace(): AgentWorkspaceSnapshot = error("Workspace read is unavailable.")
    suspend fun compareAndSetWorkspace(
        expect: AgentWorkspaceSnapshot,
        update: AgentWorkspaceSnapshot,
    ): AgentWorkspaceUpdateResult = error("Workspace update is unavailable.")
}

public actual class RpcSessionBinding private constructor(
    public actual val agentId: AgentId,
    public actual val storage: ObservableKodexAgentStorage,
    public actual val latestIndex: StateFlow<Int>,
    public actual val state: StateFlow<AgentStateValue>,
    public actual val displayState: StateFlow<KodexAgentStateValue>,
    public actual val running: StateFlow<Boolean>,
    public actual val environmentTerminals: StateFlow<Map<Int, EnvironmentTerminalSummary>>,
    public actual val settings: SuspendMutableStateFlow<KodexAgentSettings>,
    public actual val pendingSteer: StateFlow<List<AgentCommit.Steerable>>,
    internal val pendingAskUser: StateFlow<AskUserEntry?>,
    public actual val tokenCount: StateFlow<LlmRequestMeta?>,
    private val owner: Job,
    private val actions: SessionBindingActions,
    private val invalidate: (Throwable) -> Unit,
) {
    public actual fun ensureActive(): Unit = owner.ensureActive()
    /** Reports against this exact binding generation, not whichever tab binding comes later. */
    internal fun failRecovery(failure: Throwable) { if (owner.isActive) invalidate(failure) }

    private suspend fun <R> command(action: suspend () -> R): R =
        runSessionCommand(owner, invalidate, action)

    public actual suspend fun submit(content: List<ContentItem>): Unit =
        command { actions.submit(content) }
    public actual suspend fun resume(): Unit = command { actions.resume() }
    public actual suspend fun stop(): Unit = command { actions.stop() }
    public actual suspend fun forcedCompact(): Int = command { actions.forcedCompact() }
    public actual suspend fun clearPending(): Int = command { actions.clearPending() }
    public actual suspend fun submitAskUserAnswer(askId: AskId, response: RequestUserInputResponse): Unit =
        command { actions.submitAskUserAnswer(askId, response) }
    public actual suspend fun readEnvironmentTerminalOutput(ref: EnvironmentTerminalRef, offset: ULong, limit: UInt): StdoutSlice =
        command { actions.readEnvironmentTerminalOutput(ref, offset, limit) }
    public actual suspend fun killEnvironmentTerminal(ref: EnvironmentTerminalRef): Unit =
        command { actions.killEnvironmentTerminal(ref) }
    public actual suspend fun revertHistory(untilExclusive: Int, selectedCacheNonce: Long): Unit =
        command { actions.revertHistory(untilExclusive, selectedCacheNonce) }
    public actual suspend fun forkHistory(untilExclusive: Int, selectedCacheNonce: Long): AgentId =
        command { actions.forkHistory(untilExclusive, selectedCacheNonce) }
    internal val hasWorkspaceApi: Boolean get() = actions.supportsWorkspaceApi
    internal suspend fun getWorkspace(): AgentWorkspaceSnapshot = command { actions.getWorkspace() }
    internal suspend fun compareAndSetWorkspace(
        expect: AgentWorkspaceSnapshot,
        update: AgentWorkspaceSnapshot,
    ): AgentWorkspaceUpdateResult = command { actions.compareAndSetWorkspace(expect, update) }
    public actual suspend fun readCreatedAt(): Instant? =
        storage.getCommitAtOrBefore(0)?.createdAt?.takeIf { it != Instant.DISTANT_PAST }
    public actual suspend fun readUpdatedAt(): Instant? =
        latestIndex.value.takeIf { it >= 0 }?.let {
            storage.getCommitAtOrBefore(it)?.createdAt?.takeIf { ts -> ts != Instant.DISTANT_PAST }
        }

    internal companion object {
        suspend fun createFromHttp(
            global: GlobalBusiness,
            runtime: AgentBusiness,
            scope: CoroutineScope,
            agentId: AgentId,
            invalidate: (Throwable) -> Unit,
        ): RpcSessionBinding {
            val owner = requireNotNull(scope.coroutineContext[Job])
            val httpBinding = scope.bindHttpAgentRuntimeWithPreview(agentId, runtime, invalidate)
            val preview = requireNotNull(httpBinding.previewState) {
                "bindHttpAgentRuntimeWithPreview must supply previewState."
            }
            val storage = httpBinding.storage
            val latest = storage.latestIndexFlow
            val pendingAskUser = scope.visibleValue(storage) { position ->
                if (position >= 0) {
                    storage.getAskUsersAt(position)
                        .filter { it.answer == null }
                        .minByOrNull { it.askId }
                } else {
                    null
                }
            }
            val settings = scope.visibleValue(storage) { position -> storage.getSettingsAt(position) }
            val tokenCount = scope.visibleValue(storage) { position ->
                if (position >= 0) storage.getLlmRequestMetaAtOrNull(position) else null
            }
            val terminals = scope.rpcStateIn(
                { global.listEnvironmentTerminals(agentId = agentId).toAgentTerminalMap() },
                { global.listEnvironmentTerminalsFlow(agentId = agentId).map { it.toAgentTerminalMap() } },
            )
            val actions = object : SessionBindingActions {
                override suspend fun submit(content: List<ContentItem>) = httpBinding.submit(content)
                override suspend fun resume() = httpBinding.resume()
                override suspend fun stop() = httpBinding.stop()
                override suspend fun forcedCompact() = httpBinding.forcedCompact()
                override suspend fun clearPending() = httpBinding.clearPending()
                override suspend fun submitAskUserAnswer(askId: AskId, response: RequestUserInputResponse) =
                    httpBinding.submitAskUserAnswer(askId, response)
                override suspend fun readEnvironmentTerminalOutput(ref: EnvironmentTerminalRef, offset: ULong, limit: UInt) =
                    global.readEnvironmentTerminalOutput(ref, offset, limit)
                override suspend fun killEnvironmentTerminal(ref: EnvironmentTerminalRef) =
                    global.killEnvironmentTerminal(ref)
                override suspend fun revertHistory(untilExclusive: Int, selectedCacheNonce: Long) =
                    httpBinding.revertHistory(untilExclusive, selectedCacheNonce)
                override suspend fun forkHistory(untilExclusive: Int, selectedCacheNonce: Long) =
                    global.forkAgentHistory(agentId, untilExclusive, selectedCacheNonce)
                override val supportsWorkspaceApi: Boolean get() = true
                override suspend fun getWorkspace(): AgentWorkspaceSnapshot = runtime.getWorkspace(agentId)
                override suspend fun compareAndSetWorkspace(
                    expect: AgentWorkspaceSnapshot,
                    update: AgentWorkspaceSnapshot,
                ): AgentWorkspaceUpdateResult = runtime.compareAndSetWorkspace(agentId, expect, update)
            }
            return RpcSessionBinding(
                agentId, storage, latest, preview.state, preview.displayState,
                httpBinding.running, terminals,
                settings.asSuspendMutableStateFlow { expect, update ->
                    runSessionCommand(owner, invalidate) { httpBinding.compareAndSetSettings(expect, update) }
                },
                httpBinding.pendingSteer, pendingAskUser, tokenCount, owner, actions, invalidate,
            )
        }

        suspend fun create(
            services: RpcServices,
            scope: CoroutineScope,
            agentId: AgentId,
            invalidate: (Throwable) -> Unit,
        ): RpcSessionBinding {
            val owner = requireNotNull(scope.coroutineContext[Job])
            val runtime = services.runtime
            val storage = scope.rpcCachedAgentStorage(
                agentId = agentId,
                rpc = runtime,
            )
            val latest = storage.latestIndexFlow
            val state = scope.rpcStateIn(
                { runtime.getState(agentId) }, { runtime.getStateFlow(agentId).requiredState() },
            )
            val running = scope.rpcStateIn(
                { runtime.getRunningTurn(agentId) }, { runtime.getRunningTurnFlow(agentId).requiredState() },
            )
            val terminals = MutableStateFlow<Map<Int, EnvironmentTerminalSummary>>(emptyMap()).asStateFlow()
            val pending = scope.rpcStateIn(
                { runtime.getPendingSteer(agentId) }, { runtime.getPendingSteerFlow(agentId).requiredState() },
            )
            val pendingAskUser = scope.visibleValue(storage) { position ->
                if (position >= 0) {
                    storage.getAskUsersAt(position)
                        .filter { it.answer == null }
                        .minByOrNull { it.askId }
                } else {
                    null
                }
            }
            val settings = scope.visibleValue(storage) { position -> storage.getSettingsAt(position) }
            val tokenCount = scope.visibleValue(storage) { position ->
                if (position >= 0) storage.getLlmRequestMetaAtOrNull(position) else null
            }
            val actions = object : SessionBindingActions {
                override suspend fun submit(content: List<ContentItem>) = services.runtime.submit(agentId, content)
                override suspend fun resume() = services.runtime.resume(agentId)
                override suspend fun stop() = services.runtime.cancelRunningTurn(agentId)
                override suspend fun forcedCompact() = services.runtime.forcedCompact(agentId)
                override suspend fun clearPending() = services.runtime.clearPending(agentId)
                override suspend fun submitAskUserAnswer(askId: AskId, response: RequestUserInputResponse) =
                    services.runtime.submitAskUserAnswer(agentId, askId, response)
                override suspend fun readEnvironmentTerminalOutput(ref: EnvironmentTerminalRef, offset: ULong, limit: UInt): StdoutSlice =
                    throw ShellSessionNotRegistered()
                override suspend fun killEnvironmentTerminal(ref: EnvironmentTerminalRef) =
                    throw ShellSessionNotRegistered()
                override suspend fun revertHistory(untilExclusive: Int, selectedCacheNonce: Long) =
                    services.runtime.revertHistory(agentId, untilExclusive, selectedCacheNonce)
                override suspend fun forkHistory(untilExclusive: Int, selectedCacheNonce: Long) =
                    services.global.forkAgentHistory(agentId, untilExclusive, selectedCacheNonce)
            }
            return RpcSessionBinding(
                agentId, storage, latest, state, scope.projectOutput(agentId, runtime, state), running, terminals,
                settings.asSuspendMutableStateFlow { expect, update ->
                    runSessionCommand(owner, invalidate) { runtime.compareAndSetSettings(agentId, expect, update) }
                },
                pending,
                pendingAskUser,
                tokenCount, owner, actions, invalidate,
            )
        }
    }
}

private fun List<EnvironmentTerminalSummary>.toAgentTerminalMap(): Map<Int, EnvironmentTerminalSummary> =
    filter { it.status != EnvironmentTerminalStatus.Disconnected }
        .associateBy { it.agentSessionId ?: it.sessionId }

private suspend fun <R> runSessionCommand(
    owner: Job,
    invalidate: (Throwable) -> Unit,
    action: suspend () -> R,
): R {
    owner.ensureActive()
    return try {
        action()
    } catch (error: Throwable) {
        val translated = error.toKnownSessionRejectionOrNull()
        if (translated != null) {
            if (translated is AgentNotActive || translated is AgentNotFound || translated is SessionNotActive || translated is SessionNotFound) {
                invalidate(translated)
            }
            throw translated
        }
        if (error is AgentNotActive || error is AgentNotFound || error is SessionNotActive || error is SessionNotFound) {
            invalidate(error)
        }
        throw error
    }
}

internal fun Throwable.toKnownSessionRejectionOrNull(): Throwable? {
    val reported = (this as? BusinessCallException)?.failure as? BusinessCallFailure.Reported ?: return null
    val rejection = reported.error
    if (rejection.effect != BusinessEffect.NotApplied) return null
    return when (rejection.code) {
        BusinessErrorCode.AGENT_NOT_FOUND -> AgentNotFound()
        BusinessErrorCode.AGENT_NOT_ACTIVE -> AgentNotActive()
        BusinessErrorCode.CACHE_NONCE_MISMATCH -> CacheNonceMismatch()
        BusinessErrorCode.SESSION_NOT_FOUND -> SessionNotFound()
        else -> null
    }
}

private fun <T> Flow<T>.requiredState(): Flow<T> = onCompletion { cause ->
    if (cause == null) error("A required Session state subscription ended.")
}

/**
 * A changed nonce retries a still-required read, never a command. Initial Get is not polled.
 * Keep null (absent token usage) distinct from an actual stored zero snapshot.
 */
private suspend fun <T> CoroutineScope.visibleValue(
    storage: ObservableKodexAgentStorage,
    read: suspend (Int) -> T,
): StateFlow<T> {
    suspend fun load(): T {
        while (true) {
            val nonce = storage.cacheNonce.value
            try {
                return read(storage.latestIndexFlow.value)
            } catch (_: CacheNonceMismatch) {
                storage.cacheNonce.first { it != nonce }
            }
        }
    }
    val value = MutableStateFlow(load())
    launch {
        combine(storage.cacheNonce, storage.latestIndexFlow) { nonce, tail ->
            nonce to tail
        }.collect {
            value.value = load()
        }
    }
    return value.asStateFlow()
}
