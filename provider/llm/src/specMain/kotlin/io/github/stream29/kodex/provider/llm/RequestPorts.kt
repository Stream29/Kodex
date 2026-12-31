package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.contract.AcpDispatchReadback
import io.github.stream29.kodex.agentstorage.contract.AcpNativeAskCleanupOutcome
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.ManualCompactionPreReclaimSource
import io.github.stream29.kodex.agentstorage.contract.ManualCompactionPreReclaimSourcePrefix
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.isExplicitResumeSourceEventId
import io.github.stream29.kodex.agentstorage.contract.isLegacyControlDeliverySourceEventId
import io.github.stream29.kodex.agentstorage.contract.isManualCompactionPreReclaimSourceEventId
import io.github.stream29.kodex.agentstorage.contract.manualCompactionPreReclaimSourceIds
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import kotlinx.coroutines.flow.Flow

public enum class ContinuationObligation {
    None,
    SettledWork,
    InterruptedWork,
}

public data class ProviderTurn(
    public val resumeReason: ResumeReason? = null,
    public val beforeInputsIndex: Long? = null,
    public val continuationObligation: ContinuationObligation = ContinuationObligation.None,
    public val resumeRequested: Boolean = resumeReason != null,
    public val controlsVersion: Long? = null,
) {
    init {
        require(beforeInputsIndex == null || beforeInputsIndex >= 0) {
            "beforeInputsIndex must be >= 0: $beforeInputsIndex"
        }
    }
}

public enum class SteerPreflightResult {
    Ready,
    /** Re-read controls without consuming or acknowledging the selected Steer. */
    YieldToSafepoint,
}

public fun interface ProviderStreamSink {
    public suspend fun emit(event: AgentStreamEvent)

    /**
     * Emits an incremental event, calling [recovery] synchronously only if this emission opens
     * a fresh stream generation that needs the active part's header and full uncommitted text.
     */
    public suspend fun emit(
        event: AgentStreamEvent,
        recovery: () -> List<AgentStreamEvent>,
    ) {
        emit(event)
    }
}

public typealias CheckpointCommit =
    suspend (MainTrackFrontier, List<AgentCommit>, Long?, List<PendingRecord>?) -> Long

public enum class AcpOutputSealMode {
    None,
    SealCommitted,
    DeferReasoning,
    SealDeferredHandover,
}

public interface RequestControl {
    public suspend fun requireActiveTurn()

    /**
     * Checks the direct failure of this request. True proves ordinary writes by the original turn
     * are revoked. False includes missing evidence and never authorizes a write.
     */
    public suspend fun isTurnWriteRevoked(cause: Exception): Boolean = false

    /**
     * True only if the request's original lease and turn clock are live at the time of the read,
     * including while cancelling. This does not authorize ordinary writes. Defaults to no proof.
     * @throws Exception if the lease cannot be read.
     */
    public suspend fun holdsTurnLease(): Boolean = false

    public fun observePreemptingControl(): Flow<Unit>
    public suspend fun hasValidPreemptingControl(): Boolean
    public suspend fun currentControlsVersion(): Long
    public fun observeControlsVersion(): Flow<Long>
    public suspend fun <T> withStreamingOutput(block: suspend ProviderStreamSink.() -> T): T

    /**
     * Opens a streaming output scope, optionally deferring stream creation until the first
     * qualifying event when [openOnEntry] is `false`. The default delegates to
     * [withStreamingOutput] solely for compatibility with existing [RequestControl]
     * implementations and does not guarantee deferred opening.
     */
    public suspend fun <T> withStreamingOutput(
        openOnEntry: Boolean,
        block: suspend ProviderStreamSink.() -> T,
    ): T = withStreamingOutput(block)

    /**
     * Recovery-only settlement for a model response commit whose reply was lost. Verifies
     * lease, generation, turn clock, and actual frontier under the owner's write lock before
     * sealing [commitIndex] (when [hasSealableOutput] is true and main track advanced) or revoking.
     */
    public suspend fun settleRecoveredModelResponse(
        expected: MainTrackFrontier,
        commitIndex: Long,
        hasSealableOutput: Boolean,
    ) {}

    /** Discards the active unsealed stream segment (e.g. an emitted ACP alert segment). */
    public suspend fun discardStreamingOutput() {}

    /** Attaches [mode] to ACP output commits executed inside [block]. */
    public suspend fun <T> withAcpCommitSeal(
        mode: AcpOutputSealMode,
        block: suspend () -> T,
    ): T = block()

    /** Verifies a uniquely recovered ACP commit group under the write lock before sealing. */
    public suspend fun confirmAcpRecoveredSeal(
        expected: MainTrackFrontier,
        commitIndex: Long,
        mode: AcpOutputSealMode,
    ) {}

    /** Completes sealing for the pending ACP segment after trailing `PartEnded`. */
    public suspend fun completeAcpOutputSeal(mode: AcpOutputSealMode) {}

    /** Aborts any pending or deferred ACP seal and revokes its unsealed stream. */
    public suspend fun abortAcpOutputSeal() {}
}

public interface RequestWrites {
    public val storage: KodexAgentStorage
    public suspend fun currentFrontier(): MainTrackFrontier

    /**
     * Only the original writer may read back a lost commit(before, listOf(expectedCursor)).
     * The caller must retain this prompt's binding, purpose and intent. A unique local
     * position is valid only at its checked frontier, never a send or settlement receipt.
     */
    public suspend fun readBackAcpDispatch(
        before: MainTrackFrontier,
        expectedCursor: Continuation.Acp,
    ): AcpDispatchReadback

    public suspend fun commit(
        expected: MainTrackFrontier,
        commits: List<AgentCommit>,
        replayThrough: Long? = null,
        expectedPending: List<PendingRecord>? = null,
    ): Long

    public suspend fun commitModelResponse(
        expected: MainTrackFrontier,
        commits: List<AgentCommit>,
        pendingDrafts: List<PendingToolDraft>? = null,
        replayThrough: Long? = null,
    ): Long

    public suspend fun recordResponsesObservation(observation: StableResponsesObservation)
    public suspend fun drainDeferredProgressNotes()

    public suspend fun settlePending(
        pending: PendingRecord,
        completed: AgentCommit.CompletedTool?,
        trailingCommits: List<AgentCommit> = emptyList(),
        patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)? = null,
    ): Long
}

/** Caller-supplied explicit source keys for command-bound ACP pre-mutation revocation. */
public data class AcpPreMutationSourceCheck(
    public val sourceEventId: String,
    public val conflictSourceEventIds: Set<String> = emptySet(),
) {
    init {
        require(sourceEventId.isNotBlank() && '\u0000' !in sourceEventId) {
            "ACP pre-mutation revocation sourceEventId must be non-blank without NUL."
        }
        require(!sourceEventId.startsWith("control:")) {
            "ACP pre-mutation revocation sourceEventId must not use the 'control:' terminal receipt namespace."
        }
        require(!isExplicitResumeSourceEventId(sourceEventId) && !isLegacyControlDeliverySourceEventId(sourceEventId)) {
            "ACP pre-mutation revocation sourceEventId must not use an explicit Resume or legacy delivery namespace."
        }
        if (sourceEventId.startsWith(ManualCompactionPreReclaimSourcePrefix)) {
            require(isManualCompactionPreReclaimSourceEventId(sourceEventId)) {
                "Malformed manual-compaction pre-reclaim sourceEventId."
            }
        }
        for (conflictId in conflictSourceEventIds) {
            require(conflictId.isNotBlank() && '\u0000' !in conflictId) {
                "ACP pre-mutation revocation conflictSourceEventId must be non-blank without NUL."
            }
        }
        require(sourceEventId !in conflictSourceEventIds) {
            "sourceEventId must not also appear in conflictSourceEventIds."
        }
    }

    public companion object {
        /** Builds the three-valued pre-reclaim source check for a manual compaction command. */
        public fun forManualCompaction(source: ManualCompactionPreReclaimSource): AcpPreMutationSourceCheck {
            val allKeys = manualCompactionPreReclaimSourceIds(source.commandId)
            val primary = allKeys.getValue(source.resumeIntent)
            val conflicts = buildSet {
                for ((intent, key) in allKeys) {
                    if (intent != source.resumeIntent) add(key)
                }
            }
            return AcpPreMutationSourceCheck(
                sourceEventId = primary,
                conflictSourceEventIds = conflicts,
            )
        }
    }
}

/** Reason why an existing ACP continuation `K` was not active at the checked frontier. */
public enum class AcpContinuationInactiveReason {
    EmptyHistory,
    NotAcpRunner,
    NoActiveContinuation,
    BindingMismatch,
    SessionMismatch,
    CursorMismatch,
}

/** Outcome of actively surrendering an existing ACP continuation `K` before the first mutable remote action. */
public sealed interface AcpContinuationRevocationResult {
    public val frontier: MainTrackFrontier
    public val head: TimelineHead

    /**
     * Newly committed `Continuation.Invalid("compaction_detach", historyUpperBound)` and verified
     * post-write state; caller must drive all subsequent branches from [frontier] and [head].
     */
    public data class Revoked(
        public val commitIndex: Long,
        public val externalSessionId: String,
        public val revokedCursor: Continuation.Acp,
        public val revokedCursorPosition: HistoryPosition,
        public val historyUpperBound: Long?,
        public val sourceEventId: String?,
        override val frontier: MainTrackFrontier,
        override val head: TimelineHead,
    ) : AcpContinuationRevocationResult {
        init {
            require(commitIndex > 0L) { "commitIndex must be positive: $commitIndex" }
            require(externalSessionId.isNotBlank()) { "externalSessionId must not be blank." }
            require(historyUpperBound == null || historyUpperBound >= 0L) {
                "historyUpperBound must be null or non-negative: $historyUpperBound"
            }
            require(frontier.mainTrackIndex == commitIndex) {
                "Revoked frontier mainTrackIndex (${frontier.mainTrackIndex}) must equal commitIndex ($commitIndex)."
            }
            require(head.revertClock == frontier.revertClock && head.headIndex >= commitIndex) {
                "Revoked head ($head) must match frontier ($frontier) at or after commitIndex ($commitIndex)."
            }
        }
    }

    /**
     * [sourceEventId] already exists on a `Continuation.Invalid("compaction_detach")` row in this
     * revert clock. No second write occurred; callers must not blindly replay remote mutations.
     */
    public data class AlreadyRevokedBySource(
        public val sourceEventId: String,
        public val existingRow: IndexedAgentCommit,
        override val frontier: MainTrackFrontier,
        override val head: TimelineHead,
    ) : AcpContinuationRevocationResult

    /**
     * Either a sibling intent key in `conflictSourceEventIds` is already committed, or
     * [conflictingSourceEventId] is occupied by a non-matching commit row.
     */
    public data class SourceConflict(
        public val conflictingSourceEventId: String,
        public val existingRow: IndexedAgentCommit,
        override val frontier: MainTrackFrontier,
        override val head: TimelineHead,
    ) : AcpContinuationRevocationResult

    /**
     * Unanswered or undelivered native asks remain bound to [externalSessionId]; refusing to
     * revoke `K` or mutate `E` so manual compaction falls back locally and switches preserve asks.
     */
    public data class BlockedByNativeAsk(
        public val externalSessionId: String,
        public val unansweredAskIds: Set<AskId>,
        public val undeliveredAskIds: Set<AskId>,
        override val frontier: MainTrackFrontier,
        override val head: TimelineHead,
    ) : AcpContinuationRevocationResult {
        init {
            require(unansweredAskIds.isNotEmpty() || undeliveredAskIds.isNotEmpty()) {
                "BlockedByNativeAsk requires at least one unanswered or undelivered ask ID."
            }
        }
    }

    /** No matching active cursor `K` exists for the requested session (e.g. fresh uncommitted `E`). */
    public data class NotActive(
        public val reason: AcpContinuationInactiveReason,
        override val frontier: MainTrackFrontier,
        override val head: TimelineHead,
    ) : AcpContinuationRevocationResult
}

public interface RemoteToolWrites {
    public suspend fun append(
        commits: List<AgentCommit>,
        patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)? = null,
        pendingDrafts: List<PendingToolDraft>? = null,
    ): Long

    public suspend fun addPending(pending: PendingRecord): Long
    public suspend fun replacePending(oldPending: PendingRecord, newPending: PendingRecord): Long

    public suspend fun createAskUser(
        questions: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode,
        source: AskUserSource.AcpNative,
        expectedAcpCursor: HistoryPosition,
    ): AskUserEntry

    public suspend fun withdrawPendingAcpNativeAsksSinceCursor(
        cursorPosition: HistoryPosition,
        externalSessionId: String,
    ): AcpNativeAskCleanupOutcome

    public suspend fun invalidateAcpContinuationIfCurrent(
        externalSessionId: String,
        reason: String,
        historyUpperBound: Long?,
    ): Boolean

    public suspend fun revokeAcpContinuationBeforeRemoteMutation(
        expectedFrontier: MainTrackFrontier,
        expectedHeadIndex: Long,
        expectedPending: List<PendingRecord>,
        externalSessionId: String,
        expectedCursor: Continuation.Acp? = null,
        expectedCursorPosition: HistoryPosition? = null,
        sourceCheck: AcpPreMutationSourceCheck? = null,
    ): AcpContinuationRevocationResult
}
