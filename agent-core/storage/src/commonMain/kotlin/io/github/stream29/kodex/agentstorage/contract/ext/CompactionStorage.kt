package io.github.stream29.kodex.agentstorage.contract.ext

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Resume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionSummaryInvalidationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import kotlin.time.Instant

/** Appends one compaction output, updated settings, resume and continuation record at a single index. */
public actual suspend fun MutableKodexAgentStorage.appendCompaction(
    expected: MainTrackFrontier,
    output: CompactionPoint,
    timestamp: Instant,
    nextWindowId: String,
    previousSettings: KodexAgentSettings,
    continuation: Continuation?,
): Long {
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
            Resume(),
            nextSettings,
            continuation ?: Continuation.Invalid(
                reason = if (output is CompactionPoint.Summary) CompactionSummaryInvalidationReason else "compaction",
            ),
        ),
        timestamp,
    )
}
