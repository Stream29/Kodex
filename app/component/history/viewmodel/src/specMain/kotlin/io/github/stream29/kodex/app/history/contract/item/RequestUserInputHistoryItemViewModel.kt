package io.github.stream29.kodex.app.history.contract.item

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import kotlin.time.Duration

/**
 * One answered `ask_user` event (`StableAskUserEvent`) which always renders in full and breaks
 * automatic work folding.
 * @throws IllegalArgumentException if [index] is not positive or [elapsed] is negative/infinite.
 */
public data class RequestUserInputHistoryItemViewModel(
    public val index: Long,
    public val event: StableAskUserEvent,
    public val elapsed: Duration,
    public val agentId: AgentId,
) : HistoryItemViewModel {
    init {
        requireHistoryItemIndex(index)
        requireHistoryItemElapsed(elapsed)
    }
}
