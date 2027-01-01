package io.github.stream29.kodex.utils.coroutines

import kotlinx.coroutines.CompletableDeferred
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Secret-free, non-cancellation signal thrown when primary storage fences an outdated
 * application version (`SQLSTATE KD426`).
 */
public class StorageHandoff : RuntimeException("Storage write rejected: upgrade required.")

/**
 * Coroutine-local fence latch set before cancellation replaces a primary-pool JDBC failure
 * during a concurrent cancel race, so `finally` blocks skip external settlement or second writes
 * while still propagating [kotlinx.coroutines.CancellationException].
 */
public class StorageHandoffObserver : AbstractCoroutineContextElement(Key) {
    private val signal = CompletableDeferred<Unit>()

    public val observed: Boolean
        get() = signal.isCompleted

    public fun markObserved() {
        signal.complete(Unit)
    }

    public companion object Key : CoroutineContext.Key<StorageHandoffObserver>
}
