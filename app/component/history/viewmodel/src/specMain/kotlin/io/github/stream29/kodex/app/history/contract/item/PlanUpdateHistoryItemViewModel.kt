package io.github.stream29.kodex.app.history.contract.item

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import kotlin.time.Duration

/**
 * One completed plan update which always renders its full plan and breaks work folding.
 * @throws IllegalArgumentException if [index] is not positive or [elapsed] is negative/infinite.
 */
public data class PlanUpdateHistoryItemViewModel(
    public val index: Long,
    public val event: IndexEvent.NoSteer.PlanUpdate,
    public val elapsed: Duration,
) : HistoryItemViewModel {
    init {
        requireHistoryItemIndex(index)
        requireHistoryItemElapsed(elapsed)
    }
}
