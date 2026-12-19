package io.github.stream29.kodex.agentstorage.contract.ext

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.activeContinuationAfter
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.RevertClock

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

public actual suspend fun KodexAgentStorage.activeAcpContinuationWithIndex(
    settings: KodexAgentSettings,
    frontier: MainTrackFrontier,
): IndexedContinuation<Continuation.Acp>? {
    val runner = settings.runner as? AgentRunnerSettings.Acp ?: return null
    val row = latestActiveContinuationWithIndex(frontier.revertClock.value, frontier.mainTrackIndex) ?: return null
    val cursor = row.cursor as? Continuation.Acp ?: return null
    if (cursor.clientConfigId != runner.providerConfig.clientConfigId || cursor.cwd != settings.cwd) return null
    return IndexedContinuation(row.commitIndex, row.partIndex, cursor)
}
