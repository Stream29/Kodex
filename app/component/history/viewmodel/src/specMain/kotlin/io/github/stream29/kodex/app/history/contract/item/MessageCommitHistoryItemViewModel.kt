package io.github.stream29.kodex.app.history.contract.item

import io.github.stream29.kodex.app.history.contract.HistoryReadFailure
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Duration

/** A progress note at its real commit index, optionally owning a sealed span of actions. */
public interface MessageCommitHistoryItemViewModel : WorkGroupChildHistoryItemViewModel {
    public val commitIndex: Int
    override val index: Int get() = commitIndex
    public val message: String
    public val workItemCount: Int
    public val elapsed: Duration
    public val state: StateFlow<MessageCommitHistoryItemState>

    /** Expands or collapses the actions, or retries a failed load. A leaf is unchanged. */
    public fun toggle()
}

public sealed interface MessageCommitHistoryItemState {
    /** No actions are folded here (the message is unsealed or its sealed span is empty). */
    public data object Leaf : MessageCommitHistoryItemState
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
