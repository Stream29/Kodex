package io.github.stream29.kodex.app.history.contract.item

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SubagentHistoryCommit
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.history.contract.HistoryRowKind
import kotlin.time.Duration

/** An indexed subagent event, displayed as a work item at its exact committed position. */
public data class SubagentEventHistoryItemViewModel(
    public val rowKey: HistoryRowKey,
    public val event: SubagentHistoryCommit,
    public val elapsed: Duration,
) : WorkGroupChildHistoryItemViewModel {
    override val index: Long get() = rowKey.commitIndex

    init {
        requireHistoryItemIndex(rowKey.commitIndex)
        require(rowKey.kind == HistoryRowKind.Committed && rowKey.partIndex >= 0)
        requireHistoryItemElapsed(elapsed)
    }
}
