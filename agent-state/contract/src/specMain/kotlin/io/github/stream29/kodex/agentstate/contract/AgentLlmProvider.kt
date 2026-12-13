package io.github.stream29.kodex.agentstate.contract

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.ResumeReason
import io.github.stream29.kodex.agentturn.contract.TurnControl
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

/** Protocol-specific transitions scoped to a Turn. The runtime owns the queue and lease. */
public interface AgentLlmProvider {
    public val switchCodec: SwitchCodec

    /** Checks prerequisites such as environment availability before any queued input is consumed. */
    public suspend fun beforeConsumeSteer(host: ProviderHost, settings: KodexAgentSettings) {}

    /**
     * Runs sampling with bounded, provider-owned retries and automatic compaction. [prefix] is
     * lazy so ACP need not resolve it. Return [RequestFinish.Skipped] if there is nothing to sample,
     * and [RequestFinish.Preempted] at a control safe point without consuming the queue. Only
     * hand off tools once the call set is closed.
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

    public suspend fun clearPendingMatching(
        host: ProviderHost,
        message: String,
        includeAwaits: Boolean = false,
        shouldClear: (PendingRecord) -> Boolean = { true },
        onCommitted: (Int) -> Unit = {},
    ): Int = clearPendingUsingLegacy(host.storage, host.currentFrontier(), includeAwaits, shouldClear) {
        clearPending(host, message, includeAwaits, onCommitted)
    }

    /** Providers without dynamic configuration expose an empty snapshot. */
    public fun observeConfigOptions(): Flow<List<AcpConfigOption>> = flowOf(emptyList())

    public suspend fun onEnvironmentDisconnected(environmentId: String, generation: Long) {}

    /** Releases resident resources without invalidating durable continuation state. */
    public suspend fun close() {}
}

/** Read-only history plus scoped, fenced operations for the active provider. */
public interface ProviderHost {
    public val storage: KodexAgentStorage

    /** Captures the current durable main-track frontier for a subsequent conditional write. */
    public suspend fun currentFrontier(): MainTrackFrontier

    /** Rechecks cancellation and lease ownership before starting a remote operation. */
    public suspend fun requireActiveTurn()

    /**
     * A level-triggered view: checks the live queue on collection and on changes. Signals only
     * when [hasValidLeadingSteer] holds, for AwaitPending wakeup and takeover.
     * Signals do not reserve or consume the head.
     */
    public fun observeLeadingSteer(): Flow<Unit>

    /**
     * Checks only the live queue head for a nonempty [TurnControl.Steer] whose target epoch
     * is null or matches the current revert clock. Input type is irrelevant.
     */
    public suspend fun hasValidLeadingSteer(): Boolean

    /**
     * Checks the live queue on collection and on changes. Signals when
     * [hasValidPreemptingControl] holds, without reserving or consuming the head.
     */
    public fun observePreemptingControl(): Flow<Unit>

    /**
     * Checks only the live queue head for a nonempty [TurnControl.Steer] or
     * [TurnControl.ReconfigureExecution]. Its target epoch must be null or match the current
     * revert clock. Used for sampling preemption, not AwaitPending takeover.
     */
    public suspend fun hasValidPreemptingControl(): Boolean

    /**
     * Publishes at most one ordered output stream for the active turn. The host attaches the
     * `(revertClock, turnClock, flowId)` identity and monotonic offsets. An old emission cannot
     * write to a replacement stream. Closing publication does not change the durable AgentState.
     */
    public suspend fun <T> withStreamingOutput(
        block: suspend ProviderStreamSink.() -> T,
    ): T

    /** Commits a closed history boundary with both clocks and the captured main-track position. */
    public suspend fun commit(expected: MainTrackFrontier, commits: List<AgentCommit>): Int

    /** Appends under both durable clocks, merging any settings patch with the current settings. */
    public suspend fun append(
        commits: List<AgentCommit>,
        patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)? = null,
    ): Int

    /** Adds to the latest pending snapshot under both durable clocks. */
    public suspend fun addPending(pending: PendingRecord): Int

    /**
     * With both clocks still current, removes this exact [pending] record from the latest pending
     * snapshot and appends [completed] in the same group. No main-track position check: a parallel
     * completion must merge with the current snapshot, never replace it with a stale list.
     * Null [completed] retires an orphan record that has no replayable result.
     */
    public suspend fun settlePending(
        pending: PendingRecord,
        completed: AgentCommit.CompletedTool?,
        trailingCommits: List<AgentCommit> = emptyList(),
        patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)? = null,
    ): Int

    /**
     * Delegates to [MutableKodexAgentStorage.replacePendingIfAt] with both active durable clocks.
     * Replaces the exact [oldPending] in place with [newPending] and returns the new snapshot's
     * commit index. Other records are untouched; a missing or changed record is rejected.
     */
    public suspend fun replacePending(oldPending: PendingRecord, newPending: PendingRecord): Int

    /** Records a provider-raised question using the host's normal ask persistence and delivery. */
    public suspend fun createAskUser(questions: RequestUserInputArgs, deliveryMode: AskUserDeliveryMode): AskUserEntry

    /**
     * Rolls back an unattempted ACP continuation or watermark write using durable storage as the
     * single source of truth.
     *
     * Implementations inspect the current durable frontier under write ownership:
     * - If the durable active ACP cursor does not match [externalSessionId], no-op and return `false`.
     * - If [created] is `true`, append `StableContinuationInvalid("prompt_not_attempted")` and return `true`.
     * - If [created] is `false` and `lastDispatchedCommitIndex == expectedNextWatermark`, rewrite
     *   `StableContinuation` restoring `lastDispatchedCommitIndex = previousWatermark` and return `true`.
     */
    public suspend fun rollbackAcpContinuationIfPresent(
        externalSessionId: String,
        created: Boolean,
        expectedNextWatermark: Int,
        previousWatermark: Int?,
    ): Boolean
}

/** Typed output sink scoped to the stream that produced it, not to the current output slot. */
public fun interface ProviderStreamSink {
    public suspend fun emit(event: AgentStreamEvent)
}
