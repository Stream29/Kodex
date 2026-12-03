package io.github.stream29.kodex.rpc.server

/**
 * An OAuth callback listener resource owned by an OAuth login attempt.
 * The borrowed scope owns a separately cancellable child; closing never cancels that scope.
 */
public interface OAuthLoopbackListener {
    /** Selected redirect URI without authorization query parameters. */
    public val redirectUri: String

    /**
     * Installs state with atomic admission. Non-blank `code` or `error` is always required.
     * For a structurally valid callback [admit] runs once before it is claimed; false rejects it
     * without consumption.
     */
    public suspend fun armStateWithAdmission(
        state: String,
        admit: suspend () -> Boolean = { true },
    ): Unit = error("Atomic callback admission is unavailable.")

    /**
     * Claims the sole wait and returns the redirect plus the accepted raw query.
     * Requests before arming, duplicate state/code/error fields, blank values, and requests
     * without exactly one of code/error are rejected.
     * The first valid callback wins atomically; subsequent valid callbacks are rejected too.
     * Cancellation of this wait does not close the listener; callers must close in finally.
     *
     * @throws IllegalStateException for a second wait or an engine failure.
     * @throws kotlinx.coroutines.CancellationException when closed, owner-cancelled or wait-cancelled.
     */
    public suspend fun awaitCallback(): String

    /**
     * Idempotently cancels the pending callback and joins this resource's engine and child jobs.
     * Cleanup runs even when the caller is cancelled. Concurrent closes await the same cleanup.
     *
     * @throws IllegalStateException if engine cleanup fails, without exposing callback parameters.
     */
    public suspend fun closeAndJoin()
}
