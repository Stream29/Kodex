package io.github.stream29.kodex.app.history.contract.item

import io.github.stream29.kodex.app.history.contract.HistoryReadFailure
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Duration

/**
 * One answered `ask_user` event (`StableAskUserEvent`) which always renders in full and breaks
 * automatic work folding.
 */
public interface RequestUserInputHistoryItemViewModel : HistoryItemViewModel {
    public val index: Long
    public val state: StateFlow<RequestUserInputHistoryItemState>
}

/**
 * Complete state machine for one answered `ask_user` row.
 *
 * Viewport removal and session switching preserve the current state.
 */
public sealed interface RequestUserInputHistoryItemState {
    /** @throws IllegalArgumentException if [elapsed] is negative or infinite. */
    public data class Ready(
        public val event: StableAskUserEvent,
        public val elapsed: Duration,
        public val agentId: AgentId,
    ) : RequestUserInputHistoryItemState {
        init {
            requireHistoryItemElapsed(elapsed)
        }
    }

    public data class Failed(public val failure: HistoryReadFailure) : RequestUserInputHistoryItemState
}
