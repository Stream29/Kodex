package io.github.stream29.kodex.app.history.contract.item

import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Duration

/**
 * One stable Reasoning row, initially collapsed. Blank summaries have no disclosure affordance.
 */
public interface ReasoningHistoryItemViewModel : WorkGroupChildHistoryItemViewModel {
    public override val index: Long
    public val elapsed: Duration
    public val summary: String
    public val expanded: StateFlow<Boolean>
    public fun toggleExpanded()
}

/** @throws IllegalArgumentException if [index] is not positive or [elapsed] is negative/infinite. */
public expect fun ReasoningHistoryItemViewModel(
    index: Long,
    elapsed: Duration,
    summary: String = "",
): ReasoningHistoryItemViewModel
