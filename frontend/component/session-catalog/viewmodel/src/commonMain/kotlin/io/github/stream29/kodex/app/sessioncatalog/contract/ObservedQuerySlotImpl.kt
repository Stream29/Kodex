package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.frontend.component.sessioncatalog.viewmodel.contract.createTrailingRefreshScheduler
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlin.time.Duration

public actual fun <Q : Any, R> observeQuery(
    scope: CoroutineScope,
    query: Flow<Q?>,
    revisions: SharedFlow<Long>,
    trailingWindow: Duration,
    onFailure: suspend (Q, Throwable) -> Unit,
    fetch: suspend (query: Q, invalidationEpoch: Long, previous: R?) -> R,
): ObservedQuerySlot<Q, R> = observeQueryWithInvalidation(
    scope = scope,
    query = query,
    revisions = revisions,
    trailingWindow = trailingWindow,
    onFailure = onFailure,
    fetch = { current, invalidationEpoch, previous, _, _ ->
        fetch(current, invalidationEpoch, previous)
    },
)

internal fun <Q : Any, R> observeQueryWithInvalidation(
    scope: CoroutineScope,
    query: Flow<Q?>,
    revisions: SharedFlow<Long>,
    trailingWindow: Duration = Duration.ZERO,
    onFailure: suspend (Q, Throwable) -> Unit,
    fetch: suspend (
        query: Q, invalidationEpoch: Long, previous: R?, invalidate: () -> Unit, requestImmediateRefresh: () -> Unit,
    ) -> R,
): ObservedQuerySlot<Q, R> = object : ObservedQuerySlot<Q, R> {
    private val forced = MutableStateFlow(0L)
    private val worker = scope.launch {
        var previous: R? = null
        var lastRevision: Long? = null
        // Revision and epoch must survive the same query handoff, including late invalidations.
        val wanted = MutableStateFlow(0L)
        query.distinctUntilChanged().collectLatest { current ->
            if (current == null) {
                previous = null
                return@collectLatest
            }
            coroutineScope {
                lateinit var requestImmediateRefresh: () -> Unit
                val invalidate = {
                    wanted.update { it + 1 }
                    requestImmediateRefresh()
                }
                val scheduler = createTrailingRefreshScheduler(this, trailingWindow, initialActive = false, initialDirty = true) {
                    try {
                        val result = fetch(current, wanted.value, previous, invalidate, requestImmediateRefresh)
                        ensureActive()
                        previous = result
                    } catch (failure: Exception) {
                        ensureActive()
                        onFailure(current, failure)
                    }
                }
                requestImmediateRefresh = scheduler::requestImmediateRefresh
                launch(start = CoroutineStart.UNDISPATCHED) {
                    revisions.collect { revision ->
                        if (revision != lastRevision) {
                            lastRevision = revision
                            wanted.update { it + 1 }
                            scheduler.requestRefresh()
                        }
                    }
                }
                launch(start = CoroutineStart.UNDISPATCHED) {
                    forced.drop(1).collect { invalidate() }
                }
                scheduler.setRefreshEnabled(true)
                try { awaitCancellation() } finally {
                    scheduler.close()
                }
            }
        }
    }
    override fun retry() = refresh()
    override fun refresh() { forced.update { it + 1 } }
    override fun close() = worker.cancel()
}
