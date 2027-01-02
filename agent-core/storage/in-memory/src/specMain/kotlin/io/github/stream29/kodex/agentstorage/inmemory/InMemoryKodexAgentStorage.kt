@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.agentstorage.inmemory

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.RecordedLlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSource
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.contract.AcpNativeAskDispatchFence
import io.github.stream29.kodex.agentstorage.contract.AcpCursorChange
import io.github.stream29.kodex.agentstorage.contract.AcpQuestionObligations
import io.github.stream29.kodex.agentstorage.contract.AcpSessionCursor
import io.github.stream29.kodex.agentstorage.contract.AskUserCreation
import io.github.stream29.kodex.agentstorage.contract.CancellingHandoffSettlementReceipt
import io.github.stream29.kodex.agentstorage.contract.CommitGroupPage
import io.github.stream29.kodex.agentstorage.contract.CommitGroupPageDirection
import io.github.stream29.kodex.agentstorage.contract.DeferredProgressNote
import io.github.stream29.kodex.agentstorage.contract.ExecutionBoundary
import io.github.stream29.kodex.agentstorage.contract.ExecutionWrite
import io.github.stream29.kodex.agentstorage.contract.ExecutionWriteResult
import io.github.stream29.kodex.agentstorage.contract.FailureBatchInput
import io.github.stream29.kodex.agentstorage.contract.FailureBatchReceipt
import io.github.stream29.kodex.agentstorage.contract.HistoryProjectionScope
import io.github.stream29.kodex.agentstorage.contract.MainTrackCommitIndex
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.ManualCompactionCommitResult
import io.github.stream29.kodex.agentstorage.contract.ManualCompactionFollowup
import io.github.stream29.kodex.agentstorage.contract.ManualCompactionPendingFence
import io.github.stream29.kodex.agentstorage.contract.ManualCompactionPreReclaimSource
import io.github.stream29.kodex.agentstorage.contract.ManualCompactionReceipt
import io.github.stream29.kodex.agentstorage.contract.ManualCompactionWriteOutcome
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.PositionSpan
import io.github.stream29.kodex.agentstorage.contract.ResumeIntent
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnHandoffStatus
import io.github.stream29.kodex.agentstorage.contract.TurnStopSnapshot
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.TurnStatus
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalSummary
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Instant

/** Process-local mutable storage for tests and transient agent sessions. */
public expect class InMemoryKodexAgentStorage(
    initialSettings: KodexAgentSettings,
    agentId: AgentId? = null,
) : MutableKodexAgentStorage {
    override val agentId: AgentId?
    public val revertClockFlow: StateFlow<Long>
    public val latestIndexFlow: StateFlow<Long>

    override suspend fun currentHead(): TimelineHead
    override suspend fun currentMainTrackFrontier(): MainTrackFrontier
    override suspend fun currentTurnStop(): TurnStopSnapshot
    override suspend fun currentTurnHandoffStatus(): TurnHandoffStatus
    override suspend fun executionBoundary(): ExecutionBoundary
    override suspend fun readAcpCursor(expected: ExecutionBoundary): AcpSessionCursor?
    override suspend fun commitExecutionIfAt(write: ExecutionWrite): Long
    override suspend fun reconcileExecution(write: ExecutionWrite): ExecutionWriteResult
    override suspend fun readAcpQuestions(
        expected: ExecutionBoundary,
        cursor: AcpSessionCursor,
    ): AcpQuestionObligations
    override suspend fun takeAcpCursorIfAt(
        expected: ExecutionBoundary,
        cursor: AcpSessionCursor,
        expectedLeaseId: String,
        preReclaim: ManualCompactionPreReclaimSource?,
    )
    override suspend fun sealTurnIfAt(
        expected: ExecutionBoundary,
        target: TurnStatus,
    ): Boolean
    override suspend fun findSourceRow(sourceEventId: String, through: TimelineHead): IndexedAgentCommit?
    override suspend fun findCommittedSourceEventIds(
        sourceEventIds: Set<String>,
        expectedRevertClock: RevertClock?,
    ): Set<String>
    override suspend fun getManualCompactionReceipt(
        agentId: AgentId,
        commandId: String,
    ): ManualCompactionReceipt?
    public suspend fun hasPendingAsk(): Boolean
    override suspend fun beginTurn(
        expectedTurnClock: TurnClock?,
        verifyLease: (() -> Unit)?,
    ): Pair<TimelineHead, MainTrackFrontier>
    override suspend fun stopTurn(turnClock: TurnClock): Boolean

    /**
     * Atomically pre-seals [turnClock] under the storage lock with §3.4 cancelling-handoff
     * evaluation equivalent to PostgreSQL `settleAgentStopWithHead`:
     * - Non-positive or mismatched [turnClock] performs no write and returns current [TurnHandoffStatus].
     * - An existing `cancellingHandoffPending == true` is preserved (pre-seal never clears handoff).
     * - `isCancelling == false` closes `turnStatus` to `Parked` without setting or clearing `cancellingHandoffPending`.
     * - `isCancelling == true` inspects locked valid history for `turn-failure:<revertClock>:<k>`
     *   (`Completed.Failure`) and latest effective main-track `Completed.Success > successLowerBoundFor(revertClock)`;
     *   if neither is proven, closes `turnStatus` to `Parked` and sets `cancellingHandoffPending = true` atomically.
     */
    public suspend fun preSealTurnStop(
        turnClock: TurnClock,
        isCancelling: Boolean,
        successLowerBoundFor: (RevertClock) -> MainTrackCommitIndex?,
    ): TurnHandoffStatus
    override suspend fun countCommitsIn(range: LongRange, types: Set<CommitType>, expectedRevertClock: RevertClock?): Int
    override suspend fun getFirstCommitsIn(
        range: LongRange,
        types: Set<CommitType>,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit>
    override suspend fun getLastCommitsIn(
        range: LongRange,
        types: Set<CommitType>,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit>
    override suspend fun readCommitParts(
        through: TimelineHead,
        types: Set<CommitType>,
        afterExclusive: HistoryPosition?,
        throughPartIndex: Int,
        limit: Int,
        direction: CommitGroupPageDirection,
    ): List<IndexedAgentCommit>
    override suspend fun readCommitGroupPage(
        range: LongRange,
        types: Set<CommitType>,
        limit: Int,
        direction: CommitGroupPageDirection,
        expectedRevertClock: RevertClock?,
    ): CommitGroupPage
    override suspend fun getFirstHistoryCommitsIn(
        range: LongRange,
        scope: HistoryProjectionScope,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit>
    override suspend fun getLastHistoryCommitsIn(
        range: LongRange,
        scope: HistoryProjectionScope,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit>
    override suspend fun getFirstHistoryCommitsIn(
        span: PositionSpan,
        scope: HistoryProjectionScope,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit>
    override suspend fun getLastHistoryCommitsIn(
        span: PositionSpan,
        scope: HistoryProjectionScope,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit>
    override suspend fun summarizeWorkIntervals(
        ranges: List<PositionSpan>,
        expectedRevertClock: RevertClock?,
    ): List<WorkIntervalSummary>
    override suspend fun commitInitial(expectedRevertClock: RevertClock, commits: List<AgentCommit>, timestamp: Instant)
    override suspend fun commitIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        mainTrackIndex: MainTrackCommitIndex?,
        commits: List<AgentCommit>,
        timestamp: Instant,
        replayThrough: Long?,
        expectedLeaseId: String?,
        pendingDrafts: List<PendingToolDraft>?,
        sourceEventIds: Map<Int, String>,
        expectedPending: List<PendingRecord>?,
    ): Long
    override suspend fun commitManualCompactionIfAt(
        commandId: String,
        targetRevertClock: Long?,
        resumeIntent: ResumeIntent,
        outcome: ManualCompactionWriteOutcome,
        executionFollowup: ManualCompactionFollowup,
        revertClock: RevertClock,
        turnClock: TurnClock,
        mainTrackIndex: MainTrackCommitIndex?,
        commits: List<AgentCommit>,
        timestamp: Instant,
        replayThrough: Long?,
        expectedLeaseId: String?,
        sourceEventIds: Map<Int, String>,
        pendingFence: ManualCompactionPendingFence?,
        acp: AcpCursorChange?,
    ): ManualCompactionCommitResult
    override suspend fun commitFailureBatchIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        mainTrackIndex: MainTrackCommitIndex,
        batch: FailureBatchInput,
        timestamp: Instant,
        expectedLeaseId: String?,
        verifyLease: (() -> Unit)?,
    ): FailureBatchReceipt
    override suspend fun settleCancellingHandoffByEvidence(
        turnClock: TurnClock,
        verifyLease: () -> Unit,
        successLowerBoundFor: (RevertClock) -> MainTrackCommitIndex?,
    ): CancellingHandoffSettlementReceipt.NonWrite
    override suspend fun addPendingIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        pending: PendingRecord,
        timestamp: Instant,
        expectedLeaseId: String?,
    ): Long
    override suspend fun settlePendingIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        pending: PendingRecord,
        completed: AgentCommit.CompletedTool?,
        timestamp: Instant,
        trailingCommits: List<AgentCommit>,
        expectedLeaseId: String?,
        sourceEventIds: Map<Int, String>,
        patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
    ): Long
    override suspend fun replacePendingIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        oldPending: PendingRecord,
        newPending: PendingRecord,
        timestamp: Instant,
        expectedLeaseId: String?,
    ): Long
    override suspend fun settleParkedAwaitStopIfAt(
        expectedRevertClock: RevertClock,
        pendingSnapshotIndex: Long,
        expectedTurnClock: TurnClock,
        deferredProgressNotes: List<DeferredProgressNote>,
        verifyLease: (() -> Unit)?,
    ): Long?
    override suspend fun patchSettingsIfAt(
        expectedRevertClock: RevertClock,
        expectedTurnClock: TurnClock,
        trailingCommits: List<AgentCommit>,
        timestamp: Instant,
        expectedLeaseId: String?,
        transform: (KodexAgentSettings) -> KodexAgentSettings?,
    ): Long?
    override suspend fun revertTo(
        expectedRevertClock: RevertClock,
        expectedTurnClock: TurnClock,
        commitIndex: Long,
        expectedLeaseId: String?,
        resume: Boolean,
        commandId: String?,
        verifyLease: ((Long) -> Unit)?,
    ): TimelineHead
    override suspend fun appendProgressNoteIfAt(
        expectedRevertClock: RevertClock,
        expectedTurnClock: TurnClock,
        message: String,
        sourceEventId: String,
        timestamp: Instant,
        verifyLease: (() -> Unit)?,
    ): Long

    /** Inherits the admission and rejection order of `MutableKodexAgentStorage.createAskUser`. */
    override suspend fun createAskUser(
        questions: RequestUserInputArgs,
        timestamp: Instant,
        deliveryMode: AskUserDeliveryMode,
        expectedRevertClock: RevertClock?,
        source: AskUserSource?,
    ): AskUserCreation

    /** Inherits the fenced admission contract of `MutableKodexAgentStorage.createAskUser`. */
    override suspend fun createAskUser(
        questions: RequestUserInputArgs,
        timestamp: Instant,
        deliveryMode: AskUserDeliveryMode,
        expectedRevertClock: RevertClock?,
        source: AskUserSource.AcpNative,
        acpDispatchFence: AcpNativeAskDispatchFence,
    ): AskUserCreation

    /** Inherits the owned native-ask withdrawal contract of `MutableKodexAgentStorage.withdrawPendingAcpNativeAsksIfOwned`. */
    override suspend fun withdrawPendingAcpNativeAsksIfOwned(
        fence: AcpNativeAskDispatchFence,
        timestamp: Instant,
    ): Boolean

    /** Inherits the first-answer contract of `MutableKodexAgentStorage.answerAskUser`. */
    override suspend fun answerAskUser(
        askId: AskId,
        response: RequestUserInputResponse,
        timestamp: Instant,
        expectedRevertClock: RevertClock?,
    ): AskUserEntry

    override suspend fun removePendingAskUser(askId: AskId, expectedRevertClock: RevertClock, timestamp: Instant): Boolean

    public suspend fun getWorkspace(): AgentCwd
    public suspend fun getExecutionBinding(): Pair<AgentCwd, RecordedLlmConfig>

    /**
     * Opens a handle sharing this timeline, clocks and tail, with an additional access guard.
     * [onUnstableChanged] runs under the storage lock after a write affecting the visible
     * unstable snapshot. It must not throw or reenter storage.
     */
    public fun withAccess(
        requireAccess: () -> Unit,
        onUnstableChanged: (IndexedAgentCommit?) -> Unit = {},
    ): InMemoryKodexAgentStorage

    public companion object {
        /** Creates the uninitialized storage backing a freshly spawned AgentSession. */
        public fun empty(agentId: AgentId? = null): InMemoryKodexAgentStorage
        public fun empty(agentId: AgentId?, cwd: AgentCwd, providerConfig: LlmConfig): InMemoryKodexAgentStorage

        /** Creates independent storage, preserving sparse indices and original partIndexs. */
        public fun importCommits(agentId: AgentId?, commits: List<IndexedAgentCommit>): InMemoryKodexAgentStorage
    }
}
