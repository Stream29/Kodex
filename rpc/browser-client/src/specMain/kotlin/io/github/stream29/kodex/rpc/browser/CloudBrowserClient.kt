package io.github.stream29.kodex.rpc.browser

import io.github.stream29.kodex.rpc.local.FrontendRpcConnection
import kotlinx.coroutines.CoroutineScope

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

/**
 * Probes the current same-origin cloud backend session via `GET <origin>/api/v1/auth/session`.
 *
 * @throws IllegalArgumentException if [origin] is not a valid HTTP(S) origin.
 * @throws IllegalStateException if the cloud backend is unreachable or returns an invalid response.
 */
public expect suspend fun fetchCloudSession(origin: String): CloudSessionStatus

/**
 * Authenticates with a device token via `POST <origin>/api/v1/auth/login` and establishes the
 * same-origin session cookie.
 *
 * @throws IllegalArgumentException if [origin] is invalid or [token] is blank.
 * @throws IllegalStateException if sign-in is rejected or the cloud backend is unreachable.
 */
public expect suspend fun loginCloudSession(origin: String, token: String): CloudSessionStatus

/**
 * Clears the current same-origin cloud backend session cookie via `POST <origin>/api/v1/auth/logout`.
 *
 * @throws IllegalArgumentException if [origin] is not a valid HTTP(S) origin.
 * @throws IllegalStateException if sign-out fails or the cloud backend is unreachable.
 */
public expect suspend fun logoutCloudSession(origin: String): Unit

/**
 * Connects to the same-origin cloud backend kRPC WebSocket (`/rpc/v1?protocol=...`) using the
 * browser's session cookie. On disconnect, re-probes `/api/v1/auth/session` and transitions to
 * terminal failure if the session is unauthenticated or protocol-incompatible rather than
 * retrying indefinitely. The block also receives the public backend URL for onboarding, when known.
 *
 * @throws IllegalArgumentException if [origin] is invalid or the backend business protocol is incompatible.
 * @throws IllegalStateException if the session is unauthenticated or the initial connection cannot be established.
 */
public expect suspend fun <R> withCloudBrowserClient(
    origin: String,
    block: suspend CoroutineScope.(backendUrl: String?, FrontendRpcConnection) -> R,
): R
