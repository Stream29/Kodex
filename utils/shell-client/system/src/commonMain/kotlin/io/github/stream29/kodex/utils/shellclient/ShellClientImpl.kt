@file:OptIn(io.github.stream29.kodex.utils.processclient.NativeProcessAdapterApi::class)

package io.github.stream29.kodex.utils.shellclient

import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.utils.processclient.ProcessCleanup
import io.github.stream29.kodex.utils.processclient.acquireProcessAdapterSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlin.coroutines.CoroutineContext

internal expect class PlatformShellClient(
    scope: CoroutineScope,
) : CoroutineScope, AutoCloseable {
    override val coroutineContext: CoroutineContext

    suspend fun start(command: RawProcessCommand): ProcessSession

    override fun close()
}

public actual fun CoroutineScope.ShellClient(): ShellClient {
    return SystemShellClient(PlatformShellClient(supervisorChildScope()))
}

internal fun CoroutineScope.requireOpen() {
    if (!isActive) throw ProcessException("Shell client is closed.")
}

internal suspend fun CoroutineScope.acquireShellSession(
    dispatcher: CoroutineDispatcher,
    pipe: Boolean,
    acquire: suspend (awaitHandoff: suspend () -> Unit) -> StartedShellSession,
): ProcessSession {
    requireOpen()
    return acquireProcessAdapterSession(dispatcher, nestedProcess = pipe, acquire = acquire) { rollback(it) }
}

internal interface StartedShellSession : ProcessSession {
    val cleanupJob: Job
    val cleanup: ProcessCleanup
    val rawExitFailure: Throwable? get() = null
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun Deferred<*>.completedFailure(): Throwable? = if (isCompleted) getCompletionExceptionOrNull() else null

// A close or second wait can report the very same failure again. Keep it at
// the root before collecting later failures, never underneath one of them.
// Cancellation, in contrast, may be shared by several sessions.
internal fun ProcessCleanup.recordNonCancellation(failure: Throwable?) {
    if (failure != null && failure !is CancellationException) record(failure)
}

// A cancelled owner can complete the new SupervisorJob before its first child
// attaches. Join the actual cleanup coroutine even in that case.
internal suspend fun ProcessCleanup.rollback(session: StartedShellSession) {
    attempt { session.scope.cancel() }
    attempt { session.cleanupJob.join() }
    attempt { session.scope.coroutineContext.job.join() }
    val primary = session.exitCode.completedFailure()
    if (primary != null && primary !is CancellationException) {
        record(primary) // Already carries this session's cleanup failure.
    } else {
        session.cleanup.failure?.let(::record)
    }
    // Exit observation and raw release can fail independently.
    recordNonCancellation(session.rawExitFailure?.takeUnless { it === session.cleanup.failure })
}
