package io.github.stream29.kodex.cli.rpc

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The opening caller owns failure until the first snapshot. The same collector then owns recovery. */
internal suspend fun <T> CoroutineScope.resilientRpcStateIn(
    name: String,
    getFlow: () -> Flow<T>,
    notifications: RpcReconnectNotifications,
    merge: (T, T) -> T = { _, incoming -> incoming },
): MutableStateFlow<T> {
    val first = CompletableDeferred<MutableStateFlow<T>>()
    val subscription = launch {
        var state: MutableStateFlow<T>? = null
        resilientRpcFlow(
            name,
            getFlow = {
                flow {
                    try {
                        getFlow().collect { snapshot ->
                            // Publish before crossing transformLatest's buffer: EOF may follow immediately.
                            val current = state
                            if (current == null) {
                                val initial = MutableStateFlow(snapshot)
                                state = initial
                                first.complete(initial)
                            } else {
                                current.update { merge(it, snapshot) }
                            }
                            emit(Unit)
                        }
                    } catch (cancelled: CancellationException) {
                        if (notifications.authenticationExpired.value == null) first.completeExceptionally(cancelled)
                        throw cancelled
                    }
                }
            },
            notifications = notifications,
            retry = { state != null && it.isRetryableRpcRead() },
            onInterrupted = { failure, _ -> first.completeExceptionally(failure) },
            onStopped = { first.completeExceptionally(it) },
        ).collect {}
    }
    subscription.invokeOnCompletion {
        first.completeExceptionally(it ?: IllegalStateException("$name closed before its first snapshot"))
    }
    return try {
        first.await()
    } catch (failure: Throwable) {
        subscription.cancel()
        throw failure
    }
}
