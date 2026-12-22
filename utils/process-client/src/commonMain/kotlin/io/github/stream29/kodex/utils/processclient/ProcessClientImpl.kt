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
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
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
    observation: ProcessStartObservation? = null,
    acquire: suspend () -> ProcessSession,
): ProcessSession {
    requireOpen()
    val callerObservation = observation ?: currentCoroutineContext()[ProcessStartObservation]
    return acquireProcessAdapterSession(dispatcher, nestedProcess = false, acquire = { acquire() }) { session ->
        val closed = attemptObserved(callerObservation, "process.rollbackCloseAndJoin") {
            session.closeAndJoin()
        }
        val exited = attemptObserved(callerObservation, "process.rollbackExitAwait") {
            withTimeout(6.seconds) { session.exitCode.join() }
            session.exitCode.getCompletionExceptionOrNull()?.let { throw it }
            callerObservation?.confirmExited()
        }
        if (!closed || !exited) {
            record(ProcessRollbackUnconfirmed("Process session rollback or exit could not be confirmed."))
        }
    }
}

private const val SyntheticHandoffCancelMessage = "Process session handoff was cancelled."

// Only the temporary pipe adapter guard carries this. The inner start returns
// (or throws) before the outer guard settles the same cleanup result.
private class OuterRollback(val cleanup: ProcessCleanup) : CoroutineContext.Element {
    companion object Key : CoroutineContext.Key<OuterRollback>
    override val key get() = Key
}

private class DeliveryAckElement(val ack: Job) : CoroutineContext.Element {
    companion object Key : CoroutineContext.Key<DeliveryAckElement>
    override val key get() = Key
}

@NativeProcessAdapterApi
public actual suspend fun currentDeliveryAckJob(): Job? = currentCoroutineContext()[DeliveryAckElement]?.ack

// The owner holds the session until the caller acknowledges it. Cancelling the
// caller cancels its child ack even if its dispatcher cannot resume start().
@NativeProcessAdapterApi
@OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
public actual suspend fun <S : Any> CoroutineScope.acquireProcessAdapterSession(
    dispatcher: CoroutineDispatcher,
    nestedProcess: Boolean,
    acquire: suspend (awaitHandoff: suspend () -> Unit) -> S,
    rollback: suspend ProcessCleanup.(S) -> Unit,
): S {
    val ownerJob = coroutineContext.job
    val caller = currentCoroutineContext()
    val ack = Job(caller[Job])
    // Acknowledging ownership transfers rollback responsibility. Natural release must
    // additionally wait until the recipient's final liveness check has passed.
    val deliveredToCaller = CompletableDeferred<Unit>()
    val registered = CompletableDeferred<Job>()
    val startResult = CompletableDeferred<Result<S>>()
    val releaseResult = CompletableDeferred<Result<Unit>>()
    val cleanup = ProcessCleanup()
    val context = (if (nestedProcess) dispatcher + OuterRollback(cleanup) else dispatcher) + DeliveryAckElement(ack)
    var guard: Job? = null
    var delivered = false
    try {
        guard = launch(context, start = CoroutineStart.ATOMIC) {
            val guardJob = coroutineContext.job
            if (!registered.complete(guardJob)) return@launch
            // Cancel acquisition if the caller withdraws before start returns
            // (including during a POSIX startup handshake), not only nested pipes.
            val withdrawal = ack.invokeOnCompletion { cause ->
                if (cause != null) guardJob.cancel()
            }
            val started = try {
                runCatching {
                    guardJob.ensureActive()
                    ownerJob.ensureActive()
                    caller.ensureActive()
                    ack.ensureActive()
                    acquire { deliveredToCaller.await() }
                }
            } finally {
                withdrawal.dispose()
            }
            val session = started.getOrNull()
            val prePublishRejection = (session as? NativeManagedProcessHandle)?.checkDeliverable()
            val publishResult = if (prePublishRejection != null) {
                ack.cancel()
                Result.failure(prePublishRejection.reason ?: CancellationException(SyntheticHandoffCancelMessage))
            } else {
                started
            }
            var abnormal: NativeProcessTeardownDecision? = null
            try {
                startResult.complete(publishResult)
                if (session != null && prePublishRejection == null) {
                    abnormal = if (session is NativeManagedProcessHandle) {
                        select<NativeProcessTeardownDecision?> {
                            ack.onJoin { null }
                            session.abnormalDecision.onAwait { it }
                        }
                    } else {
                        ack.join()
                        null
                    }
                    if (abnormal != null) {
                        ack.cancel()
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    val abnormalReason = prePublishRejection?.reason ?: abnormal?.reason
                    if (abnormalReason != null && abnormalReason !is CancellationException) {
                        cleanup.record(abnormalReason)
                    }
                    cleanup.attempt { ack.cancelAndJoin() }
                    if (session != null && (ack.isCancelled || prePublishRejection != null)) {
                        deliveredToCaller.cancel()
                        cleanup.attempt { cleanup.rollback(session) }
                    }
                    releaseResult.complete(cleanup.result())
                }
            }
        }

        val session = startResult.await().getOrThrow()
        caller.ensureActive()
        ownerJob.ensureActive()
        if (session is NativeManagedProcessHandle) {
            session.checkDeliverable()?.let { rejected ->
                throw rejected.reason ?: CancellationException(SyntheticHandoffCancelMessage)
            }
        }
        // complete() can race cancellation while the final state is being sealed.
        if (ack.complete() && ack.isCompleted && !ack.isCancelled) {
            delivered = true
            try {
                caller.ensureActive()
                ownerJob.ensureActive()
                if (session is NativeManagedProcessHandle) {
                    session.checkDeliverable()?.let { rejected ->
                        throw rejected.reason ?: CancellationException(SyntheticHandoffCancelMessage)
                    }
                }
                deliveredToCaller.complete(Unit)
                return session
            } catch (failure: Throwable) {
                // ack completed normally -> recipient solely owns rollback; guard will not run rollback again.
                deliveredToCaller.cancel()
                throw withContext(NonCancellable) {
                    val recipientCleanup = ProcessCleanup()
                    recipientCleanup.attempt { recipientCleanup.rollback(session) }
                    guard.join()
                    val sealed = (session as? NativeManagedProcessHandle)?.checkDeliverable()
                    val primary = if (failure is CancellationException && failure.message == SyntheticHandoffCancelMessage) {
                        sealed?.reason ?: failure
                    } else failure
                    val merged = mutableListOf<Throwable>()
                    val seen = mutableListOf<Throwable>()
                    if (sealed?.reason !== primary) collectCleanupAttachments(sealed?.reason, merged, seen)
                    val releaseFailure = recipientCleanup.failure
                    if (releaseFailure !== primary) collectCleanupAttachments(releaseFailure, merged, seen)
                    if (failure !== primary) collectCleanupAttachments(failure, merged, seen)
                    val outer = caller[OuterRollback]
                    if (primary is CancellationException && outer != null) {
                        merged.forEach(outer.cleanup::record)
                        primary
                    } else {
                        attachCleanupFailures(primary, merged)
                    }
                }
            }
        }
        val sealedReason = (session as? NativeManagedProcessHandle)?.takeIf {
            it.abnormalDecision.isCompleted && it.abnormalDecision.getCompleted().kind == NativeProcessTeardownKind.TimedOut
        }?.abnormalDecision?.getCompleted()?.reason
        throw sealedReason ?: CancellationException(SyntheticHandoffCancelMessage)
    } catch (failure: Throwable) {
        if (delivered) throw failure
        ack.cancel()
        // launch may throw after attaching the guard. Only skip the join if
        // we close registration before the guard can enter acquisition.
        if (guard == null && registered.completeExceptionally(failure)) throw failure
        throw withContext(NonCancellable) {
            (guard ?: registered.await()).join()
            val started = startResult.await()
            val startFailure = started.exceptionOrNull()
            val managedSession = started.getOrNull() as? NativeManagedProcessHandle
            val sealedTimeout = managedSession?.takeIf {
                it.abnormalDecision.isCompleted && it.abnormalDecision.getCompleted().kind == NativeProcessTeardownKind.TimedOut
            }?.abnormalDecision?.getCompleted()?.reason
            val primary = when {
                failure is CancellationException && startFailure != null && startFailure !is CancellationException -> startFailure
                failure is CancellationException && failure.message == SyntheticHandoffCancelMessage && sealedTimeout != null -> sealedTimeout
                else -> failure
            }
            val merged = mutableListOf<Throwable>()
            val seen = mutableListOf<Throwable>()
            if (startFailure !== primary) collectCleanupAttachments(startFailure, merged, seen)
            if (sealedTimeout !== primary) collectCleanupAttachments(sealedTimeout, merged, seen)
            val releaseFailure = releaseResult.await().exceptionOrNull()
            if (releaseFailure !== primary) collectCleanupAttachments(releaseFailure, merged, seen)
            if (failure !== primary) collectCleanupAttachments(failure, merged, seen)

            val outer = caller[OuterRollback]
            if (primary is CancellationException && outer != null) {
                merged.forEach(outer.cleanup::record)
                primary
            } else {
                attachCleanupFailures(primary, merged)
            }
        }
    }
}

internal fun finalizeRollbackFailure(
    primary: Throwable,
    cleanupFailure: Throwable?,
    unconfirmed: Boolean,
    unconfirmedMessage: String,
): Throwable {
    val attachments = mutableListOf<Throwable>()
    val seen = mutableListOf<Throwable>()
    if (cleanupFailure != null && cleanupFailure !== primary) {
        collectCleanupAttachments(cleanupFailure, attachments, seen)
    }
    if (unconfirmed && !hasRollbackUnconfirmed(primary) && attachments.none(::hasRollbackUnconfirmed)) {
        attachments += ProcessRollbackUnconfirmed(unconfirmedMessage)
    }
    return attachCleanupFailures(primary, attachments)
}

private fun attachCleanupFailures(primary: Throwable, attachments: List<Throwable>): Throwable {
    if (attachments.isEmpty()) return primary
    val target = if (primary is CancellationException) {
        CancellationException(primary.message ?: "Process operation was cancelled.", primary)
    } else {
        primary
    }
    val hasMarker = hasRollbackUnconfirmed(target)
    var markerAdded = hasMarker
    for (attachment in attachments) {
        if (attachment is ProcessRollbackUnconfirmed) {
            if (markerAdded) continue
            markerAdded = true
        }
        target.suppressOnce(attachment)
    }
    return target
}

private fun collectCleanupAttachments(
    source: Throwable?,
    out: MutableList<Throwable>,
    seen: MutableList<Throwable>,
) {
    if (source == null || seen.any { it === source }) return
    seen += source
    if (source is ProcessRollbackUnconfirmed) {
        out += source
        return
    }
    if (source is CancellationException) {
        for (suppressed in source.suppressedExceptions) {
            collectCleanupAttachments(suppressed, out, seen)
        }
        collectCleanupAttachments(source.cause, out, seen)
        return
    }
    out += source
}

private fun hasRollbackUnconfirmed(root: Throwable?): Boolean {
    if (root == null) return false
    val seen = mutableListOf<Throwable>()
    fun visit(current: Throwable): Boolean {
        if (seen.any { it === current }) return false
        seen += current
        if (current is ProcessRollbackUnconfirmed) return true
        if (current.cause?.let(::visit) == true) return true
        return current.suppressedExceptions.any(::visit)
    }
    return visit(root)
}

private fun Throwable.containsByIdentity(target: Throwable): Boolean {
    val seen = mutableListOf<Throwable>()
    fun visit(current: Throwable): Boolean {
        if (current === target) return true
        if (seen.any { it === current }) return false
        seen += current
        if (current.cause?.let(::visit) == true) return true
        return current.suppressedExceptions.any(::visit)
    }
    return visit(this)
}

private fun Throwable.suppressOnce(next: Throwable) {
    if (next !== this && !containsByIdentity(next) && !next.containsByIdentity(this)) {
        addSuppressed(next)
    }
}

@NativeProcessAdapterApi
public actual class ProcessCleanup actual constructor(primary: Throwable?) {
    @Volatile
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

internal inline fun ProcessCleanup.attemptObserved(
    observation: ProcessStartObservation?,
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

@NativeProcessAdapterApi
@OptIn(ExperimentalAtomicApi::class)
public actual class ProcessStartObservation actual constructor() : CoroutineContext.Element {
    // 0 = not started, 1 = may still run, 2 = exit confirmed (sticky)
    private val state = AtomicInt(0)
    private val recordedFailures = AtomicReference<List<Pair<String, Throwable>>>(emptyList())

    public actual override val key: CoroutineContext.Key<ProcessStartObservation>
        get() = Key

    public actual val mayStillRun: Boolean
        get() = state.load() == 1

    public actual val failures: List<Pair<String, Throwable>>
        get() = recordedFailures.load()

    internal fun markMayStillRun() {
        while (true) {
            val current = state.load()
            if (current != 0) return
            if (state.compareAndSet(0, 1)) return
        }
    }

    internal fun confirmExited() {
        state.store(2)
    }

    internal fun recordFailure(step: String, failure: Throwable) {
        while (true) {
            val current = recordedFailures.load()
            if (current.any { it.second === failure }) return
            val updated = ArrayList<Pair<String, Throwable>>(current.size + 1)
            updated.addAll(current)
            updated.add(step to failure)
            if (recordedFailures.compareAndSet(current, updated)) return
        }
    }

    public actual companion object Key : CoroutineContext.Key<ProcessStartObservation>
}
