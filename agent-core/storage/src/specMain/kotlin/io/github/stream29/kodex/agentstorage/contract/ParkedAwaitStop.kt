package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.toFailedToolEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord

public const val ParkedAwaitStopMessage: String = "Turn cancelled."

public data class ParkedAwaitStopBatch(
    public val commits: List<AgentCommit>,
    public val explicitSourceEventIds: Map<Int, String>,
)

/** For effective positions only: transparent switch checkpoints must already have been excluded. */
public fun CommitType.isEffectiveExecutionCompletion(): Boolean = when (this) {
    CommitType.CompletedSuccess, CommitType.CompletedFailure,
    CommitType.AssistantMessageFinal, CommitType.CompactionPoint -> true
    else -> false
}

public fun AgentCommit.isExecutionCompletion(): Boolean = when (this) {
    is CompactionPoint -> this is CompactionPoint.Native || this is CompactionPoint.Summary
    else -> commitType.isEffectiveExecutionCompletion()
}

/** Returns the original pending group, never the index of a later observation or progress note. */
public fun stoppableParkedAwaitSnapshotIndex(
    pendingSnapshotIndex: Long,
    pendingItems: List<PendingRecord>,
    stateCommitIndex: Long?,
    stateIsExecutionCompletion: Boolean,
    hasPendingAsk: Boolean,
): Long? {
    if (pendingSnapshotIndex <= 0L || hasPendingAsk) return null
    if (pendingItems.isEmpty() || pendingItems.any { it !is PendingAwaitRecord }) return null
    if (stateIsExecutionCompletion && stateCommitIndex != null && stateCommitIndex >= pendingSnapshotIndex) return null
    return pendingSnapshotIndex
}

public fun buildParkedAwaitStopBatch(
    pendingItems: List<PendingAwaitRecord>,
    deferredProgressNotes: List<DeferredProgressNote>,
    committedSourceEventIds: Set<String>,
): ParkedAwaitStopBatch {
    val sources = mutableMapOf<Int, String>()
    val commits = buildList<AgentCommit> {
        pendingItems.mapTo(this) { it.toFailedToolEvent(ParkedAwaitStopMessage) }
        add(Snapshot.PendingTools(emptyList()))
        val seen = committedSourceEventIds.toMutableSet()
        for (note in deferredProgressNotes) {
            if (!seen.add(note.sourceEventId)) continue
            sources[size] = note.sourceEventId
            add(IndexEvent.NoSteer.ProgressNote(note.message))
        }
        add(IndexEvent.Steer.TurnAborted(TurnAbortReason.Cancelled, ParkedAwaitStopMessage))
        add(Completed.Failure(ParkedAwaitStopMessage, TurnAbortReason.Cancelled))
    }
    return ParkedAwaitStopBatch(commits, sources)
}
