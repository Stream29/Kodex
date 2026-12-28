package io.github.stream29.kodex.provider.llm.acp

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionDelivery
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Completed
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ExpandedCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionSummaryInvalidationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Resume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResumeReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableRetry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScriptRunExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Work
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.expandWindow
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.ext.IndexedContinuation
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuationWithIndex
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.agentstorage.contract.getEffectivePendingCommitAt
import io.github.stream29.kodex.provider.llm.samplingEvidenceTypes

/** All non-checkpoint commit types required to reduce an ACP window strictly within [c, h]. */
internal val AcpWindowTypes: Set<CommitType> =
    (CommitType.entries.toSet() - CommitType.CompactionPoint) + samplingEvidenceTypes

private val AcpOutputCommitTypes: Set<CommitType> = setOf(
    CommitType.AssistantMessageCommentary,
    CommitType.AssistantMessageFinal,
    CommitType.WorkCompletedTool,
    CommitType.WorkReasoning,
    CommitType.WorkUnknown,
)

internal fun acpPromptRecoveryScope(boundaryCommitIndex: Long): String = "acp-prompt:$boundaryCommitIndex"

internal fun isAcpPromptRecoveryBoundaryCommit(commit: AgentCommit): Boolean = when (commit) {
    is IndexEvent.Steer,
    is StableScriptRunExitedEvent,
    is Work.Event,
    is CompactionPoint,
    -> true
    is Resume -> commit.reason != ResumeReason.Recovery
    else -> false
}

internal fun comparePositions(left: HistoryPosition?, right: HistoryPosition?): Int = when {
    left == null && right == null -> 0
    left == null -> -1
    right == null -> 1
    else -> left.compareTo(right)
}

internal fun maxPosition(left: HistoryPosition?, right: HistoryPosition?): HistoryPosition? =
    if (comparePositions(left, right) >= 0) left else right

internal fun clampPosition(
    value: HistoryPosition?,
    min: HistoryPosition?,
    max: HistoryPosition?,
): HistoryPosition? = when {
    comparePositions(value, min) < 0 -> min
    comparePositions(value, max) > 0 -> max
    else -> value
}

/**
 * Encodes a reduced `HistoryPosition?` watermark (`null` = start sentinel) into the legacy
 * whole-group `Long` column. Non-whole-group positions step back to the preceding group so
 * later parts in the same commit group are never skipped.
 */
internal fun HistoryPosition?.toPersistedGroupWatermark(): Long = when {
    this == null -> 0L
    partIndex == Int.MAX_VALUE -> commitIndex
    else -> (commitIndex - 1L).coerceAtLeast(0L)
}

internal fun groupBefore(commitIndex: Long): HistoryPosition? =
    if (commitIndex > 1L) HistoryPosition(commitIndex - 1L, Int.MAX_VALUE) else null

internal fun AgentCommit.isAcpInboundType(): Boolean =
    commitType == CommitType.IndexEventSteer || commitType == CommitType.WorkEvent

internal data class AcpResolvedWatermark(
    val position: HistoryPosition?,
    val uncertain: Boolean,
)

internal data class AcpWindowReduction(
    val window: ModelWindow,
    val checkpoint: IndexedAgentCommit?,
    val expanded: ExpandedCompaction?,
    val through: HistoryPosition?,
    val watermark: HistoryPosition?,
    val watermarkUncertain: Boolean,
    val activeWorkClosed: Boolean,
    val activeWorkDispatchPending: Boolean,
    val activeWorkUncertain: Boolean,
    val activeWorkOwed: List<AgentCommit>,
    val directInbound: List<IndexedAgentCommit>,
)

internal suspend fun KodexAgentStorage.activeAcpContinuationWithIndex(
    settings: KodexAgentSettings,
    frontier: MainTrackFrontier,
): IndexedContinuation<Continuation.Acp>? {
    val runner = settings.runner as? AgentRunnerSettings.Acp ?: return null
    val row = latestActiveContinuationWithIndex(frontier.revertClock.value, frontier.mainTrackIndex) ?: return null
    val cursor = row.cursor as? Continuation.Acp ?: return null
    if (cursor.clientConfigId != runner.providerConfig.value.clientConfigId || cursor.cwd != settings.cwd) return null
    return IndexedContinuation(row.commitIndex, row.partIndex, cursor)
}

internal suspend fun KodexAgentStorage.readAcpWindow(
    frontier: MainTrackFrontier,
    settingsAtFrontier: KodexAgentSettings? = null,
): AcpWindowReduction {
    val through = TimelineHead(frontier.revertClock, frontier.mainTrackIndex)
    val window = modelWindowAt(through, AcpWindowTypes)
    return resolveAcpWindow(window, frontier, settingsAtFrontier)
}

internal suspend fun KodexAgentStorage.resolveAcpWindow(
    window: ModelWindow,
    frontier: MainTrackFrontier,
    settingsAtFrontier: KodexAgentSettings? = null,
): AcpWindowReduction {
    val checkpoint = window.checkpoint
    val settingsBeforeWindow = when {
        checkpoint == null -> null
        window.suffix.any { it.commit is KodexAgentSettings } ->
            getLastCommitsIn(
                1L..checkpoint.commitIndex,
                setOf(CommitType.SnapshotLlmSettings),
                limit = 1,
                expectedRevertClock = frontier.revertClock,
            ).lastOrNull()?.commit as? KodexAgentSettings
        else -> settingsAtFrontier
    }
    val pendingByFinalGroup = mutableMapOf<Long, Boolean>()
    for (row in window.suffix) {
        val finalMsg = row.commit as? AssistantMessage.Final ?: continue
        if (finalMsg.alertKind != null) continue
        val groupIndex = row.commitIndex
        if (groupIndex in pendingByFinalGroup) continue
        val inSuffix = window.suffix.lastOrNull {
            it.commitIndex <= groupIndex && it.commit is Snapshot.PendingTools
        }?.commit as? Snapshot.PendingTools
        pendingByFinalGroup[groupIndex] = if (inSuffix != null) {
            inSuffix.items.isEmpty()
        } else {
            val effective = getEffectivePendingCommitAt(groupIndex, frontier.revertClock)
                ?.commit as? Snapshot.PendingTools
            effective?.items.isNullOrEmpty()
        }
    }
    return reduceAcpWindow(
        window = window,
        throughIndex = frontier.mainTrackIndex,
        settingsBeforeWindow = settingsBeforeWindow,
        pendingEmptyAtGroup = { groupIndex -> pendingByFinalGroup[groupIndex] == true },
    )
}

/** Single-window ACP watermark and active-work closure reducer; never reads before the checkpoint. */
internal fun reduceAcpWindow(
    window: ModelWindow,
    throughIndex: Long,
    settingsBeforeWindow: KodexAgentSettings? = null,
    pendingEmptyAtGroup: (Long) -> Boolean = { true },
): AcpWindowReduction {
    val checkpoint = window.checkpoint
    val expanded = (checkpoint?.commit as? CompactionPoint)?.expandWindow()
    val suffix = window.suffix
    val throughPos = if (throughIndex > 0L) HistoryPosition(throughIndex, Int.MAX_VALUE) else null
    val latestOutput = suffix.lastOrNull { it.commit.commitType in AcpOutputCommitTypes }?.position

    // Same-stream last Invalid or Acp by position; 0 is a legal start sentinel.
    val lastContRow = suffix.lastOrNull { it.commit is Continuation.Invalid || it.commit is Continuation.Acp }
    val resolvedCont = resolveLastContinuationWatermark(lastContRow, checkpoint, suffix, latestOutput)
    val watermark = clampPosition(
        value = maxPosition(maxPosition(checkpoint?.position, latestOutput), resolvedCont.position),
        min = checkpoint?.position,
        max = throughPos,
    )
    val directInbound = suffix.filter {
        it.commit.isAcpInboundType() && comparePositions(it.position, watermark) > 0
    }

    val rawActive = expanded?.active.orEmpty()
    if (expanded?.ambiguous == true) {
        return AcpWindowReduction(
            window = window,
            checkpoint = checkpoint,
            expanded = expanded,
            through = throughPos,
            watermark = watermark,
            watermarkUncertain = resolvedCont.uncertain,
            activeWorkClosed = false,
            activeWorkDispatchPending = false,
            activeWorkUncertain = true,
            activeWorkOwed = emptyList(),
            directInbound = directInbound,
        )
    }

    val owedActive = if (rawActive.isEmpty()) emptyList() else {
        val groups = expanded?.windowState?.groups.orEmpty()
        if (groups.isEmpty()) rawActive else {
            val covered = BooleanArray(rawActive.size)
            for (group in groups) {
                if (group.status == CompactionDelivery.Covered) {
                    for (index in group.first until minOf(group.end, rawActive.size)) {
                        covered[index] = true
                    }
                }
            }
            rawActive.filterIndexed { index, _ -> !covered[index] }
        }
    }

    if (checkpoint == null || owedActive.isEmpty()) {
        return AcpWindowReduction(
            window = window,
            checkpoint = checkpoint,
            expanded = expanded,
            through = throughPos,
            watermark = watermark,
            watermarkUncertain = resolvedCont.uncertain,
            activeWorkClosed = true,
            activeWorkDispatchPending = false,
            activeWorkUncertain = false,
            activeWorkOwed = emptyList(),
            directInbound = directInbound,
        )
    }

    val closure = evaluateActiveWorkClosure(
        checkpoint = checkpoint,
        suffix = suffix,
        settingsBeforeWindow = settingsBeforeWindow,
        pendingEmptyAtGroup = pendingEmptyAtGroup,
    )
    return AcpWindowReduction(
        window = window,
        checkpoint = checkpoint,
        expanded = expanded,
        through = throughPos,
        watermark = watermark,
        watermarkUncertain = resolvedCont.uncertain,
        activeWorkClosed = closure.closed,
        activeWorkDispatchPending = closure.dispatchPending,
        activeWorkUncertain = closure.uncertain,
        activeWorkOwed = if (closure.closed) emptyList() else owedActive,
        directInbound = directInbound,
    )
}

private fun resolveLastContinuationWatermark(
    row: IndexedAgentCommit?,
    checkpoint: IndexedAgentCommit?,
    suffix: List<IndexedAgentCommit>,
    latestOutput: HistoryPosition?,
): AcpResolvedWatermark {
    if (row == null) return AcpResolvedWatermark(null, uncertain = false)
    val groupIndex = when (val commit = row.commit) {
        is Continuation.Invalid -> commit.historyUpperBound
        is Continuation.Acp -> commit.lastDispatchedCommitIndex
        else -> null
    }
    if (groupIndex == null || groupIndex == 0L) return AcpResolvedWatermark(null, uncertain = false)
    if (checkpoint != null && groupIndex < checkpoint.commitIndex) {
        return AcpResolvedWatermark(null, uncertain = false)
    }
    val groupInbound = suffix.filter { it.commitIndex == groupIndex && it.commit.isAcpInboundType() }
    if (checkpoint != null && groupIndex == checkpoint.commitIndex) {
        if (groupInbound.isEmpty()) return AcpResolvedWatermark(checkpoint.position, uncertain = false)
        if (latestOutput != null && latestOutput >= groupInbound.last().position) {
            return AcpResolvedWatermark(latestOutput, uncertain = false)
        }
        val hasAmbiguousPriorInbound = groupInbound.any { it.position < row.position }
        return AcpResolvedWatermark(checkpoint.position, uncertain = hasAmbiguousPriorInbound)
    }
    if (groupInbound.isEmpty()) return AcpResolvedWatermark(HistoryPosition(groupIndex, Int.MAX_VALUE), uncertain = false)
    if (latestOutput != null && latestOutput >= groupInbound.last().position) {
        return AcpResolvedWatermark(latestOutput, uncertain = false)
    }
    if (row.commitIndex > groupIndex) {
        return AcpResolvedWatermark(HistoryPosition(groupIndex, Int.MAX_VALUE), uncertain = false)
    }
    return if (groupInbound.all { it.position > row.position }) {
        AcpResolvedWatermark(row.position, uncertain = false)
    } else {
        AcpResolvedWatermark(groupBefore(groupIndex), uncertain = true)
    }
}

private data class ActiveWorkClosure(
    val closed: Boolean,
    val dispatchPending: Boolean,
    val uncertain: Boolean,
)

private data class OpenAcpDispatch(
    val cursorRow: IndexedAgentCommit,
    val cursor: Continuation.Acp,
    val runner: AgentRunnerSettings.Acp,
    val cwd: AgentCwd,
    val promptScope: String,
)

private fun AgentRunnerSettings.Acp.matchesDispatchConfig(other: AgentRunnerSettings.Acp): Boolean =
    providerConfig.value == other.providerConfig.value && frozenDefaultModel == other.frozenDefaultModel

private fun evaluateActiveWorkClosure(
    checkpoint: IndexedAgentCommit,
    suffix: List<IndexedAgentCommit>,
    settingsBeforeWindow: KodexAgentSettings?,
    pendingEmptyAtGroup: (Long) -> Boolean,
): ActiveWorkClosure {
    val checkpointHasSameGroupInbound = suffix.any {
        it.commitIndex == checkpoint.commitIndex && it.commit.isAcpInboundType()
    }
    var currentSettings: KodexAgentSettings? = settingsBeforeWindow
    var recoveryBoundary = checkpoint.commitIndex
    var open: OpenAcpDispatch? = null
    var uncertainInvalidAfterCheckpoint = false
    val groups = LinkedHashMap<Long, MutableList<IndexedAgentCommit>>()
    for (row in suffix) groups.getOrPut(row.commitIndex) { mutableListOf() }.add(row)

    for ((groupIndex, rows) in groups) {
        var closedThisGroup = false
        for (row in rows) {
            when (val commit = row.commit) {
                is KodexAgentSettings -> {
                    currentSettings = commit
                    val currentOpen = open
                    if (currentOpen != null) {
                        val nextRunner = commit.runner as? AgentRunnerSettings.Acp
                        if (nextRunner == null || commit.cwd != currentOpen.cwd || !nextRunner.matchesDispatchConfig(currentOpen.runner)) {
                            open = null
                        }
                    }
                }
                is Continuation.Acp -> {
                    val activeRunner = currentSettings?.runner as? AgentRunnerSettings.Acp
                    val activeCwd = currentSettings?.cwd
                    val lastDispatched = commit.lastDispatchedCommitIndex
                    val coversCheckpoint =
                        row.position > checkpoint.position &&
                            commit.waitingForAskIds?.isEmpty() == true &&
                            lastDispatched != null &&
                            lastDispatched >= checkpoint.commitIndex &&
                            (!checkpointHasSameGroupInbound || row.commitIndex > checkpoint.commitIndex) &&
                            activeRunner != null &&
                            activeCwd != null &&
                            commit.clientConfigId == activeRunner.providerConfig.value.clientConfigId &&
                            commit.cwd == activeCwd
                    if (coversCheckpoint) {
                        open = OpenAcpDispatch(
                            cursorRow = row,
                            cursor = commit,
                            runner = activeRunner,
                            cwd = activeCwd,
                            promptScope = acpPromptRecoveryScope(recoveryBoundary),
                        )
                        uncertainInvalidAfterCheckpoint = false
                    } else if (open != null) {
                        open = null
                    }
                }
                is Continuation.Invalid -> {
                    val upper = commit.historyUpperBound
                    if (open != null) {
                        open = null
                    }
                    if (row.position > checkpoint.position &&
                        upper != null &&
                        upper >= checkpoint.commitIndex &&
                        commit.reason != CompactionSummaryInvalidationReason
                    ) {
                        uncertainInvalidAfterCheckpoint = true
                    } else if (row.position > checkpoint.position &&
                        upper != null &&
                        upper < checkpoint.commitIndex
                    ) {
                        uncertainInvalidAfterCheckpoint = false
                    }
                }
                is Continuation.Responses,
                is Continuation.Gemini,
                is Completed.Failure,
                is IndexEvent.Steer.TurnAborted,
                -> open = null
                is Resume -> {
                    open = null
                }
                is StableRetry -> {
                    val currentOpen = open
                    if (currentOpen != null) {
                        val isSameScopeProgressReset = commit.attempt <= 0 && commit.recoveryScope == currentOpen.promptScope
                        if (!isSameScopeProgressReset) open = null
                    }
                }
                is AssistantMessage.Final -> {
                    val currentOpen = open
                    if (currentOpen != null && commit.alertKind == null && row.position > currentOpen.cursorRow.position) {
                        val tailValid = rows.all { part ->
                            part.position <= row.position || isSafeFinalGroupTrailer(part.commit, currentOpen)
                        }
                        if (tailValid && pendingEmptyAtGroup(groupIndex)) {
                            return ActiveWorkClosure(closed = true, dispatchPending = false, uncertain = false)
                        }
                        closedThisGroup = true
                    }
                    open = null
                }
                else -> Unit
            }
            if (isAcpPromptRecoveryBoundaryCommit(row.commit)) {
                recoveryBoundary = row.commitIndex
            }
        }
        if (closedThisGroup) open = null
    }
    return ActiveWorkClosure(
        closed = false,
        dispatchPending = open != null,
        uncertain = open == null && uncertainInvalidAfterCheckpoint,
    )
}

private fun isSafeFinalGroupTrailer(commit: AgentCommit, open: OpenAcpDispatch): Boolean = when (commit) {
    is Snapshot.PendingTools -> commit.items.isEmpty()
    is KodexAgentSettings -> {
        val nextRunner = commit.runner as? AgentRunnerSettings.Acp
        nextRunner != null && commit.cwd == open.cwd && nextRunner.matchesDispatchConfig(open.runner)
    }
    is Continuation.Acp ->
        commit.clientConfigId == open.cursor.clientConfigId &&
            commit.cwd == open.cursor.cwd &&
            commit.externalSessionId == open.cursor.externalSessionId &&
            commit.waitingForAskIds?.isEmpty() == true
    is Continuation.Invalid,
    is Continuation.Responses,
    is Continuation.Gemini,
    is Resume,
    is Completed.Failure,
    is IndexEvent.Steer.TurnAborted,
    -> false
    is StableRetry -> commit.attempt <= 0 && commit.recoveryScope == open.promptScope
    else -> true
}

/** Single-window lower bound; `null` is the start sentinel and `Handoff.through` never participates. */
internal suspend fun KodexAgentStorage.acpHistoryUpperBound(frontier: MainTrackFrontier): HistoryPosition? =
    readAcpWindow(frontier).watermark
