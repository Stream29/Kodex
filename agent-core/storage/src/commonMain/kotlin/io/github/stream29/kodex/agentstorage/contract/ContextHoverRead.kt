package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.expandWindow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Resolves one on-demand A68 `context_hover` target at fixed [AgentHistoryQuery.ContextHover.atHead]
 * within the caller's single read snapshot without calling `modelWindowAt`.
 *
 * - [ContextHoverTarget.Setting]: delegates directly to [readContextSettingHover], which verifies
 *   the actual latest `Snapshot.LlmSettings` position at `atHead`, runner, field presence, and
 *   block bounds through [ContextPublicSettingFieldFact].
 * - [ContextHoverTarget.History]: probes the latest compaction commit index via
 *   [KodexAgentStorage.readLastCommitIndexAt] first:
 *   - strictly post-checkpoint `Direct` keys (`commitIndex > lastCompactionIndex`, or no checkpoint
 *     at all) point-read the single target row via [readContextPartAt] without decoding any
 *     checkpoint payload;
 *   - same-group `Direct` keys (`commitIndex == lastCompactionIndex`) verify `key.position >
 *     latestCompaction.position` before point-reading the target row;
 *   - pre-checkpoint `Direct` keys are rejected immediately without reading payloads;
 *   - checkpoint-held keys (`Retained`, `Artifact`, `Active`) require exact match to the actual
 *     latest checkpoint position and a non-ambiguous `expandWindow()` structure, then resolve the
 *     exact pre-filter `slot` and `part` through [ContextPublicLeafPart.toHoverFound] without
 *     allowing guessed keys to read filtered items.
 *
 * Callers (`HistoryRead.kt`) must have validated `currentHead.requireHistoryBoundary(query.atHead)`
 * in the same read snapshot before invoking this function.
 */
internal suspend fun KodexAgentStorage.readContextHover(
    query: AgentHistoryQuery.ContextHover,
): AgentHistoryResult.ContextHover {
    currentCoroutineContext().ensureActive()
    val atHead = query.atHead
    return when (val target = query.target) {
        is ContextHoverTarget.Setting -> readContextSettingHover(
            atHead = atHead,
            target = target,
            block = query.block,
        )
        is ContextHoverTarget.History -> AgentHistoryResult.ContextHover(
            head = atHead,
            found = readHistoryHover(
                atHead = atHead,
                key = target.key,
                block = query.block,
            ),
        )
    }
}

private suspend fun KodexAgentStorage.readHistoryHover(
    atHead: TimelineHead,
    key: ContextHistoryKey,
    block: Int?,
): ContextHoverFound.History {
    val lastCompactionIndex = readLastCommitIndexAt(atHead, setOf(CommitType.CompactionPoint))
    check(lastCompactionIndex == null || lastCompactionIndex in 1L..atHead.headIndex) {
        "Latest compaction commit index $lastCompactionIndex is outside 1..${atHead.headIndex}."
    }

    if (key.section == ContextAxisSection.Direct) {
        return readDirectHistoryHover(
            atHead = atHead,
            key = key,
            block = block,
            lastCompactionIndex = lastCompactionIndex,
        )
    }

    return readCheckpointHistoryHover(
        atHead = atHead,
        key = key,
        block = block,
        lastCompactionIndex = lastCompactionIndex,
    )
}

private suspend fun KodexAgentStorage.readDirectHistoryHover(
    atHead: TimelineHead,
    key: ContextHistoryKey,
    block: Int?,
    lastCompactionIndex: Long?,
): ContextHoverFound.History {
    if (lastCompactionIndex != null) {
        require(key.commitIndex >= lastCompactionIndex) {
            "Direct hover key $key precedes latest compaction commit $lastCompactionIndex at $atHead."
        }
        if (key.commitIndex == lastCompactionIndex) {
            val latestCompaction = readLatestCompactionPointAt(atHead)
                ?: error("Missing CompactionPoint at commit $lastCompactionIndex within $atHead.")
            check(latestCompaction.commitIndex == lastCompactionIndex) {
                "Latest compaction position ${latestCompaction.position} disagrees with index $lastCompactionIndex."
            }
            require(key.position > latestCompaction.position) {
                "Direct hover key $key does not strictly follow latest compaction position ${latestCompaction.position}."
            }
        }
    }

    val row = readContextPartAt(atHead, key.position)
        ?: throw IllegalArgumentException("No eligible direct history part exists at ${key.position} within $atHead.")
    val leaf = row.commit.projectContextPublicPartOrNull(key.part)
        ?: throw IllegalArgumentException("No visible direct history item exists for key $key at $atHead.")
    return leaf.toHoverFound(key, block)
}

private suspend fun KodexAgentStorage.readCheckpointHistoryHover(
    atHead: TimelineHead,
    key: ContextHistoryKey,
    block: Int?,
    lastCompactionIndex: Long?,
): ContextHoverFound.History {
    require(lastCompactionIndex != null && key.commitIndex == lastCompactionIndex) {
        "Checkpoint hover key $key does not match latest compaction commit $lastCompactionIndex at $atHead."
    }
    val latestCompaction = readLatestCompactionPointAt(atHead)
        ?: error("Missing CompactionPoint at commit $lastCompactionIndex within $atHead.")
    check(latestCompaction.commitIndex == lastCompactionIndex) {
        "Latest compaction position ${latestCompaction.position} disagrees with index $lastCompactionIndex."
    }
    require(key.position == latestCompaction.position) {
        "Checkpoint hover key $key does not match latest compaction position ${latestCompaction.position}."
    }

    val expanded = latestCompaction.payload.expandWindow()
    require(!expanded.ambiguous) {
        "Ambiguous compaction cut at ${latestCompaction.position} does not permit ${key.section} hover."
    }

    return when (key.section) {
        ContextAxisSection.Retained -> {
            require(key.slot in expanded.history.indices) {
                "Retained hover slot ${key.slot} out of bounds for checkpoint ${latestCompaction.position} " +
                    "(size=${expanded.history.size})."
            }
            val leaf = expanded.history[key.slot].projectContextRetainedPartOrNull(key.part)
                ?: throw IllegalArgumentException("No visible retained history item exists for key $key at $atHead.")
            leaf.toHoverFound(key, block)
        }

        ContextAxisSection.Artifact -> {
            require(key.part == 0) {
                "Artifact hover key $key must have part == 0."
            }
            val artifact = expanded.artifact
                ?: throw IllegalArgumentException(
                    "No compaction artifact exists at ${latestCompaction.position} for key $key.",
                )
            val leaf = artifact.projectContextArtifactPartOrNull(
                agentId = agentId,
                revertClock = atHead.revertClock.value,
                part = 0,
            ) ?: throw IllegalArgumentException(
                "No visible compaction artifact exists at ${latestCompaction.position} for key $key.",
            )
            leaf.toHoverFound(key, block)
        }

        ContextAxisSection.Active -> {
            require(key.slot in expanded.active.indices) {
                "Active hover slot ${key.slot} out of bounds for checkpoint ${latestCompaction.position} " +
                    "(size=${expanded.active.size})."
            }
            val commit = expanded.active[key.slot]
            require(commit.commitType in ContextInspectionDirectPartTypes) {
                "Active hover slot ${key.slot} at ${latestCompaction.position} is not an eligible conversation " +
                    "commit (${commit.commitType.wireName})."
            }
            val leaf = commit.projectContextPublicPartOrNull(key.part)
                ?: throw IllegalArgumentException("No visible active history item exists for key $key at $atHead.")
            leaf.toHoverFound(key, block)
        }

        ContextAxisSection.Direct -> error("Direct hover keys must be routed to readDirectHistoryHover.")
    }
}
