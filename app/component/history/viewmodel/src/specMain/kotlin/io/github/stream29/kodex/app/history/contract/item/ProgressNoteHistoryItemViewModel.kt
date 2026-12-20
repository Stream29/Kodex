package io.github.stream29.kodex.app.history.contract.item

import io.github.stream29.kodex.app.history.contract.HistoryReadFailure
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.openai.PlanItemArg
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
    /** Snapshot on this note only. An empty list explicitly clears the todo. */
    public val todo: List<PlanItemArg>? get() = null
    public val workItemCount: Int
    public val elapsed: Duration
    public val state: StateFlow<ProgressNoteHistoryItemState>

    /** Expands or collapses the work items, or retries a failed load. A leaf is unchanged. */
    public fun toggle()
}

public sealed interface ProgressNoteHistoryItemState {
    /** No committed work items or owned live tail; there is nothing to disclose. */
    public data object Leaf : ProgressNoteHistoryItemState

    /** An unsealed note whose work items are separate virtualized rows, not [Expanded.children]. */
    public data class Open(
        public val expanded: Boolean = true,
        public val committedWorkCount: Int = 0,
        public val pendingWorkCount: Int = 0,
        public val hasLiveTail: Boolean = false,
        public val elapsed: Duration = Duration.ZERO,
    ) : ProgressNoteHistoryItemState {
        init {
            require(committedWorkCount >= 0 && pendingWorkCount >= 0) {
                "Invalid open progress note work counts: committed=$committedWorkCount, pending=$pendingWorkCount."
            }
            require(committedWorkCount > 0 || pendingWorkCount > 0 || hasLiveTail) {
                "An open progress note without committed work or live tail must use Leaf."
            }
            requireHistoryItemElapsed(elapsed)
        }
    }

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
