package io.github.stream29.kodex.provider.llm.acp

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionDelivery
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionDetachInvalidationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionSummaryInvalidationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Completed
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ExpandedCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Resume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResumeReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableRetry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScriptRunExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Work
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.expandWindow
import io.github.stream29.kodex.agentstorage.contract.DispatchFactKind
import io.github.stream29.kodex.agentstorage.contract.DispatchReadFence
import io.github.stream29.kodex.agentstorage.contract.DispatchReadPaging
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.ext.IndexedContinuation
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuationWithIndex
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.agentstorage.contract.forEachDispatchFactPageBackward
import io.github.stream29.kodex.agentstorage.contract.forEachDispatchFactPageForward

/** All non-checkpoint commit types required to reduce an ACP window strictly within [c, h]. */
internal val AcpWindowTypes: Set<CommitType> =
    CommitType.entries.toSet() - CommitType.CompactionPoint

internal fun acpPromptRecoveryScope(boundaryCommitIndex: Long): String = "acp-prompt:$boundaryCommitIndex"

/**
 * Single-commit predicate for ACP three-tier prompt recovery boundaries.
 *
 * `CompactionPoint`, `IndexEvent.Steer.TurnAborted`, `Resume(Recovery)`, `Resume(Handoff)`, and
 * ambiguous `Resume(null)` never refresh the boundary. Callers with commit-group or `source_event_id`
 * context should use [isAcpPromptRecoveryBoundaryRow] / [resolveAcpPromptRecoveryBoundary].
 */
internal fun isAcpPromptRecoveryBoundaryCommit(commit: AgentCommit): Boolean = when (commit) {
    is IndexEvent.Steer.TurnAborted -> false
    is IndexEvent.Steer,
    is StableScriptRunExitedEvent,
    is Work.Event,
    -> true
    is Resume -> commit.reason == ResumeReason.UserRequest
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
    val closureWatermark: HistoryPosition? = null,
    val suffixPendingVerification: List<IndexedAgentCommit> = emptyList(),
    val isBareHandoffPointer: Boolean = false,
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
    provenUnwrittenRollbacks: List<AcpProvenUnwrittenRollback> = emptyList(),
    initialRecoveryBoundary: Long? = null,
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
    val pendingByFinalGroup = resolvePendingEmptyByGroup(window, frontier.revertClock)
    val branch = agentId?.let { AcpBranchIdentity(it, frontier.revertClock) }
    return reduceAcpWindow(
        window = window,
        throughIndex = frontier.mainTrackIndex,
        settingsBeforeWindow = settingsBeforeWindow,
        pendingEmptyAtGroup = { groupIndex -> pendingByFinalGroup[groupIndex] == true },
        provenUnwrittenRollbacks = provenUnwrittenRollbacks,
        branch = branch,
        initialRecoveryBoundary = initialRecoveryBoundary,
    )
}

/**
 * Resolves the cold/hot send-time inbound plan using the narrow `Continuation` index over
 * `[minOriginCommitIndex .. h]` when tracked candidates exist; never re-fetches old compaction windows.
 */
internal suspend fun resolveAcpSendPlan(
    reduction: AcpWindowReduction,
    frontier: MainTrackFrontier,
    branch: AcpBranchIdentity,
    continuationIndexReader: AcpContinuationIndexReader,
    provenUnwrittenRollbacks: List<AcpProvenUnwrittenRollback> = emptyList(),
): AcpSendInboundPlan {
    require(branch.revertClock == frontier.revertClock) {
        "Branch revertClock ${branch.revertClock} does not match frontier ${frontier.revertClock}."
    }
    val candidates = collectAcpInboundCandidates(reduction, branch)
    val minOriginCommit = candidates.minOriginCommitIndex
    val entries = if (minOriginCommit == null || frontier.mainTrackIndex < minOriginCommit) {
        emptyList()
    } else {
        continuationIndexReader.readContinuationIndex(
            through = TimelineHead(frontier.revertClock, frontier.mainTrackIndex),
            fromCommitIndex = minOriginCommit,
        )
    }
    return mergeAcpInboundByOriginalPosition(
        candidates = candidates,
        continuationEntries = entries,
        provenUnwrittenRollbacks = provenUnwrittenRollbacks,
    )
}

/**
 * Storage-backed streaming consumer wiring [AcpInboundOriginalPositionMerger] directly onto
 * [KodexAgentStorage.forEachDispatchFactPageForward] with [DispatchFactKind.AcpContinuationOnly].
 *
 * Scans `Continuation` narrow projections from the earliest relevant inbound original position
 * through `frontier.mainTrackIndex` in bounded pages with `O(1)` scan state, enforcing [fence]
 * when provided and never reloading older compaction windows.
 */
internal suspend fun KodexAgentStorage.resolveAcpSendPlan(
    reduction: AcpWindowReduction,
    frontier: MainTrackFrontier,
    branch: AcpBranchIdentity = AcpBranchIdentity(
        agentId = checkNotNull(agentId) { "ACP original-position send resolution requires a bound agentId." },
        revertClock = frontier.revertClock,
    ),
    provenUnwrittenRollbacks: List<AcpProvenUnwrittenRollback> = emptyList(),
    fence: DispatchReadFence? = null,
    requireExactHead: Boolean = false,
    pageSize: Int = DispatchReadPaging.DefaultPageSize,
): AcpSendInboundPlan {
    require(branch.revertClock == frontier.revertClock) {
        "Branch revertClock ${branch.revertClock} does not match frontier ${frontier.revertClock}."
    }
    val candidates = collectAcpInboundCandidates(reduction, branch)
    val merger = AcpInboundOriginalPositionMerger(candidates, provenUnwrittenRollbacks)
    val minOriginCommit = candidates.minOriginCommitIndex
    if (minOriginCommit != null && frontier.mainTrackIndex >= minOriginCommit) {
        forEachDispatchFactPageForward(
            through = TimelineHead(frontier.revertClock, frontier.mainTrackIndex),
            kinds = DispatchFactKind.AcpContinuationOnly,
            afterExclusive = groupBefore(minOriginCommit),
            pageSize = pageSize,
            fence = fence,
            requireExactHead = requireExactHead,
        ) { page ->
            for (row in page.items) {
                AcpContinuationIndexEntry.fromDispatchFactRowOrNull(row)?.let(merger::consume)
            }
            !merger.allTrackedClassified
        }
    }
    return merger.finish()
}

/**
 * Resolves the latest qualifying ACP three-tier prompt recovery boundary commit index without
 * resetting on `CompactionPoint`, `TurnAborted`, or attached `Resume`.
 *
 * Uses the current `[c, h]` window first; only when the window has a checkpoint and no qualifying
 * boundary in `(c, h]` does it query [boundaryReader] via the narrow type index (never reloading
 * older compaction windows).
 */
internal suspend fun resolveAcpPromptRecoveryBoundary(
    frontier: MainTrackFrontier,
    window: ModelWindow,
    boundaryReader: AcpRecoveryBoundaryIndexReader? = null,
    resumeSourceEventIds: Map<HistoryPosition, String> = emptyMap(),
    requireRoleSourceEventId: Boolean = false,
): Long {
    resolveAcpPromptRecoveryBoundaryInWindow(window, resumeSourceEventIds, requireRoleSourceEventId)?.let { return it }
    if (window.checkpoint == null) return 0L
    val entry = boundaryReader?.readLatestRecoveryBoundary(
        TimelineHead(frontier.revertClock, frontier.mainTrackIndex),
    ) ?: return 0L
    return if (isAcpPromptRecoveryBoundaryEntry(entry, requireRoleSourceEventId)) entry.position.commitIndex else 0L
}

/**
 * Storage-backed narrow-index resolver for the ACP three-tier prompt recovery boundary (`A:3336-68`).
 *
 * Scans [AcpRecoveryBoundaryFactKinds] (`BusinessBoundary` + `Resume`) backward from
 * `frontier.mainTrackIndex` via [KodexAgentStorage.forEachDispatchFactPageBackward], stopping at
 * the first qualifying boundary row without resetting on `CompactionPoint`, `TurnAborted`, or
 * attached `Resume` and without reloading old compaction windows.
 */
internal suspend fun KodexAgentStorage.resolveAcpPromptRecoveryBoundary(
    frontier: MainTrackFrontier,
    fence: DispatchReadFence? = null,
    requireExactHead: Boolean = false,
    requireRoleSourceEventId: Boolean = false,
    pageSize: Int = DispatchReadPaging.DefaultPageSize,
): Long {
    if (frontier.mainTrackIndex <= 0L) return 0L
    var foundBoundary: Long? = null
    forEachDispatchFactPageBackward(
        through = TimelineHead(frontier.revertClock, frontier.mainTrackIndex),
        kinds = AcpRecoveryBoundaryFactKinds,
        afterExclusive = null,
        pageSize = pageSize,
        fence = fence,
        requireExactHead = requireExactHead,
    ) { page ->
        for (i in page.items.lastIndex downTo 0) {
            val row = page.items[i]
            if (row.isAcpPromptRecoveryBoundaryFact(requireRoleSourceEventId)) {
                foundBoundary = row.commitIndex
                return@forEachDispatchFactPageBackward false
            }
        }
        true
    }
    return foundBoundary ?: 0L
}

/** Single-window ACP watermark and active-work closure reducer; never reads before the checkpoint. */
internal fun reduceAcpWindow(
    window: ModelWindow,
    throughIndex: Long,
    settingsBeforeWindow: KodexAgentSettings? = null,
    pendingEmptyAtGroup: (Long) -> Boolean = { true },
    provenUnwrittenRollbacks: List<AcpProvenUnwrittenRollback> = emptyList(),
    branch: AcpBranchIdentity? = null,
    initialRecoveryBoundary: Long? = null,
): AcpWindowReduction {
    val checkpoint = window.checkpoint
    val expanded = (checkpoint?.commit as? CompactionPoint)?.expandWindow()
    val suffix = window.suffix
    val throughPos = if (throughIndex > 0L) HistoryPosition(throughIndex, Int.MAX_VALUE) else null
    val isBareHandoffPointer = expanded?.artifact is CompactionPoint.Handoff &&
        expanded.active.isEmpty() &&
        !expanded.ambiguous

    // Genuine non-alert outputs only (alert Final and UnknownWork never advance delivery/output bounds).
    val latestOutput = suffix.lastOrNull { it.commit.isGenuineAcpOutputCommit() }?.position

    val (responsesSuccessGroups, geminiGroups) = extractResponsesSuccessCommitIndices(suffix)
    val closureThroughGroup = computeSuffixOriginalClosureThrough(
        checkpointRow = checkpoint,
        suffix = suffix,
        responsesSuccessCommitIndices = responsesSuccessGroups,
        geminiGroups = geminiGroups,
        pendingEmptyAtGroup = pendingEmptyAtGroup,
    )
    val rawClosureWatermark = if (closureThroughGroup > 0L) {
        HistoryPosition(closureThroughGroup, Int.MAX_VALUE)
    } else null
    val closureWatermark = clampPosition(rawClosureWatermark, min = null, max = throughPos)

    // Monotonic real-C / legacy-cursor watermark resolution: ignores compaction copies, never
    // releases an earlier real C on a lower-watermark rollback without explicit caller proof,
    // and rejects fake future watermarks.
    val resolvedCont = resolveSuffixContinuationWatermark(
        checkpoint = checkpoint,
        suffix = suffix,
        throughIndex = throughIndex,
        latestOutput = latestOutput,
        provenUnwrittenRollbacks = provenUnwrittenRollbacks,
        branch = branch,
    )

    val watermark = clampPosition(
        value = maxPosition(
            maxPosition(checkpoint?.position, maxPosition(latestOutput, closureWatermark)),
            resolvedCont.position,
        ),
        min = checkpoint?.position,
        max = throughPos,
    )

    val directInbound = suffix.filter {
        it.commit.isAcpInboundType() && comparePositions(it.position, watermark) > 0
    }
    val suffixPendingVerification = suffix.filter { row ->
        row.commit.isAcpInboundType() &&
            comparePositions(row.position, closureWatermark) > 0 &&
            comparePositions(row.position, resolvedCont.position) <= 0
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
            closureWatermark = closureWatermark,
            suffixPendingVerification = suffixPendingVerification,
            isBareHandoffPointer = false,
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
            closureWatermark = closureWatermark,
            suffixPendingVerification = suffixPendingVerification,
            isBareHandoffPointer = isBareHandoffPointer,
        )
    }

    val closure = evaluateActiveWorkClosure(
        checkpoint = checkpoint,
        suffix = suffix,
        settingsBeforeWindow = settingsBeforeWindow,
        pendingEmptyAtGroup = pendingEmptyAtGroup,
        responsesSuccessGroups = responsesSuccessGroups,
        geminiGroups = geminiGroups,
        provenUnwrittenRollbacks = provenUnwrittenRollbacks,
        branch = branch,
        initialRecoveryBoundary = initialRecoveryBoundary,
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
        closureWatermark = closureWatermark,
        suffixPendingVerification = suffixPendingVerification,
        isBareHandoffPointer = isBareHandoffPointer,
    )
}

private fun resolveSuffixContinuationWatermark(
    checkpoint: IndexedAgentCommit?,
    suffix: List<IndexedAgentCommit>,
    throughIndex: Long,
    latestOutput: HistoryPosition?,
    provenUnwrittenRollbacks: List<AcpProvenUnwrittenRollback>,
    branch: AcpBranchIdentity?,
): AcpResolvedWatermark {
    var bestPosition: HistoryPosition? = null
    var uncertain = false
    for (row in suffix) {
        val commit = row.commit as? Continuation ?: continue
        val isCompactionGroup = checkpoint != null && row.commitIndex == checkpoint.commitIndex
        val kind = classifyAcpContinuation(commit, isCompactionGroup)
        if (kind.isCompactionCopy || kind == AcpContinuationKind.ForeignContinuation) continue
        if (kind == AcpContinuationKind.Invalidated) {
            // `Continuation.Invalid` never proves delivery and never erases an earlier real `C`.
            continue
        }
        val acp = commit as Continuation.Acp
        if (kind == AcpContinuationKind.DispatchCursor &&
            branch != null &&
            provenUnwrittenRollbacks.any { it.matches(branch, row.position, acp) }
        ) {
            continue
        }
        val resolved = resolveSingleAcpContinuationWatermark(
            row = row,
            kind = kind,
            groupIndex = acp.lastDispatchedCommitIndex,
            checkpoint = checkpoint,
            suffix = suffix,
            throughIndex = throughIndex,
            latestOutput = latestOutput,
        )
        if (resolved.uncertain) uncertain = true
        bestPosition = maxPosition(bestPosition, resolved.position)
    }
    return AcpResolvedWatermark(bestPosition, uncertain)
}

private fun resolveSingleAcpContinuationWatermark(
    row: IndexedAgentCommit,
    kind: AcpContinuationKind,
    groupIndex: Long?,
    checkpoint: IndexedAgentCommit?,
    suffix: List<IndexedAgentCommit>,
    throughIndex: Long,
    latestOutput: HistoryPosition?,
): AcpResolvedWatermark {
    if (groupIndex == null) {
        return if (kind == AcpContinuationKind.DispatchCursor) {
            AcpResolvedWatermark(strictPositionBefore(row.position), uncertain = true)
        } else {
            AcpResolvedWatermark(null, uncertain = false)
        }
    }
    if (groupIndex == 0L) return AcpResolvedWatermark(null, uncertain = false)
    if (groupIndex > throughIndex || groupIndex > row.commitIndex) {
        // Fake/future watermark never advances past `row.position`.
        return AcpResolvedWatermark(strictPositionBefore(row.position), uncertain = true)
    }
    if (kind == AcpContinuationKind.HandoverCursor && groupIndex >= row.commitIndex) {
        // A real handover `H` cannot claim to cover its own commit group.
        return AcpResolvedWatermark(groupBefore(row.commitIndex), uncertain = true)
    }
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
    responsesSuccessGroups: Set<Long>,
    geminiGroups: Set<Long>,
    provenUnwrittenRollbacks: List<AcpProvenUnwrittenRollback>,
    branch: AcpBranchIdentity?,
    initialRecoveryBoundary: Long?,
): ActiveWorkClosure {
    val checkpointHasSameGroupInbound = suffix.any {
        it.commitIndex == checkpoint.commitIndex && it.commit.isAcpInboundType()
    }
    var currentSettings: KodexAgentSettings? = settingsBeforeWindow
    var recoveryBoundary = initialRecoveryBoundary ?: checkpoint.commitIndex
    var open: OpenAcpDispatch? = null
    var everDispatchedCheckpoint = false
    var uncertainInvalidAfterCheckpoint = false
    val groups = LinkedHashMap<Long, MutableList<IndexedAgentCommit>>()
    for (row in suffix) groups.getOrPut(row.commitIndex) { mutableListOf() }.add(row)

    for ((groupIndex, rows) in groups) {
        val isCompactionGroup = groupIndex == checkpoint.commitIndex
        val fullGroup = if (isCompactionGroup) {
            (listOf(checkpoint) + rows).sortedBy { it.partIndex }
        } else {
            rows
        }
        val groupInvalid = groupHasFailureAbortOrAlert(rows)
        val inlinePending = rows.lastOrNull { it.commit is Snapshot.PendingTools }?.commit as? Snapshot.PendingTools
        val groupPendingEmpty = if (inlinePending != null) inlinePending.items.isEmpty() else pendingEmptyAtGroup(groupIndex)

        // Ordinary Responses `Success` in a later group closes checkpoint work on the shared source.
        if (!isCompactionGroup && !groupInvalid && groupIndex in responsesSuccessGroups) {
            return ActiveWorkClosure(closed = true, dispatchPending = false, uncertain = false)
        }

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
                    val kind = classifyAcpContinuation(commit, isCompactionGroup)
                    when (kind) {
                        AcpContinuationKind.CompactionCopyDispatch,
                        AcpContinuationKind.CompactionCopyHandover,
                        AcpContinuationKind.CompactionCopyLegacy,
                        -> Unit
                        AcpContinuationKind.HandoverCursor -> {
                            val currentOpen = open
                            val lastDispatched = commit.lastDispatchedCommitIndex
                            val closesOpen = currentOpen != null &&
                                !groupInvalid &&
                                lastDispatched != null &&
                                lastDispatched in checkpoint.commitIndex until groupIndex &&
                                commit.clientConfigId == currentOpen.cursor.clientConfigId &&
                                commit.cwd == currentOpen.cursor.cwd &&
                                commit.externalSessionId == currentOpen.cursor.externalSessionId
                            if (closesOpen) {
                                return ActiveWorkClosure(closed = true, dispatchPending = false, uncertain = false)
                            }
                            open = null
                        }
                        AcpContinuationKind.DispatchCursor -> {
                            val exemptedRollback = branch != null &&
                                provenUnwrittenRollbacks.any { it.matches(branch, row.position, commit) }
                            if (exemptedRollback) {
                                if (open?.cursorRow?.position == row.position) open = null
                                continue
                            }
                            val activeRunner = currentSettings?.runner as? AgentRunnerSettings.Acp
                            val activeCwd = currentSettings?.cwd
                            val lastDispatched = commit.lastDispatchedCommitIndex
                            val coversCheckpoint =
                                row.position > checkpoint.position &&
                                    lastDispatched != null &&
                                    lastDispatched in checkpoint.commitIndex..row.commitIndex &&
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
                                everDispatchedCheckpoint = true
                                uncertainInvalidAfterCheckpoint = false
                            } else if (open != null) {
                                // A lower-watermark cursor without explicit rollback proof never
                                // erases the fact that an earlier real C already covered checkpoint.
                                open = null
                            }
                        }
                        AcpContinuationKind.LegacyCursor -> {
                            val lastDispatched = commit.lastDispatchedCommitIndex
                            if (row.position > checkpoint.position &&
                                lastDispatched != null &&
                                lastDispatched >= checkpoint.commitIndex
                            ) {
                                everDispatchedCheckpoint = true
                            }
                            open = null
                        }
                        AcpContinuationKind.Invalidated,
                        AcpContinuationKind.ForeignContinuation,
                        -> Unit
                    }
                }
                is Continuation.Invalid -> {
                    val upper = commit.historyUpperBound
                    if (open != null) {
                        open = null
                    }
                    val isCompactionDetachOrSummary =
                        commit.reason == CompactionSummaryInvalidationReason ||
                            (isCompactionGroup && commit.reason == CompactionDetachInvalidationReason)
                    if (row.position > checkpoint.position &&
                        upper != null &&
                        upper >= checkpoint.commitIndex &&
                        !isCompactionDetachOrSummary
                    ) {
                        uncertainInvalidAfterCheckpoint = true
                    } else if (!everDispatchedCheckpoint &&
                        row.position > checkpoint.position &&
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
                is LlmRequestMeta.Response -> {
                    val currentOpen = open
                    if (currentOpen != null &&
                        !isCompactionGroup &&
                        !groupInvalid &&
                        groupIndex !in geminiGroups &&
                        commit.timingScope == LlmRequestMeta.ResponseTimingScope.PromptTurn &&
                        row.position > currentOpen.cursorRow.position &&
                        groupPendingEmpty
                    ) {
                        val tailValid = rows.all { part ->
                            part.position <= row.position || isSafeFinalGroupTrailer(part.commit, currentOpen)
                        }
                        if (tailValid) {
                            return ActiveWorkClosure(closed = true, dispatchPending = false, uncertain = false)
                        }
                        closedThisGroup = true
                    }
                }
                is Completed.Success -> {
                    val currentOpen = open
                    if (currentOpen != null &&
                        !isCompactionGroup &&
                        !groupInvalid &&
                        groupIndex !in geminiGroups &&
                        row.position > currentOpen.cursorRow.position &&
                        groupPendingEmpty
                    ) {
                        val tailValid = rows.all { part ->
                            part.position <= row.position || isSafeFinalGroupTrailer(part.commit, currentOpen)
                        }
                        if (tailValid) {
                            return ActiveWorkClosure(closed = true, dispatchPending = false, uncertain = false)
                        }
                        closedThisGroup = true
                    }
                }
                is AssistantMessage.Final -> {
                    val currentOpen = open
                    if (currentOpen != null &&
                        !isCompactionGroup &&
                        !groupInvalid &&
                        groupIndex !in geminiGroups &&
                        commit.alertKind == null &&
                        row.position > currentOpen.cursorRow.position
                    ) {
                        val tailValid = rows.all { part ->
                            part.position <= row.position || isSafeFinalGroupTrailer(part.commit, currentOpen)
                        }
                        if (tailValid && groupPendingEmpty) {
                            return ActiveWorkClosure(closed = true, dispatchPending = false, uncertain = false)
                        }
                        closedThisGroup = true
                    }
                    open = null
                }
                else -> Unit
            }
            if (isAcpPromptRecoveryBoundaryRow(fullGroup, row)) {
                recoveryBoundary = row.commitIndex
            }
        }
        if (closedThisGroup) open = null
    }
    return ActiveWorkClosure(
        closed = false,
        dispatchPending = open != null,
        uncertain = open == null && (everDispatchedCheckpoint || uncertainInvalidAfterCheckpoint),
    )
}

private fun isSafeFinalGroupTrailer(commit: AgentCommit, open: OpenAcpDispatch): Boolean =
    isSafeGenuineFinalTrailer(
        commit = commit,
        expectedAcpCursor = open.cursor,
        expectedAcpSettingsMatches = { settings ->
            val nextRunner = settings.runner as? AgentRunnerSettings.Acp
            nextRunner != null && settings.cwd == open.cwd && nextRunner.matchesDispatchConfig(open.runner)
        },
        expectedProgressResetScope = open.promptScope,
    )

/** Single-window lower bound; `null` is the start sentinel and `Handoff.through` never participates. */
internal suspend fun KodexAgentStorage.acpHistoryUpperBound(frontier: MainTrackFrontier): HistoryPosition? =
    readAcpWindow(frontier).watermark
