package io.github.stream29.kodex.tool.spawnterminal

import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.io.files.Path
import kotlin.time.Instant
import kotlin.time.TimeMark

private val AlwaysAvailableStateFlow: StateFlow<String?> = MutableStateFlow<String?>(null).asStateFlow()

/**
 * Client backing the runtime's two-phase `spawn_terminal` execution.
 *
 * The execution environment owns background terminals. Releasing the client
 * does not end remotely managed sessions.
 */
public interface SpawnTerminalClient : AutoCloseable {
    /**
     * Sessions managed directly by this client, keyed by opaque terminal reference.
     * Terminals managed by the environment are not exposed here.
     *
     * This is a read-only view of the registry that owns session membership,
     * not a count of processes still running; inspect whether each
     * [SpawnTerminalProcessSession.exitCode] is non-null to distinguish completed sessions.
     */
    public val activeSessions: StateFlow<Map<ScriptRunRef, SpawnTerminalProcessSession>>

    /**
     * Starts and registers a terminal with caller-allocated [terminalId] and [dispatchTicket]
     * without waiting for the caller's timeout.
     * Returns an immediate result if already terminal or if [SpawnTerminalArguments.timeout] is zero;
     * otherwise the caller owns waiting and can use [snapshotTerminal] to settle the tool call.
     *
     * @throws SpawnTerminalToolException if arguments are invalid or dispatch cannot start.
     */
    public suspend fun spawnTerminal(
        arguments: SpawnTerminalArguments,
        terminalId: ScriptRunRef,
        dispatchTicket: String,
    ): SpawnTerminalStart

    /**
     * Returns the current instant from the same clock authority used to validate
     * terminal prepare deadlines, leases, and retention, or `null` to fall back to the caller clock.
     */
    public suspend fun currentClockNow(): Instant? = null

    /**
     * Starts and registers a terminal with caller-allocated [terminalId], [dispatchTicket], and
     * caller-computed [prepareDeadline]. Implementations backed by a distributed ticket store
     * enforce [prepareDeadline] inside their single-step dispatch claim CAS script.
     */
    public suspend fun spawnTerminal(
        arguments: SpawnTerminalArguments,
        terminalId: ScriptRunRef,
        dispatchTicket: String,
        prepareDeadline: Instant?,
    ): SpawnTerminalStart = spawnTerminal(arguments, terminalId, dispatchTicket)

    /**
     * Recovers an already-bound `PendingSpawnTerminal` after crash/restart without ever
     * re-dispatching the command to the remote environment (§四.4).
     */
    public suspend fun recoverBoundTerminal(
        arguments: SpawnTerminalArguments,
        terminalId: ScriptRunRef,
        dispatchTicket: String,
    ): BoundTerminalRecoveryResult = BoundTerminalRecoveryResult.UnknownOutcome(
        "Unknown outcome: terminal ${terminalId.value} dispatch status could not be confirmed after recovery.",
    )

    /**
     * Recovers an already-bound `PendingSpawnTerminal` after crash/restart without ever
     * re-dispatching the command to the remote environment (§四.4).
     *
     * A `null` [observationDeadline] means no batch observation limit applies.
     * Implementations that read terminal output internally must override this overload and apply
     * [observationDeadline] only to optional output sampling, never to mandatory adjudication
     * or settlement. In this repository, `RemoteSpawnTerminalClient` implements this overload
     * (and Cloud delegates to it); unadapted external implementations are not constrained.
     */
    public suspend fun recoverBoundTerminal(
        arguments: SpawnTerminalArguments,
        terminalId: ScriptRunRef,
        dispatchTicket: String,
        observationDeadline: TimeMark?,
    ): BoundTerminalRecoveryResult = recoverBoundTerminal(arguments, terminalId, dispatchTicket)

    /**
     * Reads retained output and state without waiting for exit, consuming output, or closing the terminal.
     * Returns `null` if no snapshot is available for this ID. [timedOut] describes the caller's wait.
     */
    public suspend fun snapshotTerminal(
        terminalId: ScriptRunRef,
        maxOutputTokens: Long,
        startedAt: Instant,
        timedOut: Boolean,
    ): SpawnTerminalOutput? = null

    /**
     * Disables future background exit/kill notifications for [terminalId].
     * Called when a `spawn_terminal` wait settles while still running and `notify_on_exit` is `false`.
     */
    public suspend fun disableExitNotification(terminalId: ScriptRunRef) {}

    /** Releases the client; remotely managed terminals remain owned by the environment. */
    override fun close()
}

/**
 * Optional [SpawnTerminalClient] subinterface for runtime recovery observation that defers
 * `wallTimeSeconds` calculation until the caller constructs the final [SpawnTerminalOutput].
 *
 * Kept off [SpawnTerminalClient] so delegating wrappers that override [recoverBoundTerminal]
 * are not bypassed by a default method.
 */
public interface BoundTerminalObservingClient : SpawnTerminalClient {
    /**
     * Recovers an already-bound `PendingSpawnTerminal` without re-dispatching the command,
     * returning either a [BoundTerminalRecoveryResult] or a [DeferredBoundTerminalExit].
     */
    public suspend fun observeBoundTerminal(
        arguments: SpawnTerminalArguments,
        terminalId: ScriptRunRef,
        dispatchTicket: String,
    ): BoundTerminalObservation

    /**
     * Recovers an already-bound `PendingSpawnTerminal` without re-dispatching the command,
     * returning either a [BoundTerminalRecoveryResult] or a [DeferredBoundTerminalExit].
     *
     * A `null` [observationDeadline] means no batch observation limit applies.
     * Implementations that read terminal output internally must override this overload and apply
     * [observationDeadline] only to optional output sampling, never to mandatory adjudication
     * or settlement. In this repository, `RemoteSpawnTerminalClient` implements this overload
     * (and Cloud delegates to it); unadapted external implementations are not constrained.
     */
    public suspend fun observeBoundTerminal(
        arguments: SpawnTerminalArguments,
        terminalId: ScriptRunRef,
        dispatchTicket: String,
        observationDeadline: TimeMark?,
    ): BoundTerminalObservation = observeBoundTerminal(arguments, terminalId, dispatchTicket)
}

/**
 * Observable control surface for one spawn-terminal process session.
 *
 * [exitCode] is the single completion state source (`null` while running, non-null once
 * final IO has drained and process exit is observed). Consumers can inspect metadata,
 * non-destructively read output slices via [readOutput], write input via [writeStdin],
 * or request process-tree termination via [close] while keeping the session registered
 * during its post-exit retention window.
 */
public interface SpawnTerminalProcessSession : AutoCloseable {
    /** The sole public identity of this terminal. */
    public val terminalId: ScriptRunRef

    /** Resolved working directory in which this session was started. */
    public val cwd: Path

    /** Original command arguments, including the nullable shell request. */
    public val arguments: SpawnTerminalArguments

    /**
     * Single source of truth for process completion: `null` while running, or the observed
     * process exit code after final process output has drained; the session remains in
     * [SpawnTerminalClient.activeSessions] until its retention window expires.
     */
    public val exitCode: StateFlow<Int?>

    /**
     * Observable unavailability reason (`null` while available; non-null when the remote execution
     * host disconnected, was superseded, or was revoked before exit could be observed).
     */
    public val unavailableState: StateFlow<String?>
        get() = AlwaysAvailableStateFlow

    /**
     * `true` when the remote execution host disconnected, was superseded, or was revoked
     * before this terminal's exit status could be observed. [exitCode] remains `null` rather
     * than forging a synthetic exit code.
     */
    public val isUnavailable: Boolean
        get() = unavailableState.value != null

    /** Human-readable reason why this terminal became unavailable, or `null` while available. */
    public val unavailableReason: String?
        get() = unavailableState.value

    /** `true` only while the terminal is still running and reachable. */
    public val isAlive: Boolean
        get() = exitCode.value == null && !isUnavailable

    /** Non-destructively reads output starting at byte [offset] up to [limit] bytes. */
    public suspend fun readOutput(offset: ULong = 0uL, limit: UInt = UInt.MAX_VALUE): StdoutSlice

    /** Writes [chars] to the session's standard input, optionally closing input afterwards when [closeInput] is `true`. */
    public suspend fun writeStdin(chars: String, closeInput: Boolean = false)

    /** Requests process-tree termination without immediately removing the session from the client. */
    override fun close()
}

/**
 * Result of [BoundTerminalObservingClient.observeBoundTerminal].
 *
 * Preserves [BoundTerminalRecoveryResult] unchanged while letting capable clients return a
 * [DeferredBoundTerminalExit] for single-pass output construction at delivery time.
 */
public sealed interface BoundTerminalObservation

/**
 * Pure deferred constructor for a confirmed non-running bound terminal exit.
 *
 * Implementations capture only resolved immutable output fields (`chunkId`, bound `terminalId`,
 * `exitedEventId`, non-running `status`, `exitCode`, `timedOut = false`, and output text, token
 * count, shell, and issue) without retaining a client, raw slice, clock, or I/O handle, and must
 * not be cached or persisted.
 */
public fun interface DeferredBoundTerminalExit : BoundTerminalObservation {
    /** Constructs the final [SpawnTerminalOutput] with caller-computed elapsed [wallTimeSeconds]. */
    public fun build(wallTimeSeconds: Double): SpawnTerminalOutput
}

/**
 * Authoritative recovery classification for a `PendingSpawnTerminal` that already had
 * `(terminalId, dispatchTicket)` durably bound before a crash or restart (§四.4).
 */
public sealed interface BoundTerminalRecoveryResult : BoundTerminalObservation {
    /** Authoritative terminal exit fact was observed; complete the tool call directly. */
    public data class Exited(public val output: SpawnTerminalOutput) : BoundTerminalRecoveryResult

    /** Authoritative non-preparing running state was confirmed; safe to transition to await/snapshot. */
    public data object Running : BoundTerminalRecoveryResult

    /** Dispatch outcome cannot be proven; fail closed without re-spawning. */
    public data class UnknownOutcome(public val message: String) : BoundTerminalRecoveryResult

    /** Recovery storage is unavailable or adjudication outcome is unknown; retain pending binding and retry by the same identity. */
    public data class Unavailable(public val message: String) : BoundTerminalRecoveryResult
}

/**
 * Remaining whole milliseconds until this deadline expires, clamped to zero without rounding up
 * or overflowing integer negation.
 */
public inline val TimeMark.remainingTerminalObservationMillis: Long
    get() = (-elapsedNow()).inWholeMilliseconds.coerceAtLeast(0L)
