package io.github.stream29.kodex.agentstorage.contract.ext

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableResume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionCheckpoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import kotlin.time.Instant

/** Appends one compaction output, updated settings, metadata, and continuation record at a single index. */
public actual suspend fun MutableKodexAgentStorage.appendCompaction(
    expected: MainTrackFrontier,
    output: CompactionCheckpoint,
    timestamp: Instant,
    nextWindowId: String,
    previousSettings: KodexAgentSettings,
    continuation: StableContinuation?,
): Int {
    val nextSettings = previousSettings.copy(
        windowNumber = previousSettings.windowNumber + 1,
        firstWindowId = previousSettings.firstWindowId,
        previousWindowId = previousSettings.windowId,
        windowId = nextWindowId,
    )
    return commitIfAt(
        expected.revertClock,
        expected.turnClock,
        expected.mainTrackIndex,
        listOf(
            output,
            StableResume(),
            nextSettings,
            LlmRequestMeta.Compaction(0L),
            continuation ?: StableContinuationInvalid(
                reason = if (output is StableSummaryCompaction) "compaction_summary" else "compaction",
            ),
        ),
        timestamp,
    )
}
