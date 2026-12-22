package io.github.stream29.kodex.utils.processclient

import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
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

// The owner holds the session until the caller acknowledges it. Cancelling the
// caller cancels its child ack even if its dispatcher cannot resume start().
@OptIn(DelicateCoroutinesApi::class)
internal suspend fun CoroutineScope.acquireProcessSession(
    dispatcher: CoroutineDispatcher,
    acquire: suspend () -> ProcessSession,
): ProcessSession {
    requireOpen()
    val ownerJob = coroutineContext.job
    val caller = currentCoroutineContext()
    val ack = Job(caller[Job])
    val registered = CompletableDeferred<Job>()
    val startResult = CompletableDeferred<Result<ProcessSession>>()
    val releaseResult = CompletableDeferred<Result<Unit>>()
    var guard: Job? = null
    try {
        guard = launch(dispatcher, start = CoroutineStart.ATOMIC) {
            val guardJob = coroutineContext.job
            if (!registered.complete(guardJob)) return@launch
            val started = runCatching {
                guardJob.ensureActive()
                ownerJob.ensureActive()
                caller.ensureActive()
                acquire()
            }
            val session = started.getOrNull()
            try {
                startResult.complete(started)
                if (session != null) ack.join()
            } finally {
                withContext(NonCancellable) {
                    val cleanup = ProcessCleanup()
                    cleanup.attempt { ack.cancelAndJoin() }
                    if (session != null && ack.isCancelled) {
                        cleanup.attempt { session.closeAndJoin() }
                        cleanup.attempt { withTimeout(6.seconds) { session.exitCode.await() } }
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
            releaseResult.await().exceptionOrNull()?.let { primary.suppressOnce(it) }
            primary
        }
    }
}

private fun Throwable.suppressOnce(next: Throwable) {
    if (next !== this && suppressedExceptions.none { it === next }) addSuppressed(next)
}

internal class ProcessCleanup(private var failure: Throwable? = null) {
    fun record(next: Throwable) {
        val first = failure
        if (first == null) failure = next else first.suppressOnce(next)
    }

    inline fun attempt(action: () -> Unit) {
        try {
            action()
        } catch (next: Throwable) {
            record(next)
        }
    }

    fun result(): Result<Unit> = failure?.let { Result.failure(it) } ?: Result.success(Unit)
}
