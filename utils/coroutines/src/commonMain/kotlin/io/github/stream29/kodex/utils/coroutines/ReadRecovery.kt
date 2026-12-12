package io.github.stream29.kodex.utils.coroutines

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random

public actual suspend fun <F : Any> observeReadRecovery(
    failures: Flow<F?>,
    recoverySignal: StateFlow<Long>?,
    coreReady: StateFlow<Boolean>?,
    isRetryable: (F) -> Boolean,
    retry: suspend (F) -> Unit,
) {
    var nextWait = 1_000L
    var seenEpoch = recoverySignal?.value
    failures.distinctUntilChanged().collectLatest { failure ->
        if (failure == null || !isRetryable(failure)) {
            nextWait = 1_000L
            seenEpoch = recoverySignal?.value
            return@collectLatest
        }
        val ready = coreReady
        if (ready?.value == false) {
            ready.first { it }
        } else {
            val wait = (nextWait * Random.nextDouble(0.8, 1.2)).toLong().coerceAtMost(15_000L)
            withTimeoutOrNull(wait) {
                merge(
                    (recoverySignal ?: flowOf(seenEpoch)).dropWhile { it == seenEpoch },
                    (ready ?: flowOf(true)).dropWhile { it }.firstReadyAfterLoss(),
                ).first()
            }
            if (ready?.value == false) ready.first { it }
        }
        seenEpoch = recoverySignal?.value
        nextWait = (nextWait * 2).coerceAtMost(15_000L)
        retry(failure)
    }
}

private fun Flow<Boolean>.firstReadyAfterLoss(): Flow<Boolean> = dropWhile { !it }
