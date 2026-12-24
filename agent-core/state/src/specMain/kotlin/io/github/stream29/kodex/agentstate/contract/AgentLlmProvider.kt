package io.github.stream29.kodex.agentstate.contract

import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSource
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableResponsesObservation
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.contract.AcpNativeAskCleanupOutcome
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResumeReason
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.tool.requestuserinput.InvalidAskUserException
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

public enum class ContinuationObligation {
    None,

    SettledWork,

    InterruptedWork,
}

/**
 * Returns the subset of matching `SteerTurn` `AcpNative` asks from the latest `Snapshot.AskUser`
 * at [expectedRevertClock] that are still unanswered or have a current-epoch answer not yet
 * delivered to the owner's main track. Either the recipient delivery key or the legacy bare event
 * ID proves consumption for that ask.
 */
public expect suspend fun KodexAgentStorage.findPendingAcpNativeAskIds(
    expectedRevertClock: RevertClock,
    externalSessionId: String? = null,
    askIds: Set<AskId>? = null,
): Set<AskId>

/**
 * Shared waiting predicate for one ACP continuation cursor:
 * - Unanswered asks match only [waitingForAskIds] (or all same-[externalSessionId] asks when `null`).
 * - Current-epoch answered asks not yet delivered to the owner's main track always match for
 *   [externalSessionId], even when [waitingForAskIds] is empty.
 */
public expect suspend fun KodexAgentStorage.hasPendingAcpNativeAskOrDelivery(
    expectedRevertClock: RevertClock,
    externalSessionId: String,
    waitingForAskIds: Set<AskId>?,
): Boolean

/**
 * Returns whether the latest `Snapshot.AskUser` at [expectedRevertClock] contains an unanswered
 * `SteerTurn` `AcpNative` ask or a current-epoch answer not yet delivered to the owner's main track.
 * Either the recipient delivery key or the legacy bare event ID proves consumption for that ask.
 * Answers with no `resolvedRevertClock`, a different epoch, or no [KodexAgentStorage.agentId] do not wait.
 *
 * [externalSessionId] restricts matching to one ACP session when non-null. [askIds] restricts
 * matching to agent-local [AskId]s; `null` includes all matching asks, and an empty set returns
 * `false` without reading storage.
 *
 * @throws io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException if a fenced
 *   storage read observes a revert clock different from [expectedRevertClock].
 */
public expect suspend fun KodexAgentStorage.hasPendingAcpNativeAsk(
    expectedRevertClock: RevertClock,
    externalSessionId: String? = null,
    askIds: Set<AskId>? = null,
): Boolean

/** PostgreSQL can fetch the last row of each ACP leaf in one snapshot without materializing the timeline. */
public fun interface AcpHistoryBounds {
    public suspend fun readAcpHistoryBound(frontier: MainTrackFrontier): Long?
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

public fun interface AgentContextPrefixSource {
    /** Remote instructions can change without a settings or history commit. */
    public val hasRemoteWorkspace: Boolean get() = false

    public suspend fun resolve(
        settings: KodexAgentSettings,
        includeWorkspaceDocs: Boolean,
    ): AgentContextPrefix

    public suspend fun resolve(settings: KodexAgentSettings): AgentContextPrefix =
        resolve(settings, includeWorkspaceDocs = true)
}

public interface AgentLlmTurnSession : AutoCloseable {
    public fun reset()

    override fun close()
}

public enum class SteerPreflightResult {
    /** The provider is ready to consume the selected Steer immediately. */
    Ready,

    /**
     * The provider waited for availability or observed a control version change and is yielding
     * back to the Turn safepoint without consuming or acknowledging the selected Steer.
     */
    YieldToSafepoint,
}

public interface AgentLlmProvider {
    public val switchCodec: SwitchCodec

    public fun openTurnSession(): AgentLlmTurnSession? = null

    public suspend fun beforeConsumeSteer(
        host: ProviderHost,
        settings: KodexAgentSettings,
        controlsVersion: Long? = null,
    ): SteerPreflightResult = SteerPreflightResult.Ready

    public suspend fun requestLlm(
        host: ProviderHost,
        turn: ProviderTurn,
        prefix: AgentContextPrefixSource,
    ): RequestFinish

    public suspend fun compact(
        host: ProviderHost,
        prefix: AgentContextPrefixSource,
        trigger: CompactionTrigger,
        reason: CompactionReason,
        phase: CompactionPhase,
    ): Long

    public suspend fun completeToolCall(host: ProviderHost, completed: AgentCommit.CompletedTool): Long

}

public interface ProviderHost {
    public val storage: KodexAgentStorage

    public val compactionCommandId: String? get() = null

    public suspend fun currentFrontier(): MainTrackFrontier

    public suspend fun requireActiveTurn()

    public fun observePreemptingControl(): Flow<Unit>

    public suspend fun hasValidPreemptingControl(): Boolean

    public suspend fun currentControlsVersion(): Long = 0L

    public fun observeControlsVersion(): Flow<Long> = emptyFlow()

    public suspend fun <T> withStreamingOutput(
        block: suspend ProviderStreamSink.() -> T,
    ): T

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
    ): Long {
        check(pendingDrafts.isNullOrEmpty()) { "This provider host does not support fenced pending drafts." }
        return commit(expected, commits, replayThrough)
    }

    public suspend fun append(
        commits: List<AgentCommit>,
        patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)? = null,
        pendingDrafts: List<PendingToolDraft>? = null,
    ): Long

    public suspend fun recordResponsesObservation(observation: StableResponsesObservation) {
        append(listOf(observation))
    }

    public suspend fun addPending(pending: PendingRecord): Long

    public suspend fun settlePending(
        pending: PendingRecord,
        completed: AgentCommit.CompletedTool?,
        trailingCommits: List<AgentCommit> = emptyList(),
        patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)? = null,
    ): Long

    public suspend fun replacePending(oldPending: PendingRecord, newPending: PendingRecord): Long

    public suspend fun drainDeferredProgressNotes() {}

    /**
     * Creates a non-ACP-native ask user entry.
     *
     * @throws InvalidAskUserException if a new form is invalid after checking the epoch and [source].
     * @throws IllegalArgumentException if [source] is [AskUserSource.AcpNative], which requires
     *   the cursor-fenced overload below.
     */
    public suspend fun createAskUser(
        questions: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode,
        source: AskUserSource? = null,
    ): AskUserEntry

    /**
     * Creates an [AskUserSource.AcpNative] entry fenced to [expectedAcpCursor] under the runtime
     * write lock and storage lock. Never fall back to unfenced creation.
     */
    public suspend fun createAskUser(
        questions: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode,
        source: AskUserSource.AcpNative,
        expectedAcpCursor: HistoryPosition,
    ): AskUserEntry = error("Fenced ACP native ask creation is not supported by this provider host.")

    /**
     * Narrowly withdraws pending `AcpNative` asks created after [cursorPosition] for
     * [externalSessionId] using the current lease and write lock.
     */
    public suspend fun withdrawPendingAcpNativeAsksSinceCursor(
        cursorPosition: HistoryPosition,
        externalSessionId: String,
    ): AcpNativeAskCleanupOutcome = error("ACP native ask cursor withdrawal is not supported by this provider host.")

    public suspend fun invalidateAcpContinuationIfCurrent(
        externalSessionId: String,
        reason: String,
        historyUpperBound: Long?,
    ): Boolean

    public fun turnSession(factory: () -> AgentLlmTurnSession?): AgentLlmTurnSession? = null

    public fun resetTurnSession(): Unit = Unit
}

public fun interface ProviderStreamSink {
    public suspend fun emit(event: AgentStreamEvent)
}
