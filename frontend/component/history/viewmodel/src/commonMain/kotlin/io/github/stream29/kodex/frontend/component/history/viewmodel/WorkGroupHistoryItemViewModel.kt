package io.github.stream29.kodex.frontend.component.history.viewmodel

import io.github.stream29.kodex.agentstorage.contract.PositionSpan
import io.github.stream29.kodex.app.history.contract.HistoryReadFailure
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ProgressNoteHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupChildHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.time.Duration

/**
 * A collapsed group retains only its sparse range, counts, and elapsed time. Work payloads and
 * nested VMs are created only on explicit expansion, then released when the group closes.
 */
internal class WorkGroupHistoryItemViewModelImpl(
    override val positionRange: PositionSpan,
    override val itemCount: Int,
    private val groupElapsed: Duration,
    context: HistoryItemLoadContext,
    childFactory: suspend () -> List<Pair<HistoryRowKey, WorkGroupChildHistoryItemViewModel>>,
    override val progressNoteCount: Int = 0,
    onStructureChanged: () -> Unit,
) : HistoryChildExpansion<WorkGroupHistoryItemState>(
    WorkGroupHistoryItemState.Collapsed(groupElapsed),
    context,
    childFactory,
    onStructureChanged,
), WorkGroupHistoryItemViewModel {
    init {
        require(itemCount >= 0 && progressNoteCount >= 0 && (itemCount > 0 || progressNoteCount > 0))
    }

    override val indexRange: LongRange
        get() = positionRange.commitSpan.toLongRange()

    fun containsMaterializedChild(target: HistoryItemViewModel): Boolean =
        children(state.value)?.any { child ->
            child === target || (child as? ProgressNoteHistoryItemViewModelImpl)?.containsMaterializedChild(target) == true
        } == true

    override fun expand() = expand(state.value)

    override fun collapse() = reset(notifyStructure = true)

    override fun canLoad(state: WorkGroupHistoryItemState): Boolean =
        state is WorkGroupHistoryItemState.Collapsed || state is WorkGroupHistoryItemState.Failed

    override fun loadingJob(state: WorkGroupHistoryItemState) =
        (state as? WorkGroupHistoryItemState.Expanding)?.loadingJob

    override fun children(state: WorkGroupHistoryItemState) =
        (state as? WorkGroupHistoryItemState.Expanded)?.children

    override fun failure(state: WorkGroupHistoryItemState) =
        (state as? WorkGroupHistoryItemState.Failed)?.failure

    override fun expanding(job: Job) = WorkGroupHistoryItemState.Expanding(groupElapsed, job)

    override fun expanded(children: List<WorkGroupChildHistoryItemViewModel>, childKeys: List<HistoryRowKey>) =
        WorkGroupHistoryItemState.Expanded(children, groupElapsed, childKeys)

    override fun failed(failure: HistoryReadFailure) = WorkGroupHistoryItemState.Failed(failure, groupElapsed)

    override fun validateChildren(children: List<WorkGroupChildHistoryItemViewModel>) {
        val notes = children.filterIsInstance<ProgressNoteHistoryItemViewModel>()
        val workCount = notes.sumOf { it.workItemCount } + (children.size - notes.size)
        check(workCount == itemCount && notes.size == progressNoteCount) {
            "History work group $indexRange expected $itemCount work items and $progressNoteCount progress notes, " +
                "but loaded $workCount work items and ${notes.size} progress notes."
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
        state: WorkGroupHistoryItemState.Open,
    ) {
        currentRange = range
        mutableState.value = state
    }

    override fun expand() {
        if (!mutableState.value.expanded && context.isCurrent()) onSetExpanded(true)
    }

    override fun collapse() {
        if (mutableState.value.expanded && context.isCurrent()) onSetExpanded(false)
    }

    override fun release() = Unit
}
