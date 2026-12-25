package io.github.stream29.kodex.frontend.component.history.viewmodel

import io.github.stream29.kodex.agentstorage.contract.PositionSpan
import io.github.stream29.kodex.app.history.contract.HistoryReadFailure
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ProgressNoteHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.ProgressNoteHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupChildHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.requireHistoryItemElapsed
import io.github.stream29.kodex.app.history.contract.item.requireHistoryItemIndex
import kotlinx.coroutines.Job
import kotlin.time.Duration

internal class ProgressNoteHistoryItemViewModelImpl(
    override val commitIndex: Long,
    override val partIndex: Int = 0,
    override val message: String,
    override val workItemCount: Int,
    override val elapsed: Duration,
    context: HistoryItemLoadContext,
    override val workPositionRange: PositionSpan? = null,
    onStructureChanged: () -> Unit,
    childFactory: suspend () -> List<Pair<HistoryRowKey, WorkGroupChildHistoryItemViewModel>>,
) : HistoryChildExpansion<ProgressNoteHistoryItemState>(
    if (workItemCount == 0) ProgressNoteHistoryItemState.Leaf else ProgressNoteHistoryItemState.Collapsed,
    context,
    childFactory,
    onStructureChanged,
), ProgressNoteHistoryItemViewModel, ReleasableHistoryItem {
    init {
        requireHistoryItemIndex(commitIndex)
        require(partIndex >= 0) { "A progress note partIndex must be non-negative." }
        requireHistoryItemElapsed(elapsed)
        require(workItemCount >= 0) { "A progress note work item count must be non-negative." }
    }

    fun containsStableIndex(index: Long): Boolean =
        index == commitIndex ||
            (workItemCount > 0 && workPositionRange != null && index in workPositionRange.commitSpan.toLongRange())

    fun containsMaterializedChild(target: HistoryItemViewModel): Boolean =
        children(state.value)?.any { it === target } == true

    override fun toggle() {
        when (val current = state.value) {
            ProgressNoteHistoryItemState.Leaf -> Unit
            ProgressNoteHistoryItemState.Collapsed, is ProgressNoteHistoryItemState.Failed -> expand(current)
            is ProgressNoteHistoryItemState.Expanding, is ProgressNoteHistoryItemState.Expanded ->
                reset(notifyStructure = true, expected = current)
        }
    }

    override fun release() = reset(notifyStructure = false)

    override fun canLoad(state: ProgressNoteHistoryItemState): Boolean =
        state == ProgressNoteHistoryItemState.Collapsed || state is ProgressNoteHistoryItemState.Failed

    override fun loadingJob(state: ProgressNoteHistoryItemState) =
        (state as? ProgressNoteHistoryItemState.Expanding)?.loadingJob

    override fun children(state: ProgressNoteHistoryItemState) =
        (state as? ProgressNoteHistoryItemState.Expanded)?.children

    override fun failure(state: ProgressNoteHistoryItemState) =
        (state as? ProgressNoteHistoryItemState.Failed)?.failure

    override fun expanding(job: Job) = ProgressNoteHistoryItemState.Expanding(job)

    override fun expanded(children: List<WorkGroupChildHistoryItemViewModel>, childKeys: List<HistoryRowKey>) =
        ProgressNoteHistoryItemState.Expanded(children, childKeys)

    override fun failed(failure: HistoryReadFailure) = ProgressNoteHistoryItemState.Failed(failure)

    override fun validateChildren(children: List<WorkGroupChildHistoryItemViewModel>) {
        check(children.size == workItemCount) {
            "Progress note $commitIndex:$partIndex expected $workItemCount work items, but loaded ${children.size}."
        }
    }
}
