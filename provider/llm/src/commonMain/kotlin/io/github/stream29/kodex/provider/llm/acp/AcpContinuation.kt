package io.github.stream29.kodex.provider.llm.acp

import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSource
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionAcpState
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Completed
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Resume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResumeReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.agentstorage.contract.isExplicitResumeSourceEventId
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.eventbus.contract.dynamicEventDeliveryCommandId
import io.github.stream29.kodex.eventbus.contract.encode
import io.github.stream29.kodex.provider.llm.ContinuationDecision

internal val AcpContinuationWindowTypes: Set<CommitType> = setOf(
    CommitType.Continuation,
    CommitType.Resume,
    CommitType.AssistantMessageFinal,
    CommitType.CompletedSuccess,
    CommitType.CompletedFailure,
    CommitType.IndexEventSteer,
    CommitType.WorkEvent,
    CommitType.SnapshotLlmSettings,
    CommitType.SnapshotPendingTools,
    CommitType.LogProviderRequest,
)

/** Reduced ACP continuation facts strictly within one `[c, h]` window. */
internal data class AcpContinuationReducerState(
    val clientConfigId: String,
    val cwd: AgentCwd,
    val externalSessionId: String,
    val lastDispatchedCommitIndex: Long?,
    val origin: CompactionAcpState.Origin,
    val originPosition: HistoryPosition?,
    val terminated: Boolean,
    val inputAfterOrigin: Boolean,
    val inputAfterWatermark: Boolean,
    val explicitResumeAfterOrigin: Boolean,
    val waitingForAskIds: Set<AskId>?,
    val unconsumedResume: Resume?,
) {
    fun toCompactionAcpState(): CompactionAcpState = CompactionAcpState(
        clientConfigId = clientConfigId,
        cwd = cwd,
        externalSessionId = externalSessionId,
        origin = origin,
        terminated = terminated,
        inputAfterOrigin = inputAfterOrigin || inputAfterWatermark,
        explicitResumeAfterOrigin = explicitResumeAfterOrigin,
        waitingForAskIds = waitingForAskIds,
        unconsumedResume = unconsumedResume,
    )
}

/** Main-track reduction stays inside the latest `[c, h]` window; auxiliary ask snapshots use [replayThrough]. */
internal suspend fun KodexAgentStorage.acpContinuationAt(
    frontier: MainTrackFrontier,
    replayThrough: Long,
    settings: KodexAgentSettings,
    stateCommit: IndexedAgentCommit?,
    resumeSourceEventIds: Map<HistoryPosition, String> = emptyMap(),
    provenUnwrittenRollbacks: List<AcpProvenUnwrittenRollback> = emptyList(),
): ContinuationDecision {
    val resume = stateCommit?.commit as? Resume
    if (settings.runner !is AgentRunnerSettings.Acp) return ContinuationDecision(resume)
    val window = modelWindowAt(TimelineHead(frontier.revertClock, frontier.mainTrackIndex), AcpContinuationWindowTypes)
    val pendingByFinalGroup = resolvePendingEmptyByGroup(window, frontier.revertClock)
    val branch = agentId?.let { AcpBranchIdentity(it, frontier.revertClock) }
    val state = reduceAcpContinuationState(
        window = window,
        settings = settings,
        pendingEmptyAtGroup = { groupIndex -> pendingByFinalGroup[groupIndex] == true },
        resumeSourceEventIds = resumeSourceEventIds,
        provenUnwrittenRollbacks = provenUnwrittenRollbacks,
        branch = branch,
    ) ?: return ContinuationDecision(resume)
    val checkpoint = window.checkpoint
    val asks = acpAskWaitAt(frontier, replayThrough, state.externalSessionId, state.waitingForAskIds)
    val isHandover = state.origin == CompactionAcpState.Origin.Handover
    val originPos = state.originPosition
    val watermarkValid = when {
        isHandover -> {
            val w = state.lastDispatchedCommitIndex
            w != null &&
                w in 0L..frontier.mainTrackIndex &&
                (originPos == null || w < originPos.commitIndex)
        }
        else -> {
            val w = state.lastDispatchedCommitIndex
            w == null || (w in 0L..frontier.mainTrackIndex && (originPos == null || w <= originPos.commitIndex))
        }
    }
    val canWait = (asks.unanswered.isNotEmpty() || asks.undelivered.isNotEmpty()) &&
        watermarkValid &&
        !state.inputAfterOrigin &&
        !state.inputAfterWatermark
    val isDispatch = state.origin == CompactionAcpState.Origin.Dispatch ||
        (state.origin == CompactionAcpState.Origin.Unknown && state.waitingForAskIds?.isEmpty() == true)
    val openDispatch = isDispatch && !state.terminated
    val handover = if (isHandover) (originPos ?: checkpoint?.position) else null
    val stateResume = resume?.takeIf {
        stateCommit != null && (checkpoint == null || stateCommit.position > checkpoint.position)
    }
    val remaining = state.unconsumedResume ?: if (
        handover != null && stateCommit != null && stateCommit.position <= handover
    ) null else stateResume
    val explicitForWait = when {
        !canWait -> false
        isHandover -> state.explicitResumeAfterOrigin
        remaining != null -> state.explicitResumeAfterOrigin || (
            remaining.reason != ResumeReason.Recovery &&
                stateCommit?.commit === remaining &&
                isExplicitResumeInWindow(window, stateCommit, resumeSourceEventIds[stateCommit.position])
            )
        else -> false
    }
    return ContinuationDecision(
        unconsumedResume = remaining,
        hasUnanswered = asks.unanswered.isNotEmpty(),
        hasUndelivered = asks.undelivered.isNotEmpty(),
        unfinishedDispatch = openDispatch && !state.explicitResumeAfterOrigin,
        parked = canWait && !explicitForWait,
        handover = handover,
    )
}

/**
 * Pure associative reducer for [ModelWindow]:
 * reducing `[c0, h]` matches reducing `[c0, m]` into [CompactionAcpState] and then `[m, h]`.
 * Never inspects commits before `window.checkpoint`.
 *
 * Uses the same original-closure rules as [AcpHistoryQueries] and [ResponsesWindowEvidence]:
 * alert `AssistantMessage.Final`, failed/aborted groups, non-empty `PendingTools`, compaction
 * copies, and unproven rollback watermarks never close an open dispatch.
 */
internal fun reduceAcpContinuationState(
    window: ModelWindow,
    settings: KodexAgentSettings,
    pendingEmptyAtGroup: (Long) -> Boolean = { true },
    resumeSourceEventIds: Map<HistoryPosition, String> = emptyMap(),
    provenUnwrittenRollbacks: List<AcpProvenUnwrittenRollback> = emptyList(),
    branch: AcpBranchIdentity? = null,
): AcpContinuationReducerState? {
    val runner = settings.runner as? AgentRunnerSettings.Acp ?: return null
    val clientConfigId = runner.providerConfig.value.clientConfigId
    val checkpoint = window.checkpoint
    val checkpointAcp = (checkpoint?.commit as? CompactionPoint)?.windowState?.acp
    var state: AcpContinuationReducerState? = checkpointAcp
        ?.takeIf { it.clientConfigId == clientConfigId && it.cwd == settings.cwd }
        ?.let {
            AcpContinuationReducerState(
                clientConfigId = it.clientConfigId,
                cwd = it.cwd,
                externalSessionId = it.externalSessionId,
                lastDispatchedCommitIndex = null,
                origin = it.origin,
                originPosition = null,
                terminated = it.terminated,
                inputAfterOrigin = it.inputAfterOrigin,
                inputAfterWatermark = false,
                explicitResumeAfterOrigin = it.explicitResumeAfterOrigin,
                waitingForAskIds = it.waitingForAskIds,
                unconsumedResume = it.unconsumedResume,
            )
        }

    val groups = LinkedHashMap<Long, MutableList<IndexedAgentCommit>>()
    for (row in window.suffix) groups.getOrPut(row.commitIndex) { mutableListOf() }.add(row)
    val inboundPositions = window.suffix.asSequence()
        .filter { it.commit.isAcpInboundType() }
        .map { it.position }
        .toList()

    fun hasInboundAfterWatermark(watermark: Long?, cursorPos: HistoryPosition): Boolean {
        if (watermark == null) return false
        if (checkpoint != null && watermark < checkpoint.commitIndex) return false
        val floor = if (checkpoint != null && watermark == checkpoint.commitIndex) {
            checkpoint.position
        } else if (watermark == 0L) {
            null
        } else {
            HistoryPosition(watermark, Int.MAX_VALUE)
        }
        return inboundPositions.any { pos ->
            comparePositions(pos, floor) > 0 && pos <= cursorPos
        }
    }

    for ((groupIndex, groupRows) in groups) {
        val isCompactionGroup = checkpoint != null && checkpoint.commitIndex == groupIndex
        val fullGroup = if (isCompactionGroup) {
            (listOf(checkpoint) + groupRows).sortedBy { it.partIndex }
        } else {
            groupRows
        }
        val groupInvalid = groupHasFailureAbortOrAlert(groupRows)
        val inlinePending = groupRows.lastOrNull { it.commit is Snapshot.PendingTools }?.commit as? Snapshot.PendingTools
        val groupPendingEmpty = if (inlinePending != null) inlinePending.items.isEmpty() else pendingEmptyAtGroup(groupIndex)

        for (row in groupRows) {
            when (val commit = row.commit) {
                is Continuation.Invalid,
                is Continuation.Responses,
                is Continuation.Gemini,
                -> state = null
                is Continuation.Acp -> {
                    if (commit.clientConfigId != clientConfigId || commit.cwd != settings.cwd) {
                        state = null
                    } else {
                        val kind = classifyAcpContinuation(commit, isCompactionGroup)
                        when (kind) {
                            AcpContinuationKind.CompactionCopyDispatch,
                            AcpContinuationKind.CompactionCopyHandover,
                            AcpContinuationKind.CompactionCopyLegacy,
                            -> {
                                val current = state
                                if (current != null &&
                                    current.externalSessionId == commit.externalSessionId &&
                                    current.waitingForAskIds == commit.waitingForAskIds
                                ) {
                                    state = current.copy(
                                        lastDispatchedCommitIndex = commit.lastDispatchedCommitIndex,
                                        inputAfterWatermark = current.inputAfterWatermark ||
                                            hasInboundAfterWatermark(commit.lastDispatchedCommitIndex, row.position),
                                    )
                                } else {
                                    // Legacy checkpoint without window_state.acp cannot prove origin or termination.
                                    val origin = if (kind == AcpContinuationKind.CompactionCopyHandover) {
                                        CompactionAcpState.Origin.Handover
                                    } else {
                                        CompactionAcpState.Origin.Unknown
                                    }
                                    state = AcpContinuationReducerState(
                                        clientConfigId = commit.clientConfigId,
                                        cwd = commit.cwd,
                                        externalSessionId = commit.externalSessionId,
                                        lastDispatchedCommitIndex = commit.lastDispatchedCommitIndex,
                                        origin = origin,
                                        originPosition = row.position,
                                        terminated = false,
                                        inputAfterOrigin = false,
                                        inputAfterWatermark = hasInboundAfterWatermark(commit.lastDispatchedCommitIndex, row.position),
                                        explicitResumeAfterOrigin = false,
                                        waitingForAskIds = commit.waitingForAskIds,
                                        unconsumedResume = null,
                                    )
                                }
                            }
                            AcpContinuationKind.DispatchCursor -> {
                                val exemptedRollback = branch != null &&
                                    provenUnwrittenRollbacks.any { it.matches(branch, row.position, commit) }
                                val current = state
                                if (exemptedRollback) {
                                    // An explicitly proven unwritten & closed C does not open a new
                                    // dispatch and never erases an earlier unclosed dispatch on this session.
                                    if (current == null || current.terminated || current.externalSessionId != commit.externalSessionId) {
                                        state = AcpContinuationReducerState(
                                            clientConfigId = commit.clientConfigId,
                                            cwd = commit.cwd,
                                            externalSessionId = commit.externalSessionId,
                                            lastDispatchedCommitIndex = commit.lastDispatchedCommitIndex,
                                            origin = CompactionAcpState.Origin.Dispatch,
                                            originPosition = row.position,
                                            terminated = true,
                                            inputAfterOrigin = false,
                                            inputAfterWatermark = hasInboundAfterWatermark(commit.lastDispatchedCommitIndex, row.position),
                                            explicitResumeAfterOrigin = false,
                                            waitingForAskIds = commit.waitingForAskIds,
                                            unconsumedResume = null,
                                        )
                                    }
                                    continue
                                }
                                val commitWatermark = commit.lastDispatchedCommitIndex
                                val rollbackPreserved = current?.takeIf { prev ->
                                    val prevWatermark = prev.lastDispatchedCommitIndex
                                    prev.externalSessionId == commit.externalSessionId &&
                                        prev.origin == CompactionAcpState.Origin.Dispatch &&
                                        !prev.terminated &&
                                        prevWatermark != null &&
                                        commitWatermark != null &&
                                        commitWatermark < prevWatermark
                                }
                                val effectiveWatermark = rollbackPreserved?.lastDispatchedCommitIndex
                                    ?: commitWatermark
                                state = AcpContinuationReducerState(
                                    clientConfigId = commit.clientConfigId,
                                    cwd = commit.cwd,
                                    externalSessionId = commit.externalSessionId,
                                    lastDispatchedCommitIndex = effectiveWatermark,
                                    origin = CompactionAcpState.Origin.Dispatch,
                                    originPosition = if (rollbackPreserved != null) rollbackPreserved.originPosition else row.position,
                                    terminated = false,
                                    inputAfterOrigin = rollbackPreserved?.inputAfterOrigin ?: false,
                                    inputAfterWatermark = hasInboundAfterWatermark(effectiveWatermark, row.position),
                                    explicitResumeAfterOrigin = false,
                                    waitingForAskIds = commit.waitingForAskIds,
                                    unconsumedResume = null,
                                )
                            }
                            AcpContinuationKind.HandoverCursor -> {
                                state = AcpContinuationReducerState(
                                    clientConfigId = commit.clientConfigId,
                                    cwd = commit.cwd,
                                    externalSessionId = commit.externalSessionId,
                                    lastDispatchedCommitIndex = commit.lastDispatchedCommitIndex,
                                    origin = CompactionAcpState.Origin.Handover,
                                    originPosition = row.position,
                                    terminated = false,
                                    inputAfterOrigin = false,
                                    inputAfterWatermark = hasInboundAfterWatermark(commit.lastDispatchedCommitIndex, row.position),
                                    explicitResumeAfterOrigin = false,
                                    waitingForAskIds = commit.waitingForAskIds,
                                    unconsumedResume = null,
                                )
                            }
                            AcpContinuationKind.LegacyCursor -> {
                                state = AcpContinuationReducerState(
                                    clientConfigId = commit.clientConfigId,
                                    cwd = commit.cwd,
                                    externalSessionId = commit.externalSessionId,
                                    lastDispatchedCommitIndex = commit.lastDispatchedCommitIndex,
                                    origin = CompactionAcpState.Origin.Unknown,
                                    originPosition = row.position,
                                    terminated = false,
                                    inputAfterOrigin = false,
                                    inputAfterWatermark = hasInboundAfterWatermark(commit.lastDispatchedCommitIndex, row.position),
                                    explicitResumeAfterOrigin = false,
                                    waitingForAskIds = commit.waitingForAskIds,
                                    unconsumedResume = null,
                                )
                            }
                            AcpContinuationKind.Invalidated,
                            AcpContinuationKind.ForeignContinuation,
                            -> state = null
                        }
                    }
                }
                is Resume -> {
                    val current = state ?: continue
                    val explicit = isExplicitResumeInGroup(fullGroup, row, resumeSourceEventIds[row.position])
                    state = current.copy(
                        explicitResumeAfterOrigin = current.explicitResumeAfterOrigin || explicit,
                        unconsumedResume = commit,
                    )
                }
                is AssistantMessage.Final -> {
                    val current = state ?: continue
                    val afterOrigin = current.originPosition == null || row.position > current.originPosition
                    if (!isCompactionGroup &&
                        !groupInvalid &&
                        commit.alertKind == null &&
                        afterOrigin &&
                        groupPendingEmpty
                    ) {
                        val tailSafe = groupRows.all { part ->
                            part.position <= row.position || isSafeGenuineFinalTrailer(part.commit)
                        }
                        if (tailSafe) {
                            state = current.copy(terminated = true, unconsumedResume = null)
                        }
                    }
                }
                is LlmRequestMeta.Response -> {
                    val current = state ?: continue
                    val afterOrigin = current.originPosition == null || row.position > current.originPosition
                    if (!isCompactionGroup &&
                        !groupInvalid &&
                        commit.timingScope == LlmRequestMeta.ResponseTimingScope.PromptTurn &&
                        afterOrigin &&
                        groupPendingEmpty
                    ) {
                        val tailSafe = groupRows.all { part ->
                            part.position <= row.position || isSafeGenuineFinalTrailer(part.commit)
                        }
                        if (tailSafe) {
                            state = current.copy(terminated = true, unconsumedResume = null)
                        }
                    }
                }
                is Completed.Success -> {
                    val current = state ?: continue
                    val afterOrigin = current.originPosition == null || row.position > current.originPosition
                    if (!isCompactionGroup && !groupInvalid && afterOrigin) {
                        state = current.copy(terminated = true, unconsumedResume = null)
                    }
                }
                is Completed.Failure -> {
                    // Failure does not prove delivery closure of `u`; preserve `terminated = false`
                    // so pending-verification (`InterruptedWork`) survives, while clearing stale Resume.
                    val current = state ?: continue
                    state = current.copy(unconsumedResume = null)
                }
                else -> {
                    val current = state ?: continue
                    if (commit.isAcpInboundType()) {
                        state = current.copy(inputAfterOrigin = true)
                    }
                }
            }
        }
    }
    return state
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
    val revertClock = frontier.revertClock
    val entries = (getLastCommitsIn(1L..replayThrough, setOf(CommitType.SnapshotAskUser), 1, revertClock)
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
        } else if (owner != null && answer.resolvedRevertClock == revertClock &&
            (answeredAskIds == null || ask.askId in answeredAskIds)
        ) {
            val bare = DynamicEventId.Resolved(owner, revertClock, ask.askId).encode()
            keys[ask.askId] = bare to dynamicEventDeliveryCommandId(bare, owner)
        }
    }
    if (keys.isEmpty()) return AcpAskWait(unanswered, emptySet())
    val candidates = buildSet { for ((bare, delivery) in keys.values) { add(bare); add(delivery) } }
    val committed = findCommittedSourceEventIds(candidates, revertClock)
    // The batch lookup is revert-clock-fenced but unbounded. Only recheck hits if the main track moved.
    val moved = committed.isNotEmpty() && currentMainTrackFrontier() != frontier
    val through = TimelineHead(revertClock, frontier.mainTrackIndex)
    suspend fun delivered(key: String): Boolean = key in committed && (!moved || findSourceRow(key, through) != null)
    val undelivered = keys.filterValues { (bare, delivery) -> !delivered(delivery) && !delivered(bare) }.keys
    return AcpAskWait(unanswered, undelivered)
}

/**
 * Returns `true` when [resumeRow] inside [group] (ordered by `partIndex ASC`) represents an
 * independent explicit user resume intent. `ResumeReason.Recovery`, `ResumeReason.Handoff`, and
 * compaction/switch-attached resumes never refresh recovery boundaries or clear `InterruptedWork`.
 */
internal fun isExplicitResumeInGroup(
    group: List<IndexedAgentCommit>,
    resumeRow: IndexedAgentCommit,
    sourceEventId: String? = null,
): Boolean = isIndependentExplicitResume(group, resumeRow, sourceEventId)

private fun isExplicitResumeInWindow(
    window: ModelWindow,
    resumeRow: IndexedAgentCommit,
    sourceEventId: String? = null,
): Boolean {
    val reason = (resumeRow.commit as Resume).reason
    if (reason == ResumeReason.Recovery) return false
    if (sourceEventId != null) return isExplicitResumeSourceEventId(sourceEventId)
    val groupRows = window.suffix.filter { it.commitIndex == resumeRow.commitIndex }
    val checkpoint = window.checkpoint
    val fullGroup = if (checkpoint != null && checkpoint.commitIndex == resumeRow.commitIndex) {
        (listOf(checkpoint) + groupRows).sortedBy { it.partIndex }
    } else {
        groupRows
    }
    return if (fullGroup.isEmpty()) reason == ResumeReason.UserRequest else isExplicitResumeInGroup(fullGroup, resumeRow, sourceEventId)
}
