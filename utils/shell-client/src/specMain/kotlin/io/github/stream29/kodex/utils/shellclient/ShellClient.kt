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
    /** Layer 0: starts an executable with literal arguments, without a shell. */
    public suspend fun start(command: RawProcessCommand): ProcessSession =
        throw ProcessException("This shell client does not implement raw process startup.")

    /**
     * Starts [command] in the resolved [shell], using login initialization where supported and
     * falling back to a private temporary script file when platform or shell inline command limits
     * require one.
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
    ): ProcessSession = throw ProcessException("This shell client does not implement resolved shell commands.")

    /** Cancels the client and all owned process sessions. */
    override fun close()
}
