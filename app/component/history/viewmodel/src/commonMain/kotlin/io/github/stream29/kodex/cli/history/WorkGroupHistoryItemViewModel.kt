package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.history.contract.HistoryReadFailure
import io.github.stream29.kodex.app.history.contract.item.WorkGroupChildHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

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
) : WorkGroupHistoryItemViewModel {
    init {
        require(!indexRange.isEmpty())
        require(itemCount > 0)
    }

    private val mutableState: MutableStateFlow<WorkGroupHistoryItemState> =
        MutableStateFlow(WorkGroupHistoryItemState.Collapsed(groupElapsed))

    override val state: StateFlow<WorkGroupHistoryItemState> = mutableState.asStateFlow()

    override fun expand() {
        val collapsed = mutableState.value as? WorkGroupHistoryItemState.Collapsed ?: return
        lateinit var loadingJob: Job
        loadingJob = context.launch(start = CoroutineStart.LAZY) {
            var children: List<WorkGroupChildHistoryItemViewModel> = emptyList()
            var retainedByExpandedState = false
            try {
                val keyed = childFactory()
                children = keyed.map { it.second }
                check(children.size == itemCount) {
                    "History work group $indexRange expected $itemCount children, " +
                        "but loaded ${children.size}."
                }
                if (context.isCurrent() && mutableState.value.isExpanding(loadingJob)) {
                    mutableState.value = WorkGroupHistoryItemState.Expanded(
                        children = children,
                        elapsed = collapsed.elapsed,
                        childKeys = keyed.map { it.first },
                    )
                    retainedByExpandedState = true
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Throwable) {
                if (context.isCurrent() && mutableState.value.isExpanding(loadingJob)) {
                    mutableState.value = WorkGroupHistoryItemState.Failed(HistoryReadFailure(failure))
                }
            } finally {
                if (!retainedByExpandedState) {
                    children.forEach { child -> child.release() }
                }
            }
        }
        mutableState.value = WorkGroupHistoryItemState.Expanding(collapsed.elapsed, loadingJob)
        loadingJob.start()
    }

    override fun collapse() {
        when (val current = mutableState.value) {
            is WorkGroupHistoryItemState.Expanding -> {
                current.loadingJob.cancel()
                mutableState.value = WorkGroupHistoryItemState.Collapsed(current.elapsed)
            }

            is WorkGroupHistoryItemState.Expanded -> {
                current.children.forEach { child -> child.release() }
                mutableState.value = WorkGroupHistoryItemState.Collapsed(current.elapsed)
            }

            else -> Unit
        }
    }

    private fun WorkGroupHistoryItemState.isExpanding(job: Job): Boolean =
        this is WorkGroupHistoryItemState.Expanding && loadingJob === job
}
