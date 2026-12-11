package io.github.stream29.kodex.app.history.contract.item

import io.github.stream29.kodex.app.history.contract.HistoryReadFailure

import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Duration

/**
 * One folded run of Reasoning, ordinary-tool, and patch items.
 *
 * The collapsed form retains only its sparse storage range, count, and collapsed state. Concrete
 * nested child ViewModels exist only in [WorkGroupHistoryItemState.Expanded].
 */
public interface WorkGroupHistoryItemViewModel : HistoryItemViewModel {
    /** Non-empty sparse storage span covered by this group, with a non-negative first index. */
    public val indexRange: IntRange

    /** Number of stable items represented by this group; always positive. */
    public val itemCount: Int

    public val state: StateFlow<WorkGroupHistoryItemState>

    /** Requests `Collapsed -> Expanding -> Expanded`; all other states are unchanged. */
    public fun expand()

    /**
     * Releases nested child ViewModels via `Expanding|Expanded -> Collapsed`. Collapsing
     * [WorkGroupHistoryItemState.Expanding] also cancels its loading Job.
     */
    public fun collapse()
}

/** Complete state machine for one folded work group. */
public sealed interface WorkGroupHistoryItemState {
    /**
     * Only [WorkGroupHistoryItemViewModel.indexRange], item count, and this state are retained.
     * @throws IllegalArgumentException if [elapsed] is negative or infinite.
     */
    public data class Collapsed(
        public val elapsed: Duration,
    ) : WorkGroupHistoryItemState {
        init {
            requireHistoryItemElapsed(elapsed)
        }
    }

    /**
     * Nested child ViewModels are being created while the collapsed header remains renderable.
     * @throws IllegalArgumentException if [elapsed] is negative or infinite.
     */
    public data class Expanding(
        public val elapsed: Duration,
        public val loadingJob: Job,
    ) : WorkGroupHistoryItemState {
        init {
            requireHistoryItemElapsed(elapsed)
        }
    }

    /**
     * Exact newest-first child ViewModels are published atomically and retained until explicit
     * collapse. Their count and boundary indices match the owning group's public properties.
     * @throws IllegalArgumentException if [children] is empty or not strictly newest-first, or
     * [elapsed] is negative or infinite.
     */
    public data class Expanded(
        public val children: List<WorkGroupChildHistoryItemViewModel>,
        public val elapsed: Duration,
        public val childKeys: List<HistoryRowKey> = children.map { HistoryRowKey(it.index, 0) },
    ) : WorkGroupHistoryItemState {
        init {
            require(children.isNotEmpty()) {
                "An expanded history work group must contain at least one child."
            }
            require(childKeys.size == children.size && childKeys.indices.all { childKeys[it].commitIndex == children[it].index })
            require(childKeys.zipWithNext().all { (newer, older) ->
                newer.commitIndex > older.commitIndex ||
                    (newer.commitIndex == older.commitIndex && newer.ordinal > older.ordinal)
            }) {
                "History work group children must be strictly newest-first."
            }
            requireHistoryItemElapsed(elapsed)
        }
    }

    /** Nested-child loading failed; the View renders the red error fallback. */
    public data class Failed(public val failure: HistoryReadFailure) : WorkGroupHistoryItemState
}
