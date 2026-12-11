package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.history.contract.HistoryReadFailure
import io.github.stream29.kodex.app.history.contract.item.MessageCommitHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupChildHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate

/**
 * A collapsed group retains only its sparse range, count, and elapsed time. Work payloads and
 * nested VMs are created only on explicit expansion, then released when the group closes.
 */
internal class WorkGroupHistoryItemViewModelImpl(
    override val indexRange: IntRange,
    override val itemCount: Int,
    groupElapsed: kotlin.time.Duration,
    private val context: HistoryItemLoadContext,
    private val childFactory: suspend () -> List<Pair<HistoryRowKey, WorkGroupChildHistoryItemViewModel>>,
    override val messageCommitCount: Int = 0,
) : WorkGroupHistoryItemViewModel {
    init {
        require(!indexRange.isEmpty())
        require(itemCount >= 0 && messageCommitCount >= 0 && (itemCount > 0 || messageCommitCount > 0))
    }

    private val mutableState: MutableStateFlow<WorkGroupHistoryItemState> =
        MutableStateFlow(WorkGroupHistoryItemState.Collapsed(groupElapsed))

    override val state: StateFlow<WorkGroupHistoryItemState> = mutableState.asStateFlow()

    override fun expand() {
        val collapsed = mutableState.value as? WorkGroupHistoryItemState.Collapsed ?: return
        lateinit var loading: WorkGroupHistoryItemState.Expanding
        val loadingJob = context.launch(start = CoroutineStart.LAZY) {
            var children: List<WorkGroupChildHistoryItemViewModel> = emptyList()
            var retainedByExpandedState = false
            try {
                val keyed = childFactory()
                children = keyed.map { it.second }
                val messages = children.filterIsInstance<MessageCommitHistoryItemViewModel>()
                val workCount = messages.sumOf { it.workItemCount } + (children.size - messages.size)
                check(workCount == itemCount && messages.size == messageCommitCount) {
                    "History work group $indexRange expected $itemCount work items and $messageCommitCount messages, " +
                        "but loaded $workCount work items and ${messages.size} messages."
                }
                if (context.isCurrent()) {
                    val expanded = WorkGroupHistoryItemState.Expanded(
                        children = children,
                        elapsed = collapsed.elapsed,
                        childKeys = keyed.map { it.first },
                    )
                    retainedByExpandedState = mutableState.compareAndSet(loading, expanded)
                }
            } catch (failure: CancellationException) {
                mutableState.compareAndSet(loading, collapsed)
                throw failure
            } catch (failure: Throwable) {
                if (context.isCurrent()) {
                    mutableState.compareAndSet(loading, WorkGroupHistoryItemState.Failed(HistoryReadFailure(failure)))
                }
            } finally {
                if (!retainedByExpandedState) {
                    children.forEach { child -> child.release() }
                }
            }
        }
        loading = WorkGroupHistoryItemState.Expanding(collapsed.elapsed, loadingJob)
        if (mutableState.compareAndSet(collapsed, loading)) loadingJob.start() else loadingJob.cancel()
    }

    override fun collapse() {
        val previous = mutableState.getAndUpdate { current ->
            when (current) {
                is WorkGroupHistoryItemState.Expanding -> WorkGroupHistoryItemState.Collapsed(current.elapsed)
                is WorkGroupHistoryItemState.Expanded -> WorkGroupHistoryItemState.Collapsed(current.elapsed)
                else -> current
            }
        }
        when (previous) {
            is WorkGroupHistoryItemState.Expanding -> previous.loadingJob.cancel()
            is WorkGroupHistoryItemState.Expanded -> previous.children.forEach { it.release() }
            else -> Unit
        }
    }
}
