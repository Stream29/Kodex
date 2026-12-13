package io.github.stream29.kodex.rpc.browser

/** Session state reported by the same-origin cloud backend or desktop host. */
public data class CloudSessionStatus(
    public val authenticated: Boolean,
    public val businessProtocol: String,
    public val tokenLabel: String? = null,
    public val hostManagedAuth: Boolean = false,
    /** Public upstream base URL supplied by a desktop relay, never used for browser requests. */
    public val backendUrl: String? = null,
)

/** Typed session probe/connection error carrying whether auth is managed by the desktop host. */
public open class CloudSessionException(
    message: String,
    public val hostManagedAuth: Boolean = false,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)
