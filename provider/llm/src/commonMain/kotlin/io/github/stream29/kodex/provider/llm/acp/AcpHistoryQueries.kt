package io.github.stream29.kodex.provider.llm.acp

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.ext.IndexedContinuation
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuationWithIndex

internal suspend fun KodexAgentStorage.activeAcpContinuationWithIndex(
    settings: KodexAgentSettings,
    frontier: MainTrackFrontier,
): IndexedContinuation<Continuation.Acp>? {
    val runner = settings.runner as? AgentRunnerSettings.Acp ?: return null
    val row = latestActiveContinuationWithIndex(frontier.revertClock.value, frontier.mainTrackIndex) ?: return null
    val cursor = row.cursor as? Continuation.Acp ?: return null
    if (cursor.clientConfigId != runner.providerConfig.clientConfigId || cursor.cwd != settings.cwd) return null
    return IndexedContinuation(row.commitIndex, row.partIndex, cursor)
}

internal suspend fun KodexAgentStorage.latestNonCompactionAcpContinuationWithIndex(
    settings: KodexAgentSettings,
    frontier: MainTrackFrontier,
): IndexedContinuation<Continuation.Acp>? {
    val active = activeAcpContinuationWithIndex(settings, frontier) ?: return null
    return acpCursorOrigin(active, frontier)
}

internal suspend fun KodexAgentStorage.acpCursorOrigin(
    active: IndexedContinuation<Continuation.Acp>,
    frontier: MainTrackFrontier,
): IndexedContinuation<Continuation.Acp>? {
    var candidate = active
    while (true) {
        val hasCompactionInGroup = getLastCommitsIn(
            candidate.commitIndex..candidate.commitIndex,
            setOf(CommitType.CompactionPoint),
            1,
            frontier.revertClock,
        ).isNotEmpty()
        if (!hasCompactionInGroup) return candidate
        if (candidate.commitIndex <= 1L) return null
        val upper = candidate.commitIndex - 1L
        val previous = latestActiveContinuationWithIndex(frontier.revertClock.value, upper) ?: return null
        val prevCursor = previous.cursor as? Continuation.Acp ?: return null
        if (prevCursor.externalSessionId != active.cursor.externalSessionId ||
            prevCursor.clientConfigId != active.cursor.clientConfigId ||
            prevCursor.cwd != active.cursor.cwd ||
            prevCursor.waitingForAskIds != active.cursor.waitingForAskIds
        ) {
            return null
        }
        candidate = IndexedContinuation(previous.commitIndex, previous.partIndex, prevCursor)
    }
}

/** Match the PG lateral query: only the newest occurrence of each leaf contributes. */
internal suspend fun KodexAgentStorage.acpHistoryUpperBound(frontier: MainTrackFrontier): Long {
    val outputs = setOf(
        CommitType.AssistantMessageCommentary, CommitType.AssistantMessageFinal,
        CommitType.WorkCompletedTool, CommitType.WorkReasoning, CommitType.WorkUnknown,
    )
    val epoch = frontier.revertClock
    var end = frontier.mainTrackIndex
    val output = getLastCommitsIn(1L..end, outputs, 1, epoch).lastOrNull()?.commitIndex ?: 0L
    var invalid: Long? = null
    var dispatched: Long? = null
    var handoff: Long? = null
    while (end > 0 && (invalid == null || dispatched == null || handoff == null)) {
        val types = buildSet {
            if (invalid == null || dispatched == null) add(CommitType.Continuation)
            if (handoff == null) add(CommitType.CompactionPoint)
        }
        val page = getLastCommitsIn(1L..end, types, 64, epoch)
        if (page.isEmpty()) break
        for (row in page.asReversed()) {
            when (val item = row.commit) {
                is Continuation.Invalid -> if (invalid == null) invalid = item.historyUpperBound ?: 0L
                is Continuation.Acp -> if (dispatched == null) dispatched = item.lastDispatchedCommitIndex ?: 0L
                is CompactionPoint.Handoff -> if (handoff == null) handoff = item.throughCommitIndex
                else -> Unit
            }
        }
        end = page.first().commitIndex - 1L
    }
    return maxOf(output, invalid ?: 0L, dispatched ?: 0L, handoff ?: 0L)
}
