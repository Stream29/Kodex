package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.history.contract.HistoryReadFailure
import io.github.stream29.kodex.app.history.contract.item.MessageCommitHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupChildHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import io.github.stream29.kodex.utils.coroutines.observeReadRecovery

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
    private val recoverySource: AgentHistorySource? = null,
    private val recoveryScope: CoroutineScope? = null,
) : WorkGroupHistoryItemViewModel {
    init {
        require(!indexRange.isEmpty())
        require(itemCount >= 0 && messageCommitCount >= 0 && (itemCount > 0 || messageCommitCount > 0))
    }

    private val mutableState: MutableStateFlow<WorkGroupHistoryItemState> =
        MutableStateFlow(WorkGroupHistoryItemState.Collapsed(groupElapsed))

    override val state: StateFlow<WorkGroupHistoryItemState> = mutableState.asStateFlow()
    private var recovery: Job? = null

    override fun expand() = expand(mutableState.value)

    fun expandWith(children: () -> List<Pair<HistoryRowKey, WorkGroupChildHistoryItemViewModel>>) =
        expand(mutableState.value) { children() }

    private fun expand(
        previous: WorkGroupHistoryItemState,
        load: suspend () -> List<Pair<HistoryRowKey, WorkGroupChildHistoryItemViewModel>> = childFactory,
    ) {
        val elapsed = when (previous) {
            is WorkGroupHistoryItemState.Collapsed -> previous.elapsed
            is WorkGroupHistoryItemState.Failed -> previous.elapsed
            else -> return
        }
        if (!context.isCurrent()) return
        lateinit var loading: WorkGroupHistoryItemState.Expanding
        val loadingJob = context.launch(start = CoroutineStart.LAZY) {
            var children: List<WorkGroupChildHistoryItemViewModel> = emptyList()
            var retainedByExpandedState = false
            try {
                val keyed = load()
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
                        elapsed = elapsed,
                        childKeys = keyed.map { it.first },
                    )
                    retainedByExpandedState = mutableState.compareAndSet(loading, expanded)
                }
            } catch (failure: CancellationException) {
                mutableState.compareAndSet(loading, WorkGroupHistoryItemState.Collapsed(elapsed))
                throw failure
            } catch (failure: Throwable) {
                if (context.isCurrent()) {
                    mutableState.compareAndSet(
                        loading,
                        WorkGroupHistoryItemState.Failed(HistoryReadFailure(failure), elapsed),
                    )
                }
            } finally {
                if (!retainedByExpandedState) {
                    children.forEach { child -> child.release() }
                }
            }
        }
        loading = WorkGroupHistoryItemState.Expanding(elapsed, loadingJob)
        if (!mutableState.compareAndSet(previous, loading)) {
            loadingJob.cancel()
            return
        }
        val source = recoverySource
        if (recovery == null && source != null && recoveryScope != null) {
            recovery = recoveryScope.launch {
                observeReadRecovery(
                    state.map { it as? WorkGroupHistoryItemState.Failed }, source.recoverySignal, source.coreReady,
                    { source.isRetryableFailure(it.failure.cause) },
                ) { expand(it) }
            }
        }
        loadingJob.start()
    }

    override fun collapse() {
        recovery?.cancel()
        recovery = null
        val previous = mutableState.getAndUpdate { current ->
            when (current) {
                is WorkGroupHistoryItemState.Expanding -> WorkGroupHistoryItemState.Collapsed(current.elapsed)
                is WorkGroupHistoryItemState.Expanded -> WorkGroupHistoryItemState.Collapsed(current.elapsed)
                is WorkGroupHistoryItemState.Failed -> WorkGroupHistoryItemState.Collapsed(current.elapsed)
                is WorkGroupHistoryItemState.Collapsed -> current
            }
        }
        when (previous) {
            is WorkGroupHistoryItemState.Expanding -> previous.loadingJob.cancel()
            is WorkGroupHistoryItemState.Expanded -> previous.children.forEach { it.release() }
            else -> Unit
        }
    }
}
