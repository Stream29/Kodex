package io.github.stream29.kodex.utils.processclient

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope

/**
 * Starts one session on [dispatcher] under this client scope. [acquire] must bind
 * the session to the client, not the temporary acquisition coroutine. Its argument
 * lets an independent exit observer wait for delivery; never await it in [acquire].
 * Set [nestedProcess] only for an adapter acquiring a [ProcessClient] session:
 * withdrawal also cancels that in-flight acquisition, not the long-lived client.
 *
 * Until the caller acknowledges delivery the owner runs [rollback] on an acquired
 * but undelivered session, non-cancellably. Rollback must wait for actual release.
 * @throws IllegalStateException if the client scope has no Job.
 * @throws CancellationException if delivery is cancelled and startup did not otherwise fail.
 * @throws Throwable if startup fails, even after caller cancellation. Distinct rollback
 * failures are suppressed on the primary failure.
 */
@NativeProcessAdapterApi
public expect suspend fun <S : Any> CoroutineScope.acquireProcessAdapterSession(
    dispatcher: CoroutineDispatcher,
    nestedProcess: Boolean,
    acquire: suspend (awaitHandoff: suspend () -> Unit) -> S,
    rollback: suspend ProcessCleanup.(S) -> Unit,
): S

/** Returns the current acquisition delivery confirmation job, if running inside [acquireProcessAdapterSession]. */
@NativeProcessAdapterApi
public expect suspend fun currentDeliveryAckJob(): kotlinx.coroutines.Job?

/** Single-writer failure accumulator for one process cleanup, optionally seeded with [primary]. */
@NativeProcessAdapterApi
public expect class ProcessCleanup(primary: Throwable? = null) {
    /** The first failure, or null if all steps succeeded. Read after the writer finishes. */
    public val failure: Throwable?

    /** Keeps the first failure and suppresses subsequent distinct failures on it. */
    public fun record(next: Throwable)

    /** Runs one step, recording any thrown failure. Returns whether this step succeeded. */
    public inline fun attempt(action: () -> Unit): Boolean
}
