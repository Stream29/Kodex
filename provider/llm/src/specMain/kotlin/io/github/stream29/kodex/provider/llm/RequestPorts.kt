package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.contract.AcpDispatchReadback
import io.github.stream29.kodex.agentstorage.contract.AcpNativeAskCleanupOutcome
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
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
}
