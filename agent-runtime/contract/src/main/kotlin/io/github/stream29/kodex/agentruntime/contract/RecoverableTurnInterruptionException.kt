package io.github.stream29.kodex.agentruntime.contract

/**
 * A transient infrastructure interruption, such as an environment disconnect. Releases execution
 * for Watchdog recovery instead of recording a terminal turn outcome.
 */
public open class RecoverableTurnInterruptionException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)
