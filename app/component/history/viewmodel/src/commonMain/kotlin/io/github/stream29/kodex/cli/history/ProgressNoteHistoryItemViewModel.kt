package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.agentstorage.contract.PositionSpan
import io.github.stream29.kodex.app.history.contract.HistoryReadFailure
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ProgressNoteHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.ProgressNoteHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupChildHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.requireHistoryItemElapsed
import io.github.stream29.kodex.app.history.contract.item.requireHistoryItemIndex
import io.github.stream29.kodex.openai.PlanItemArg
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

internal class ProgressNoteHistoryItemViewModelImpl(
    override val commitIndex: Long,
    override val partIndex: Int = 0,
    override val message: String,
    override val workItemCount: Int,
    override val elapsed: Duration,
    private val context: HistoryItemLoadContext,
    private val workPositionRange: PositionSpan? = null,
    private val onToggleOpen: (() -> Unit)? = null,
    private val onStructureChanged: (() -> Unit)? = null,
    override val todo: List<PlanItemArg>? = null,
    private val recoverySource: AgentHistorySource? = null,
    private val recoveryScope: CoroutineScope? = null,
    private val childFactory: suspend () -> List<Pair<HistoryRowKey, WorkGroupChildHistoryItemViewModel>>,
) : ProgressNoteHistoryItemViewModel, ReleasableHistoryItem {
    init {
        requireHistoryItemIndex(commitIndex)
        require(partIndex >= 0) { "A progress note partIndex must be non-negative." }
        requireHistoryItemElapsed(elapsed)
        require(workItemCount >= 0) { "A progress note work item count must be non-negative." }
    }

    private val restingState =
        if (workItemCount == 0) ProgressNoteHistoryItemState.Leaf else ProgressNoteHistoryItemState.Collapsed
    private val mutableState = MutableStateFlow<ProgressNoteHistoryItemState>(restingState)
    override val state: StateFlow<ProgressNoteHistoryItemState> = mutableState.asStateFlow()
    private var recovery: Job? = null
    private var openThrough: Long = commitIndex

    fun containsStableIndex(index: Long): Boolean =
        index in commitIndex..openThrough ||
            (workItemCount > 0 && workPositionRange != null && index in workPositionRange.commitSpan.toLongRange())

    fun containsMaterializedChild(target: HistoryItemViewModel): Boolean {
        val expanded = mutableState.value as? ProgressNoteHistoryItemState.Expanded ?: return false
        return expanded.children.any { it === target }
    }

    fun updateOpenState(
        expanded: Boolean,
        committedWorkCount: Int,
        pendingWorkCount: Int,
        hasLiveTail: Boolean,
        elapsed: Duration,
        snapshotIndex: Long,
    ) {
        checkNotNull(onToggleOpen)
        openThrough = maxOf(commitIndex, snapshotIndex)
        mutableState.value = if (committedWorkCount == 0 && pendingWorkCount == 0 && !hasLiveTail) {
            ProgressNoteHistoryItemState.Leaf
        } else {
            ProgressNoteHistoryItemState.Open(expanded, committedWorkCount, pendingWorkCount, hasLiveTail, elapsed)
        }
    }

    fun expandImmediately(
        keyed: List<Pair<HistoryRowKey, WorkGroupChildHistoryItemViewModel>>,
        notifyStructure: Boolean = true,
    ) {
        if (!context.isCurrent()) {
            keyed.forEach { it.second.release() }
            return
        }
        val current = mutableState.value
        if (current is ProgressNoteHistoryItemState.Expanded ||
            current == ProgressNoteHistoryItemState.Leaf ||
            current is ProgressNoteHistoryItemState.Open
        ) {
            keyed.forEach { it.second.release() }
            return
        }
        val children = keyed.map { it.second }
        var retained = false
        try {
            check(children.size == workItemCount) {
                "Progress note $commitIndex:$partIndex expected $workItemCount work items, but loaded ${children.size}."
            }
            val expanded = ProgressNoteHistoryItemState.Expanded(children, keyed.map { it.first })
            val previous = mutableState.getAndUpdate { existing ->
                if (existing is ProgressNoteHistoryItemState.Expanded) existing else expanded
            }
            if (previous !is ProgressNoteHistoryItemState.Expanded) {
                retained = true
                if (previous is ProgressNoteHistoryItemState.Expanding) previous.loadingJob.cancel()
                recovery?.cancel()
                recovery = null
                if (notifyStructure) onStructureChanged?.invoke()
            }
        } finally {
            if (!retained) children.forEach { it.release() }
        }
    }

    override fun toggle() {
        when (val current = mutableState.value) {
            ProgressNoteHistoryItemState.Leaf -> Unit
            is ProgressNoteHistoryItemState.Open -> if (context.isCurrent()) onToggleOpen?.invoke()
            ProgressNoteHistoryItemState.Collapsed, is ProgressNoteHistoryItemState.Failed -> expand(current)
            is ProgressNoteHistoryItemState.Expanding, is ProgressNoteHistoryItemState.Expanded -> {
                recovery?.cancel()
                recovery = null
                if (mutableState.compareAndSet(current, restingState)) {
                    current.releaseChildren()
                    if (current is ProgressNoteHistoryItemState.Expanded) onStructureChanged?.invoke()
                }
            }
        }
    }

    private fun expand(previous: ProgressNoteHistoryItemState) {
        if (!context.isCurrent()) return
        lateinit var loading: ProgressNoteHistoryItemState.Expanding
        val job = context.launch(start = CoroutineStart.LAZY) {
            var children = emptyList<WorkGroupChildHistoryItemViewModel>()
            var retained = false
            try {
                val keyed = childFactory()
                children = keyed.map { it.second }
                check(children.size == workItemCount) {
                    "Progress note $commitIndex:$partIndex expected $workItemCount work items, but loaded ${children.size}."
                }
                if (context.isCurrent()) {
                    val expanded = ProgressNoteHistoryItemState.Expanded(children, keyed.map { it.first })
                    retained = mutableState.compareAndSet(loading, expanded)
                    if (retained) onStructureChanged?.invoke()
                }
            } catch (failure: CancellationException) {
                mutableState.compareAndSet(loading, restingState)
                throw failure
            } catch (failure: Throwable) {
                if (context.isCurrent()) {
                    mutableState.compareAndSet(loading, ProgressNoteHistoryItemState.Failed(HistoryReadFailure(failure)))
                }
            } finally {
                if (!retained) children.forEach { it.release() }
            }
        }
        loading = ProgressNoteHistoryItemState.Expanding(job)
        if (!mutableState.compareAndSet(previous, loading)) {
            job.cancel()
            return
        }
        val source = recoverySource
        if (recovery == null && source != null && recoveryScope != null) {
            recovery = recoveryScope.launch {
                observeReadRecovery(
                    state.map { it as? ProgressNoteHistoryItemState.Failed },
                    source.recoverySignal,
                    source.coreReady,
                    { source.isRetryableFailure(it.failure.cause) },
                ) { expand(it) }
            }
        }
        job.start()
    }

    override fun release() {
        recovery?.cancel()
        recovery = null
        mutableState.getAndUpdate { restingState }.releaseChildren()
    }

    private fun ProgressNoteHistoryItemState.releaseChildren() {
        when (this) {
            is ProgressNoteHistoryItemState.Expanding -> loadingJob.cancel()
            is ProgressNoteHistoryItemState.Expanded -> children.forEach { it.release() }
            ProgressNoteHistoryItemState.Leaf,
            is ProgressNoteHistoryItemState.Open,
            ProgressNoteHistoryItemState.Collapsed,
            is ProgressNoteHistoryItemState.Failed,
                -> Unit
        }
    }
}
