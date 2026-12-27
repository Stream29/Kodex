@file:OptIn(io.github.stream29.kodex.utils.processclient.NativeProcessAdapterApi::class)

package io.github.stream29.kodex.utils.shellclient

import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.utils.processclient.NativeManagedProcessHandle
import io.github.stream29.kodex.utils.processclient.NativeProcessTeardownKind
import io.github.stream29.kodex.utils.processclient.ProcessCleanup
import io.github.stream29.kodex.utils.processclient.acquireProcessAdapterSession
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile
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
    val sessionJob = ShellOwner(sessionParent.coroutineContext.job)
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

// Job.invokeOnCompletion runs after isCancelled becomes observable. Attach the adapter,
// not its private supervisor, so that parent cancellation also enters before that transition.
@Suppress("DEPRECATION_ERROR")
@OptIn(
    kotlinx.coroutines.InternalCoroutinesApi::class,
    kotlinx.coroutines.InternalForInheritanceCoroutinesApi::class,
    ExperimentalCoroutinesApi::class,
)
internal class ShellOwner private constructor(
    parentJob: Job, private val life: CompletableJob,
) : CompletableJob by life, kotlinx.coroutines.ChildJob {
    constructor(parentJob: Job) : this(parentJob, SupervisorJob())

    // A temporary script exposes the outer owner but publishes the inner session's code.
    val settlement: ShellSettlement = (parentJob as? ShellOwner)?.settlement ?: ShellSettlement()
    @Volatile
    private var link: kotlinx.coroutines.ChildHandle? = null

    init {
        parentJob.start()
        link = parentJob.attachChild(this)
        life.invokeOnCompletion {
            link?.dispose()
            link = null
        }
    }

    override val parent: Job? get() = link?.parent

    override fun cancel(cause: CancellationException?) {
        val reason = cause ?: CancellationException("Shell session was cancelled.")
        settlement.reject(reason)
        life.cancel(reason)
    }

    // Do not delegate the old Job ABI directly to life either.
    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    override fun cancel() = cancel(null as CancellationException?)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    override fun cancel(cause: Throwable?): Boolean {
        cancel(cause as? CancellationException ?: CancellationException("Shell session was cancelled.", cause))
        return true
    }

    override fun parentCancelled(parentJob: kotlinx.coroutines.ParentJob) {
        cancel(parentJob.getChildJobCancellationCause())
    }

    override fun completeExceptionally(exception: Throwable): Boolean {
        settlement.reject(exception)
        return life.completeExceptionally(exception)
    }

    // Keep context lookup, parent.children and child.parent on this same cancellation entry.
    override fun <E : CoroutineContext.Element> get(key: CoroutineContext.Key<E>): E? =
        super<kotlinx.coroutines.ChildJob>.get(key)
    override fun <R> fold(initial: R, operation: (R, CoroutineContext.Element) -> R): R = operation(initial, this)
    override fun plus(context: CoroutineContext): CoroutineContext = super<kotlinx.coroutines.ChildJob>.plus(context)
    override fun minusKey(key: CoroutineContext.Key<*>): CoroutineContext = super<kotlinx.coroutines.ChildJob>.minusKey(key)

    override fun attachChild(child: kotlinx.coroutines.ChildJob): kotlinx.coroutines.ChildHandle {
        return ShellChildHandle(this, life.attachChild(child))
    }
}

@Suppress("DEPRECATION_ERROR")
@OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)
private class ShellChildHandle(
    private val owner: Job,
    private val handle: kotlinx.coroutines.ChildHandle,
) : kotlinx.coroutines.ChildHandle by handle {
    override val parent: Job? get() = handle.parent?.let { owner }
}

// exitCode is itself a Job. A child attached during a success commit would move
// its final transition out of the gate to the last child's completion thread.
@Suppress("DEPRECATION_ERROR")
@OptIn(kotlinx.coroutines.InternalCoroutinesApi::class, kotlinx.coroutines.InternalForInheritanceCoroutinesApi::class)
private class ShellResult(
    private val result: Deferred<Int>,
    private val gate: SynchronizedObject,
) : Deferred<Int> by result {
    override fun <E : CoroutineContext.Element> get(key: CoroutineContext.Key<E>): E? = super<Deferred>.get(key)
    override fun <R> fold(initial: R, operation: (R, CoroutineContext.Element) -> R): R = operation(initial, this)
    override fun plus(context: CoroutineContext): CoroutineContext = super<Deferred>.plus(context)
    override fun minusKey(key: CoroutineContext.Key<*>): CoroutineContext = super<Deferred>.minusKey(key)
    override fun attachChild(child: kotlinx.coroutines.ChildJob): kotlinx.coroutines.ChildHandle =
        synchronized(gate) { ShellChildHandle(this, result.attachChild(child)) }
}

// Cancellation reserves the original cause before the owner becomes cancelled. Success
// cannot expose a gap between its authorization and publication on the actual Deferred.
internal class ShellSettlement {
    private val gate = SynchronizedObject()
    private val published = CompletableDeferred<Int>()
    val code: Deferred<Int> = ShellResult(published, gate)
    private val rejected = CompletableDeferred<Unit>()
    @Volatile
    private var primary: Throwable? = null
    val failure: Throwable? get() = primary ?: published.completedFailure()

    fun reject(cause: Throwable): Boolean {
        if (published.isCompleted) return false
        synchronized(gate) {
            if (primary != null || published.isCompleted) return false
            primary = cause
        }
        rejected.complete(Unit)
        return true
    }

    fun publishFailure(cause: Throwable) {
        published.completeExceptionally(cause)
    }

    suspend fun finish(drainedCode: Int?): Throwable? {
        if (drainedCode == null) {
            primary?.let { publishFailure(it) }
            return failure
        }
        while (true) {
            val child = synchronized(gate) {
                if (primary != null || published.isCompleted) return@synchronized null
                published.children.firstOrNull().also {
                    if (it == null) published.complete(drainedCode)
                }
            } ?: break
            // Only children of the result itself matter, never session children awaiting it.
            select<Unit> {
                child.onJoin { }
                rejected.onAwait { }
            }
        }
        primary?.let { publishFailure(it) }
        if (!published.isCompleted) withContext(NonCancellable) { published.join() }
        return published.completedFailure()
    }
}

@OptIn(ExperimentalCoroutinesApi::class, kotlinx.coroutines.InternalCoroutinesApi::class)
internal class ShellExit(private val owner: Job, private val output: MutableStdoutBuffer) {
    private val settlement = (owner as ShellOwner).settlement
    val code: Deferred<Int> get() = settlement.code
    val failure: Throwable? get() = settlement.failure

    // An earlier synchronous handler can hold up propagation anywhere in the chain,
    // including the script's public outer scope. Check the session itself last.
    private fun cancellation(): CancellationException? {
        var parent = owner.parent
        while (parent != null) {
            if (parent.isCancelled) return parent.getCancellationException()
            parent = parent.parent
        }
        return if (owner.isCancelled) owner.getCancellationException() else null
    }

    fun reject(cause: Throwable): Boolean {
        val primary = cancellation() ?: cause
        return settlement.reject(primary) && primary === cause
    }

    /** Explicit termination freezes bytes but leaves observation of the exit code to the owner. */
    fun freezeForClose(managed: NativeManagedProcessHandle? = null) {
        if (output !is InteractiveStdout) return
        cancellation()?.let { reject(it) }
        // A reactor decision can precede delivery of abnormalDecision to the observer.
        managed?.checkDeliverable()?.let { decided ->
            if (decided.reason != null || decided.kind == NativeProcessTeardownKind.TimedOut) {
                reject(decided.reason ?: ProcessException("Process timed out after exit."))
            }
        }
        output.freeze(incomplete = failure != null)
    }

    // A synchronous failure can re-enter the first finisher's onSeal callback. In that
    // case the non-cancellable cleanup path will publish after the callback returns.
    fun fail(cause: Throwable): Throwable? {
        reject(cause)
        val primary = failure ?: return null
        output.freeze(incomplete = true)
        if (output !is InteractiveStdout || output.seal.value != null) {
            settlement.publishFailure(primary)
        }
        return primary
    }

    suspend fun publish(drainedCode: Int? = null): Throwable? {
        cancellation()?.let { reject(it) }
        if (failure != null) output.freeze(incomplete = true) else output.signalTerminal()
        // A concurrent close may own first seal and still be notifying its handler.
        if (output is InteractiveStdout && output.seal.value == null) output.seal.first { it != null }

        cancellation()?.let { reject(it) }
        return settlement.finish(drainedCode)
    }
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
