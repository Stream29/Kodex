package io.github.stream29.kodex.utils.externalurl

/**
 * Requests that the client system open [url] with its registered external URL handler.
 *
 * A [OpenExternalUrlResult.Started] result only confirms that the client URL launcher
 * accepted the request; it does not confirm that the destination application loaded the URL.
 * If launching succeeded and only local cleanup failed, [OpenExternalUrlResult.Started] is
 * still returned after emitting a short stderr diagnostic on Native without URL, command,
 * path, raw error text, or process output.
 *
 * Blank, NUL, and local command-preparation failures return [OpenExternalUrlResult.Failed]
 * before any client launcher is invoked. Once launching is attempted,
 * [OpenExternalUrlResult.Failed] does not prove that nothing was opened or that no side effect
 * occurred; do not automatically reopen without checking the target. Ordinary launcher failure
 * is returned without including the URL, which may contain credentials. Cancellation is
 * propagated to the caller even if it arrives after handoff.
 *
 * @throws kotlinx.coroutines.CancellationException if the caller is cancelled.
 */
public expect suspend fun openExternalUrl(url: String): OpenExternalUrlResult

/** Result of requesting that the client system open an external URL. */
public sealed interface OpenExternalUrlResult {
    /** The client URL launcher accepted the request. */
    public data object Started : OpenExternalUrlResult

    /**
     * Local validation rejected the request before launch, the client URL launcher returned a
     * non-zero status, or acceptance could not be confirmed. Once launching is attempted, this
     * does not prove that the target was not opened.
     */
    public data class Failed(
        public val message: String,
    ) : OpenExternalUrlResult
}
