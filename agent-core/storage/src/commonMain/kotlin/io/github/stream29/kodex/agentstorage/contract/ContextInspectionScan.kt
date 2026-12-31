package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Hard per-batch ceiling on raw commit parts read during Context Inspection projection. */
internal const val ContextInspectionRawBatchLimit: Int = 64

/** Candidate raw commit types for direct suffix, append, and direct point reads (never checkpoints). */
internal val ContextInspectionDirectPartTypes: Set<CommitType> =
    (CommitType.IndexCommitTypes + CommitType.WorkCommitTypes) - CommitType.CompactionPoint

/** Strongly typed raw commit part carrying its exact storage row and decoded payload. */
internal data class ContextTypedRawPart<out T : AgentCommit>(
    val row: IndexedAgentCommit,
    val payload: T,
) {
    val position: HistoryPosition
        get() = row.position

    val commitIndex: Long
        get() = row.commitIndex

    val partIndex: Int
        get() = row.partIndex
}

/**
 * Reads the actual latest [CompactionPoint] part at or before [atHead] with its decoded payload.
 *
 * Callers that only need the latest checkpoint commit index (equal-head append, crossing detection,
 * or strict post-checkpoint direct hover) should call
 * [KodexAgentStorage.readLastCommitIndexAt] directly to avoid decoding checkpoint payloads.
 */
internal suspend fun KodexAgentStorage.readLatestCompactionPointAt(
    atHead: TimelineHead,
): ContextTypedRawPart<CompactionPoint>? {
    currentCoroutineContext().ensureActive()
    val row = readCommitParts(
        through = atHead,
        types = setOf(CommitType.CompactionPoint),
        afterExclusive = null,
        throughPartIndex = Int.MAX_VALUE,
        limit = 1,
        direction = CommitGroupPageDirection.Last,
    ).singleOrNull() ?: return null
    check(row.commitIndex <= atHead.headIndex) {
        "Latest compaction point ${row.position} exceeds target head ${atHead.headIndex}."
    }
    val point = row.commit as? CompactionPoint
        ?: error("Expected CompactionPoint at ${row.position}, got ${row.commit.commitType.wireName}.")
    return ContextTypedRawPart(row = row, payload = point)
}

/**
 * Reads the latest stored [KodexAgentSettings] snapshot at or before [atHead] together with its
 * exact [HistoryPosition] for saved-prefix projection and Setting hover verification.
 */
internal suspend fun KodexAgentStorage.readLatestSettingsAt(
    atHead: TimelineHead,
): ContextTypedRawPart<KodexAgentSettings>? {
    currentCoroutineContext().ensureActive()
    val row = readCommitParts(
        through = atHead,
        types = setOf(CommitType.SnapshotLlmSettings),
        afterExclusive = null,
        throughPartIndex = Int.MAX_VALUE,
        limit = 1,
        direction = CommitGroupPageDirection.Last,
    ).singleOrNull() ?: return null
    check(row.commitIndex <= atHead.headIndex) {
        "Latest settings snapshot ${row.position} exceeds target head ${atHead.headIndex}."
    }
    val settings = row.commit as? KodexAgentSettings
        ?: error("Expected KodexAgentSettings at ${row.position}, got ${row.commit.commitType.wireName}.")
    return ContextTypedRawPart(row = row, payload = settings)
}

/**
 * Scans matching raw commit parts forward in `(afterExclusive, (atHead.headIndex, Int.MAX_VALUE)]`
 * in batches of at most [ContextInspectionRawBatchLimit] (64) parts.
 *
 * Advances exclusively by the actual last returned [HistoryPosition] so trailing parts in the same
 * commit group are never lost or duplicated, checks coroutine cancellation on every batch, and stops
 * immediately when [onBatch] returns `false` or a short batch exhausts the interval.
 *
 * Callers must validate [atHead] against the snapshot head via [TimelineHead.requireHistoryBoundary]
 * inside the same read snapshot before scanning.
 */
internal suspend fun KodexAgentStorage.forEachContextRawPartBatch(
    atHead: TimelineHead,
    types: Set<CommitType>,
    afterExclusive: HistoryPosition? = null,
    batchSize: Int = ContextInspectionRawBatchLimit,
    onBatch: suspend (List<IndexedAgentCommit>) -> Boolean,
) {
    require(batchSize in 1..ContextInspectionRawBatchLimit) {
        "Context inspection raw batch size $batchSize must be in 1..$ContextInspectionRawBatchLimit."
    }
    currentCoroutineContext().ensureActive()
    if (types.isEmpty() || atHead.headIndex == 0L) return
    val upperExclusiveGuard = HistoryPosition(atHead.headIndex, Int.MAX_VALUE)
    if (afterExclusive != null && afterExclusive >= upperExclusiveGuard) return

    var cursor = afterExclusive
    while (true) {
        currentCoroutineContext().ensureActive()
        val batch = readCommitParts(
            through = atHead,
            types = types,
            afterExclusive = cursor,
            throughPartIndex = Int.MAX_VALUE,
            limit = batchSize,
            direction = CommitGroupPageDirection.First,
        )
        if (batch.isEmpty()) return

        var previous = cursor
        for (row in batch) {
            check(previous == null || row.position > previous) {
                "Forward context scan did not advance strictly past $previous (got ${row.position})."
            }
            check(row.commitIndex <= atHead.headIndex) {
                "Forward context scan row ${row.position} exceeds target head ${atHead.headIndex}."
            }
            check(row.commit.commitType in types) {
                "Forward context scan returned unexpected commit type ${row.commit.commitType.wireName} at ${row.position}."
            }
            previous = row.position
        }

        currentCoroutineContext().ensureActive()
        if (!onBatch(batch)) return
        if (batch.size < batchSize) return
        val tail = batch.last().position
        if (tail == upperExclusiveGuard) return
        cursor = tail
    }
}

/**
 * Scans direct suffix parts after [afterCheckpoint] through [atHead] in batches of at most 64.
 *
 * Passing the actual checkpoint [HistoryPosition] preserves trailing parts inside the checkpoint's
 * own commit group (`partIndex > checkpoint.partIndex`).
 */
internal suspend fun KodexAgentStorage.forEachContextDirectSuffixBatch(
    atHead: TimelineHead,
    afterCheckpoint: HistoryPosition?,
    types: Set<CommitType> = ContextInspectionDirectPartTypes,
    batchSize: Int = ContextInspectionRawBatchLimit,
    onBatch: suspend (List<IndexedAgentCommit>) -> Boolean,
) {
    require(CommitType.CompactionPoint !in types) {
        "Direct suffix scan must not include CompactionPoint."
    }
    if (afterCheckpoint != null) {
        require(afterCheckpoint.commitIndex in 1L..atHead.headIndex) {
            "Checkpoint position $afterCheckpoint is outside 1..${atHead.headIndex}."
        }
    }
    forEachContextRawPartBatch(
        atHead = atHead,
        types = types,
        afterExclusive = afterCheckpoint,
        batchSize = batchSize,
        onBatch = onBatch,
    )
}

/**
 * Scans direct parts strictly in `(baseHead, atHead]` in batches of at most 64, excluding the entire
 * commit group at `baseHead.headIndex`.
 *
 * When `baseHead.headIndex == atHead.headIndex` (equal-head append), returns immediately without
 * reading any commit parts. Callers must first verify that no checkpoint exists strictly after
 * `baseHead.headIndex` via [KodexAgentStorage.readLastCommitIndexAt].
 */
internal suspend fun KodexAgentStorage.forEachContextAppendDirectBatch(
    atHead: TimelineHead,
    baseHead: TimelineHead,
    types: Set<CommitType> = ContextInspectionDirectPartTypes,
    batchSize: Int = ContextInspectionRawBatchLimit,
    onBatch: suspend (List<IndexedAgentCommit>) -> Boolean,
) {
    require(CommitType.CompactionPoint !in types) {
        "Append direct scan must not include CompactionPoint."
    }
    require(baseHead.revertClock == atHead.revertClock) {
        "Append baseHead revertClock ${baseHead.revertClock.value} differs from target ${atHead.revertClock.value}."
    }
    require(baseHead.headIndex in 1L..atHead.headIndex) {
        "Append baseHead ${baseHead.headIndex} must be in 1..${atHead.headIndex}."
    }
    currentCoroutineContext().ensureActive()
    if (baseHead.headIndex == atHead.headIndex) return
    forEachContextRawPartBatch(
        atHead = atHead,
        types = types,
        afterExclusive = HistoryPosition(baseHead.headIndex, Int.MAX_VALUE),
        batchSize = batchSize,
        onBatch = onBatch,
    )
}

/**
 * Point-reads the exact single raw commit part at [position] within [atHead] without decoding
 * checkpoints or sibling parts in the same commit group.
 *
 * Returns `null` when [position] is outside `1..atHead.headIndex`, does not exist, does not match
 * [types], or if the returned row position does not exactly equal [position].
 */
internal suspend fun KodexAgentStorage.readContextPartAt(
    atHead: TimelineHead,
    position: HistoryPosition,
    types: Set<CommitType> = ContextInspectionDirectPartTypes,
): IndexedAgentCommit? {
    currentCoroutineContext().ensureActive()
    if (types.isEmpty() || position.commitIndex !in 1L..atHead.headIndex) {
        return null
    }
    val row = readCommitParts(
        through = TimelineHead(atHead.revertClock, position.commitIndex),
        types = types,
        afterExclusive = position.previousPositionOrNull(),
        throughPartIndex = position.partIndex,
        limit = 1,
        direction = CommitGroupPageDirection.First,
    ).singleOrNull() ?: return null
    if (row.position != position || row.commit.commitType !in types) return null
    return row
}
