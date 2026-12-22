package io.github.stream29.kodex.utils.processclient

import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSink
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSource
import kotlinx.coroutines.Deferred
import kotlin.coroutines.CoroutineContext

/** Low-level endpoint adapter for the platform process and terminal implementations. */
@RequiresOptIn
public annotation class NativeProcessAdapterApi

@NativeProcessAdapterApi
public interface NativeProcessStream : CoroutineRawSource, CoroutineRawSink {
    /** Closes admission and requests cancellation of pending I/O without waiting for it. */
    public fun requestClose()

    /** Requests close and waits for deregistration, native I/O and handle release, even on cancellation. */
    override suspend fun close()
}

/** Readiness-based endpoints can drain already available output after the root process exits. */
@NativeProcessAdapterApi
public interface NativeReadyProcessStream : NativeProcessStream {
    /** Wakes the reader. After buffered data, the first would-block read becomes EOF. */
    public fun finishReadsWithoutWaiting()
}

/**
 * Registers one owned POSIX fd or Windows overlapped pipe handle (encoded as address bits).
 * [terminal] enables terminal-specific EOF handling where needed. The caller retains the
 * handle on failure; on success it must close it through the returned endpoint only.
 */
@NativeProcessAdapterApi
public expect fun adoptNativeProcessStream(handle: Long, terminal: Boolean): NativeProcessStream

@NativeProcessAdapterApi
public enum class NativeProcessTeardownKind {
    /** Natural handoff after root exit and consumer completion; never signals the process group. */
    Natural,

    /** Explicit termination, rollback, cancellation, or observation failure. */
    Terminate,

    /** Post-exit grace period expired before release was decided. */
    TimedOut,
}

@NativeProcessAdapterApi
public data class NativeProcessTeardownDecision(
    public val kind: NativeProcessTeardownKind,
    public val reason: Throwable? = null,
)

/** Narrow opt-in handle exposing the single decision and release receipt on managed POSIX sessions/exits. */
@NativeProcessAdapterApi
public interface NativeManagedProcessHandle {
    /** Completes outside the reactor poll thread once decided as [NativeProcessTeardownKind.Terminate] or [NativeProcessTeardownKind.TimedOut]. */
    public val abnormalDecision: Deferred<NativeProcessTeardownDecision>

    /**
     * Checks atomically against the sealed decision and post-exit deadline whether delivery may proceed.
     * Returns `null` if deliverable (or already sealed naturally); otherwise returns the rejecting decision
     * and wakes the reactor when the deadline has expired without stealing it as a plain termination.
     */
    public fun checkDeliverable(): NativeProcessTeardownDecision?

    /** Returns whether the post-exit grace period has elapsed. */
    public fun isExitDeadlineExpired(): Boolean

    /** Wakes the reactor to evaluate expired post-exit deadlines without claiming termination. */
    public fun requestDeadlineCheck()

    /** Atomically claims [NativeProcessTeardownKind.Terminate] if undecided and wakes the owner, returning the winning decision. */
    public fun requestTerminate(reason: Throwable? = null): NativeProcessTeardownDecision
}

@NativeProcessAdapterApi
public interface NativeProcessExit {
    /** Awaits the root exit status independently of its pipe or terminal readers. */
    public suspend fun await(): Int

    /** Requests process-tree termination, serialized with native exit observation. */
    public fun terminate()

    /**
     * Releases native observation resources, including draining registered callbacks before
     * borrowed handles can be released. Call [await] first when a real exit status is needed.
     * POSIX additionally reaps the child before this returns.
     */
    public suspend fun close()
}

/** Narrow opt-in controller implemented by POSIX managed process watchers. */
@NativeProcessAdapterApi
public interface NativeManagedProcessExit : NativeProcessExit, NativeManagedProcessHandle {
    /** Completes after final reap succeeds (or fails permanently), strictly after [await] observes the root exit code. */
    public val released: Deferred<Unit>

    /**
     * Requests sealing [NativeProcessTeardownKind.Natural] on the sole reactor thread after root exit is confirmed.
     * Re-evaluates [canSeal] and the post-exit deadline when sealing; seals [NativeProcessTeardownKind.TimedOut]
     * if expired, or [NativeProcessTeardownKind.Terminate] if [canSeal] returns `false`.
     */
    public fun requestNaturalRelease(canSeal: () -> Boolean)

    /** Awaits the actual release outcome (distinct from root exit status and business failure). */
    public suspend fun awaitRelease(): Result<Unit>
}

/** Narrow opt-in controller implemented by POSIX managed raw process sessions. */
@NativeProcessAdapterApi
public interface NativeManagedProcessSession : ProcessSession, NativeManagedProcessHandle {
    /**
     * Requests sealing [NativeProcessTeardownKind.Natural] on the underlying owner after root exit and consumer EOF.
     * Must only be called after the consumer has confirmed delivery and completed required draining.
     */
    public fun requestNaturalRelease(canSeal: () -> Boolean)

    /** Awaits the actual release outcome (distinct from root exit status and business failure). */
    public suspend fun awaitRelease(): Result<Unit>
}

/**
 * Registers the POSIX child PID or Windows process handle (address bits). [processTree] is
 * the POSIX process group ID or Windows Job Object handle (address bits), or zero if absent.
 *
 * On POSIX, [processTree] equal to `0` enables root-only observation with immediate final reap on
 * exit and never sends process-group signals. When [processTree] is non-zero it must equal [process]
 * (`> 1`); the caller must exclusively own the unreaped child. A clean exec-pipe EOF
 * does not prove group creation. The watcher pins the exited root with
 * `waitid(WNOWAIT)` for up to 120 seconds awaiting a single release decision, and owns the sole
 * final `waitpid(WNOHANG)` reap. Windows handles are borrowed through [NativeProcessExit.close].
 * The caller must terminate a live child before closing its watcher during cancellation.
 */
@NativeProcessAdapterApi
public expect fun watchNativeProcessExit(process: Long, processTree: Long): NativeProcessExit

/**
 * Per-attempt read-only observation of whether a started pipe process may still
 * be running and which step-labelled failures occurred during acquisition,
 * exit observation, or rollback.
 *
 * Attach an instance to the caller context of a single [ProcessClient.start]
 * call. Read [mayStillRun] and [failures] only after that call has settled and
 * any acquired session has finished releasing; before then, concurrent native
 * acquisition steps may still update the record.
 */
@NativeProcessAdapterApi
public expect class ProcessStartObservation() : CoroutineContext.Element {
    public override val key: CoroutineContext.Key<ProcessStartObservation>

    /**
     * `true` once the child process may have entered execution and its root exit
     * has not yet been confirmed by an actual exit observation.
     */
    public val mayStillRun: Boolean

    /**
     * Immutable step-labelled failure records captured during startup, exit
     * observation, or rollback. Empty when no failure was recorded.
     */
    public val failures: List<Pair<String, Throwable>>

    public companion object Key : CoroutineContext.Key<ProcessStartObservation>
}
