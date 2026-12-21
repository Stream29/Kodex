package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.agentstorage.contract.PositionSpan
import io.github.stream29.kodex.app.history.contract.HistoryReadFailure
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ProgressNoteHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupChildHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemViewModel
import io.github.stream29.kodex.utils.coroutines.observeReadRecovery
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
import kotlin.time.Duration

/**
 * A collapsed group retains only its sparse range, counts, and elapsed time. Work payloads and
 * nested VMs are created only on explicit expansion, then released when the group closes.
 */
internal class WorkGroupHistoryItemViewModelImpl(
    override val positionRange: PositionSpan,
    override val itemCount: Int,
    groupElapsed: Duration,
    private val context: HistoryItemLoadContext,
    private val childFactory: suspend () -> List<Pair<HistoryRowKey, WorkGroupChildHistoryItemViewModel>>,
    override val progressNoteCount: Int = 0,
    private val onStructureChanged: (() -> Unit)? = null,
    private val recoverySource: AgentHistorySource? = null,
    private val recoveryScope: CoroutineScope? = null,
) : WorkGroupHistoryItemViewModel {
    init {
        require(itemCount >= 0 && progressNoteCount >= 0 && (itemCount > 0 || progressNoteCount > 0))
    }

    override val indexRange: LongRange
        get() = positionRange.commitSpan.toLongRange()

    private val mutableState: MutableStateFlow<WorkGroupHistoryItemState> =
        MutableStateFlow(WorkGroupHistoryItemState.Collapsed(groupElapsed))

    override val state: StateFlow<WorkGroupHistoryItemState> = mutableState.asStateFlow()
    private var recovery: Job? = null

    fun containsMaterializedChild(target: HistoryItemViewModel): Boolean {
        val expanded = mutableState.value as? WorkGroupHistoryItemState.Expanded ?: return false
        return expanded.children.any { child ->
            child === target || (child as? ProgressNoteHistoryItemViewModelImpl)?.containsMaterializedChild(target) == true
        }
    }

    override fun expand() = expand(mutableState.value)

    fun expandImmediately(
        keyed: List<Pair<HistoryRowKey, WorkGroupChildHistoryItemViewModel>>,
        notifyStructure: Boolean = true,
    ) {
        if (!context.isCurrent()) {
            keyed.forEach { it.second.release() }
            return
        }
        val current = mutableState.value
        val elapsed = when (current) {
            is WorkGroupHistoryItemState.Collapsed -> current.elapsed
            is WorkGroupHistoryItemState.Expanding -> current.elapsed
            is WorkGroupHistoryItemState.Failed -> current.elapsed
            is WorkGroupHistoryItemState.Expanded,
            is WorkGroupHistoryItemState.Open,
                -> {
                keyed.forEach { it.second.release() }
                return
            }
        }
        val children = keyed.map { it.second }
        var retained = false
        try {
            validateChildren(children)
            val expanded = WorkGroupHistoryItemState.Expanded(
                children = children,
                elapsed = elapsed,
                childKeys = keyed.map { it.first },
            )
            val previous = mutableState.getAndUpdate { existing ->
                if (existing is WorkGroupHistoryItemState.Expanded) existing else expanded
            }
            if (previous !is WorkGroupHistoryItemState.Expanded) {
                retained = true
                if (previous is WorkGroupHistoryItemState.Expanding) previous.loadingJob.cancel()
                recovery?.cancel()
                recovery = null
                if (notifyStructure) onStructureChanged?.invoke()
            }
        } finally {
            if (!retained) children.forEach { it.release() }
        }
    }

    private fun validateChildren(children: List<WorkGroupChildHistoryItemViewModel>) {
        val notes = children.filterIsInstance<ProgressNoteHistoryItemViewModel>()
        val workCount = notes.sumOf { it.workItemCount } + (children.size - notes.size)
        check(workCount == itemCount && notes.size == progressNoteCount) {
            "History work group $indexRange expected $itemCount work items and $progressNoteCount progress notes, " +
                "but loaded $workCount work items and ${notes.size} progress notes."
        }
    }

    private fun expand(
        previous: WorkGroupHistoryItemState,
        load: suspend () -> List<Pair<HistoryRowKey, WorkGroupChildHistoryItemViewModel>> = childFactory,
    ) {
        val elapsed = when (previous) {
            is WorkGroupHistoryItemState.Collapsed -> previous.elapsed
            is WorkGroupHistoryItemState.Failed -> previous.elapsed
            is WorkGroupHistoryItemState.Expanding,
            is WorkGroupHistoryItemState.Expanded,
            is WorkGroupHistoryItemState.Open,
                -> return
        }
        if (!context.isCurrent()) return
        lateinit var loading: WorkGroupHistoryItemState.Expanding
        val loadingJob = context.launch(start = CoroutineStart.LAZY) {
            var children: List<WorkGroupChildHistoryItemViewModel> = emptyList()
            var retainedByExpandedState = false
            try {
                val keyed = load()
                children = keyed.map { it.second }
                validateChildren(children)
                if (context.isCurrent()) {
                    val expanded = WorkGroupHistoryItemState.Expanded(
                        children = children,
                        elapsed = elapsed,
                        childKeys = keyed.map { it.first },
                    )
                    retainedByExpandedState = mutableState.compareAndSet(loading, expanded)
                    if (retainedByExpandedState) onStructureChanged?.invoke()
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
                    state.map { it as? WorkGroupHistoryItemState.Failed },
                    source.recoverySignal,
                    source.coreReady,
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
                is WorkGroupHistoryItemState.Collapsed,
                is WorkGroupHistoryItemState.Open,
                    -> current
            }
        }
        when (previous) {
            is WorkGroupHistoryItemState.Expanding -> previous.loadingJob.cancel()
            is WorkGroupHistoryItemState.Expanded -> {
                previous.children.forEach { it.release() }
                onStructureChanged?.invoke()
            }
            is WorkGroupHistoryItemState.Collapsed,
            is WorkGroupHistoryItemState.Failed,
            is WorkGroupHistoryItemState.Open,
                -> Unit
        }
    }
}

/**
 * Unsealed outer work group for the latest open span. Children remain virtualized window rows;
 * toggling [expand]/[collapse] routes back to the history actor to show or hide open rows and live tail.
 */
internal class OpenWorkGroupHistoryItemViewModelImpl(
    initialRange: PositionSpan,
    initialState: WorkGroupHistoryItemState.Open,
    private val context: HistoryItemLoadContext,
    private val onSetExpanded: (Boolean) -> Unit,
) : WorkGroupHistoryItemViewModel, ReleasableHistoryItem {
    private var currentRange: PositionSpan = initialRange
    private val mutableState = MutableStateFlow(initialState)

    override val positionRange: PositionSpan get() = currentRange
    override val indexRange: LongRange get() = currentRange.commitSpan.toLongRange()
    override val itemCount: Int get() = mutableState.value.committedWorkCount
    override val progressNoteCount: Int get() = mutableState.value.progressNoteCount
    override val state: StateFlow<WorkGroupHistoryItemState> = mutableState.asStateFlow()

    fun updateOpenState(
        range: PositionSpan,
        expanded: Boolean,
        committedWorkCount: Int,
        pendingWorkCount: Int,
        progressNoteCount: Int,
        elapsed: Duration,
    ) {
        currentRange = range
        mutableState.value = WorkGroupHistoryItemState.Open(
            expanded = expanded,
            committedWorkCount = committedWorkCount,
            pendingWorkCount = pendingWorkCount,
            progressNoteCount = progressNoteCount,
            elapsed = elapsed,
        )
    }

    override fun expand() {
        if (!mutableState.value.expanded && context.isCurrent()) onSetExpanded(true)
    }

    override fun collapse() {
        if (mutableState.value.expanded && context.isCurrent()) onSetExpanded(false)
    }

    override fun release() = Unit
}
