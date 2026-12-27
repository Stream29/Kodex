package io.github.stream29.kodex.app.sessioncatalog.contract

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlin.time.Duration

public interface ObservedQuerySlot<Q : Any, R> : AutoCloseable {
    public fun retry(): Unit
    public fun refresh(): Unit
}

public expect fun <Q : Any, R> observeQuery(
    scope: CoroutineScope,
    query: Flow<Q?>,
    revisions: SharedFlow<Long>,
    trailingWindow: Duration = Duration.ZERO,
    onFailure: suspend (Q, Throwable) -> Unit,
    fetch: suspend (query: Q, invalidationEpoch: Long, previous: R?) -> R,
): ObservedQuerySlot<Q, R>

public expect fun <Q : Any, R> observeScopedQuery(
    scope: CoroutineScope,
    query: Flow<Q?>,
    source: CatalogInvalidationSource,
    scopeOf: (Q) -> CatalogScope,
    trailingWindow: Duration = Duration.ZERO,
    onFailure: suspend (Q, Throwable) -> Unit,
    fetch: suspend (query: Q, invalidationEpoch: Long, previous: R?, isCalibrationOnly: Boolean) -> R,
): ObservedQuerySlot<Q, R>
