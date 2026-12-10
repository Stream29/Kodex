package io.github.stream29.kodex.agentstorage.contract.ext

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn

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

public actual suspend fun KodexAgentStorage.latestActiveContinuation(
    revertClock: Long,
    throughIndex: Int,
): StableContinuation? {
    if (throughIndex < 0) return null
    val expected = RevertClock(revertClock)
    try {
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
        return continuation
    } catch (_: RevertClockMismatchException) {
        return null
    }
}
