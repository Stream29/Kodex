package io.github.stream29.kodex.rpc.browser

/** Session state reported by the same-origin cloud backend. */
public data class CloudSessionStatus(
    public val authenticated: Boolean,
    public val businessProtocol: String,
    public val tokenLabel: String? = null,
    public val backendInstanceId: String? = null,
)

/** Typed session probe/connection error for the same-origin cloud backend. */
public open class CloudSessionException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)
