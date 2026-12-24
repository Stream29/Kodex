package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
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
}

public typealias CheckpointCommit =
    suspend (MainTrackFrontier, List<AgentCommit>, Long?, List<PendingRecord>?) -> Long

public interface RequestControl {
    public suspend fun requireActiveTurn()
    public fun observePreemptingControl(): Flow<Unit>
    public suspend fun hasValidPreemptingControl(): Boolean
    public suspend fun currentControlsVersion(): Long
    public fun observeControlsVersion(): Flow<Long>
    public suspend fun <T> withStreamingOutput(block: suspend ProviderStreamSink.() -> T): T
}

public interface RequestWrites {
    public val storage: KodexAgentStorage
    public suspend fun currentFrontier(): MainTrackFrontier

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
