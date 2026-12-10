package io.github.stream29.kodex.agentstorage.contract.ext

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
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
): List<AgentCommit> {
    require(index >= 0) { "Index $index must be non-negative." }
    val contextStart = getLastCommitsIn(0..index, AgentCommitType.CompactionCheckpointTypes, limit = 1)
        .lastOrNull()
        ?.index ?: 0
    return getCommitsIn(contextStart..index, AgentCommitType.CleanEventTypes)
        .map { it.commit }
}

public actual suspend fun KodexAgentStorage.latestActiveContinuation(
    revertClock: Long,
    throughIndex: Int,
): StableContinuation? {
    if (throughIndex < 0) return null
    val contextStart = getLastCommitsIn(0..throughIndex, AgentCommitType.CompactionCheckpointTypes, limit = 1)
        .lastOrNull()
        ?.index ?: 0
    val latest = getLastCommitsIn(contextStart..throughIndex, AgentCommitType.ContinuationTypes, limit = 1)
        .lastOrNull()
        ?: return null
    val continuation = latest.commit as? StableContinuation ?: return null
    if (continuation.revertClock != revertClock) return null
    if (latest.index < throughIndex) {
        val superseded = countCommitsIn(
            (latest.index + 1)..throughIndex,
            AgentCommitType.ContinuationInvalidatingTypes,
        ) > 0
        if (superseded) return null
    }
    return continuation
}
