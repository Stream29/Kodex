package io.github.stream29.kodex.frontend.component.history.viewmodel

import io.github.stream29.kodex.app.history.contract.HistoryReadFailure
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.history.contract.item.WorkGroupChildHistoryItemViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate

internal abstract class HistoryChildExpansion<S : Any>(
    private val restingState: S,
    private val context: HistoryItemLoadContext,
    private val childFactory: suspend () -> List<Pair<HistoryRowKey, WorkGroupChildHistoryItemViewModel>>,
    private val onStructureChanged: () -> Unit,
) {
    private val mutableState = MutableStateFlow(restingState)
    val state: StateFlow<S> = mutableState.asStateFlow()
    private var recovery: Job? = null

    protected abstract fun canLoad(state: S): Boolean
    protected abstract fun loadingJob(state: S): Job?
    protected abstract fun children(state: S): List<WorkGroupChildHistoryItemViewModel>?
    protected abstract fun failure(state: S): HistoryReadFailure?
    protected abstract fun validateChildren(children: List<WorkGroupChildHistoryItemViewModel>)
    protected abstract fun expanding(job: Job): S
    protected abstract fun expanded(children: List<WorkGroupChildHistoryItemViewModel>, childKeys: List<HistoryRowKey>): S
    protected abstract fun failed(failure: HistoryReadFailure): S

    protected fun expand(previous: S) {
        if (!canLoad(previous) || !context.isCurrent()) return
        lateinit var loading: S
        val job = context.launch(start = CoroutineStart.LAZY) {
            acceptChildren(loading) { childFactory() }
        }
        loading = expanding(job)
        if (!mutableState.compareAndSet(previous, loading)) {
            job.cancel()
            return
        }
        if (recovery == null) {
            recovery = context.observeFailures(state, ::failure, ::expand)
        }
        job.start()
    }

    fun expandImmediately(keyed: List<Pair<HistoryRowKey, WorkGroupChildHistoryItemViewModel>>) {
        acceptChildren(loading = null) { keyed }
    }

    // A window delivery has no loading state to match and publishes its own structure change.
    private inline fun acceptChildren(
        loading: S?,
        load: () -> List<Pair<HistoryRowKey, WorkGroupChildHistoryItemViewModel>>,
    ) {
        var keyed = emptyList<Pair<HistoryRowKey, WorkGroupChildHistoryItemViewModel>>()
        var retained = false
        try {
            keyed = load()
            if (loading == null) {
                if (!context.isCurrent()) return
                val current = state.value
                if (!canLoad(current) && loadingJob(current) == null) return
            }
            val items = keyed.map { it.second }
            validateChildren(items)
            if (loading != null && !context.isCurrent()) return
            val result = expanded(items, keyed.map { it.first })
            if (loading != null) {
                retained = mutableState.compareAndSet(loading, result)
                if (retained) onStructureChanged()
            } else {
                val previous = mutableState.getAndUpdate { if (children(it) != null) it else result }
                if (children(previous) != null) return
                retained = true
                loadingJob(previous)?.cancel()
                stopRecovery()
            }
        } catch (cancelled: CancellationException) {
            if (loading != null) mutableState.compareAndSet(loading, restingState)
            throw cancelled
        } catch (error: Throwable) {
            if (loading == null) throw error
            if (context.isCurrent()) mutableState.compareAndSet(loading, failed(HistoryReadFailure(error)))
        } finally {
            if (!retained) keyed.forEach { it.second.release() }
        }
    }

    protected fun reset(notifyStructure: Boolean, expected: S? = null) {
        stopRecovery()
        val previous = if (expected == null) {
            mutableState.getAndUpdate { restingState }
        } else {
            if (!mutableState.compareAndSet(expected, restingState)) return
            expected
        }
        loadingJob(previous)?.cancel()
        val removed = children(previous) ?: return
        removed.forEach { it.release() }
        if (notifyStructure) onStructureChanged()
    }

    private fun stopRecovery() {
        recovery?.cancel()
        recovery = null
    }
}
