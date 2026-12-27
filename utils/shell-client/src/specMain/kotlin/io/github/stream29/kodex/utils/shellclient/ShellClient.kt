package io.github.stream29.kodex.utils.shellclient

import kotlinx.coroutines.CoroutineScope
import kotlinx.io.files.Path

/**
 * Stateful local shell-process owner, independently cancellable under its parent scope.
 *
 * Every started [ProcessSession] belongs to this client's child scope. Closing
 * or cancelling the client aborts owned sessions and their process-I/O scopes.
 * Session [ProcessSession.close] instead preserves exit observation while
 * requesting process-tree termination.
 */
public interface ShellClient : CoroutineScope, AutoCloseable {
    /**
     * Layer 0: starts an executable with literal arguments directly, without a shell or implicit
     * shell fallback (for example, `ENOEXEC` or a missing interpreter is reported directly).
     *
     * Reportable startup failures fail [start] without returning a session, cancellation before
     * session delivery propagates after rolling back any spawned child, and a real process exiting
     * after startup (including exit code `127`) is reported through [ProcessSession.exitCode].
     *
     * Native POSIX diagnostics include command, working directory, and available OS error details
     * (without arguments or environment values); other platforms do not necessarily report POSIX
     * errno values.
     *
     * @throws ProcessException when the client is closed, PTY creation fails, startup fails, or
     * this client does not implement raw process startup.
     * @throws kotlinx.coroutines.CancellationException when startup is cancelled before session delivery.
     */
    public suspend fun start(command: RawProcessCommand): ProcessSession =
        throw ProcessException("This shell client does not implement raw process startup.")

    /**
     * Starts [command] in the resolved [shell], using login initialization where supported and
     * falling back to a private temporary script file when platform or shell inline command limits
     * require one.
     *
     * Set [interactiveOutput] to retain output for independent [InteractiveStdout] readers,
     * regardless of [tty]. This cannot be combined with continuous [requireOutputAck] reporting.
     *
     * @throws ProcessException when the client is closed, [command] is blank, a required temporary
     * script cannot be created, the platform cannot create the requested PTY, or process startup
     * fails.
     * @throws IllegalArgumentException when [command] or [workingDirectory] contains NUL
     * or [environment] violates [RawProcessCommand] validation.
     * @throws kotlinx.coroutines.CancellationException when suspendable startup is cancelled.
     */
    public suspend fun launchShellCommand(
        shell: ResolvedShellSpec,
        command: String,
        workingDirectory: Path = Path("."),
        environment: Map<String, String> = emptyMap(),
        tty: Boolean = false,
        login: Boolean = false,
        requireOutputAck: Boolean = false,
        interactiveOutput: Boolean = false,
    ): ProcessSession = throw ProcessException("This shell client does not implement resolved shell commands.")

    /** Cancels the client and all owned process sessions. */
    override fun close()
}
