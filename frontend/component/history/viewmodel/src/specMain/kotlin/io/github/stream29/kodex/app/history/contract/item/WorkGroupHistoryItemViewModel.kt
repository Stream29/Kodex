package io.github.stream29.kodex.app.history.contract.item

import io.github.stream29.kodex.agentstorage.contract.PositionSpan
import io.github.stream29.kodex.app.history.contract.HistoryReadFailure
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.history.contract.HistoryRowKind
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Duration

/**
 * One span of work items and progress notes (either sealed by an outer anchor or currently open).
 *
 * A collapsed sealed group retains only its sparse storage range, counts, and collapsed state.
 * Concrete nested child ViewModels exist only in [WorkGroupHistoryItemState.Expanded].
 * An unsealed open group uses [WorkGroupHistoryItemState.Open] and projects its children as
 * virtualized window rows in [io.github.stream29.kodex.app.history.contract.HistoryItemWindow].
 */
public interface WorkGroupHistoryItemViewModel : HistoryItemViewModel {
    /** Non-empty sparse storage span covered by this group, with a positive first index. */
    public val indexRange: LongRange

    /** Exact inclusive position span covered by this group. */
    public val positionRange: PositionSpan
        get() = PositionSpan.ofCommits(indexRange.first, indexRange.last)

    /** Number of work items, including those nested under progress notes. */
    public val itemCount: Int

    /** Number of progress notes contained in this group. */
    public val progressNoteCount: Int get() = 0

    public val state: StateFlow<WorkGroupHistoryItemState>

    /** Requests `Collapsed|Failed -> Expanding -> Expanded`, or expands a collapsed open group. */
    public fun expand()

    /**
     * Releases nested child ViewModels via `Expanding|Expanded|Failed -> Collapsed`, or collapses
     * an expanded open group. Collapsing [WorkGroupHistoryItemState.Expanding] also cancels its loading Job.
     */
    public fun collapse()
}

/** Complete state machine for one folded or open work group. */
public sealed interface WorkGroupHistoryItemState {
    /**
     * An unsealed outer work group whose children are projected as virtualized window rows,
     * not retained inside [Expanded.children]. Defaults to expanded and can be collapsed or expanded.
     * @throws IllegalArgumentException if counts are negative, all counts are zero, or [elapsed] is negative or infinite.
     */
    public data class Open(
        public val expanded: Boolean = true,
        public val committedWorkCount: Int = 0,
        public val pendingWorkCount: Int = 0,
        public val progressNoteCount: Int = 0,
        public val elapsed: Duration = Duration.ZERO,
    ) : WorkGroupHistoryItemState {
        init {
            require(committedWorkCount >= 0 && pendingWorkCount >= 0 && progressNoteCount >= 0) {
                "Invalid open work group counts: committed=$committedWorkCount, pending=$pendingWorkCount, notes=$progressNoteCount."
            }
            require(committedWorkCount > 0 || pendingWorkCount > 0 || progressNoteCount > 0) {
                "An open work group must cover at least one work item or progress note."
            }
            requireHistoryItemElapsed(elapsed)
        }
    }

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
     * Bare work items and [ProgressNoteHistoryItemViewModel]s, newest first, retained until collapse.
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
    require(childKeys.size == children.size && childKeys.indices.all {
        childKeys[it].kind == HistoryRowKind.Committed && childKeys[it].commitIndex == children[it].index
    })
    require(childKeys.zipWithNext().all { (newer, older) ->
        newer.commitIndex > older.commitIndex ||
            (newer.commitIndex == older.commitIndex && newer.partIndex > older.partIndex)
    }) { "History children must be strictly newest-first." }
}
