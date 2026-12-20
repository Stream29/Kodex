package io.github.stream29.kodex.app.history.contract.item

import kotlin.time.Duration

/**
 * One context-compaction boundary which always breaks work folding.
 * @throws IllegalArgumentException if [index] is not positive or [elapsed] is negative/infinite.
 */
public data class ContextCompactionHistoryItemViewModel(
    public val index: Long,
    public val elapsed: Duration,
    public val summary: String? = null,
) : HistoryItemViewModel {
    init {
        requireHistoryItemIndex(index)
        requireHistoryItemElapsed(elapsed)
    }
}
