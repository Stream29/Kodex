package io.github.stream29.kodex.app.history.contract.item

import io.github.stream29.kodex.app.history.contract.HistoryReadFailure
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.openai.PlanItemArg
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Duration

/** A progress note at its real commit index, optionally owning a span of actions. */
public interface MessageCommitHistoryItemViewModel : WorkGroupChildHistoryItemViewModel {
    public val commitIndex: Int
    override val index: Int get() = commitIndex
    public val message: String
    /** Snapshot on this note only. An empty list explicitly clears the todo. */
    public val todo: List<PlanItemArg>? get() = null
    public val workItemCount: Int
    public val elapsed: Duration
    public val state: StateFlow<MessageCommitHistoryItemState>

    /** Expands or collapses the actions, or retries a failed load. A leaf is unchanged. */
    public fun toggle()
}

public sealed interface MessageCommitHistoryItemState {
    /** No committed actions or owned live tail; there is nothing to disclose. */
    public data object Leaf : MessageCommitHistoryItemState

    /** An unsealed group whose actions are separate virtualized rows, not [Expanded.children]. */
    public data class Open(
        public val expanded: Boolean = true,
        public val committedWorkCount: Int = 0,
        public val pendingWorkCount: Int = 0,
        public val hasLiveTail: Boolean = false,
        public val elapsed: Duration = Duration.ZERO,
    ) : MessageCommitHistoryItemState {
        init {
            require(committedWorkCount >= 0 && pendingWorkCount >= 0)
            require(committedWorkCount > 0 || pendingWorkCount > 0 || hasLiveTail) {
                "An open message commit without committed work or live tail must use Leaf."
            }
            requireHistoryItemElapsed(elapsed)
        }
    }
    public data object Collapsed : MessageCommitHistoryItemState
    public data class Expanding(public val loadingJob: Job) : MessageCommitHistoryItemState

    /** Actions and their storage keys, in strict newest-first order. */
    public data class Expanded(
        public val children: List<WorkGroupChildHistoryItemViewModel>,
        public val childKeys: List<HistoryRowKey> = children.map { HistoryRowKey(it.index, 0) },
    ) : MessageCommitHistoryItemState {
        init {
            require(children.isNotEmpty() && children.none { it is MessageCommitHistoryItemViewModel })
            requireNewestFirstChildren(children, childKeys)
        }
    }

    public data class Failed(public val failure: HistoryReadFailure) : MessageCommitHistoryItemState
}
