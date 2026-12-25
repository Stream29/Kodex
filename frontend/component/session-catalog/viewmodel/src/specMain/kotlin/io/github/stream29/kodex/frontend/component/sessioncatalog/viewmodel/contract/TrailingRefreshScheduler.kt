package io.github.stream29.kodex.frontend.component.sessioncatalog.viewmodel.contract

import kotlinx.coroutines.CoroutineScope
import kotlin.time.Duration

/**
 * Single-flight trailing-coalescing refresh controller owned by one lifecycle scope.
 *
 * The first eligible read starts immediately without waiting for the trailing window. Signals
 * arriving while a read is in flight mark state dirty without cancelling or overlapping the active
 * read. After completion, or after an idle ordinary invalidation, at most one trailing read runs
 * once the fixed window elapses; forced refreshes skip waiting without preempting an in-flight
 * read.
 */
public interface TrailingRefreshScheduler : AutoCloseable {
    /** Marks the current snapshot dirty under the normal trailing window. */
    public fun requestRefresh(): Unit

    /** Requests an immediate refresh when idle, or right after the in-flight read completes. */
    public fun requestImmediateRefresh(): Unit

    /**
     * Updates whether normal refreshes are eligible to run. Becoming active while dirty flushes
     * pending dirtiness immediately without waiting for the trailing window.
     */
    public fun setRefreshEnabled(active: Boolean): Unit

    override fun close(): Unit
}

public expect fun createTrailingRefreshScheduler(
    scope: CoroutineScope,
    window: Duration,
    initialActive: Boolean = true,
    initialDirty: Boolean = false,
    onRefresh: suspend () -> Unit,
): TrailingRefreshScheduler
