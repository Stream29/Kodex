@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.agentstorage.inmemory

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSource
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ExecutionFrontierKind
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.contract.AskUserCreation
import io.github.stream29.kodex.agentstorage.contract.MainTrackCommitIndex
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MutableObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnBarrierSnapshot
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.TurnStopResult
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalRange
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalSummary
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Instant

/** Process-local mutable storage for tests and transient agent sessions. */
public expect class InMemoryKodexAgentStorage(
    initialSettings: KodexAgentSettings,
    agentId: AgentId? = null,
) : MutableObservableKodexAgentStorage {
    override val agentId: AgentId?
    override val cacheNonce: StateFlow<Long>
    override val latestIndexFlow: StateFlow<Int>

    override suspend fun currentHead(): TimelineHead
    override suspend fun currentMainTrackFrontier(): MainTrackFrontier
    override suspend fun lastErrorTurnClock(): TurnClock?
    override suspend fun currentTurnBarrier(): TurnBarrierSnapshot
    override suspend fun findCommittedSourceEventIds(
        sourceEventIds: Set<String>,
        expectedRevertClock: RevertClock?,
    ): Set<String>
    override suspend fun hasStopErrorCommand(
        stopCommandId: String,
        expectedRevertClock: RevertClock?,
    ): Boolean
    public suspend fun currentFrontierKind(): ExecutionFrontierKind
    public suspend fun hasPendingAsk(): Boolean
    override suspend fun beginTurn(
        leaseId: String?,
        expectedTurnClock: TurnClock?,
        confirmedClosedLeaseId: String?,
    ): Pair<TimelineHead, MainTrackFrontier>
    override suspend fun stopTurn(
        turnClock: TurnClock,
        leaseId: String,
    ): TurnStopResult
    override suspend fun countCommitsIn(range: IntRange, types: Set<AgentCommitType>, expectedRevertClock: RevertClock?): Int
    override suspend fun getFirstCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType>,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit>
    override suspend fun getLastCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType>,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit>
    override suspend fun summarizeWorkIntervals(ranges: List<WorkIntervalRange>): List<WorkIntervalSummary>
    override suspend fun commitInitial(expectedRevertClock: RevertClock, commits: List<AgentCommit>, timestamp: Instant)
    override suspend fun commitIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        mainTrackIndex: MainTrackCommitIndex?,
        commits: List<AgentCommit>,
        timestamp: Instant,
        replayThrough: Int?,
        expectedLeaseId: String?,
        pendingDrafts: List<PendingToolDraft>?,
        sourceEventIds: Map<Int, String>,
    ): Int
    override suspend fun addPendingIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        pending: PendingRecord,
        timestamp: Instant,
        expectedLeaseId: String?,
    ): Int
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
    ): Int
    override suspend fun replacePendingIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        oldPending: PendingRecord,
        newPending: PendingRecord,
        timestamp: Instant,
        expectedLeaseId: String?,
    ): Int
    override suspend fun patchSettingsIfAt(
        expectedRevertClock: RevertClock,
        expectedTurnClock: TurnClock?,
        trailingCommits: List<AgentCommit>,
        timestamp: Instant,
        expectedLeaseId: String?,
        transform: (KodexAgentSettings) -> KodexAgentSettings?,
    ): Int?
    override suspend fun revertTo(
        expectedRevertClock: RevertClock,
        expectedTurnClock: TurnClock,
        commitIndex: Int,
        expectedLeaseId: String?,
    ): TimelineHead
    override suspend fun appendMessageCommit(
        message: String,
        timestamp: Instant,
        expectedRevertClock: RevertClock?,
    ): IndexedAgentCommit
    override suspend fun createAskUser(
        questions: RequestUserInputArgs,
        timestamp: Instant,
        deliveryMode: AskUserDeliveryMode,
        expectedRevertClock: RevertClock?,
        source: AskUserSource?,
    ): AskUserCreation
    override suspend fun answerAskUser(
        askId: AskId,
        response: RequestUserInputResponse,
        timestamp: Instant,
        expectedRevertClock: RevertClock?,
    ): AskUserEntry

    override suspend fun cancelAskUser(
        askId: AskId,
        reason: AskUserCancellationReason,
        timestamp: Instant,
        expectedRevertClock: RevertClock?,
    ): AskUserEntry?

    override suspend fun cancelPendingAskUsers(
        reason: AskUserCancellationReason,
        timestamp: Instant,
    ): List<AskUserEntry>

    public suspend fun getWorkspace(): AgentCwd
    public suspend fun getExecutionBinding(): Pair<AgentCwd, AgentProviderConfig>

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
        public fun empty(agentId: AgentId?, cwd: AgentCwd, providerConfig: AgentProviderConfig): InMemoryKodexAgentStorage

        /** Creates independent storage, preserving sparse indices and original ordinals. */
        public fun importCommits(agentId: AgentId?, commits: List<IndexedAgentCommit>): InMemoryKodexAgentStorage
    }
}
