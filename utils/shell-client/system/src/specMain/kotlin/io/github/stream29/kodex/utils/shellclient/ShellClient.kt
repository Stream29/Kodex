package io.github.stream29.kodex.utils.shellclient

import io.github.stream29.kodex.utils.processclient.ProcessSession as RawProcessSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.io.files.Path

/**
 * Host shell-process owner returned by [ShellClient].
 *
 * In addition to merged text and PTY sessions from [ShellClient], it launches an inline
 * resolved shell command while returning raw stdin, stdout, and stderr pipes owned by this client.
 */
public interface HostShellClient : ShellClient {
    /**
     * Starts [command] inline in the resolved [shell] and returns its raw, unmerged pipes.
     *
     * Never writes temporary script files, allocates a PTY, buffers output, or waits for output
     * acknowledgement. Always inherits the host environment. The returned session belongs to this
     * client: close a single session with [RawProcessSession.closeAndJoin]; closing this client
     * requests termination of all owned sessions.
     *
     * If delivery fails or is cancelled after acquiring any resource whose rollback cannot be
     * confirmed, [io.github.stream29.kodex.utils.processclient.ProcessRollbackUnconfirmed]
     * is present in the thrown exception graph. Absence of that marker means no resource was
     * acquired or rollback was confirmed. Custom or injected implementations must uphold this
     * same contract.
     *
     * @throws IllegalArgumentException when [command] is blank or [command] or [workingDirectory] contains NUL.
     * @throws io.github.stream29.kodex.utils.processclient.ProcessException when this client is closed or process startup fails.
     * @throws kotlinx.coroutines.CancellationException when startup or handoff is cancelled.
     */
    public suspend fun launchShellPipes(
        shell: ResolvedShellSpec,
        command: String,
        workingDirectory: Path,
        login: Boolean = false,
    ): RawProcessSession
}

/**
 * Creates an independently cancellable host shell client under this scope.
 * @throws IllegalArgumentException when this scope has no parent Job.
 */
public expect fun CoroutineScope.ShellClient(): HostShellClient
