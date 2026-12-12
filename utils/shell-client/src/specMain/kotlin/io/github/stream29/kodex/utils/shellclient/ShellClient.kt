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
     * Starts [command] using its explicitly selected shell and pipe/PTY mode.
     *
     * @throws ProcessException when the client is closed, the command is blank,
     * or the platform cannot create the requested PTY.
     * @throws IllegalStateException when a pipe backend forwards a direct-process
     * startup failure.
     * @throws kotlinx.coroutines.CancellationException when suspendable startup
     * is cancelled outside a platform failure-wrapping boundary.
     */
    public suspend fun start(command: ShellProcessCommand): ProcessSession

    /** Layer 0: starts an executable with literal arguments, without a shell. */
    public suspend fun start(command: RawProcessCommand): ProcessSession =
        throw ProcessException("This shell client does not implement raw process startup.")

    /** Layer 1: opens the root stream and runs the derived hops, returning once the target is ready. */
    public suspend fun openStream(
        shell: ResolvedShellSpec,
        workingDirectory: Path = Path("."),
        environment: Map<String, String> = emptyMap(),
        tty: Boolean = false,
    ): ProcessSession = throw ProcessException("This shell client does not implement shell streams.")

    /**
     * Layer 2: starts the root process synchronously. For a derived shell, the returned
     * session performs setup under its owner; use [ProcessSession.awaitReady] before writing.
     */
    public suspend fun launchShellCommand(
        shell: ResolvedShellSpec,
        command: String,
        workingDirectory: Path = Path("."),
        environment: Map<String, String> = emptyMap(),
        tty: Boolean = false,
    ): ProcessSession = throw ProcessException("This shell client does not implement resolved shell commands.")

    /** Cancels the client and all owned process sessions. */
    override fun close()
}
