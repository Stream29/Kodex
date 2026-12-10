package io.github.stream29.kodex.agentstate.contract

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionCheckpoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.StorageFrontier
import io.github.stream29.kodex.agentturn.contract.ResumeReason
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/**
 * Input already accepted by the runtime, in queue order. [beforeInputsIndex] is the history tail
 * before those inputs were appended (`-1` for empty storage), not an offset inferred from their
 * count. On resume without new input, [inputs] is empty and the provider uses durable history to
 * recover; it must not blindly resend input whose delivery is unknown.
 */
public data class ProviderTurn(
    public val inputs: List<AgentCommit.Steerable>,
    public val beforeInputsIndex: Int,
    /** Null for ordinary sampling; otherwise the reason for the accepted resume obligation. */
    public val resumeReason: ResumeReason? = null,
)

/** Protocol-specific execution for one resident Agent. The runtime owns the queue and lease. */
public interface AgentLlmProvider {
    public val switchCodec: SwitchCodec

    /** Checks prerequisites such as environment availability before any queued input is consumed. */
    public suspend fun beforeConsumeSteer(host: ProviderHost, settings: KodexAgentSettings) {}

    /**
     * Executes one sampling attempt. [prefix] is lazy so a provider that supplies its own context
     * need not resolve it. After an in-flight steer cancellation, return [RequestFinish.Continue]
     * at a safe point without consuming the queue or recording a terminal Stop.
     */
    public suspend fun requestLlm(
        host: ProviderHost,
        turn: ProviderTurn,
        prefix: suspend (KodexAgentSettings) -> List<ResponseItem.HistoryItem>,
    ): RequestFinish

    public suspend fun compact(
        host: ProviderHost,
        turn: ProviderTurn,
        trigger: CompactionTrigger,
        reason: CompactionReason,
        phase: CompactionPhase,
    ): Int

    /** Completes a locally dispatched tool and updates its pending snapshot atomically. */
    public suspend fun completeToolCall(host: ProviderHost, completed: AgentCommit.CompletedTool): Int

    /** Settles dangling records, reporting each durable partial effect before attempting the next. */
    public suspend fun clearPending(
        host: ProviderHost,
        message: String,
        includeAwaits: Boolean = false,
        onCommitted: (Int) -> Unit = {},
    ): Int

    public fun supportsAutoCompaction(settings: KodexAgentSettings): Boolean

    /** Providers without dynamic configuration expose an empty snapshot. */
    public fun observeConfigOptions(): Flow<List<AcpConfigOption>> = flowOf(emptyList())

    /** Applies a live option under the caller's execution ownership and persists the confirmed value. */
    public suspend fun setConfigOption(host: ProviderHost, configId: String, value: String): List<AcpConfigOption> =
        throw UnsupportedOperationException("This provider does not support live configuration.")

    public suspend fun onEnvironmentDisconnected(environmentId: String, generation: Long) {}

    /** Releases resident resources without invalidating durable continuation state. */
    public suspend fun close() {}
}

/** Output of a provider's explicit or automatic compaction, before the host commits it. */
public data class ProviderCompaction(
    public val checkpoint: CompactionCheckpoint,
    /** Null clears the cursor; native in-place compaction can return the retained cursor. */
    public val continuation: ContinuationCursor? = null,
    public val usage: LlmRequestMeta = LlmRequestMeta.Compaction(0L),
)

/** Read-only history plus scoped, fenced operations for the active provider. */
public interface ProviderHost {
    public val storage: KodexAgentStorage
    /** The resume reason for this sampling attempt, or null for ordinary provider operations. */
    public val resumeReason: ResumeReason? get() = null

    /** Rechecks cancellation and lease ownership before starting a remote operation. */
    public suspend fun requireActiveTurn()

    /**
     * A level-triggered view: checks the live queue on collection and on changes. Signals only
     * when [hasValidLeadingSteer] holds. Signals do not reserve or consume the head.
     */
    public fun observeLeadingSteer(): Flow<Unit>

    /**
     * Checks the live queue head: a non-empty, unsettled steer for the current history epoch (or
     * with no expected epoch). A non-steer head blocks later items. Input type is irrelevant.
     */
    public suspend fun hasValidLeadingSteer(): Boolean

    /**
     * Publishes streaming state, exposing the fixed settings snapshot, output slots, and atomic
     * streaming writes through [StreamingTurnScope]. The host captures the owner's fence for
     * callbacks dispatched on provider reader coroutines and rejects writes after the scope ends.
     * On exit it restores the projection from durable history.
     */
    public suspend fun <T> withStreamingTurn(
        allowEmpty: Boolean = false,
        block: suspend StreamingTurnScope.() -> T,
    ): T

    /**
     * Runs [produce] with compaction ownership. On success atomically writes the checkpoint,
     * next-window settings (including the selected continuation), and usage at one index.
     */
    public suspend fun withCompactingTurn(
        produce: suspend (snapshotIndex: Int, settings: KodexAgentSettings) -> ProviderCompaction,
    ): Int

    /** Commits one batch if both [expected] and the owning lease still match, then refreshes state. */
    public suspend fun commit(expected: StorageFrontier, commits: List<AgentCommit>): Int

    /** Records a provider-raised question using the host's normal ask persistence and delivery. */
    public suspend fun createAskUser(questions: RequestUserInputArgs, deliveryMode: AskUserDeliveryMode): AskUserEntry
}
