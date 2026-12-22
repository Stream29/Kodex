package io.github.stream29.kodex.app.history.contract.item

import io.github.stream29.kodex.agentstorage.contract.PositionSpan
import io.github.stream29.kodex.app.history.contract.HistoryReadFailure
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Duration

/** A progress note at its real commit row, optionally owning a span of work items. */
public interface ProgressNoteHistoryItemViewModel : WorkGroupChildHistoryItemViewModel {
    public val commitIndex: Long
    public val partIndex: Int get() = 0
    public val rowKey: HistoryRowKey get() = HistoryRowKey(commitIndex, partIndex)
    override val index: Long get() = commitIndex
    public val message: String
    public val workItemCount: Int

    /** Exact inclusive span of committed work owned by this note, or null for a leaf. */
    public val workPositionRange: PositionSpan?
        get() = null

    public val elapsed: Duration
    public val state: StateFlow<ProgressNoteHistoryItemState>

    /** Expands or collapses the work items, or retries a failed load. A leaf is unchanged. */
    public fun toggle()
}

public sealed interface ProgressNoteHistoryItemState {
    /** No committed work items; there is nothing to disclose. */
    public data object Leaf : ProgressNoteHistoryItemState

    public data object Collapsed : ProgressNoteHistoryItemState
    public data class Expanding(public val loadingJob: Job) : ProgressNoteHistoryItemState

    /** Work items and their storage keys, in strict newest-first order. */
    public data class Expanded(
        public val children: List<WorkGroupChildHistoryItemViewModel>,
        public val childKeys: List<HistoryRowKey> = children.map { HistoryRowKey(it.index, 0) },
    ) : ProgressNoteHistoryItemState {
        init {
            require(children.isNotEmpty() && children.none { it is ProgressNoteHistoryItemViewModel }) {
                "Expanded progress note children must be non-empty and cannot contain nested progress notes."
            }
            requireNewestFirstChildren(children, childKeys)
        }
    }

    public data class Failed(public val failure: HistoryReadFailure) : ProgressNoteHistoryItemState
}
