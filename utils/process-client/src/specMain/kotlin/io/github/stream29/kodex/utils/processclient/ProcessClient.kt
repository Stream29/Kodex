package io.github.stream29.kodex.utils.processclient

import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSink
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.io.files.Path

/**
 * One direct executable invocation without an intermediate shell.
 * Keep [arguments] and [environment] unchanged while the command is in use.
 *
 * @throws IllegalArgumentException on construction or `copy` if [executable] is blank,
 * an [environment] key is empty or contains `=`, or [executable], an argument,
 * [workingDirectory], an override key or an override value contains NUL.
 */
public data class ProcessCommand(
    public val executable: String,
    public val arguments: List<String> = emptyList(),
    /** [Path](`.`) inherits the host process working directory. */
    public val workingDirectory: Path = Path("."),
    /** Overrides layered over the inherited host environment. */
    public val environment: Map<String, String> = emptyMap(),
) {
    init {
        require(executable.isNotBlank()) { "Process executable must not be blank." }
        require('\u0000' !in executable) { "Process executable must not contain NUL." }
        require(arguments.none { '\u0000' in it }) { "Process arguments must not contain NUL." }
        require('\u0000' !in workingDirectory.toString()) { "Process working directory must not contain NUL." }
        for ((key, value) in environment) {
            require(key.isNotEmpty()) { "Environment override keys must not be empty." }
            require('\u0000' !in key) { "Environment override keys must not contain NUL." }
            require('=' !in key) { "Environment override keys must not contain '='." }
            require('\u0000' !in value) { "Environment override values must not contain NUL." }
        }
    }
}

/**
 * Direct child process with independent raw standard input/output/error pipes.
 *
 * Stream reads, writes, flushes and closes suspend rather than blocking the
 * caller's dispatcher. Streams remain owned by this session and its client:
 * closing/cancelling the client invalidates its sessions and streams.
 * Stream failures are platform-specific I/O failures, not uniformly
 * [ProcessException]. [exitCode] publishes the final observed root process status
 * and is never replaced by a post-exit grace timeout or cleanup error.
 */
public interface ProcessSession : AutoCloseable {
    public val stdin: CoroutineRawSink
    public val stdout: CoroutineRawSource
    public val stderr: CoroutineRawSource
    public val exitCode: Deferred<Int>

    override fun close()

    public suspend fun closeAndJoin()
}

/** Failure raised by a direct process implementation. */
public class ProcessException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/**
 * Marker attached to a failure or cancellation from [ProcessClient.start] when an
 * acquired resource could not be confirmed released during startup rollback.
 *
 * Callers must check for this type in the exception graph instead of parsing messages
 * or treating every suppressed exception as an unconfirmed rollback.
 */
public class ProcessRollbackUnconfirmed(
    message: String = "Acquired process resources could not be confirmed released.",
) : IllegalStateException(message)

/**
 * Stateful owner for direct child processes using ordinary byte pipes.
 *
 * Scope factories create an independently cancellable child of the supplied
 * scope. Closing/cancelling a client terminates all sessions it still owns.
 */
public interface ProcessClient : CoroutineScope, AutoCloseable {
    /**
     * Starts [command] directly without inserting a shell.
     *
     * Reportable startup failures (such as a missing or non-executable command, non-regular file,
     * invalid working directory, or pipe/process setup or startup-handshake failure) fail [start]
     * without returning a session. Cancellation before session delivery propagates as
     * [kotlinx.coroutines.CancellationException] after rolling back any spawned child. Once a
     * session is delivered, a real child process exiting with any status (including `127`) is
     * reported through [ProcessSession.exitCode], not inferred as a startup failure.
     *
     * On POSIX native targets, non-PTY children call `setsid()` before executing the target
     * program so the child runs in its own session without inheriting the host's controlling
     * terminal (which can affect `/dev/tty` and job control). After the reactor first confirms
     * the root process exited, a still-undecided managed session may wait up to 120 seconds
     * before sealing a post-exit timeout, requesting termination of the original group, and
     * performing the sole final reap. Natural handoff before that deadline seals without
     * signalling the group; root exit status, business result, and release confirmation remain
     * separate. Startup diagnostics include command, working directory, and available OS error
     * details (without arguments or environment values); other platforms do not necessarily
     * report POSIX errno values.
     *
     * Throwing without [ProcessRollbackUnconfirmed] attached means either no resource
     * was acquired or every acquired resource was confirmed released during rollback.
     * If any acquired resource could not be confirmed released (including when startup
     * or handoff is cancelled), [ProcessRollbackUnconfirmed] is attached while any real
     * cleanup exceptions remain suppressed as thrown. Custom or injected implementations
     * must uphold this same contract.
     *
     * @throws ProcessException when the client is closed or process creation fails.
     * @throws kotlinx.coroutines.CancellationException when startup or handoff is cancelled.
     */
    public suspend fun start(command: ProcessCommand): ProcessSession

    /** Cancels this owner and requests termination of all owned sessions. */
    override fun close()
}

/**
 * Creates an independently cancellable direct-process client under this scope.
 * @throws IllegalArgumentException when this scope has no parent Job.
 */
public expect fun CoroutineScope.ProcessClient(): ProcessClient
