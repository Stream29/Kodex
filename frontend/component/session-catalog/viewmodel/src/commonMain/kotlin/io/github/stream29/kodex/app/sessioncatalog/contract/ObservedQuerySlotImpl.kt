package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.frontend.component.sessioncatalog.viewmodel.contract.createTrailingRefreshScheduler
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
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

public actual fun <Q : Any, R> observeScopedQuery(
    scope: CoroutineScope,
    query: Flow<Q?>,
    source: CatalogInvalidationSource,
    scopeOf: (Q) -> CatalogScope,
    trailingWindow: Duration,
    onFailure: suspend (Q, Throwable) -> Unit,
    fetch: suspend (query: Q, invalidationEpoch: Long, previous: R?, isCalibrationOnly: Boolean) -> R,
): ObservedQuerySlot<Q, R> = observeScopedQueryWithInvalidation(
    scope = scope,
    query = query,
    source = source,
    scopeOf = scopeOf,
    trailingWindow = trailingWindow,
    onFailure = onFailure,
    fetch = { current, invalidationEpoch, previous, isCalibrationOnly, _, _ ->
        fetch(current, invalidationEpoch, previous, isCalibrationOnly)
    },
)

internal fun <Q : Any, R> observeScopedQueryWithInvalidation(
    scope: CoroutineScope,
    query: Flow<Q?>,
    source: CatalogInvalidationSource,
    scopeOf: (Q) -> CatalogScope,
    trailingWindow: Duration = Duration.ZERO,
    onFailure: suspend (Q, Throwable) -> Unit,
    fetch: suspend (
        query: Q,
        invalidationEpoch: Long,
        previous: R?,
        isCalibrationOnly: Boolean,
        invalidate: () -> Unit,
        requestImmediateRefresh: () -> Unit,
    ) -> R,
): ObservedQuerySlot<Q, R> = object : ObservedQuerySlot<Q, R> {
    private val forced = MutableStateFlow(0L)
    private val worker = scope.launch {
        val lock = SynchronizedObject()
        var previous: R? = null
        var coverage = SlotCoverageState()
        var epoch = 0L
        var forceNext = false
        query.distinctUntilChanged().collectLatest { current ->
            if (current == null) {
                synchronized(lock) {
                    coverage = coverage.onNewBinding()
                    forceNext = false
                }
                previous = null
                return@collectLatest
            }
            val (gen, ready) = source.currentReadiness()
            synchronized(lock) {
                coverage = coverage.onNewBinding(gen, ready)
                epoch++
                forceNext = true
            }
            coroutineScope {
                lateinit var requestImmediateRefresh: () -> Unit
                lateinit var requestFollowUp: () -> Unit
                val invalidate = {
                    synchronized(lock) {
                        epoch++
                        forceNext = true
                    }
                    requestImmediateRefresh()
                }
                val scheduler = createTrailingRefreshScheduler(this, trailingWindow, initialActive = false, initialDirty = true) {
                    val (token, callEpoch, calibrationOnly) = synchronized(lock) {
                        val manual = forceNext
                        forceNext = false
                        val t = coverage.beginRead()
                        val calOnly = !manual &&
                            t.readyAtStart &&
                            !coverage.hasInvalidationPending &&
                            coverage.observedCalibrateSeq > coverage.coveredCalibrateSeq
                        Triple(t, epoch, calOnly)
                    }
                    try {
                        val result = fetch(current, callEpoch, previous, calibrationOnly, invalidate, requestImmediateRefresh)
                        ensureActive()
                        val (accepted, followUp) = synchronized(lock) {
                            if (!coverage.canPublish(token)) {
                                false to false
                            } else {
                                coverage = coverage.completeRead(token)
                                true to coverage.needsFollowUp
                            }
                        }
                        if (accepted) {
                            previous = result
                            if (followUp) requestFollowUp()
                        }
                    } catch (failure: Exception) {
                        ensureActive()
                        val stillCurrent = synchronized(lock) { coverage.canPublish(token) }
                        if (stillCurrent) onFailure(current, failure)
                    }
                }
                requestImmediateRefresh = scheduler::requestImmediateRefresh
                requestFollowUp = scheduler::requestRefresh
                launch(start = CoroutineStart.UNDISPATCHED) {
                    source.observe(scopeOf(current)).collect { signal ->
                        val shouldRefresh = synchronized(lock) {
                            when (signal) {
                                is CatalogSlotSignal.Ready -> {
                                    val prevGen = coverage.connectionGen
                                    coverage = coverage.onReady(signal.connectionGen)
                                    val advanced = signal.connectionGen > prevGen
                                    if (advanced) epoch++
                                    coverage.needsFollowUp
                                }
                                CatalogSlotSignal.Changed -> {
                                    coverage = coverage.onSignal(SlotSignalKind.Changed)
                                    epoch++
                                    true
                                }
                                CatalogSlotSignal.Calibrate -> {
                                    coverage = coverage.onSignal(SlotSignalKind.Calibrate)
                                    epoch++
                                    true
                                }
                                CatalogSlotSignal.ResyncAll -> {
                                    coverage = coverage.onSignal(SlotSignalKind.ResyncAll)
                                    epoch++
                                    true
                                }
                            }
                        }
                        if (shouldRefresh) scheduler.requestRefresh()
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
