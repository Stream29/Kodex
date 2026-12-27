package io.github.stream29.kodex.utils.shellclient

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.io.files.Path

private val EnvironmentVariableName: Regex = Regex("[A-Za-z_][A-Za-z0-9_]*")

/**
 * An OS executable and its literal arguments (not including argv[0]).
 * Keep [argv] and [environment] unchanged while the command is in use.
 *
 * @throws IllegalArgumentException on construction or `copy` if [executable] is blank,
 * an [environment] key does not match `[A-Za-z_][A-Za-z0-9_]*`, or [executable],
 * an argument, [workingDirectory] or an override value contains NUL.
 */
public data class RawProcessCommand(
    public val executable: String,
    public val argv: List<String> = emptyList(),
    public val workingDirectory: Path = Path("."),
    public val environment: Map<String, String> = emptyMap(),
    public val tty: Boolean = false,
    public val requireOutputAck: Boolean = false,
    /** Opt into [InteractiveStdout] from the first byte, independently of the stream type. */
    public val interactiveOutput: Boolean = false,
) {
    init {
        require(!interactiveOutput || !requireOutputAck) { "Interactive output cannot require continuous output ACKs." }
        require(executable.isNotBlank() && '\u0000' !in executable && argv.none { '\u0000' in it }) {
            "An executable must be nonblank and process arguments must not contain NUL."
        }
        require('\u0000' !in workingDirectory.toString()) { "Process working directory must not contain NUL." }
        require(environment.keys.all(EnvironmentVariableName::matches) && environment.values.none { '\u0000' in it }) {
            "Environment overrides must use portable names and NUL-free values."
        }
    }
}

/**
 * A local child process with explicit input, output, and lifecycle ownership.
 *
 * [scope] is a child of the [ShellClient] that created it. Cancelling that
 * scope aborts the session. [close] instead requests termination of the
 * child-process tree while preserving the platform observer until it reports
 * the resulting [exitCode] or the session fails. [writeStdin] completes after
 * the corresponding platform write settles.
 *
 * On POSIX native targets, non-PTY children call `setsid()` before executing the target
 * program and therefore do not inherit the host's controlling terminal (affecting
 * `/dev/tty` and job control). Once the reactor first observes root exit, an undecided
 * managed session waits at most 120 seconds before sealing a post-exit timeout,
 * requesting termination of the original group, and performing the sole final reap.
 * Natural completion of delivered sessions seals release before reporting shell success;
 * root exit status, business outcome, and confirmed release remain separate.
 * On PTY sessions, explicit [close] immediately closes the master descriptor and wakes
 * blocked reads/writes rather than waiting for continuously writing descendants, while
 * [closeStdin] leaves the master open.
 */
public interface ProcessSession : AutoCloseable {
    /** Scope that owns this session's process and I/O resources. */
    public val scope: CoroutineScope

    /**
     * Writes UTF-8 [text] to the child process's standard input in strict caller order,
     * completing after the corresponding platform write settles.
     *
     * @throws ProcessStdinClosedException when standard input was closed or the process has exited.
     * @throws kotlinx.io.IOException when a platform input write fails.
     * @throws ProcessException when the session reports a platform input failure.
     * @throws kotlinx.coroutines.CancellationException when the caller or session is cancelled.
     */
    public suspend fun writeStdin(text: String)

    /**
     * Closes the child process's standard input (sending EOF on pipes; on PTYs this only stops
     * further input admission without closing the shared master descriptor). Idempotent.
     */
    public suspend fun closeStdin()

    /** Merged stdout/stderr. An [InteractiveStdout] when [RawProcessCommand.interactiveOutput] was selected. */
    public val stdout: StdoutBuffer

    /**
     * Completes with the final child-process exit code, including after
     * [close] requests termination, unless a session I/O or observer failure
     * completes it exceptionally first. An input/output failure can win even
     * when the platform exit status is known or could subsequently be observed.
     * Cancelling [scope] before completion also fails this deferred.
     *
     * Awaiting propagates the original platform/session failure; the exception
     * families below are not an exhaustive list of platform failures.
     *
     * @throws ProcessException when a process observation or session I/O operation fails.
     * @throws kotlinx.io.IOException when a platform I/O failure is forwarded.
     * @throws kotlinx.coroutines.CancellationException when the session or awaiting caller is cancelled.
     */
    public val exitCode: Deferred<Int>

    /**
     * Requests termination of the child process tree and returns without
     * waiting for it to exit. The request may take time to settle; await
     * [exitCode] for the resulting platform exit code or session failure.
     * Joining [scope]'s Job waits for owned cleanup, not just exit observation.
     */
    override fun close()
}

/** Failure raised by the local process boundary. */
public class ProcessException(
    message: String,
    /**
     * Nullable because a process operation can fail before a platform API
     * produces a lower-level throwable; `null` means no cause is available.
     */
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/** Failure raised when writing to a closed or exited process's standard input. */
public class ProcessStdinClosedException(
    message: String = "Process standard input is closed.",
    cause: Throwable? = null,
) : IllegalStateException(message, cause)
