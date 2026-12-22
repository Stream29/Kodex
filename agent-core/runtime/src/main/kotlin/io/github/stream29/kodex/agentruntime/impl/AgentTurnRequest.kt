package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.agentstate.contract.hasPendingAcpNativeAskOrDelivery
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Resume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResumeReason
import io.github.stream29.kodex.agentstorage.contract.CommitGroupPageDirection
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.ext.activeAcpContinuationWithIndex
import io.github.stream29.kodex.agentstorage.contract.ext.latestNonCompactionAcpContinuationWithIndex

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

internal data class AcpResumeEvaluation(
    val unconsumedResume: Resume?,
    val explicitResume: Boolean,
)

/** Shared active-cursor waiting/delivery check used by automatic recovery and parking. */
internal suspend fun KodexAgentStorage.hasActiveAcpNativeAskWait(
    frontier: MainTrackFrontier,
    settings: KodexAgentSettings,
): Boolean {
    if (settings.runner !is AgentRunnerSettings.Acp) return false
    val cursor = activeAcpContinuationWithIndex(settings, frontier)?.cursor ?: return false
    return hasPendingAcpNativeAskOrDelivery(
        expectedRevertClock = frontier.revertClock,
        externalSessionId = cursor.externalSessionId,
        waitingForAskIds = cursor.waitingForAskIds,
    )
}

/** Called after controls and tool dispatch. The caller still uses the queue's atomic idle check. */
internal suspend fun KodexAgentStorage.shouldParkForAcpNativeAsk(
    frontier: MainTrackFrontier,
    settings: KodexAgentSettings,
    beforeInputsIndex: Long?,
    explicitResume: Boolean,
): Boolean {
    if (explicitResume || beforeInputsIndex != null || settings.runner !is AgentRunnerSettings.Acp) return false
    val cursor = activeAcpContinuationWithIndex(settings, frontier)?.cursor ?: return false
    val watermark = cursor.lastDispatchedCommitIndex ?: return false
    val through = frontier.mainTrackIndex
    if (watermark !in 0L..through) return false
    if (watermark < through && countCommitsIn(
            (watermark + 1)..through, setOf(CommitType.IndexEventSteer, CommitType.WorkEvent), frontier.revertClock,
        ) != 0
    ) return false
    return hasPendingAcpNativeAskOrDelivery(
        expectedRevertClock = frontier.revertClock,
        externalSessionId = cursor.externalSessionId,
        waitingForAskIds = cursor.waitingForAskIds,
    )
}

/** Returns `true` when [resumePosition] was already consumed by the latest non-compaction handover `H`. */
internal suspend fun KodexAgentStorage.isResumeConsumedByAcpHandover(
    settings: KodexAgentSettings,
    frontier: MainTrackFrontier,
    resumePosition: HistoryPosition,
): Boolean {
    if (settings.runner !is AgentRunnerSettings.Acp) return false
    val handover = latestNonCompactionAcpContinuationWithIndex(settings, frontier) ?: return false
    if (handover.cursor.waitingForAskIds.isNullOrEmpty()) return false
    return resumePosition <= HistoryPosition(handover.commitIndex, handover.partIndex)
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

/**
 * Evaluates the current [stateCommit] resume against the latest non-compaction ACP handover `H`
 * and determines whether an unconsumed explicit `Resume` exists strictly after `H` (or on
 * [stateCommit] itself when no non-empty handover `H` exists).
 */
internal suspend fun KodexAgentStorage.evaluateResumeForAcp(
    frontier: MainTrackFrontier,
    settings: KodexAgentSettings,
    stateCommit: IndexedAgentCommit?,
): AcpResumeEvaluation {
    val resumeRow = stateCommit?.takeIf { it.commit is Resume }
    val resume = resumeRow?.commit as? Resume
    if (settings.runner !is AgentRunnerSettings.Acp) {
        return AcpResumeEvaluation(
            unconsumedResume = resume,
            explicitResume = resume != null && resume.reason != ResumeReason.Recovery,
        )
    }
    val handover = latestNonCompactionAcpContinuationWithIndex(settings, frontier)
        ?.takeIf { !it.cursor.waitingForAskIds.isNullOrEmpty() }
    if (handover != null) {
        val handoverPos = HistoryPosition(handover.commitIndex, handover.partIndex)
        val unconsumedResume = if (resumeRow != null && resumeRow.position > handoverPos) resume else null
        val explicitResume = stateCommit != null &&
            stateCommit.position > handoverPos &&
            hasExplicitResumeAfter(frontier, handoverPos)
        return AcpResumeEvaluation(unconsumedResume, explicitResume)
    }
    val explicitResume = resumeRow != null && isExplicitResumeAt(frontier, resumeRow)
    return AcpResumeEvaluation(resume, explicitResume)
}

/**
 * Returns `true` when the active non-compaction ACP cursor is an explicit empty-set dispatch `C`
 * with no subsequent terminal commit (`AssistantMessage.Final` or `Completed`) and no subsequent
 * explicit `Resume`. Attached middle `Resume(reason = null)` rows from
 * `CompactionStorage.appendCompaction` are ignored without masking later explicit resumes.
 */
internal suspend fun KodexAgentStorage.hasUnfinishedAcpDispatch(
    frontier: MainTrackFrontier,
    settings: KodexAgentSettings,
): Boolean {
    if (frontier.mainTrackIndex == 0L || settings.runner !is AgentRunnerSettings.Acp) return false
    val origin = latestNonCompactionAcpContinuationWithIndex(settings, frontier) ?: return false
    if (origin.cursor.waitingForAskIds != emptySet<AskId>()) return false
    val originPos = HistoryPosition(origin.commitIndex, origin.partIndex)

    val latestTerminal = getLastCommitsIn(
        origin.commitIndex..frontier.mainTrackIndex,
        AcpDispatchTerminalTypes,
        limit = 1,
        expectedRevertClock = frontier.revertClock,
    ).lastOrNull()
    if (latestTerminal != null && latestTerminal.position > originPos) return false

    return !hasExplicitResumeAfter(frontier, originPos)
}

/**
 * Returns `true` only when a non-compaction handover `H` written strictly after
 * [afterMainTrackIndex] still satisfies the unified parking condition at [frontier].
 */
internal suspend fun KodexAgentStorage.isAcpNativeAskHandoverParked(
    frontier: MainTrackFrontier,
    settings: KodexAgentSettings,
    afterMainTrackIndex: Long,
): Boolean {
    if (settings.runner !is AgentRunnerSettings.Acp) return false
    val handover = latestNonCompactionAcpContinuationWithIndex(settings, frontier) ?: return false
    if (handover.cursor.waitingForAskIds.isNullOrEmpty()) return false
    if (handover.commitIndex <= afterMainTrackIndex) return false
    val handoverPos = HistoryPosition(handover.commitIndex, handover.partIndex)
    val explicitResume = hasExplicitResumeAfter(frontier, handoverPos)
    return shouldParkForAcpNativeAsk(frontier, settings, beforeInputsIndex = null, explicitResume = explicitResume)
}
