@file:OptIn(io.github.stream29.kodex.utils.processclient.NativeProcessAdapterApi::class)

package io.github.stream29.kodex.utils.shellclient

import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.utils.processclient.NativeManagedProcessHandle
import io.github.stream29.kodex.utils.processclient.NativeProcessTeardownKind
import io.github.stream29.kodex.utils.processclient.ProcessCleanup
import io.github.stream29.kodex.utils.processclient.acquireProcessAdapterSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

internal expect class PlatformShellClient(
    scope: CoroutineScope,
) : CoroutineScope, AutoCloseable {
    override val coroutineContext: CoroutineContext

    suspend fun start(
        command: RawProcessCommand,
        operand: String? = null,
        sessionParent: CoroutineScope = this,
        scriptObservation: ShellScriptObservation? = null,
    ): ProcessSession

    override fun close()
}

public actual fun CoroutineScope.ShellClient(): HostShellClient {
    return SystemShellClient(PlatformShellClient(supervisorChildScope()))
}

internal fun CoroutineScope.requireOpen() {
    if (!isActive) throw ProcessException("Shell client is closed.")
}

internal suspend fun CoroutineScope.acquireShellSession(
    dispatcher: CoroutineDispatcher,
    pipe: Boolean,
    sessionParent: CoroutineScope = this,
    acquire: suspend (
        sessionScope: CoroutineScope,
        sessionJob: CompletableJob,
        awaitHandoff: suspend () -> Unit,
    ) -> StartedShellSession,
): ProcessSession {
    requireOpen()
    val sessionJob = SupervisorJob(sessionParent.coroutineContext.job)
    val sessionScope = CoroutineScope(sessionParent.coroutineContext + sessionJob)
    val acquisitionDone = CompletableDeferred<Unit>()
    val acquisitionGuard = try {
        sessionScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                acquisitionDone.await()
            } finally {
                withContext(NonCancellable) {
                    acquisitionDone.await()
                }
            }
        }
    } catch (registrationFailure: Throwable) {
        sessionJob.cancel()
        throw registrationFailure
    }

    try {
        return acquireProcessAdapterSession(
            dispatcher = dispatcher,
            nestedProcess = pipe,
            acquire = { awaitHandoff ->
                try {
                    sessionJob.ensureActive()
                    acquire(sessionScope, sessionJob, awaitHandoff)
                } finally {
                    acquisitionDone.complete(Unit)
                }
            },
            rollback = { rollback(it) },
        )
    } catch (failure: Throwable) {
        sessionJob.cancel(failure as? CancellationException)
        acquisitionDone.complete(Unit)
        withContext(NonCancellable) {
            acquisitionGuard.join()
            sessionJob.join()
        }
        throw failure
    } finally {
        acquisitionDone.complete(Unit)
    }
}

internal inline fun ProcessCleanup.attemptObserved(
    observation: ShellScriptObservation?,
    step: String,
    action: () -> Unit,
): Boolean = try {
    action()
    true
} catch (next: Throwable) {
    observation?.recordFailure(step, next)
    record(next)
    false
}

internal interface StartedShellSession : ProcessSession {
    val cleanupJob: Job
    val cleanup: ProcessCleanup
    val releaseFailure: Throwable? get() = null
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

private fun ProcessCleanup.recordCleanupError(
    error: Throwable?,
    expectedCancellation: CancellationException?,
    visited: MutableList<Throwable> = mutableListOf(),
) {
    if (error == null || visited.any { it === error }) return
    visited.add(error)
    if (error is CancellationException && error === expectedCancellation) {
        for (suppressed in error.suppressedExceptions) {
            recordCleanupError(suppressed, expectedCancellation, visited)
        }
    } else {
        record(error)
    }
}

internal fun NativeManagedProcessHandle.claimTermination(): Boolean {
    if (isExitDeadlineExpired()) {
        requestDeadlineCheck()
        return true
    }
    return requestTerminate(null).kind != NativeProcessTeardownKind.Natural
}

// The acquisition guard is itself a child of the session. During construction
// only wait for the cleanup job; the outer catch joins the whole scope later.
internal suspend fun ProcessCleanup.rollback(session: StartedShellSession, joinSession: Boolean = true) {
    if (session is NativeManagedProcessHandle) attempt { session.claimTermination() }
    attempt { session.scope.cancel() }
    attempt { session.cleanupJob.join() }
    if (joinSession) attempt { session.scope.coroutineContext.job.join() }
    val primary = session.exitCode.completedFailure()
    recordNonCancellation(primary)
    val release = session.releaseFailure ?: session.cleanup.failure
    recordCleanupError(release, primary as? CancellationException)
    // Exit observation and raw release can fail independently.
    recordNonCancellation(session.rawExitFailure?.takeUnless { it === release })
}
