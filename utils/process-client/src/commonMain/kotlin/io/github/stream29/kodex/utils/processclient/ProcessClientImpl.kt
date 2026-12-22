@file:OptIn(NativeProcessAdapterApi::class)

package io.github.stream29.kodex.utils.processclient

import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds

internal expect class PlatformProcessClient(
    scope: CoroutineScope,
) : ProcessClient {
    override val coroutineContext: CoroutineContext

    /** Starts [command] without inserting a shell between the caller and child process. */
    override suspend fun start(command: ProcessCommand): ProcessSession

    override fun close()
}

public actual fun CoroutineScope.ProcessClient(): ProcessClient {
    return PlatformProcessClient(supervisorChildScope())
}

internal fun CoroutineScope.requireOpen() {
    if (!isActive) throw ProcessException("Process client is closed.")
}

@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun CoroutineScope.acquireProcessSession(
    dispatcher: CoroutineDispatcher,
    acquire: suspend () -> ProcessSession,
): ProcessSession {
    requireOpen()
    return acquireProcessAdapterSession(dispatcher, nestedProcess = false, acquire = { acquire() }) { session ->
        attempt { session.closeAndJoin() }
        attempt {
            withTimeout(6.seconds) { session.exitCode.join() }
            session.exitCode.getCompletionExceptionOrNull()?.let { throw it }
        }
    }
}

// Only the temporary pipe adapter guard carries this. The inner start returns
// (or throws) before the outer guard settles the same cleanup result.
private class OuterRollback(val cleanup: ProcessCleanup) : CoroutineContext.Element {
    companion object Key : CoroutineContext.Key<OuterRollback>
    override val key get() = Key
}

// The owner holds the session until the caller acknowledges it. Cancelling the
// caller cancels its child ack even if its dispatcher cannot resume start().
@NativeProcessAdapterApi
@OptIn(DelicateCoroutinesApi::class)
public actual suspend fun <S : Any> CoroutineScope.acquireProcessAdapterSession(
    dispatcher: CoroutineDispatcher,
    nestedProcess: Boolean,
    acquire: suspend (awaitHandoff: suspend () -> Unit) -> S,
    rollback: suspend ProcessCleanup.(S) -> Unit,
): S {
    val ownerJob = coroutineContext.job
    val caller = currentCoroutineContext()
    val ack = Job(caller[Job])
    val registered = CompletableDeferred<Job>()
    val startResult = CompletableDeferred<Result<S>>()
    val releaseResult = CompletableDeferred<Result<Unit>>()
    val cleanup = ProcessCleanup()
    val context = if (nestedProcess) dispatcher + OuterRollback(cleanup) else dispatcher
    var guard: Job? = null
    try {
        guard = launch(context, start = CoroutineStart.ATOMIC) {
            val guardJob = coroutineContext.job
            if (!registered.complete(guardJob)) return@launch
            // This job is the caller of the nested start. Cancelling it withdraws
            // the inner ack even while this dispatcher has not resumed us.
            val withdrawal = if (nestedProcess) ack.invokeOnCompletion { cause ->
                if (cause != null) guardJob.cancel()
            } else null
            val started = try {
                runCatching {
                    guardJob.ensureActive()
                    ownerJob.ensureActive()
                    caller.ensureActive()
                    acquire {
                        ack.join()
                        if (ack.isCancelled) throw CancellationException("Process session was not delivered.")
                    }
                }
            } finally {
                withdrawal?.dispose()
            }
            val session = started.getOrNull()
            try {
                startResult.complete(started)
                if (session != null) ack.join()
            } finally {
                withContext(NonCancellable) {
                    cleanup.attempt { ack.cancelAndJoin() }
                    if (session != null && ack.isCancelled) {
                        cleanup.attempt { cleanup.rollback(session) }
                    }
                    releaseResult.complete(cleanup.result())
                }
            }
        }

        val session = startResult.await().getOrThrow()
        caller.ensureActive()
        ownerJob.ensureActive()
        // complete() can race cancellation while the final state is being sealed.
        if (ack.complete() && ack.isCompleted && !ack.isCancelled) return session
        throw CancellationException("Process session handoff was cancelled.")
    } catch (failure: Throwable) {
        ack.cancel()
        // launch may throw after attaching the guard. Only skip the join if
        // we close registration before the guard can enter acquisition.
        if (guard == null && registered.completeExceptionally(failure)) throw failure
        throw withContext(NonCancellable) {
            (guard ?: registered.await()).join()
            val startFailure = startResult.await().exceptionOrNull()
            val primary = if (failure is CancellationException &&
                startFailure != null && startFailure !is CancellationException
            ) {
                startFailure
            } else {
                failure
            }
            releaseResult.await().exceptionOrNull()?.let { releaseFailure ->
                val outer = caller[OuterRollback]
                if (primary is CancellationException && outer != null) outer.cleanup.record(releaseFailure)
                else primary.suppressOnce(releaseFailure)
            }
            primary
        }
    }
}

private fun Throwable.suppressOnce(next: Throwable) {
    if (next !== this && suppressedExceptions.none { it === next } && next.suppressedExceptions.none { it === this }) {
        addSuppressed(next)
    }
}

@NativeProcessAdapterApi
public actual class ProcessCleanup actual constructor(primary: Throwable?) {
    private var firstFailure = primary
    public actual val failure: Throwable? get() = firstFailure

    public actual fun record(next: Throwable) {
        val first = firstFailure
        if (first == null) firstFailure = next else first.suppressOnce(next)
    }

    public actual inline fun attempt(action: () -> Unit): Boolean = try {
        action()
        true
    } catch (next: Throwable) {
        record(next)
        false
    }

    internal fun result(): Result<Unit> = failure?.let { Result.failure(it) } ?: Result.success(Unit)
}
