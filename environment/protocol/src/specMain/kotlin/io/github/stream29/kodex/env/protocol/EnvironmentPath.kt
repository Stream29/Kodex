package io.github.stream29.kodex.env.protocol

/**
 * Performs pure lexical path normalization strictly according to [platform] rules.
 *
 * - On POSIX ([OsPlatform.Linux], [OsPlatform.Macos]): rejects NUL, collapses duplicate `/`,
 *   resolves `.` segments, keeps `~` untouched, and preserves exact case.
 * - On [OsPlatform.Windows]: rejects NUL, converts `/` to `\`, uppercases ASCII drive letters
 *   (preserving drive roots such as `C:\`), preserves UNC roots (`\\server\share`), collapses
 *   duplicate `\`, and resolves `.` segments.
 *
 * @throws IllegalArgumentException if [path] is blank or contains NUL characters.
 */
public expect fun normalizePathForPlatform(path: String, platform: OsPlatform): String

/**
 * Validates that a remote Backend endpoint [url] satisfies transport security rules.
 *
 * - Requires `https://` or `wss://` by default.
 * - Rejects `http://` and `ws://` for any non-loopback host, even when [allowInsecureLoopback] is `true`.
 * - Allows `http://` and `ws://` for loopback hosts (`localhost`, `127.0.0.1`, `[::1]`) only when
 *   [allowInsecureLoopback] is `true`.
 * - Rejects embedded credentials (`user:pass@host`) and secret/token query parameters (e.g., `?token=`).
 *
 * @throws IllegalArgumentException if [url] violates any transport security constraint.
 */
public expect fun validateRemoteBackendUrl(url: String, allowInsecureLoopback: Boolean = false): Unit

/** Parse a backend base URL and enforce transport policy before attaching credentials. */
public expect fun validateBackendEndpoint(
    rawUrl: String,
    allowInsecureLoopback: Boolean = false,
    stripAgentConnectSuffix: Boolean = false,
): NormalizedBackendEndpoint

/** Native CLI and launcher opt-in for local development. Never inferred from the URL. */
public const val AllowInsecureLoopbackEnvironmentVariable: String = "KODEX_ALLOW_INSECURE_LOOPBACK"

/**
 * Canonical `(origin, basePath)` representation of a Kodex Cloud Backend endpoint.
 *
 * [scheme] is always `"http"` or `"https"`, [host] is lowercased (with `[...]` for IPv6),
 * [port] is the explicit or default port (`80`/`443`), and [basePath] is either `""` or
 * a `/`-prefixed path without a trailing slash.
 */
public data class NormalizedBackendEndpoint(
    public val scheme: String,
    public val host: String,
    public val port: Int,
    public val basePath: String,
) {
    public val isSecure: Boolean get() = scheme == "https"

    public val authority: String
        get() {
            val isDefault = (scheme == "https" && port == 443) || (scheme == "http" && port == 80)
            return if (isDefault) host else "$host:$port"
        }

    public val origin: String get() = "$scheme://$authority"

    public val httpBaseUrl: String get() = "$origin$basePath"

    public fun wsUrl(pathSuffix: String): String {
        val wsScheme = if (isSecure) "wss" else "ws"
        val normalizedSuffix = if (pathSuffix.startsWith("/")) pathSuffix else "/$pathSuffix"
        return "$wsScheme://$authority$basePath$normalizedSuffix"
    }
}

/**
 * Parses and normalizes a backend URL into its canonical `(origin, basePath)` pair.
 *
 * When [stripAgentConnectSuffix] is `true`, a trailing [AgentConnectWebSocketPath]
 * (`/agent/v1/connect`) is stripped to recover the public base path.
 */
public expect fun parseNormalizedBackendEndpoint(
    rawUrl: String,
    stripAgentConnectSuffix: Boolean = false,
): NormalizedBackendEndpoint

/**
 * Terminal HTTP upgrade rejection categories shared across CLI, Daemon, and relay clients.
 */
public enum class HttpUpgradeRejection(public val statusCode: Int) {
    Unauthorized(401),
    Forbidden(403),
    UpgradeRequired(426),
}

/** A read-only compatibility probe rejected the client's protocol before business dispatch. */
public class BackendPreflightProtocolMismatch(message: String) : IllegalStateException(message)

/** Classifies HTTP `401`, `403`, and `426` status codes into [HttpUpgradeRejection]. */
public expect fun classifyHttpUpgradeStatus(statusCode: Int): HttpUpgradeRejection?

/**
 * Walks [failure]'s cause chain to classify terminal HTTP `401`/`403`/`426` handshake rejections,
 * using [statusCodeExtractor] for transport-specific exceptions and structured message fallbacks.
 */
public expect fun classifyHttpUpgradeFailure(
    failure: Throwable,
    statusCodeExtractor: (Throwable) -> Int? = { null },
): HttpUpgradeRejection?
