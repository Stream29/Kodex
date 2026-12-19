package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.app.application.contract.createTrailingRefreshScheduler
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
): ObservedQuerySlot<Q, R> = object : ObservedQuerySlot<Q, R> {
    private val forced = MutableStateFlow(0L)
    private val worker = scope.launch {
        var previous: R? = null
        var lastRevision: Long? = null
        var epoch = 0L
        query.distinctUntilChanged().collectLatest { current ->
            if (current == null) {
                previous = null
                return@collectLatest
            }
            coroutineScope {
                val wanted = MutableStateFlow(epoch)
                val scheduler = createTrailingRefreshScheduler(this, trailingWindow, initialActive = false, initialDirty = true) {
                    try {
                        val result = fetch(current, wanted.value, previous)
                        ensureActive()
                        previous = result
                    } catch (failure: Exception) {
                        ensureActive()
                        onFailure(current, failure)
                    }
                }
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
                    forced.drop(1).collect {
                        wanted.update { it + 1 }
                        scheduler.requestImmediateRefresh()
                    }
                }
                scheduler.setRefreshEnabled(true)
                try { awaitCancellation() } finally {
                    epoch = wanted.value
                    scheduler.close()
                }
            }
        }
    }
    override fun retry() = refresh()
    override fun refresh() { forced.update { it + 1 } }
    override fun close() = worker.cancel()
}
