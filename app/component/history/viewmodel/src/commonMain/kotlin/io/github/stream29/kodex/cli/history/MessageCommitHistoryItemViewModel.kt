package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.app.history.contract.HistoryReadFailure
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.history.contract.item.MessageCommitHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.MessageCommitHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupChildHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.requireHistoryItemElapsed
import io.github.stream29.kodex.app.history.contract.item.requireHistoryItemIndex
import io.github.stream29.kodex.openai.PlanItemArg
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlin.time.Duration

internal class MessageCommitHistoryItemViewModelImpl(
    override val commitIndex: Int,
    override val message: String,
    override val workItemCount: Int,
    override val elapsed: Duration,
    private val context: HistoryItemLoadContext,
    private val workIndexRange: IntRange = IntRange.EMPTY,
    private val onToggleOpen: (() -> Unit)? = null,
    override val todo: List<PlanItemArg>? = null,
    private val childFactory: suspend () -> List<Pair<HistoryRowKey, WorkGroupChildHistoryItemViewModel>>,
) : MessageCommitHistoryItemViewModel, ReleasableHistoryItem {
    init {
        requireHistoryItemIndex(commitIndex)
        requireHistoryItemElapsed(elapsed)
        require(workItemCount >= 0)
    }

    private val restingState =
        if (workItemCount == 0) MessageCommitHistoryItemState.Leaf else MessageCommitHistoryItemState.Collapsed
    private val mutableState = MutableStateFlow<MessageCommitHistoryItemState>(restingState)
    override val state: StateFlow<MessageCommitHistoryItemState> = mutableState.asStateFlow()

    private var openThrough = commitIndex

    fun containsStableIndex(index: Int): Boolean =
        index in commitIndex..openThrough || (workItemCount > 0 && index in workIndexRange)

    fun updateOpenState(
        expanded: Boolean, committedWorkCount: Int, pendingWorkCount: Int, hasLiveTail: Boolean,
        elapsed: Duration, snapshotIndex: Int,
    ) {
        checkNotNull(onToggleOpen)
        openThrough = maxOf(commitIndex, snapshotIndex)
        mutableState.value = if (committedWorkCount == 0 && pendingWorkCount == 0 && !hasLiveTail) {
            MessageCommitHistoryItemState.Leaf
        } else {
            MessageCommitHistoryItemState.Open(expanded, committedWorkCount, pendingWorkCount, hasLiveTail, elapsed)
        }
    }

    override fun toggle() {
        when (val current = mutableState.value) {
            MessageCommitHistoryItemState.Leaf -> Unit
            is MessageCommitHistoryItemState.Open -> if (context.isCurrent()) onToggleOpen?.invoke() else Unit
            MessageCommitHistoryItemState.Collapsed, is MessageCommitHistoryItemState.Failed -> expand(current)
            is MessageCommitHistoryItemState.Expanding, is MessageCommitHistoryItemState.Expanded -> {
                if (mutableState.compareAndSet(current, restingState)) current.releaseChildren()
            }
        }
    }

    private fun expand(previous: MessageCommitHistoryItemState) {
        if (!context.isCurrent()) return
        lateinit var loading: MessageCommitHistoryItemState.Expanding
        val job = context.launch(start = CoroutineStart.LAZY) {
            var children = emptyList<WorkGroupChildHistoryItemViewModel>()
            var retained = false
            try {
                val keyed = childFactory()
                children = keyed.map { it.second }
                check(children.size == workItemCount) {
                    "Message commit $commitIndex expected $workItemCount work items, but loaded ${children.size}."
                }
                if (context.isCurrent()) {
                    val expanded = MessageCommitHistoryItemState.Expanded(children, keyed.map { it.first })
                    retained = mutableState.compareAndSet(loading, expanded)
                }
            } catch (failure: CancellationException) {
                mutableState.compareAndSet(loading, restingState)
                throw failure
            } catch (failure: Throwable) {
                if (context.isCurrent()) {
                    mutableState.compareAndSet(loading, MessageCommitHistoryItemState.Failed(HistoryReadFailure(failure)))
                }
            } finally {
                if (!retained) children.forEach { it.release() }
            }
        }
        loading = MessageCommitHistoryItemState.Expanding(job)
        if (mutableState.compareAndSet(previous, loading)) job.start() else job.cancel()
    }

    override fun release() {
        mutableState.getAndUpdate { restingState }.releaseChildren()
    }

    private fun MessageCommitHistoryItemState.releaseChildren() {
        when (this) {
            is MessageCommitHistoryItemState.Expanding -> loadingJob.cancel()
            is MessageCommitHistoryItemState.Expanded -> children.forEach { it.release() }
            else -> Unit
        }
    }
}
