package io.github.stream29.kodex.agentstorage.contract.ext

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionCheckpoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionRetainedItem
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import kotlin.time.Instant

/** Publishes the required snapshot-zero state into an empty AgentStorage. */
public expect suspend fun MutableKodexAgentStorage.initialize(initialSettings: KodexAgentSettings)

/**
 * Reconstructs the model-visible message window at [index].
 *
 * When a compaction checkpoint exists at or before [index], projection starts directly
 * at that self-contained [StableContextCompaction] commit (which already carries its
 * bounded `retainedItems` and encrypted compaction summary) and appends commits after
 * the checkpoint through [index], without scanning commits before the checkpoint.
 * Only semantic history is included. If [expectedRevertClock] is supplied, all reads
 * must observe that generation; otherwise the generation is captured at entry.
 */
public expect suspend fun KodexAgentStorage.activeMessageWindowAt(
    index: Int,
    expectedRevertClock: RevertClock? = null,
): List<AgentCommit>

/**
 * Returns the latest active [StableContinuation] visible at [throughIndex] for [revertClock],
 * or `null` if no continuation exists in the active compaction window, if a
 * [StableContinuationInvalid] sentinel supersedes it, if its `revertClock` does not match
 * [revertClock], or if subsequent model-output commits supersede it.
 */
public expect suspend fun KodexAgentStorage.latestActiveContinuation(
    revertClock: Long,
    throughIndex: Int,
): StableContinuation?

/**
 * Appends one self-contained compaction output, updated settings, compaction metadata, and
 * continuation record ([continuation] when preserved, otherwise [StableContinuationInvalid]) at
 * a single commit index. The append is fenced by [expected].
 */
public expect suspend fun MutableKodexAgentStorage.appendCompaction(
    expected: MainTrackFrontier,
    output: CompactionCheckpoint,
    timestamp: Instant,
    nextWindowId: String,
    previousSettings: KodexAgentSettings,
    continuation: StableContinuation? = null,
): Int

/**
 * Computes the bounded retained prefix (up to the 64,000-token retention budget) for a new
 * compaction checkpoint covering commits through [upToIndex].
 */
public expect suspend fun KodexAgentStorage.buildCompactionRetainedItems(
    upToIndex: Int,
    expectedRevertClock: RevertClock? = null,
): List<CompactionRetainedItem>
