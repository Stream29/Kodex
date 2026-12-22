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

/**
 * Starts one raw pipe process owned by [owner] using [prefix] plus an optional trailing [operand].
 *
 * [owner] must be a managed long-lived scope with a `Job` (supply a `SupervisorJob` when sibling
 * isolation is required); this function does not create, cancel, or join [owner]. Reads
 * [ProcessStartObservation] from the caller coroutine context. Only `null` omits the trailing
 * operand (an ordinary empty argument is `""` on POSIX/JVM, or the pre-encoded empty argument on
 * Windows). On POSIX and JVM, [operand] is delivered as one literal argument; on Windows MinGW it
 * is appended verbatim after a single space following the encoded [prefix], so the adapter must
 * pass an already-encoded single trailing segment.
 *
 * If delivery fails or is cancelled after acquiring any resource whose rollback cannot be
 * confirmed, [ProcessRollbackUnconfirmed] is attached in the thrown exception graph. Absence of
 * that marker means no resource was acquired or rollback was confirmed.
 *
 * @throws IllegalArgumentException when [operand] contains NUL.
 * @throws ProcessException when [owner] is closed or process creation fails.
 * @throws CancellationException when startup or handoff is cancelled.
 */
@NativeProcessAdapterApi
public expect suspend fun startPlatformPipe(
    owner: CoroutineScope,
    prefix: ProcessCommand,
    operand: String?,
): ProcessSession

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
