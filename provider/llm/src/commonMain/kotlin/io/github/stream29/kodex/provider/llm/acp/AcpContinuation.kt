package io.github.stream29.kodex.provider.llm.acp

import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSource
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionAcpState
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Resume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResumeReason
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.eventbus.contract.dynamicEventDeliveryCommandId
import io.github.stream29.kodex.eventbus.contract.encode
import io.github.stream29.kodex.provider.llm.ContinuationDecision

private val AcpDispatchTerminalTypes: Set<CommitType> = setOf(
    CommitType.AssistantMessageFinal,
    CommitType.CompletedSuccess,
    CommitType.CompletedFailure,
)

internal val AcpContinuationWindowTypes: Set<CommitType> = setOf(
    CommitType.Continuation,
    CommitType.Resume,
    CommitType.AssistantMessageFinal,
    CommitType.CompletedSuccess,
    CommitType.CompletedFailure,
    CommitType.IndexEventSteer,
    CommitType.WorkEvent,
    CommitType.SnapshotLlmSettings,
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
): ContinuationDecision {
    val resume = stateCommit?.commit as? Resume
    if (settings.runner !is AgentRunnerSettings.Acp) return ContinuationDecision(resume)
    val window = modelWindowAt(TimelineHead(frontier.revertClock, frontier.mainTrackIndex), AcpContinuationWindowTypes)
    val state = reduceAcpContinuationState(window, settings) ?: return ContinuationDecision(resume)
    val checkpoint = window.checkpoint
    val asks = acpAskWaitAt(frontier, replayThrough, state.externalSessionId, state.waitingForAskIds)
    val watermarkValid = state.lastDispatchedCommitIndex == null ||
        state.lastDispatchedCommitIndex in 0L..frontier.mainTrackIndex
    val canWait = (asks.unanswered.isNotEmpty() || asks.undelivered.isNotEmpty()) &&
        watermarkValid &&
        !state.inputAfterOrigin &&
        !state.inputAfterWatermark
    val isDispatch = state.origin == CompactionAcpState.Origin.Dispatch ||
        (state.origin == CompactionAcpState.Origin.Unknown && state.waitingForAskIds?.isEmpty() == true)
    val openDispatch = isDispatch && !state.terminated
    val isHandover = state.origin == CompactionAcpState.Origin.Handover
    val handover = if (isHandover) (state.originPosition ?: checkpoint?.position) else null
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
                isExplicitResumeInWindow(window, stateCommit)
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
 */
internal fun reduceAcpContinuationState(
    window: ModelWindow,
    settings: KodexAgentSettings,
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
        for (row in groupRows) {
            when (val commit = row.commit) {
                is Continuation.Invalid,
                is Continuation.Responses,
                is Continuation.Gemini,
                -> state = null
                is Continuation.Acp -> {
                    if (commit.clientConfigId != clientConfigId || commit.cwd != settings.cwd) {
                        state = null
                    } else if (isCompactionGroup) {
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
                            val origin = if (!commit.waitingForAskIds.isNullOrEmpty()) {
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
                    } else {
                        val origin = when {
                            !commit.waitingForAskIds.isNullOrEmpty() -> CompactionAcpState.Origin.Handover
                            commit.waitingForAskIds?.isEmpty() == true -> CompactionAcpState.Origin.Dispatch
                            else -> CompactionAcpState.Origin.Unknown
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
                is Resume -> {
                    val current = state ?: continue
                    val explicit = isExplicitResumeInGroup(fullGroup, row)
                    state = current.copy(
                        explicitResumeAfterOrigin = current.explicitResumeAfterOrigin || explicit,
                        unconsumedResume = commit,
                    )
                }
                else -> {
                    val current = state ?: continue
                    when {
                        commit.commitType in AcpDispatchTerminalTypes ->
                            state = current.copy(terminated = true, unconsumedResume = null)
                        commit.isAcpInboundType() ->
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
 * Returns `true` when [resumeRow] inside [group] (ordered by `partIndex ASC`) represents an explicit
 * resume intent. `ResumeReason.Recovery` is never explicit. A `Resume(reason = null)` is treated as
 * attached only when it sits inside `CompactionStorage.appendCompaction`'s shape (preceded by a
 * `CompactionPoint` and followed by `Snapshot.LlmSettings` or `Continuation` in the same group);
 * tail command resumes from manual compaction, `SwitchLlm`, or `revertTo` remain explicit even when
 * non-main-track rows such as `Snapshot.AskUser` trail them.
 */
internal fun isExplicitResumeInGroup(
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

private fun isExplicitResumeInWindow(
    window: ModelWindow,
    resumeRow: IndexedAgentCommit,
): Boolean {
    val reason = (resumeRow.commit as Resume).reason
    if (reason == ResumeReason.Recovery) return false
    if (reason != null) return true
    val groupRows = window.suffix.filter { it.commitIndex == resumeRow.commitIndex }
    val checkpoint = window.checkpoint
    val fullGroup = if (checkpoint != null && checkpoint.commitIndex == resumeRow.commitIndex) {
        (listOf(checkpoint) + groupRows).sortedBy { it.partIndex }
    } else {
        groupRows
    }
    return if (fullGroup.isEmpty()) true else isExplicitResumeInGroup(fullGroup, resumeRow)
}
