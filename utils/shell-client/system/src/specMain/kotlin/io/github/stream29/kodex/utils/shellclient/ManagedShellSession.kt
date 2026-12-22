package io.github.stream29.kodex.utils.shellclient

/** Opt-in narrow adapter capability for POSIX shell sessions requiring synchronized termination and release confirmation. */
@RequiresOptIn
public annotation class ManagedShellSessionApi

/**
 * Exposes synchronized termination claiming and actual release confirmation to trusted
 * runtime owners without adding mandatory operations to [ProcessSession], JVM, or Windows.
 */
@ManagedShellSessionApi
public interface ManagedShellSession : ProcessSession {
    /**
     * Atomically claims termination on the underlying owner without running callbacks or waiting.
     * Does not suppress subsequent [close] from waking streams, closing descriptors, or releasing backpressure.
     * Returns `false` if natural handoff had already been sealed.
     */
    public fun requestTerminate(): Boolean

    /** Waits for session cleanup and underlying process release confirmation, throwing if unconfirmed. */
    public suspend fun awaitRelease()
}
