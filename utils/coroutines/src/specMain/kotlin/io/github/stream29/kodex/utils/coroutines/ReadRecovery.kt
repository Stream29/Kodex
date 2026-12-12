package io.github.stream29.kodex.utils.coroutines

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Observes failed reads and invokes [retry] for the exact current failure after bounded backoff
 * or immediately when the core recovers. A null failure resets the backoff.
 * Never use this for writes with an unknown outcome.
 */
public expect suspend fun <F : Any> observeReadRecovery(
    failures: Flow<F?>,
    recoverySignal: StateFlow<Long>?,
    coreReady: StateFlow<Boolean>?,
    isRetryable: (F) -> Boolean,
    retry: suspend (F) -> Unit,
): Unit
