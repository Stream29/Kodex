package io.github.stream29.kodex.agentstorage.contract.ext

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.activeContinuationAfter
import io.github.stream29.kodex.agentstorage.contract.AcpNativeAskBatchEffect
import io.github.stream29.kodex.agentstorage.contract.CommitGroupPageDirection
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.applyAcpNativeAskBatchEffect
import io.github.stream29.kodex.agentstorage.contract.classifyAcpNativeAskBatchEffect

public actual suspend fun KodexAgentStorage.activeMessageWindowAt(
    index: Long,
    expectedRevertClock: RevertClock?,
): List<AgentCommit> = modelWindowAt(index, expectedRevertClock ?: currentHead().revertClock).map { it.commit }

public actual suspend fun KodexAgentStorage.modelWindowAt(
    index: Long,
    expectedRevertClock: RevertClock,
    after: IndexedContinuation<Continuation>?,
): List<IndexedAgentCommit> {
    val window = readModelWindow(
        TimelineHead(expectedRevertClock, index),
        CommitType.IndexCommitTypes + CommitType.WorkCommitTypes,
        cursor = after?.let { HistoryPosition(it.commitIndex, it.partIndex) },
    )
    val checkpoint = window.checkpoint
    if (after != null || checkpoint == null) return window.suffix
    return listOf(checkpoint) + window.suffix
}

public actual suspend fun KodexAgentStorage.modelWindowAt(
    through: TimelineHead,
    types: Set<CommitType>,
    throughPartIndex: Int,
): ModelWindow = readModelWindow(through, types, throughPartIndex)

internal actual suspend fun KodexAgentStorage.latestWindowPartAt(
    through: TimelineHead,
    type: CommitType,
): IndexedAgentCommit? = readModelWindow(through, setOf(type), latestOnly = true).suffix.singleOrNull()

private suspend fun KodexAgentStorage.readModelWindow(
    through: TimelineHead,
    types: Set<CommitType>,
    throughPartIndex: Int = Int.MAX_VALUE,
    cursor: HistoryPosition? = null,
    latestOnly: Boolean = false,
): ModelWindow {
    val checkpoint = readCommitParts(
        through, setOf(CommitType.CompactionPoint), throughPartIndex = throughPartIndex,
        limit = 1, direction = CommitGroupPageDirection.Last,
    ).singleOrNull()
    if (cursor != null) {
        require(cursor.commitIndex <= through.headIndex && (checkpoint == null || cursor > checkpoint.position))
    }
    val suffix = readCommitParts(
        through, types - CommitType.CompactionPoint, cursor ?: checkpoint?.position, throughPartIndex,
        limit = if (latestOnly) 1 else Int.MAX_VALUE,
        direction = if (latestOnly) CommitGroupPageDirection.Last else CommitGroupPageDirection.First,
    )
    return ModelWindow(checkpoint, suffix)
}

public actual suspend fun KodexAgentStorage.latestActiveContinuationWithIndex(
    revertClock: Long,
    throughIndex: Long,
): IndexedContinuation<Continuation>? {
    val head = TimelineHead(RevertClock(revertClock), throughIndex)
    val row = latestWindowPartAt(head, CommitType.Continuation) ?: return null
    val cursor = row.activeContinuationAfter(null) ?: return null
    return IndexedContinuation(row.commitIndex, row.partIndex, cursor)
}

public actual suspend fun KodexAgentStorage.matchesSwitchGroup(
    before: Long,
    expectedRevertClock: RevertClock,
    cursor: Continuation?,
    submitted: List<AgentCommit>,
    actual: List<AgentCommit>,
): Boolean = when (val effect = classifyAcpNativeAskBatchEffect(cursor as? Continuation.Acp, submitted)) {
    AcpNativeAskBatchEffect.None -> actual == submitted
    is AcpNativeAskBatchEffect.Withdraw -> false
    is AcpNativeAskBatchEffect.Unbind, is AcpNativeAskBatchEffect.Detach -> {
        val snapshot = getLastCommitsIn(1L..before, setOf(CommitType.SnapshotAskUser), 1, expectedRevertClock).lastOrNull()
        val entries = snapshot?.let { (it.commit as AskUserSnapshot).entries }.orEmpty()
        actual == applyAcpNativeAskBatchEffect(submitted, effect, entries)
    }
}
