package io.github.stream29.kodex.agentstorage.contract.ext

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.activeContinuationAfter
import io.github.stream29.kodex.agentstorage.contract.AcpNativeAskBatchEffect
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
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
    require(index >= 0L)
    val checkpoint = getLastCommitsIn(1L..index, setOf(CommitType.CompactionPoint), 1, expectedRevertClock).lastOrNull()
    val cursor = after?.let { HistoryPosition(it.commitIndex, it.partIndex) }
    if (cursor != null) require(cursor.commitIndex <= index && (checkpoint == null || cursor > checkpoint.position))
    val start = cursor?.commitIndex ?: checkpoint?.commitIndex ?: 1L
    return getFirstCommitsIn(start..index, CommitType.IndexCommitTypes + CommitType.WorkCommitTypes,
        expectedRevertClock = expectedRevertClock).filter { row ->
        when {
            cursor != null -> row.position > cursor
            checkpoint != null -> row.position >= checkpoint.position
            else -> true
        }
    }
}

public actual suspend fun KodexAgentStorage.latestActiveContinuationWithIndex(
    revertClock: Long,
    throughIndex: Long,
): IndexedContinuation<Continuation>? {
    val clock = RevertClock(revertClock)
    val row = getLastCommitsIn(1L..throughIndex, setOf(CommitType.Continuation), 1, clock).lastOrNull() ?: return null
    val checkpoint = getLastCommitsIn(row.commitIndex..throughIndex, setOf(CommitType.CompactionPoint), 1, clock).lastOrNull()
    val cursor = row.activeContinuationAfter(checkpoint?.position) ?: return null
    return IndexedContinuation(row.commitIndex, row.partIndex, cursor)
}

public actual suspend fun KodexAgentStorage.matchesSwitchGroup(
    before: Long,
    epoch: RevertClock,
    cursor: Continuation?,
    submitted: List<AgentCommit>,
    actual: List<AgentCommit>,
): Boolean = when (val effect = classifyAcpNativeAskBatchEffect(cursor as? Continuation.Acp, submitted)) {
    AcpNativeAskBatchEffect.None -> actual == submitted
    is AcpNativeAskBatchEffect.Withdraw -> false
    is AcpNativeAskBatchEffect.Unbind -> {
        val snapshot = getLastCommitsIn(1L..before, setOf(CommitType.SnapshotAskUser), 1, epoch).lastOrNull()
        val entries = snapshot?.let { (it.commit as AskUserSnapshot).entries }.orEmpty()
        actual == applyAcpNativeAskBatchEffect(submitted, effect, entries)
    }
}
