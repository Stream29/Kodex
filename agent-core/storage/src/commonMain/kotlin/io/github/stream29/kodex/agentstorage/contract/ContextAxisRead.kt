package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.expandWindow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Reads the structure-only A68 `context_axis` directory at fixed [AgentHistoryQuery.ContextAxis.atHead]
 * within the caller's single read snapshot without calling `modelWindowAt`.
 *
 * - Always reads the latest stored `Snapshot.LlmSettings` at or before `atHead` via
 *   [readContextSavedPrefix].
 * - When `query.baseHead` is supplied, probes the latest compaction commit index via
 *   [KodexAgentStorage.readLastCommitIndexAt] without decoding checkpoint payloads:
 *   - if a newer checkpoint exists strictly after `baseHead.headIndex`, falls back to `Full` in the
 *     same response;
 *   - if `baseHead.headIndex == atHead.headIndex`, returns an empty `Append` with zero direct-part
 *     scans;
 *   - otherwise scans only `(baseHead, atHead]` in batches of at most 64 raw parts (excluding the
 *     entire `baseHead` commit group).
 * - On `Full`, expands the actual latest checkpoint at most once in canonical order
 *   `Retained -> Artifact -> Active -> Direct` (including same-group trailing direct parts after
 *   the checkpoint). Ambiguous checkpoints emit `cut.ambiguous = true` and `Direct` suffix items
 *   only.
 * - Uses [ContextPublicLeafPart] from `ContextPublicProjection.kt` as the single source of truth
 *   for allowlist projection, sanitization, and token estimation; `CompactionPoint.Handoff` uses
 *   the trusted `storage.agentId` and `atHead.revertClock.value` and fails explicitly if
 *   `storage.agentId` is absent.
 * - Stops immediately upon encountering the 8,193rd displayable history item and returns
 *   [ContextAxisBody.TooManyItems] (`limit = 8_192`) without returning a partial directory.
 *
 * Callers (`HistoryRead.kt`) must have validated `currentHead.requireHistoryBoundary(query.atHead)`
 * in the same read snapshot before invoking this function.
 */
internal suspend fun KodexAgentStorage.readContextAxis(
    query: AgentHistoryQuery.ContextAxis,
): AgentHistoryResult.ContextAxis {
    currentCoroutineContext().ensureActive()
    val atHead = query.atHead
    val savedPrefix = readContextSavedPrefix(atHead)

    val baseHead = query.baseHead
    val body: ContextAxisBody = if (baseHead != null) {
        val lastCompactionIndex = readLastCommitIndexAt(atHead, setOf(CommitType.CompactionPoint))
        check(lastCompactionIndex == null || lastCompactionIndex in 1L..atHead.headIndex) {
            "Latest compaction commit index $lastCompactionIndex is outside 1..${atHead.headIndex}."
        }
        if (lastCompactionIndex != null && lastCompactionIndex > baseHead.headIndex) {
            foldFullContextAxisBody(
                atHead = atHead,
                expectedCompactionIndex = lastCompactionIndex,
            )
        } else {
            foldAppendContextAxisBody(
                atHead = atHead,
                baseHead = baseHead,
                lastCompactionIndex = lastCompactionIndex,
            )
        }
    } else {
        foldFullContextAxisBody(
            atHead = atHead,
            expectedCompactionIndex = null,
        )
    }

    return AgentHistoryResult.ContextAxis(
        head = atHead,
        meterId = ContextInspectionContract.MeterId,
        savedPrefix = savedPrefix,
        body = body,
    )
}

internal fun CompactionPoint.toContextCompactionCutKind(): ContextCompactionCutKind = when (this) {
    is CompactionPoint.Native -> ContextCompactionCutKind.Native
    is CompactionPoint.Summary -> ContextCompactionCutKind.Summary
    is CompactionPoint.Pruned -> ContextCompactionCutKind.Pruned
    is CompactionPoint.Repaired -> ContextCompactionCutKind.Repaired
    is CompactionPoint.Handoff -> ContextCompactionCutKind.Handoff
}

private suspend fun KodexAgentStorage.foldAppendContextAxisBody(
    atHead: TimelineHead,
    baseHead: TimelineHead,
    lastCompactionIndex: Long?,
): ContextAxisBody {
    if (baseHead.headIndex == atHead.headIndex) {
        return ContextAxisBody.Append(
            baseHead = baseHead,
            lastCompactionIndex = lastCompactionIndex,
            items = emptyList(),
        )
    }

    val collector = BoundedAxisItemCollector(ContextInspectionContract.MaxHistoryItems)
    forEachContextAppendDirectBatch(
        atHead = atHead,
        baseHead = baseHead,
    ) { batch ->
        for (row in batch) {
            currentCoroutineContext().ensureActive()
            val parts = row.commit.projectContextPublicParts()
            if (!collector.appendLeafParts(row.position, ContextAxisSection.Direct, slot = 0, parts)) {
                return@forEachContextAppendDirectBatch false
            }
        }
        true
    }

    if (collector.overflowed) {
        return ContextAxisBody.TooManyItems(ContextInspectionContract.MaxHistoryItems)
    }
    return ContextAxisBody.Append(
        baseHead = baseHead,
        lastCompactionIndex = lastCompactionIndex,
        items = collector.items,
    )
}

private suspend fun KodexAgentStorage.foldFullContextAxisBody(
    atHead: TimelineHead,
    expectedCompactionIndex: Long?,
): ContextAxisBody {
    val latestCompaction = readLatestCompactionPointAt(atHead)
    if (expectedCompactionIndex != null) {
        check(latestCompaction != null && latestCompaction.commitIndex == expectedCompactionIndex) {
            "Latest compaction point ${latestCompaction?.position} disagrees with detected commit index $expectedCompactionIndex."
        }
    }

    val collector = BoundedAxisItemCollector(ContextInspectionContract.MaxHistoryItems)
    val cut: ContextCompactionCut? = if (latestCompaction == null) {
        null
    } else {
        val cutPosition = latestCompaction.position
        val expanded = latestCompaction.payload.expandWindow()
        val cutMetadata = ContextCompactionCut(
            position = cutPosition,
            kind = latestCompaction.payload.toContextCompactionCutKind(),
            ambiguous = expanded.ambiguous,
        )
        if (!expanded.ambiguous) {
            for ((slot, retained) in expanded.history.withIndex()) {
                currentCoroutineContext().ensureActive()
                val parts = retained.projectContextRetainedParts()
                if (!collector.appendLeafParts(cutPosition, ContextAxisSection.Retained, slot, parts)) {
                    return ContextAxisBody.TooManyItems(ContextInspectionContract.MaxHistoryItems)
                }
            }

            currentCoroutineContext().ensureActive()
            val artifactParts = expanded.artifact?.projectContextArtifactParts(
                agentId = agentId,
                revertClock = atHead.revertClock.value,
            ).orEmpty()
            if (!collector.appendLeafParts(cutPosition, ContextAxisSection.Artifact, slot = 0, artifactParts)) {
                return ContextAxisBody.TooManyItems(ContextInspectionContract.MaxHistoryItems)
            }

            for ((slot, commit) in expanded.active.withIndex()) {
                currentCoroutineContext().ensureActive()
                if (commit.commitType !in ContextInspectionDirectPartTypes) continue
                val parts = commit.projectContextPublicParts()
                if (!collector.appendLeafParts(cutPosition, ContextAxisSection.Active, slot, parts)) {
                    return ContextAxisBody.TooManyItems(ContextInspectionContract.MaxHistoryItems)
                }
            }
        }
        cutMetadata
    }

    forEachContextDirectSuffixBatch(
        atHead = atHead,
        afterCheckpoint = latestCompaction?.position,
    ) { batch ->
        for (row in batch) {
            currentCoroutineContext().ensureActive()
            val parts = row.commit.projectContextPublicParts()
            if (!collector.appendLeafParts(row.position, ContextAxisSection.Direct, slot = 0, parts)) {
                return@forEachContextDirectSuffixBatch false
            }
        }
        true
    }

    if (collector.overflowed) {
        return ContextAxisBody.TooManyItems(ContextInspectionContract.MaxHistoryItems)
    }
    return ContextAxisBody.Full(
        cut = cut,
        items = collector.items,
    )
}

private class BoundedAxisItemCollector(
    private val limit: Int,
) {
    val items: MutableList<ContextAxisItem> = ArrayList()
    var overflowed: Boolean = false
        private set

    fun appendLeafParts(
        position: HistoryPosition,
        section: ContextAxisSection,
        slot: Int,
        parts: List<ContextPublicLeafPart>,
    ): Boolean {
        for ((part, leaf) in parts.withIndex()) {
            if (items.size >= limit) {
                overflowed = true
                return false
            }
            items.add(leaf.toAxisItem(position, section, slot, part))
        }
        return true
    }
}
