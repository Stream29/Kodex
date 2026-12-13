package io.github.stream29.kodex.agentstorage.contract.ext

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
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

private val ContinuationAndCheckpointInvalidatingTypes: Set<AgentCommitType> =
    AgentCommitType.ContinuationInvalidatingTypes + AgentCommitType.CompactionCheckpointTypes

/**
 * Reconstructs the model-visible message window at [index].
 *
 * When a compaction checkpoint exists at or before [index], projection starts directly
 * at that self-contained `StableContextCompaction` commit (which already carries its
 * bounded `retainedItems` and encrypted compaction summary) and appends commits after
 * the checkpoint through [index], without scanning commits before the checkpoint.
 */
public actual suspend fun KodexAgentStorage.activeMessageWindowAt(
    index: Int,
    expectedRevertClock: RevertClock?,
): List<AgentCommit> {
    require(index >= 0) { "Index $index must be non-negative." }
    val revertClock = expectedRevertClock ?: currentHead().revertClock
    val point = getLastCommitsIn(0..index, AgentCommitType.CompactionCheckpointTypes, 1, revertClock).lastOrNull()
    return getCommitsIn((point?.index ?: 0)..index, AgentCommitType.CleanEventTypes, revertClock)
        .mapNotNull { if (point == null || it.index > point.index || it.ordinal >= point.ordinal) it.commit else null }
}

private suspend fun KodexAgentStorage.latestActiveContinuationWithIndexOrThrow(
    revertClock: Long,
    throughIndex: Int,
): IndexedContinuation<ContinuationCursor>? {
    if (throughIndex < 0) return null
    val expected = RevertClock(revertClock)
    val contextStart = getLastCommitsIn(0..throughIndex, AgentCommitType.CompactionCheckpointTypes, 1, expected)
        .lastOrNull()
        ?.index ?: 0
    val latest = getLastCommitsIn(contextStart..throughIndex, AgentCommitType.ContinuationTypes, 1, expected)
        .lastOrNull() ?: return null
    val continuation = latest.commit as? StableContinuation ?: return null
    if (continuation.revertClock != revertClock) return null
    if (latest.index < throughIndex && countCommitsIn(
            (latest.index + 1)..throughIndex,
            AgentCommitType.ContinuationInvalidatingTypes,
            expected,
        ) > 0
    ) return null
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
                    (prior.index >= m - 1 || countCommitsIn(
                        (prior.index + 1)..(m - 1),
                        ContinuationAndCheckpointInvalidatingTypes,
                        expectedClock,
                    ) == 0)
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
