package io.github.stream29.kodex.tool.spawnterminal

import io.github.stream29.kodex.utils.shellclient.ShellSettings
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.io.files.Path
import kotlin.time.Instant

private val AlwaysAvailableStateFlow: StateFlow<String?> = MutableStateFlow<String?>(null).asStateFlow()

/**
 * Session-scoped client backing `spawn_terminal` and background terminal controls.
 *
 * Closing the client cancels its owned process sessions. Commands use the
 * selected shell's login initialization; model calls cannot disable it. A
 * command without an explicit shell captures the current [ShellSettings.shell]
 * when its process starts. A still-running command remains registered in
 * [activeSessions] and returns its opaque terminal ID; completed background sessions
 * remain addressable in [activeSessions] for [SpawnTerminalCompletedSessionRetentionMillis]
 * after final process output and [SpawnTerminalProcessSession.exitCode] settle.
 */
public interface SpawnTerminalClient : AutoCloseable {
    /**
     * Managed terminal sessions keyed by their opaque terminal reference,
     * including running sessions and completed sessions within their retention window.
     *
     * This is a read-only view of the registry that owns session membership,
     * not a count of processes still running; inspect whether each
     * [SpawnTerminalProcessSession.exitCode] is non-null to distinguish completed sessions.
     */
    public val activeSessions: StateFlow<Map<EnvironmentTerminalRef, SpawnTerminalProcessSession>>

    /**
     * `true` when this client has an in-flight process start or at least one alive managed
     * terminal session that requires the owning Agent session to remain resident.
     * Completed historical sessions in retention or unavailable disconnected sessions do NOT hold residency.
     */
    public val hasActiveResidencyClaim: Boolean
        get() = activeSessions.value.values.any { it.isAlive }

    /**
     * Starts and registers a terminal with caller-allocated [terminalId] and [dispatchTicket]
     * without waiting for the caller's timeout.
     * Returns an immediate result if already terminal or if [SpawnTerminalArguments.timeout] is zero;
     * otherwise the caller owns waiting and can use [snapshotTerminal] to settle the tool call.
     *
     * @throws SpawnTerminalToolException if arguments are invalid, the client
     * cannot register a session, or a local process operation fails.
     */
    public suspend fun spawnTerminal(
        arguments: SpawnTerminalArguments,
        terminalId: EnvironmentTerminalRef,
        dispatchTicket: String,
    ): SpawnTerminalStart

    /**
     * Starts and registers a terminal with caller-allocated [terminalId], [dispatchTicket], and
     * PostgreSQL-durable [prepareDeadline]. Implementations backed by a distributed ticket store
     * enforce [prepareDeadline] inside their reservation and dispatch CAS scripts.
     */
    public suspend fun spawnTerminal(
        arguments: SpawnTerminalArguments,
        terminalId: EnvironmentTerminalRef,
        dispatchTicket: String,
        prepareDeadline: Instant?,
    ): SpawnTerminalStart = spawnTerminal(arguments, terminalId, dispatchTicket)

    /**
     * Recovers an already-bound `PendingSpawnTerminal` after crash/restart without ever
     * re-dispatching the command to the remote environment (§四.4).
     */
    public suspend fun recoverBoundTerminal(
        arguments: SpawnTerminalArguments,
        terminalId: EnvironmentTerminalRef,
        dispatchTicket: String,
    ): BoundTerminalRecoveryResult = BoundTerminalRecoveryResult.UnknownOutcome(
        "Unknown outcome: terminal ${terminalId.value} dispatch status could not be confirmed after recovery.",
    )

    /**
     * Reads retained output and state without waiting for exit, consuming output, or closing the terminal.
     * Returns `null` if no snapshot is available for this ID. [timedOut] describes the caller's wait.
     */
    public suspend fun snapshotTerminal(
        terminalId: EnvironmentTerminalRef,
        maxOutputTokens: Long,
        startedAt: Instant,
        timedOut: Boolean,
    ): SpawnTerminalOutput? = null

    /**
     * Disables future background exit/kill notifications for [terminalId].
     * Called when a `spawn_terminal` wait settles while still running and `notify_on_exit` is `false`.
     */
    public suspend fun disableExitNotification(terminalId: EnvironmentTerminalRef) {}

    /** Requests termination of owned process sessions and releases the client. */
    override fun close()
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
    public val terminalId: EnvironmentTerminalRef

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
 * Authoritative recovery classification for a `PendingSpawnTerminal` that already had
 * `(terminalId, dispatchTicket)` durably bound before a crash or restart (§四.4).
 */
public sealed interface BoundTerminalRecoveryResult {
    /** Authoritative terminal exit fact was observed; complete the tool call directly. */
    public data class Exited(public val output: SpawnTerminalOutput) : BoundTerminalRecoveryResult

    /** Authoritative non-preparing running state was confirmed; safe to transition to await/snapshot. */
    public data object Running : BoundTerminalRecoveryResult

    /** Dispatch outcome cannot be proven; fail closed without re-spawning. */
    public data class UnknownOutcome(public val message: String) : BoundTerminalRecoveryResult
}
