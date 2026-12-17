package io.github.stream29.kodex.agentstate.contract

import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSource
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableResponsesObservation
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.AcpPromptScope
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResumeReason
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import kotlinx.coroutines.flow.Flow

public sealed interface AcpPreemptDecision {
    public data object None : AcpPreemptDecision
    public data object NormalPreempt : AcpPreemptDecision
    public data class AcpAwaitWon(public val awaitId: AwaitId, public val commandId: String) : AcpPreemptDecision
}

/**
 * Runner-owned continuation obligation when no new renderable inbound input is present for a
 * sampling request. Providers must not guess this obligation from the latest durable phase or
 * commit count.
 */
public enum class ContinuationObligation {
    /** No independent continuation obligation beyond direct inputs or [ProviderTurn.resumeReason]. */
    None,

    /** Pending tool execution or await just settled and the model should continue. */
    SettledWork,

    /** An in-flight sampling attempt was interrupted before completion and should resume. */
    InterruptedWork,
}

/** Pending native ACP questions and answers whose Steer has not reached history both wait. */
public suspend fun KodexAgentStorage.hasPendingAcpNativeAsk(
    expectedRevertClock: RevertClock,
    externalSessionId: String? = null,
): Boolean {
    val asks = (getLastCommitsIn(0..Int.MAX_VALUE, AgentCommitType.AskUserTypes, 1, expectedRevertClock)
        .lastOrNull()?.commit as? AskUserSnapshot)?.entries.orEmpty().filter { ask ->
        val source = ask.source as? AskUserSource.AcpNative
        ask.cancelled == null && ask.deliveryMode == AskUserDeliveryMode.SteerTurn &&
            source != null && (externalSessionId == null || externalSessionId == source.externalSessionId)
    }
    if (asks.any { it.isPending }) return true
    val owner = agentId ?: return false
    val answers = asks.filter { it.answer != null }.mapTo(mutableSetOf()) {
        DynamicEventId.Resolved(owner, expectedRevertClock, it.askId).encode()
    }
    return answers.isNotEmpty() && findCommittedSourceEventIds(answers, expectedRevertClock) != answers
}

/**
 * Sampling obligations owned by the active turn runner. Providers always read inbound message
 * payloads from durable storage rather than an in-memory copy.
 *
 * [beforeInputsIndex] is the main-track index immediately before the first newly committed inbound
 * input of the current unattempted turn batch (`-1` for empty storage), or `null` when no such
 * new input is pending.
 */
public data class ProviderTurn(
    /** Null for ordinary sampling; otherwise the reason for the accepted resume obligation. */
    public val resumeReason: ResumeReason? = null,
    public val beforeInputsIndex: Int? = null,
    public val continuationObligation: ContinuationObligation = ContinuationObligation.None,
    /** Distinguishes a reasonless durable Resume from an ordinary request. */
    public val resumeRequested: Boolean = resumeReason != null,
) {
    init {
        require(beforeInputsIndex == null || beforeInputsIndex >= -1) {
            "beforeInputsIndex must be >= -1: $beforeInputsIndex"
        }
    }
}

/** Supplies the Turn's complete transient context for the requested workspace-doc policy. */
public fun interface AgentContextPrefixSource {
    public suspend fun resolve(
        settings: KodexAgentSettings,
        includeWorkspaceDocs: Boolean,
    ): AgentContextPrefix

    public suspend fun resolve(settings: KodexAgentSettings): AgentContextPrefix =
        resolve(settings, includeWorkspaceDocs = true)
}

/**
 * Turn-scoped stateful transport session held by the active Turn host and borrowed by
 * per-step [AgentLlmProvider] instances within the same Turn lease.
 *
 * Implementations own connection lifecycle, in-memory continuation baselines, and
 * Turn-scoped fallback or self-heal state. Never shared across Turns, leases, forks,
 * or Agents.
 */
public interface AgentLlmTurnSession : AutoCloseable {
    /**
     * Resets active transport connections and clears in-memory continuation baselines
     * while preserving Turn-scoped disable latches and per-Turn counters.
     */
    public fun reset()

    /** Idempotently releases all transport connections and resources owned by this Turn. */
    override fun close()
}

/** Protocol-specific transitions scoped to a Turn. The runtime owns the queue and lease. */
public interface AgentLlmProvider {
    public val switchCodec: SwitchCodec

    /**
     * Optionally opens a Turn-scoped [AgentLlmTurnSession] to be held by the active Turn host
     * for the lifetime of a single Turn lease. Returns `null` by default for stateless providers.
     */
    public fun openTurnSession(): AgentLlmTurnSession? = null

    /** Checks prerequisites such as environment availability before any queued input is consumed. */
    public suspend fun beforeConsumeSteer(host: ProviderHost, settings: KodexAgentSettings) {}

    /**
     * Runs sampling with bounded, provider-owned retries and automatic compaction. [prefix] is
     * supplied from the Turn's snapshot (with `includeWorkspaceDocs = false` when the remote
     * runner owns doc loading, such as ACP). The provider projects it for its own protocol and
     * may omit items already known to be carried by a validated remote continuation.
     * Return [RequestFinish.Deferred] if a preempting control
     * arrived before sampling was attempted, [RequestFinish.Skipped] if there is nothing to
     * sample, [RequestFinish.Continue] if sampling was attempted and cooperatively cancelled or
     * requires continuation, and [RequestFinish.Finish] on normal completion. Only hand off tools
     * once the call set is closed.
     */
    public suspend fun requestLlm(
        host: ProviderHost,
        turn: ProviderTurn,
        prefix: AgentContextPrefixSource,
    ): RequestFinish

    /** Manual checkpoints obtain their successor from the host; automatic checkpoints resume. */
    public suspend fun compact(
        host: ProviderHost,
        prefix: AgentContextPrefixSource,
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
}

/** Read-only history plus scoped, fenced operations for the active provider. */
public interface ProviderHost {
    public val storage: KodexAgentStorage

    /** Captures the current durable main-track frontier for a subsequent conditional write. */
    public suspend fun currentFrontier(): MainTrackFrontier

    /** Rechecks cancellation and lease ownership before starting a remote operation. */
    public suspend fun requireActiveTurn()

    /**
     * Conservative level-triggered wake signal backed only by the in-memory control mirror and
     * revert clock (zero Redis/PG I/O). Callers must confirm preemption authoritatively with
     * [hasValidPreemptingControl]. Signals never reserve or consume the queue.
     */
    public fun observePreemptingControl(): Flow<Unit>

    /**
     * Authoritatively refreshes the live control queue under lease ownership and checks whether
     * the first effective (non-provably-no-op) control is a nonempty [TurnControl.Steer],
     * [TurnControl.ReconfigureExecution], or [TurnControl.Revert].
     */
    public suspend fun hasValidPreemptingControl(): Boolean

    /** Open a scope before dispatch. A null result requires rechecking the queue and lease. */
    public suspend fun openAcpPromptScope(
        invocationId: String,
        attachmentGeneration: Long,
        expectedEpoch: RevertClock,
    ): AcpPromptScope? = null

    /** Recheck the queue and claim a live wait at most once for this prompt. */
    public suspend fun evaluateAcpPreemption(
        scope: AcpPromptScope,
        existingWinner: Pair<AwaitId, String>? = null,
    ): AcpPreemptDecision = if (hasValidPreemptingControl()) AcpPreemptDecision.NormalPreempt else AcpPreemptDecision.None

    /** Seal a winner only after cancellation was acknowledged without a superseding stop or error. */
    public suspend fun sealAcpPromptScope(
        scope: AcpPromptScope,
        winner: Pair<AwaitId, String>? = null,
    ) {}

    /**
     * Publishes at most one ordered output stream for the active turn. The host attaches the
     * `(revertClock, turnClock, flowId)` identity and monotonic offsets. An old emission cannot
     * write to a replacement stream. Closing publication does not change the durable AgentState.
     */
    public suspend fun <T> withStreamingOutput(
        block: suspend ProviderStreamSink.() -> T,
    ): T

    /** Commits a closed history boundary with both clocks, the captured main-track position, and optional replay fence. */
    public suspend fun commit(
        expected: MainTrackFrontier,
        commits: List<AgentCommit>,
        replayThrough: Int? = null,
    ): Int

    /** Atomically commits model output and any pending tool drafts at the frontier used for sampling. */
    public suspend fun commitModelResponse(
        expected: MainTrackFrontier,
        commits: List<AgentCommit>,
        pendingDrafts: List<PendingToolDraft>? = null,
        replayThrough: Int? = null,
    ): Int {
        check(pendingDrafts.isNullOrEmpty()) { "This provider host does not support fenced pending drafts." }
        return commit(expected, commits, replayThrough)
    }

    /**
     * Appends under both durable clocks, merging any settings patch with the current settings.
     * When [pendingDrafts] is non-null, durable storage materializes unanchored await intents
     * against the authoritative storage clock inside the write transaction.
     */
    public suspend fun append(
        commits: List<AgentCommit>,
        patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)? = null,
        pendingDrafts: List<PendingToolDraft>? = null,
    ): Int

    /** Observation only. A stopped worker may still own its lease during cancellation cleanup. */
    public suspend fun recordResponsesObservation(observation: StableResponsesObservation) {
        append(listOf(observation))
    }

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
    public suspend fun createAskUser(
        questions: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode,
        source: AskUserSource? = null,
    ): AskUserEntry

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

    /**
     * Durably invalidates the current active ACP continuation under write ownership when it still
     * matches [externalSessionId].
     *
     * Only `cancel_unfenced` is accepted as [reason]. Returns `true` when this call appended
     * `StableContinuationInvalid(reason)`, or `false` when the durable active ACP binding no
     * longer points to [externalSessionId]. Never mutates a replacement cursor; throws on lease
     * loss, clock mismatch, or storage failure.
     */
    public suspend fun invalidateAcpContinuationIfCurrent(
        externalSessionId: String,
        reason: String,
    ): Boolean

    /**
     * Borrows or lazily installs the Turn-scoped [AgentLlmTurnSession] owned by this Turn host.
     *
     * Returns `null` when this host does not manage a Turn session slot, keeping providers
     * stateless over HTTP SSE.
     */
    public fun turnSession(factory: () -> AgentLlmTurnSession?): AgentLlmTurnSession? = null

    /**
     * Resets any active [AgentLlmTurnSession] owned by this Turn host without clearing
     * Turn-scoped disable latches or per-Turn counters.
     */
    public fun resetTurnSession(): Unit = Unit
}

/** Typed output sink scoped to the stream that produced it, not to the current output slot. */
public fun interface ProviderStreamSink {
    public suspend fun emit(event: AgentStreamEvent)
}
