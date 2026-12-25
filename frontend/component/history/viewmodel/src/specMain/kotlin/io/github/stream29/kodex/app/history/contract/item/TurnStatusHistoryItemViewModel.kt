package io.github.stream29.kodex.app.history.contract.item

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.WorkCommit
import kotlin.time.Duration

public data class NoticeHistoryItemViewModel(
    public val index: Long,
    public val event: IndexEvent.NoSteer,
    public val elapsed: Duration,
) : HistoryItemViewModel {
    init {
        requireHistoryItemIndex(index)
        requireHistoryItemElapsed(elapsed)
    }
}

public data class WorkEventHistoryItemViewModel(
    override val index: Long,
    public val event: WorkCommit,
    public val elapsed: Duration,
) : WorkGroupChildHistoryItemViewModel {
    init {
        requireHistoryItemIndex(index)
        requireHistoryItemElapsed(elapsed)
    }
}

public data class TurnStatusHistoryItemViewModel(
    public val index: Long,
    public val event: IndexEvent.Steer.TurnAborted,
    public val elapsed: Duration,
) : HistoryItemViewModel {
    init {
        requireHistoryItemIndex(index)
        requireHistoryItemElapsed(elapsed)
    }
}

public fun IndexEvent.Steer.TurnAborted.historyTitle(): String = when (abortReason) {
    TurnAbortReason.Cancelled -> "Turn cancelled"
    TurnAbortReason.Interrupted -> "Turn interrupted"
    TurnAbortReason.NonMessageStop -> rawStopReason?.takeIf(String::isNotBlank)?.let { "Turn stopped ($it)" } ?: "Turn stopped"
    TurnAbortReason.Failed -> "Turn failed"
}

public fun IndexEvent.Steer.TurnAborted.historyDetail(): String? = message?.takeIf { it.isNotBlank() && it != historyTitle() }
