package io.github.stream29.kodex.app.history.contract.item

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentLifecycleCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentCompleted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableResume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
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
 * One terminal turn-status boundary (`StableError`) which seals preceding work
 * and renders why a turn ended without a final assistant message.
 * @throws IllegalArgumentException if [index] is negative or [elapsed] is negative/infinite.
 */
public data class TurnStatusHistoryItemViewModel(
    public val index: Int,
    public val event: StableError,
    public val elapsed: Duration,
) : HistoryItemViewModel {
    init {
        requireHistoryItemIndex(index)
        requireHistoryItemElapsed(elapsed)
    }
}

public fun StableError.historyTitle(): String = when (abortReason) {
    TurnAbortReason.Cancelled -> "Turn cancelled"
    TurnAbortReason.Interrupted -> "Turn interrupted"
    TurnAbortReason.NonMessageStop -> rawStopReason?.takeIf(String::isNotBlank)?.let { "Turn stopped ($it)" } ?: "Turn stopped"
    TurnAbortReason.Failed, null -> "Turn failed"
}

public fun StableError.historyDetail(): String? = message?.takeIf { it.isNotBlank() && it != historyTitle() }
