package io.github.stream29.kodex.agentstate.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Completed
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.hasImmediateOutcome
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.executionPositionInGroup
import io.github.stream29.kodex.agentstorage.contract.getEffectivePendingCommitAt

/** Exactly one durable phase at a history position; runtime phases belong to TurnState. */
public sealed interface AgentState {
    public data object Empty : AgentState
    public data object UserMessage : AgentState
    public data object AssistantCommentary : AgentState
    public sealed interface Completed : AgentState {
        public data object Success : Completed
        public data class Failure(public val reason: String?, public val cancelled: Boolean) : Completed
    }

    /** A mixed pending batch stays in this phase until the last ordinary record is settled. */
    public data class ToolPending(public val events: List<PendingRecord>) : AgentState {
        init {
            require(events.any { it !is PendingAwaitRecord })
        }
    }

    public data class AwaitPending(public val events: List<PendingAwaitRecord>) : AgentState {
        init {
            require(events.isNotEmpty())
        }
    }

    public data object ToolCompleted : AgentState
    public data object Resuming : AgentState
}

public val AgentState.canRequestLlm: Boolean
    get() = this == AgentState.UserMessage || this == AgentState.AssistantCommentary ||
        this == AgentState.ToolCompleted || this == AgentState.Resuming

public val AgentState.AwaitPending.hasImmediateOutcome: Boolean
    get() = events.any { it.hasImmediateOutcome }

public val AgentState.canPark: Boolean
    get() = this is AgentState.Completed || (this is AgentState.AwaitPending && !hasImmediateOutcome)

public val AgentState.allowsCompactionPhase: Boolean
    get() = this != AgentState.Empty && this !is AgentState.ToolPending && this !is AgentState.AwaitPending

public val AgentState.canResume: Boolean
    get() = canRequestLlm || this is AgentState.ToolPending || this is AgentState.Completed

private fun AgentCommit.isTransparentSwitchCheckpoint(): Boolean =
    this is CompactionPoint.Repaired || this is CompactionPoint.Pruned || this is CompactionPoint.Handoff

/**
 * Scans [types] in reverse commit-group batches at or before [commitIndex]. Transparent switch
 * checkpoints are filtered from every group before [select] runs. Every read is fenced to
 * [revertClock]; read, decode and generation failures propagate.
 */
internal suspend fun KodexAgentStorage.findLatestNonTransparentGroupCommitAt(
    revertClock: RevertClock,
    commitIndex: Long,
    types: Set<CommitType>,
    select: (List<IndexedAgentCommit>) -> IndexedAgentCommit?,
): IndexedAgentCommit? {
    var upper = commitIndex
    var batchSize = 1
    while (true) {
        val rows = getLastCommitsIn(
            1L..upper,
            types,
            limit = batchSize,
            expectedRevertClock = revertClock,
        )
        if (rows.isEmpty()) return null
        val groupsByIndex = LinkedHashMap<Long, MutableList<IndexedAgentCommit>>()
        for (row in rows) {
            groupsByIndex.getOrPut(row.commitIndex) { mutableListOf() }.add(row)
        }
        val groupList = groupsByIndex.values.toList()
        for (i in groupList.lastIndex downTo 0) {
            val selected = select(groupList[i].filterNot { it.commit.isTransparentSwitchCheckpoint() })
            if (selected != null) return selected
        }
        if (groupList.size < batchSize) return null
        val oldestIndex = groupList.first().first().commitIndex
        if (oldestIndex <= 1L) return null
        upper = oldestIndex - 1L
        batchSize = 16
    }
}

/** Reads the selected state-bearing record at or before a fixed history boundary. */
public suspend fun KodexAgentStorage.getLatestStateCommitAt(revertClock: RevertClock, commitIndex: Long): IndexedAgentCommit? =
    findLatestNonTransparentGroupCommitAt(revertClock, commitIndex, CommitType.StateHistoryCommitTypes) { group ->
        group.executionPositionInGroup { it.commit.commitType }
    }

/**
 * Projects the latest state-bearing group and effective pending snapshot at or before [commitIndex].
 * `0L` is the empty position. A destructive rewind invalidates the read via [revertClock]; later
 * appends are bounded out.
 */
public suspend fun KodexAgentStorage.getStateAt(revertClock: RevertClock, commitIndex: Long): AgentState =
    getStateAndPendingAt(revertClock, commitIndex).state

/**
 * The chosen durable state position and the independently effective pending snapshot.
 *
 * @property pendingCommit Effective pending snapshot commit, or `null` when history has no pending
 * snapshot. A non-null commit with an empty `pending` list is an explicit clearing snapshot, not a
 * missing snapshot.
 * @property stateCommit Selected state-bearing commit, or `null` when history has no state-bearing
 * commit at or before the requested position.
 * @property pending Pending records projected from `pendingCommit` with the existing safe cast;
 * empty for both a missing snapshot and an explicit clearing snapshot.
 * @property state Durable state projected once from `stateCommit` and `pending`.
 */
public class AgentStateAndPending internal constructor(
    public val pendingCommit: IndexedAgentCommit?,
    public val stateCommit: IndexedAgentCommit?,
) {
    public val pending: List<PendingRecord> =
        (pendingCommit?.commit as? Snapshot.PendingTools)?.items.orEmpty()

    public val state: AgentState =
        projectAgentState(stateCommit?.commit?.commitType, pending) {
            checkNotNull(stateCommit).commit
        }
}

public suspend fun KodexAgentStorage.getStateAndPendingAt(revertClock: RevertClock, commitIndex: Long): AgentStateAndPending {
    require(commitIndex >= 0L) { "Invalid history position: $commitIndex." }
    val pendingCommit = getEffectivePendingCommitAt(commitIndex, revertClock)
    val stateCommit = getLatestStateCommitAt(revertClock, commitIndex)
    return AgentStateAndPending(pendingCommit, stateCommit)
}

/**
 * Returns whether manual compaction is admissible for [position] in [revertClock].
 *
 * [position] must be read from this same storage through [getStateAndPendingAt] at the same
 * [revertClock] generation and history position. Empty, ToolPending and AwaitPending phases
 * reject. Otherwise a selected non-lifecycle state record passes directly. When the selected
 * record is a lifecycle decision (`Completed.*` or `Resume`), this checks the seven conversation
 * commit types at or before the selected group's inclusive index without decoding payloads,
 * then falls back to a reverse-batched scan for a non-transparent checkpoint in that prefix.
 * Transparent switch checkpoints neither create nor erase eligibility.
 *
 * Reads use the selected group index as an inclusive upper bound, so later appends are not
 * observed. Every read carries [revertClock] as its expected generation; results are not cached
 * and failures are never treated as an empty history.
 *
 * @throws io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException if the
 * storage's current revert clock differs from [revertClock].
 * @throws Exception propagates storage read/decode failures and cancellation.
 */
public expect suspend fun KodexAgentStorage.canManuallyCompact(
    position: AgentStateAndPending,
    revertClock: RevertClock,
): Boolean

/** Batch readers need no assistant text, media or tool output to identify those phases. */
public fun projectAgentState(
    stateType: CommitType?,
    pending: List<PendingRecord>,
    statePayload: () -> AgentCommit,
): AgentState = when {
    pending.isEmpty() -> stateFromCommit(stateType, statePayload)
    pending.any { it !is PendingAwaitRecord } -> AgentState.ToolPending(pending)
    else -> AgentState.AwaitPending(pending.filterIsInstance<PendingAwaitRecord>())
}

/** Call after selecting the lifecycle decision of the latest group. */
public expect fun CommitType.atSafePoint(): CommitType

private fun stateFromCommit(type: CommitType?, payload: () -> AgentCommit): AgentState = when (type?.atSafePoint()) {
    null -> AgentState.Empty
    CommitType.CompletedFailure -> (payload() as Completed.Failure).let {
        AgentState.Completed.Failure(it.detail, it.wasCancelled)
    }
    CommitType.CompletedSuccess -> AgentState.Completed.Success
    CommitType.AssistantMessageCommentary, CommitType.WorkReasoning, CommitType.WorkUnknown -> AgentState.AssistantCommentary
    CommitType.Resume -> AgentState.Resuming
    CommitType.IndexEventSteer, CommitType.WorkEvent -> AgentState.UserMessage
    CommitType.WorkCompletedTool -> AgentState.ToolCompleted
    else -> throw IllegalArgumentException("Not a state-bearing commit type: $type")
}
