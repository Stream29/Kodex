package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.ObservableKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.ControlQueueSnapshot
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.OutputSlot
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRequest
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** One rendered active-output slot state tracked by [HttpOutput]. */
public sealed interface HttpOutputPartState {
    public val slot: OutputSlot

    public data class Text(
        override val slot: OutputSlot,
        public val text: String,
        public val unavailable: Boolean = false,
    ) : HttpOutputPartState

    public data class ImagePlaceholder(override val slot: OutputSlot) : HttpOutputPartState
    public data class EncryptedPlaceholder(override val slot: OutputSlot) : HttpOutputPartState
}

/** Atomic preview projection of the active output without modifying committed history. */
public data class HttpPreviewState(
    public val snapshot: AgentStateSnapshot,
    public val parts: List<HttpOutputPartState>,
)

/** Disposable FHP-07 state + active-text preview reader; closing unmounts without waiting for EOF. */
public interface HttpOutput : AutoCloseable {
    public val snapshot: StateFlow<AgentStateSnapshot>
    public val state: StateFlow<AgentStateValue>
    public val displayState: StateFlow<KodexAgentStateValue>
    public val preview: StateFlow<HttpPreviewState>
}

/** One open Agent view generation. Closing it ends its reads/waits, not the Agent or a process. */
public interface HttpAgentRuntimeBinding : AutoCloseable {
    public val agentId: AgentId
    public val storage: ObservableKodexAgentStorage
    public val running: StateFlow<Boolean>
    public val pendingSteer: StateFlow<List<AgentCommit.Steerable>>
    /** Pending turn controls; settings still come from the applied storage timeline. */
    public val controls: StateFlow<ControlQueueSnapshot>
    public val previewState: HttpOutput? get() = null

    public suspend fun submit(content: List<ContentItem>, expectedInvocationId: String? = null)
    public suspend fun resume()
    public suspend fun requestResume(): Boolean
    public suspend fun stop()
    public suspend fun forcedCompact(): Int
    public suspend fun clearPending(): Int
    public suspend fun submitAskUserAnswer(askId: AskId, response: RequestUserInputResponse)
    public suspend fun compareAndSetSettings(expect: KodexAgentSettings, update: KodexAgentSettings): Boolean
    public suspend fun reconfigureExecution(request: ReconfigureAgentExecutionRequest): ReconfigureAgentExecutionResult
    public suspend fun renameSession(name: String)
    public suspend fun getAcpConfigOptions(): List<AcpConfigOption>
    public fun getAcpConfigOptionsFlow(): Flow<List<AcpConfigOption>>
    public suspend fun setAcpConfigOption(configId: String, value: String): List<AcpConfigOption>
    public suspend fun revertHistory(untilExclusive: Int, selectedCacheNonce: Long)
}

/**
 * Explicit activation then one sequential keep-alive every 20 seconds while this page owns the
 * binding. The caller supplies a separate child scope per generation and owns recovery. No
 * immediate retry of a lost activation or keep-alive receipt. This never fetches A12–A14. Compose
 * FHP-07's state and preview in the page scope independently from history. A terminal failure
 * reaches the caller's scope; don't continue using the old snapshots as a live binding.
 */
public expect suspend fun CoroutineScope.bindHttpAgentRuntime(
    agentId: AgentId, runtime: AgentBusiness, onOwnerInvalid: (Throwable) -> Unit,
): HttpAgentRuntimeBinding

/** Opens an independent FHP-07 preview reader scoped to the caller's [CoroutineScope]. */
public expect fun CoroutineScope.openHttpOutput(
    agentId: AgentId,
    runtime: AgentBusiness,
    initialSnapshot: AgentStateSnapshot = AgentStateSnapshot.Empty,
    onStateFailure: (Throwable) -> Unit = {},
): HttpOutput

/** Binds an Agent runtime together with an attached [HttpOutput] preview lifecycle. */
public expect suspend fun CoroutineScope.bindHttpAgentRuntimeWithPreview(
    agentId: AgentId,
    runtime: AgentBusiness,
    onOwnerInvalid: (Throwable) -> Unit,
): HttpAgentRuntimeBinding
