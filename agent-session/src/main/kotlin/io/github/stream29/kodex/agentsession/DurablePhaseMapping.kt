package io.github.stream29.kodex.agentsession

import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstate.contract.projectAgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.executionPositionInGroup
import io.github.stream29.kodex.app.sessioncatalog.contract.DurablePhase

/**
 * Exhaustively projects an already-interpreted [AgentState] onto the ten-value [DurablePhase]
 * without re-interpreting commit history or dropping the cancellation distinction.
 *
 * Failure messages are excluded from [DurablePhase]. Both [DurablePhase.CompletedFailure] and
 * [DurablePhase.CompletedCancelled] preserve [DurablePhase.hasError] and fold to the legacy
 * `error` catalog frontier.
 */
public fun AgentState.toDurablePhase(): DurablePhase = when (this) {
    AgentState.Empty -> DurablePhase.Empty
    AgentState.UserMessage -> DurablePhase.UserMessage
    AgentState.AssistantCommentary -> DurablePhase.AssistantCommentary
    AgentState.Completed.Success -> DurablePhase.CompletedSuccess
    is AgentState.Completed.Failure ->
        if (cancelled) DurablePhase.CompletedCancelled else DurablePhase.CompletedFailure
    is AgentState.ToolPending -> DurablePhase.ToolPending
    is AgentState.AwaitPending -> DurablePhase.AwaitPending
    AgentState.ToolCompleted -> DurablePhase.ToolCompleted
    AgentState.Resuming -> DurablePhase.Resuming
}

/**
 * Reads the ten-value [DurablePhase] at [head] from [this] storage via canonical [getStateAt],
 * fenced to [TimelineHead.revertClock].
 *
 * Empty history (`head.headIndex == 0L`) resolves to [DurablePhase.Empty]; transparent switch
 * checkpoints ([CompactionPoint.Repaired], [CompactionPoint.Pruned], [CompactionPoint.Handoff])
 * are skipped; mixed pending batches resolve to [DurablePhase.ToolPending] while pure wait-only
 * pending batches resolve to [DurablePhase.AwaitPending]; and cancelled failures split from other
 * failures without retaining failure details. `hasPendingAsk` stays orthogonal and is read
 * separately via [KodexAgentStorage.hasPendingAskUserAt].
 */
public suspend fun KodexAgentStorage.readDurablePhaseAt(head: TimelineHead): DurablePhase =
    getStateAt(head.revertClock, head.headIndex).toDurablePhase()

/**
 * Evaluates the independent `hasPendingAsk` predicate from the latest effective [AskUserSnapshot].
 *
 * Orthogonal to [DurablePhase.AwaitPending] and unaffected by superseded historical snapshots.
 */
public fun AskUserSnapshot?.hasPendingAsk(): Boolean =
    this?.entries?.any(AskUserEntry::isPending) == true

/**
 * Evaluates the independent `hasPendingAsk` predicate over ascending commit groups by inspecting
 * only the latest [AskUserSnapshot] part (`false` for empty history or when absent).
 */
public fun projectHasPendingAsk(commitGroups: List<List<AgentCommit>>): Boolean {
    for (groupIndex in commitGroups.lastIndex downTo 0) {
        val group = commitGroups[groupIndex]
        for (partIndex in group.lastIndex downTo 0) {
            val commit = group[partIndex]
            if (commit is AskUserSnapshot) {
                return commit.hasPendingAsk()
            }
        }
    }
    return false
}

private fun AgentCommit.isTransparentDurableCheckpoint(): Boolean = this is CompactionPoint

/**
 * Purely projects the ten-value [DurablePhase] over ascending commit groups using the same 0.23.1
 * effective-history rules as [getStateAt] and PostgreSQL `agent_history_position()`.
 *
 * - Empty history (`commitGroups.isEmpty()`) or history with only non-state commits and
 *   transparent switch checkpoints ([CompactionPoint.Repaired], [CompactionPoint.Pruned],
 *   [CompactionPoint.Handoff]) projects to [DurablePhase.Empty].
 * - Non-transparent checkpoints ([CompactionPoint.Native], [CompactionPoint.Summary]) project to
 *   [DurablePhase.CompletedSuccess] at a safe point unless superseded by a lifecycle decision in
 *   the same commit group.
 * - The latest [Snapshot.PendingTools] part overrides the state commit whenever non-empty:
 *   pure wait-only pending batches (`PendingAwaitRecord` only) project to
 *   [DurablePhase.AwaitPending], while any ordinary or mixed pending batch projects to
 *   [DurablePhase.ToolPending]. An explicit empty pending snapshot clears prior pending state and
 *   falls back to the latest non-transparent state commit.
 * - Cancellation (`Completed.Failure.wasCancelled`) projects to [DurablePhase.CompletedCancelled]
 *   and other failures project to [DurablePhase.CompletedFailure] without retaining failure text.
 */
public fun projectDurablePhase(commitGroups: List<List<AgentCommit>>): DurablePhase {
    var effectivePending: List<PendingRecord> = emptyList()
    findPending@ for (groupIndex in commitGroups.lastIndex downTo 0) {
        val group = commitGroups[groupIndex]
        for (partIndex in group.lastIndex downTo 0) {
            val commit = group[partIndex]
            if (commit is Snapshot.PendingTools) {
                effectivePending = commit.items
                break@findPending
            }
        }
    }
    if (effectivePending.isNotEmpty()) {
        return projectAgentState(
            stateType = null,
            pending = effectivePending,
        ) { error("State payload is unused when pending records are present.") }.toDurablePhase()
    }
    var selected: AgentCommit? = null
    for (groupIndex in commitGroups.lastIndex downTo 0) {
        val candidate = commitGroups[groupIndex]
            .filterNot { it.isTransparentDurableCheckpoint() }
            .executionPositionInGroup { it.commitType }
        if (candidate != null) {
            selected = candidate
            break
        }
    }
    return projectAgentState(
        stateType = selected?.commitType,
        pending = emptyList(),
    ) { checkNotNull(selected) }.toDurablePhase()
}
