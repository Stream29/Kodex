package io.github.stream29.kodex.app.history.contract.item

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentLifecycleCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentCompleted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentReopened
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableResume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTurnAborted
import kotlin.time.Duration

public data class AgentLifecycleHistoryItemViewModel(
    public val index: Int,
    public val event: AgentLifecycleCommit,
    public val elapsed: Duration,
) : HistoryItemViewModel {
    init {
        requireHistoryItemIndex(index)
        requireHistoryItemElapsed(elapsed)
    }
}

public val AgentLifecycleCommit.historyTitle: String
    get() = when (this) {
        is StableAgentReopened -> "Agent reopened"
        is StableResume -> "Agent resumed"
        is StableAgentCompleted -> if (outcome == AgentCompletionOutcome.Failure) "Agent failed" else "Agent completed"
    }

/** An observation row, not a turn boundary or a replay input. */
public data class ObservationHistoryItemViewModel(
    public val index: Int,
    public val message: String,
    /** Non-null for a retry; null for an execution error. */
    public val retryAttempt: Int?,
) : HistoryItemViewModel

/**
 * One terminal turn-status boundary (`StableTurnAborted`) which seals preceding work
 * and renders why a turn ended without a final assistant message.
 * @throws IllegalArgumentException if [index] is negative or [elapsed] is negative/infinite.
 */
public data class TurnStatusHistoryItemViewModel(
    public val index: Int,
    public val event: StableTurnAborted,
    public val elapsed: Duration,
) : HistoryItemViewModel {
    init {
        requireHistoryItemIndex(index)
        requireHistoryItemElapsed(elapsed)
    }
}
