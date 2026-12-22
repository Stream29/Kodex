package io.github.stream29.kodex.utils.osenvironment

/** The native executable's absolute path, or null when it cannot be resolved (including on the JVM). */
public expect fun currentNativeExecutablePath(): String?

/** An executable could not be started. Unlike a child exit status, this permits trying another executable. */
public class ProcessHandoffException(public val platformError: Int) :
    IllegalStateException("Could not start executable (OS error $platformError).")

/** A child executable was started, so it may already have produced output or side effects, but its status could not be observed. */
public class ProcessHandoffStatusException(
    public val platformError: Int,
    message: String,
) : IllegalStateException(message)

/**
 * Replaces the process on POSIX. On Windows or JVM, starts a child with inherited stdio
 * and returns its exit status. A null environment value removes that variable in the new image.
 */
public expect fun handoffProcess(executable: String, arguments: List<String>, environment: Map<String, String?>): Int
