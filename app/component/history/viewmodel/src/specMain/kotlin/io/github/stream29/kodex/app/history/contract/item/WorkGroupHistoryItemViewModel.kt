package io.github.stream29.kodex.app.history.contract.item

import io.github.stream29.kodex.app.history.contract.HistoryReadFailure

import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Duration

/**
 * One sealed span of work items and progress notes.
 *
 * The collapsed form retains only its sparse storage range, count, and collapsed state. Concrete
 * nested child ViewModels exist only in [WorkGroupHistoryItemState.Expanded].
 */
public interface WorkGroupHistoryItemViewModel : HistoryItemViewModel {
    /** Non-empty sparse storage span covered by this group, with a non-negative first index. */
    public val indexRange: IntRange

    /** Number of work items, including those nested under progress notes. */
    public val itemCount: Int
    public val messageCommitCount: Int get() = 0

    public val state: StateFlow<WorkGroupHistoryItemState>

    /** Requests `Collapsed|Failed -> Expanding -> Expanded`; all other states are unchanged. */
    public fun expand()

    /**
     * Releases nested child ViewModels via `Expanding|Expanded|Failed -> Collapsed`. Collapsing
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
     * Bare work items and [MessageCommitHistoryItemViewModel]s, newest first, retained until collapse.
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
            requireNewestFirstChildren(children, childKeys)
            requireHistoryItemElapsed(elapsed)
        }
    }

    /**
     * Nested-child loading failed; the View renders the error fallback with retry and collapse.
     * @throws IllegalArgumentException if [elapsed] is negative or infinite.
     */
    public data class Failed(
        public val failure: HistoryReadFailure,
        public val elapsed: Duration = Duration.ZERO,
    ) : WorkGroupHistoryItemState {
        init {
            requireHistoryItemElapsed(elapsed)
        }
    }
}

internal fun requireNewestFirstChildren(
    children: List<WorkGroupChildHistoryItemViewModel>,
    childKeys: List<HistoryRowKey>,
) {
    require(childKeys.size == children.size && childKeys.indices.all { childKeys[it].commitIndex == children[it].index })
    require(childKeys.zipWithNext().all { (newer, older) ->
        newer.commitIndex > older.commitIndex ||
            (newer.commitIndex == older.commitIndex && newer.ordinal > older.ordinal)
    }) { "History children must be strictly newest-first." }
}
