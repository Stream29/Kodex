package io.github.stream29.kodex.agentstorage.contract.ext

import io.github.stream29.kodex.agentstorage.contract.invalidatedAfter
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionCheckpoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSwitchHandoff
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.clippedToolOrNull
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.position
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn

private const val ColdStartScanPageSize: Int = 64

private val ManagementInvalidationReasons: Set<String> = setOf(
    "compaction_summary",
    "switch_llm",
    "external_session_missing",
)

public actual suspend fun KodexAgentStorage.activeMessageWindowAt(
    index: Int,
    expectedRevertClock: RevertClock?,
): List<AgentCommit> {
    require(index >= 0) { "Index $index must be non-negative." }
    val revertClock = expectedRevertClock ?: currentHead().revertClock
    return clippedRowsAt(index, revertClock, switchHandoffAt(index, revertClock)).map { it.commit }
}

private suspend fun KodexAgentStorage.clippedRowsAt(
    index: Int, epoch: RevertClock, marker: StableSwitchHandoff?,
): List<IndexedAgentCommit> {
    val rows = unclippedWindowAt(index, epoch)
    val clips = marker?.clipped?.toSet().orEmpty()
    if (clips.isEmpty()) return rows
    return rows.map { if (it.position in clips) it.copy(commit = checkNotNull(it.clippedToolOrNull())) else it }
}

public actual suspend fun KodexAgentStorage.modelWindowAt(
    index: Int,
    expectedRevertClock: RevertClock,
): List<IndexedAgentCommit> {
    val marker = switchHandoffAt(index, expectedRevertClock)
    val rows = clippedRowsAt(index, expectedRevertClock, marker)
    return if (marker == null) rows else rows.withHandoffProgress(marker)
}

public actual fun List<IndexedAgentCommit>.withHandoffProgress(handoff: StableSwitchHandoff): List<IndexedAgentCommit> {
    if (handoff.progress.isEmpty()) return this
    val boundary = checkNotNull(handoff.through)
    val marker = IndexedAgentCommit(boundary.index, handoff, ordinal = boundary.ordinal)
    val supersedes = handoff.progress.any { it.hasTodo }
    return buildList {
        var delivered = false
        for (row in this@withHandoffProgress) {
            val checkpoint = row.commit as? CompactionCheckpoint
            if (checkpoint != null && supersedes) {
                val retained = checkpoint.retainedItems.mapNotNull {
                    when {
                        !it.hasTodo -> it
                        it is StableMessageCommit -> it.copy(todo = null)
                        else -> null
                    }
                }
                add(row.copy(commit = when (checkpoint) {
                    is StableSummaryCompaction -> checkpoint.copy(retainedItems = retained)
                    is StableContextCompaction -> checkpoint.copy(retainedItems = retained)
                }))
            } else {
                if (!delivered && row.position > boundary) {
                    add(marker)
                    delivered = true
                }
                add(row)
            }
        }
        if (!delivered) add(marker)
    }
}

public actual suspend fun KodexAgentStorage.switchHandoffAt(
    index: Int,
    expectedRevertClock: RevertClock,
): StableSwitchHandoff? {
    val row = getLastCommitsIn(
        0..index, AgentCommitType.CompactionCheckpointTypes + AgentCommitType.SwitchHandoff, 1, expectedRevertClock,
    ).lastOrNull() ?: return null
    val marker = row.commit as? StableSwitchHandoff ?: return null
    return if (marker.through == null) marker.copy(through = row.position) else marker
}

public actual suspend fun KodexAgentStorage.unclippedWindowAt(
    index: Int,
    expectedRevertClock: RevertClock,
): List<IndexedAgentCommit> {
    val point = getLastCommitsIn(0..index, AgentCommitType.CompactionCheckpointTypes, 1, expectedRevertClock).lastOrNull()
    val checkpoint = point?.commit as? CompactionCheckpoint
    val boundary = checkpoint?.handoff
    val through = boundary?.through ?: point?.position
    val rows = getCommitsIn((through?.index ?: 0)..index, AgentCommitType.CleanEventTypes, expectedRevertClock)
    if (point == null || through == null) return rows
    val first = if (checkpoint is StableSummaryCompaction && boundary?.readHistory == true) {
        val upper = boundary.through ?: getLastCommitsIn(
            point.index..point.index, setOf(AgentCommitType.SwitchHandoff), 1, expectedRevertClock,
        ).single().position
        point.copy(commit = checkpoint.copy(summary = historyReadInstruction(upper, expectedRevertClock)))
    } else point
    return buildList {
        add(first)
        for (row in rows) {
            if (row.position <= through || row.position == point.position) continue
            val replaced = row.commit as? CompactionCheckpoint
            if (replaced != null) {
                check(replaced.handoff?.through == through) { "Switch recovery crossed an independent window." }
                continue
            }
            add(row)
        }
    }
}

public actual fun KodexAgentStorage.historyReadInstruction(
    through: HistoryPosition,
    expectedRevertClock: RevertClock,
): String = """
    Recover the current task, requirements and last results from Kodex history before continuing.
    For message_commit, the latest payload_json.todo overrides prior plans; [] clears them.
    Previous tool results are facts; never rerun a tool just to reconstruct its output.
    Use spawn_terminal to run:
    kodex agent sql --query "SELECT c.commit_index,c.ordinal,c.type,left(c.payload_json,240) AS preview
    FROM agent_commits c JOIN agents a USING(agent_id)
    WHERE c.agent_id=${checkNotNull(agentId).value} AND a.revert_clock=${expectedRevertClock.value}
      AND (c.commit_index,c.ordinal)<(${through.index},${through.ordinal})
      AND (c.commit_index,c.ordinal)>(-1,-1)
      AND c.type NOT IN ('settings_snapshot','unstable_snapshot','continuation','continuation_invalid',
                         'switch_boundary','switch_handoff','reasoning','ask_user_snapshot')
    ORDER BY c.commit_index,c.ordinal LIMIT 30;"
    Page from the last returned pair instead of (-1,-1); check truncated. For exact bodies use
    substr(c.payload_json,1,8192) at a single pair, advancing the offset with the same agent and
    generation filters. If history is missing, check revert_clock; report changed or inaccessible
    history instead of guessing. Preserve newer messages following this instruction.
""".trimIndent()

private suspend fun KodexAgentStorage.latestActiveContinuationWithIndexOrThrow(
    revertClock: Long,
    throughIndex: Int,
): IndexedContinuation<ContinuationCursor>? {
    if (throughIndex < 0) return null
    val expected = RevertClock(revertClock)
    val latest = getLastCommitsIn(0..throughIndex, AgentCommitType.ContinuationTypes, 1, expected)
        .lastOrNull() ?: return null
    val continuation = latest.commit as? StableContinuation ?: return null
    if (continuation.revertClock != revertClock) return null
    if (invalidatedAfter(latest, throughIndex, expected)) return null
    return IndexedContinuation(
        index = latest.index,
        cursor = continuation.cursor,
        revertClock = continuation.revertClock,
    )
}

public actual suspend fun KodexAgentStorage.latestActiveContinuationWithIndex(
    revertClock: Long,
    throughIndex: Int,
): IndexedContinuation<ContinuationCursor>? {
    if (throughIndex < 0) return null
    return try {
        latestActiveContinuationWithIndexOrThrow(revertClock, throughIndex)
    } catch (_: RevertClockMismatchException) {
        null
    }
}

public actual suspend fun KodexAgentStorage.activeAcpContinuationWithIndex(
    settings: KodexAgentSettings,
    frontier: MainTrackFrontier,
): IndexedContinuation<ContinuationCursor.Acp>? {
    val runner = settings.runner as? AgentRunnerSettings.Acp ?: return null
    val active = latestActiveContinuationWithIndex(frontier.revertClock.value, frontier.mainTrackIndex) ?: return null
    val cursor = active.cursor as? ContinuationCursor.Acp ?: return null
    if (cursor.clientConfigId != runner.providerConfig.clientConfigId || cursor.cwd != settings.cwd) return null
    return IndexedContinuation(
        index = active.index,
        cursor = cursor,
        revertClock = active.revertClock,
    )
}

public actual suspend fun KodexAgentStorage.latestActiveContinuation(
    revertClock: Long,
    throughIndex: Int,
): StableContinuation? = latestActiveContinuationWithIndex(revertClock, throughIndex)?.continuation

public actual suspend fun KodexAgentStorage.computeAcpColdStartPlan(
    frontier: MainTrackFrontier,
    beforeInputsIndex: Int?,
): AcpColdStartPlan {
    val h = frontier.mainTrackIndex
    require(h >= -1) { "Invalid frontier mainTrackIndex: $h" }
    require(beforeInputsIndex == null || beforeInputsIndex in -1..h) {
        "Invalid beforeInputsIndex $beforeInputsIndex for frontier mainTrackIndex $h."
    }
    val expectedClock = frontier.revertClock
    if (h < 0) {
        val head = currentHead()
        if (head.revertClock != expectedClock) throw RevertClockMismatchException(expectedClock, head.revertClock)
        return AcpColdStartPlan(directRange = IntRange.EMPTY, historyUpperBound = -1)
    }

    val eMax = getLastCommitsIn(
        0..h,
        AgentCommitType.ExecutionEvidenceTypes,
        limit = 1,
        expectedRevertClock = expectedClock,
    ).lastOrNull()?.index ?: -1

    val foldedContinuationKeys = HashSet<Pair<Int, Int>>()

    suspend fun resolveLegacyBound(
        stopBound: Int,
        allowEqualBefore: Boolean,
    ): Int {
        val conservative = maxOf(eMax, stopBound)
        val b = beforeInputsIndex ?: return conservative
        val withinStop = if (allowEqualBefore) b <= stopBound else b < stopBound
        if (!withinStop || eMax > b) return conservative
        if (b < h) {
            val retainedAfterB = getCommitsIn(
                (b + 1)..h,
                setOf(AgentCommitType.Continuation),
                expectedClock,
            ).any { (it.index to it.ordinal) !in foldedContinuationKeys }
            if (retainedAfterB) return conservative
        }
        return maxOf(eMax, b)
    }

    // Step 1: If the active continuation projection already hits a same-epoch legacy null watermark
    // (including one sharing its commit index with a Final answer at E_max), route straight to
    // Step 3's legacy null watermark rule instead of missing it below E_max.
    val active = latestActiveContinuationWithIndexOrThrow(expectedClock.value, h)
    val activeAcp = active?.cursor as? ContinuationCursor.Acp
    if (active != null && activeAcp != null && activeAcp.lastDispatchedCommitIndex == null) {
        val bCold = resolveLegacyBound(stopBound = h, allowEqualBefore = true)
        return finalizeColdStartPlan(bCold, h, expectedClock, emptyList())
    }

    val warnings = mutableListOf<String>()
    val reader = ReverseContinuationReader(this, afterIndex = eMax, maxEnd = h, expectedClock = expectedClock)
    var lastConsumedInvalidationIndex: Int? = null
    var bCold: Int? = null

    while (bCold == null) {
        // Step 2: Fold valid consecutive (Created, prompt_not_attempted) rollback pairs.
        val first = reader.peek(0)
        if (first != null && (first.commit as? StableContinuationInvalid)?.reason == "prompt_not_attempted") {
            val candidates = mutableListOf<Pair<IndexedAgentCommit, IndexedAgentCommit>>()
            var offset = 0
            while (true) {
                val inv = reader.peek(offset) ?: break
                val invCommit = inv.commit as? StableContinuationInvalid ?: break
                if (invCommit.reason != "prompt_not_attempted") break
                val prev = reader.peek(offset + 1) ?: break
                val prevCont = prev.commit as? StableContinuation ?: break
                val prevAcp = prevCont.cursor as? ContinuationCursor.Acp ?: break
                val prevWatermark = prevAcp.lastDispatchedCommitIndex ?: break
                val ordered = prev.index < inv.index || (prev.index == inv.index && prev.ordinal < inv.ordinal)
                if (prevCont.revertClock != expectedClock.value || !ordered || prevWatermark !in -1..prev.index) {
                    break
                }
                candidates.add(prev to inv)
                offset += 2
            }
            if (candidates.isEmpty()) {
                warnings += "Unpaired prompt_not_attempted invalidation at index ${first.index}."
                bCold = maxOf(eMax, first.index)
                break
            }
            val earliestKeys = findEarliestSameEpochAcpSessionKeys(
                targetSessionIds = candidates.mapTo(HashSet()) {
                    ((it.first.commit as StableContinuation).cursor as ContinuationCursor.Acp).externalSessionId
                },
                maxIndex = candidates.maxOf { it.first.index },
                expectedClock = expectedClock,
            )
            var foldingStopped = false
            for ((prev, inv) in candidates) {
                val sid = ((prev.commit as StableContinuation).cursor as ContinuationCursor.Acp).externalSessionId
                val prevKey = prev.index to prev.ordinal
                if (earliestKeys[sid] == prevKey) {
                    foldedContinuationKeys.add(prevKey)
                    reader.consume(2)
                } else {
                    warnings += "Unpaired prompt_not_attempted at index ${inv.index}: session '$sid' already existed earlier."
                    bCold = maxOf(eMax, inv.index)
                    foldingStopped = true
                    break
                }
            }
            if (foldingStopped) break
            continue
        }

        // Step 3: Decide on remaining latest C_top (or exhausted scan).
        val top = reader.peek(0)
        if (top == null) {
            val m = lastConsumedInvalidationIndex
            if (m != null && eMax >= 0) {
                val prior = getLastCommitsIn(
                    0..eMax,
                    AgentCommitType.ContinuationTypes,
                    limit = 1,
                    expectedRevertClock = expectedClock,
                ).lastOrNull()
                val priorCont = prior?.commit as? StableContinuation
                val priorAcp = priorCont?.cursor as? ContinuationCursor.Acp
                val legacyLookbackMatched = prior != null &&
                    priorCont != null &&
                    priorCont.revertClock == expectedClock.value &&
                    priorAcp != null &&
                    priorAcp.lastDispatchedCommitIndex == null &&
                    !invalidatedAfter(prior, m - 1, expectedClock)
                if (legacyLookbackMatched) {
                    bCold = resolveLegacyBound(stopBound = m, allowEqualBefore = false)
                    break
                }
            }
            bCold = eMax
            break
        }

        when (val commit = top.commit) {
            is StableContinuation -> {
                val acp = commit.cursor as? ContinuationCursor.Acp
                if (commit.revertClock != expectedClock.value || acp == null) {
                    bCold = maxOf(eMax, top.index)
                } else {
                    val w = acp.lastDispatchedCommitIndex
                    bCold = when {
                        w == null -> resolveLegacyBound(
                            stopBound = lastConsumedInvalidationIndex ?: h,
                            allowEqualBefore = lastConsumedInvalidationIndex == null,
                        )
                        w in -1..top.index -> maxOf(eMax, w)
                        else -> {
                            warnings += "Out-of-range ACP continuation watermark $w at index ${top.index}."
                            maxOf(eMax, top.index)
                        }
                    }
                }
            }

            is StableContinuationInvalid -> {
                val reason = commit.reason
                when {
                    reason != null && reason in ManagementInvalidationReasons -> {
                        lastConsumedInvalidationIndex = top.index
                        reader.consume(1)
                    }
                    reason == "legacy_watermark_unknown" -> {
                        bCold = resolveLegacyBound(stopBound = top.index, allowEqualBefore = false)
                    }
                    reason == "cancel_unfenced" -> {
                        bCold = maxOf(eMax, top.index)
                    }
                    else -> {
                        warnings += "Unexpected continuation invalidation reason '${reason ?: "<null>"}' at index ${top.index}."
                        bCold = maxOf(eMax, top.index)
                    }
                }
            }

            else -> {
                warnings += "Unexpected commit type ${commit.commitType.wireName} in continuation scan at index ${top.index}."
                bCold = maxOf(eMax, top.index)
            }
        }
    }

    return finalizeColdStartPlan(checkNotNull(bCold), h, expectedClock, warnings)
}

private suspend fun KodexAgentStorage.findEarliestSameEpochAcpSessionKeys(
    targetSessionIds: Set<String>,
    maxIndex: Int,
    expectedClock: RevertClock,
): Map<String, Pair<Int, Int>> {
    if (targetSessionIds.isEmpty() || maxIndex < 0) return emptyMap()
    val earliest = HashMap<String, Pair<Int, Int>>(targetSessionIds.size)
    var cursorEnd = maxIndex
    while (cursorEnd >= 0) {
        val page = getLastCommitsIn(
            0..cursorEnd,
            setOf(AgentCommitType.Continuation),
            limit = ColdStartScanPageSize,
            expectedRevertClock = expectedClock,
        )
        if (page.isEmpty()) break
        for (item in page) {
            val cont = item.commit as? StableContinuation ?: continue
            if (cont.revertClock != expectedClock.value) continue
            val acp = cont.cursor as? ContinuationCursor.Acp ?: continue
            if (acp.externalSessionId !in targetSessionIds) continue
            val key = item.index to item.ordinal
            val existing = earliest[acp.externalSessionId]
            if (existing == null || key.first < existing.first || (key.first == existing.first && key.second < existing.second)) {
                earliest[acp.externalSessionId] = key
            }
        }
        val oldestIndex = page.first().index
        if (oldestIndex <= 0) break
        cursorEnd = oldestIndex - 1
    }
    return earliest
}

private suspend fun KodexAgentStorage.finalizeColdStartPlan(
    bCold: Int,
    h: Int,
    expectedClock: RevertClock,
    warnings: List<String>,
): AcpColdStartPlan {
    if (bCold >= h) {
        return AcpColdStartPlan(
            directRange = IntRange.EMPTY,
            historyUpperBound = h,
            warnings = warnings,
        )
    }
    val start = bCold + 1
    val firstInbound = getFirstCommitsIn(
        start..h,
        AgentCommitType.InboundSteerTypes,
        limit = 1,
        expectedRevertClock = expectedClock,
    ).firstOrNull()
    return if (firstInbound == null) {
        AcpColdStartPlan(
            directRange = IntRange.EMPTY,
            historyUpperBound = h,
            warnings = warnings,
        )
    } else {
        AcpColdStartPlan(
            directRange = firstInbound.index..h,
            historyUpperBound = firstInbound.index - 1,
            warnings = warnings,
        )
    }
}

private class ReverseContinuationReader(
    private val storage: KodexAgentStorage,
    afterIndex: Int,
    maxEnd: Int,
    private val expectedClock: RevertClock,
) {
    private val buffer = ArrayDeque<IndexedAgentCommit>()
    private var nextEnd = maxEnd
    private var hasMore = afterIndex < maxEnd && maxEnd >= 0
    private val minStart = if (afterIndex < maxEnd) afterIndex + 1 else 0

    suspend fun peek(offset: Int): IndexedAgentCommit? {
        while (buffer.size <= offset && hasMore) {
            val page = storage.getLastCommitsIn(
                minStart..nextEnd,
                AgentCommitType.ContinuationTypes,
                limit = ColdStartScanPageSize,
                expectedRevertClock = expectedClock,
            )
            if (page.isEmpty()) {
                hasMore = false
                break
            }
            for (i in page.lastIndex downTo 0) {
                buffer.addLast(page[i])
            }
            val oldestIndex = page.first().index
            if (oldestIndex <= minStart) {
                hasMore = false
            } else {
                nextEnd = oldestIndex - 1
            }
        }
        return buffer.getOrNull(offset)
    }

    fun consume(count: Int) {
        repeat(count) { buffer.removeFirst() }
    }
}
