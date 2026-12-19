package io.github.stream29.kodex.app.history.contract.item

import io.github.stream29.kodex.app.history.contract.HistoryReadFailure

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Duration

/** One completed plan update which always renders its full plan and breaks work folding. */
public interface PlanUpdateHistoryItemViewModel : HistoryItemViewModel {
    public val index: Long
    public val state: StateFlow<PlanUpdateHistoryItemState>
}

/** Complete state machine for one plan-update row. */
public sealed interface PlanUpdateHistoryItemState {
    /** @throws IllegalArgumentException if [elapsed] is negative or infinite. */
    public data class Ready(
        public val event: IndexEvent.NoSteer.PlanUpdate,
        public val elapsed: Duration,
    ) : PlanUpdateHistoryItemState {
        init {
            requireHistoryItemElapsed(elapsed)
        }
    }

    public data class Failed(public val failure: HistoryReadFailure) : PlanUpdateHistoryItemState
}
