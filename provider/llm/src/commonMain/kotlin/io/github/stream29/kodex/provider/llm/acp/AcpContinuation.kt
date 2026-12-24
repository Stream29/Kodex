package io.github.stream29.kodex.provider.llm.acp

import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSource
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Resume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResumeReason
import io.github.stream29.kodex.agentstorage.contract.CommitGroupPageDirection
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.eventbus.contract.dynamicEventDeliveryCommandId
import io.github.stream29.kodex.eventbus.contract.encode
import io.github.stream29.kodex.provider.llm.ContinuationDecision

private val AcpDispatchTerminalTypes: Set<CommitType> = setOf(
    CommitType.AssistantMessageFinal,
    CommitType.CompletedSuccess,
    CommitType.CompletedFailure,
)

private val AcpResumeInspectionTypes: Set<CommitType> = setOf(
    CommitType.Resume,
    CommitType.CompactionPoint,
    CommitType.SnapshotLlmSettings,
    CommitType.Continuation,
)

/** Main-track evidence and auxiliary ask snapshots have distinct frozen upper bounds. */
internal suspend fun KodexAgentStorage.acpContinuationAt(
    frontier: MainTrackFrontier,
    replayThrough: Long,
    settings: KodexAgentSettings,
    stateCommit: IndexedAgentCommit?,
): ContinuationDecision {
    val resume = stateCommit?.commit as? Resume
    val active = activeAcpContinuationWithIndex(settings, frontier) ?: return ContinuationDecision(resume)
    val cursor = active.cursor
    val origin = acpCursorOrigin(active, frontier)?.let { HistoryPosition(it.commitIndex, it.partIndex) }
    val handover = origin?.takeIf { !cursor.waitingForAskIds.isNullOrEmpty() }
    val dispatch = origin?.takeIf { cursor.waitingForAskIds?.isEmpty() == true }
    val remaining = if (handover != null && stateCommit != null && stateCommit.position <= handover) null else resume
    val asks = acpAskWaitAt(frontier, replayThrough, cursor.externalSessionId, cursor.waitingForAskIds)
    val watermark = cursor.lastDispatchedCommitIndex
    val canWait = (asks.unanswered.isNotEmpty() || asks.undelivered.isNotEmpty()) &&
        watermark != null && watermark in 0L..frontier.mainTrackIndex &&
        (watermark == frontier.mainTrackIndex || countCommitsIn(
            (watermark + 1)..frontier.mainTrackIndex,
            setOf(CommitType.IndexEventSteer, CommitType.WorkEvent), frontier.revertClock,
        ) == 0)
    val openDispatch = dispatch != null && getLastCommitsIn(
        dispatch.commitIndex..frontier.mainTrackIndex, AcpDispatchTerminalTypes, 1, frontier.revertClock,
    ).none { it.position > dispatch }
    val explicitAfterOrigin = origin != null && (openDispatch || canWait && handover != null) &&
        hasExplicitResumeAfter(frontier, origin)
    val explicitForWait = when {
        !canWait -> false
        handover != null -> explicitAfterOrigin
        remaining != null -> isExplicitResumeAt(frontier, requireNotNull(stateCommit))
        else -> false
    }
    return ContinuationDecision(
        unconsumedResume = remaining,
        hasUnanswered = asks.unanswered.isNotEmpty(),
        hasUndelivered = asks.undelivered.isNotEmpty(),
        unfinishedDispatch = openDispatch && !explicitAfterOrigin,
        parked = canWait && !explicitForWait,
        handover = handover,
    )
}

internal class AcpAskWait(
    val unanswered: Set<AskId>,
    val undelivered: Set<AskId>,
)

/** At prompt termination restrict both sets to observed IDs. For parking, all session deliveries matter. */
internal suspend fun KodexAgentStorage.acpAskWaitAt(
    frontier: MainTrackFrontier,
    replayThrough: Long,
    externalSessionId: String,
    unansweredAskIds: Set<AskId>?,
    answeredAskIds: Set<AskId>? = null,
): AcpAskWait {
    require(replayThrough >= frontier.mainTrackIndex)
    val epoch = frontier.revertClock
    val entries = (getLastCommitsIn(1L..replayThrough, setOf(CommitType.SnapshotAskUser), 1, epoch)
        .lastOrNull()?.commit as? AskUserSnapshot)?.entries.orEmpty()
    val owner = agentId
    val unanswered = mutableSetOf<AskId>()
    val keys = mutableMapOf<AskId, Pair<String, String>>()
    for (ask in entries) {
        val source = ask.source as? AskUserSource.AcpNative ?: continue
        if (ask.deliveryMode != AskUserDeliveryMode.SteerTurn || source.externalSessionId != externalSessionId) continue
        val answer = ask.answer
        if (answer == null) {
            if (unansweredAskIds == null || ask.askId in unansweredAskIds) unanswered.add(ask.askId)
        } else if (owner != null && answer.resolvedRevertClock == epoch &&
            (answeredAskIds == null || ask.askId in answeredAskIds)
        ) {
            val bare = DynamicEventId.Resolved(owner, epoch, ask.askId).encode()
            keys[ask.askId] = bare to dynamicEventDeliveryCommandId(bare, owner)
        }
    }
    if (keys.isEmpty()) return AcpAskWait(unanswered, emptySet())
    val candidates = buildSet { for ((bare, delivery) in keys.values) { add(bare); add(delivery) } }
    val committed = findCommittedSourceEventIds(candidates, epoch)
    // The batch lookup is epoch-fenced but unbounded. Only recheck hits if the main track moved.
    val moved = committed.isNotEmpty() && currentMainTrackFrontier() != frontier
    val through = TimelineHead(epoch, frontier.mainTrackIndex)
    suspend fun delivered(key: String): Boolean = key in committed && (!moved || findSourceRow(key, through) != null)
    val undelivered = keys.filterValues { (bare, delivery) -> !delivered(delivery) && !delivered(bare) }.keys
    return AcpAskWait(unanswered, undelivered)
}

/**
 * Returns `true` when [resumeRow] inside [group] (ordered by `partIndex ASC`) represents an explicit
 * resume intent. `ResumeReason.Recovery` is never explicit. A `Resume(reason = null)` is treated as
 * attached only when it sits inside `CompactionStorage.appendCompaction`'s shape (preceded by a
 * `CompactionPoint` and followed by `Snapshot.LlmSettings` or `Continuation` in the same group);
 * tail command resumes from manual compaction, `SwitchLlm`, or `revertTo` remain explicit even when
 * non-main-track rows such as `Snapshot.AskUser` trail them.
 */
private fun isExplicitResumeInGroup(
    group: List<IndexedAgentCommit>,
    resumeRow: IndexedAgentCommit,
): Boolean {
    val reason = (resumeRow.commit as Resume).reason
    if (reason == ResumeReason.Recovery) return false
    if (reason != null) return true
    val hasCompactionBefore = group.any {
        it.commit.commitType == CommitType.CompactionPoint && it.partIndex < resumeRow.partIndex
    }
    val hasSettingsOrContinuationAfter = group.any {
        (it.commit.commitType == CommitType.SnapshotLlmSettings ||
            it.commit.commitType == CommitType.Continuation) &&
            it.partIndex > resumeRow.partIndex
    }
    return !(hasCompactionBefore && hasSettingsOrContinuationAfter)
}

private suspend fun KodexAgentStorage.isExplicitResumeAt(
    frontier: MainTrackFrontier,
    resumeRow: IndexedAgentCommit,
): Boolean {
    val reason = (resumeRow.commit as Resume).reason
    if (reason == ResumeReason.Recovery) return false
    if (reason != null) return true
    val group = readCommitGroupPage(
        range = resumeRow.commitIndex..resumeRow.commitIndex,
        types = AcpResumeInspectionTypes,
        limit = 1,
        direction = CommitGroupPageDirection.Last,
        expectedRevertClock = frontier.revertClock,
    ).groups.singleOrNull() ?: return true
    return isExplicitResumeInGroup(group, resumeRow)
}

private suspend fun KodexAgentStorage.hasExplicitResumeAfter(
    frontier: MainTrackFrontier,
    afterPosition: HistoryPosition,
): Boolean {
    var through = frontier.mainTrackIndex
    while (through >= afterPosition.commitIndex) {
        val page = readCommitGroupPage(
            range = afterPosition.commitIndex..through,
            types = AcpResumeInspectionTypes,
            limit = 16,
            direction = CommitGroupPageDirection.Last,
            expectedRevertClock = frontier.revertClock,
        )
        if (page.groups.isEmpty()) return false
        for (group in page.groups.asReversed()) {
            for (row in group.asReversed()) {
                if (row.position <= afterPosition) return false
                if (row.commit is Resume && isExplicitResumeInGroup(group, row)) {
                    return true
                }
            }
        }
        val oldest = page.groups.first().first().commitIndex
        if (!page.hasMore || oldest <= afterPosition.commitIndex) return false
        through = oldest - 1L
    }
    return false
}
