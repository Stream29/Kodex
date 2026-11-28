package io.github.stream29.kodex.env.protocol

import kotlinx.serialization.Serializable

/**
 * File-system path explicitly scoped to a single execution environment and its [OsPlatform].
 *
 * Prevents collapsing identical path strings belonging to different environments or normalizing
 * remote paths using the Backend host's OS conventions.
 */
@Serializable
public data class EnvironmentPath(
    public val environmentId: EnvironmentId,
    public val path: String,
    public val platform: OsPlatform,
) {
    init {
        require(path.isNotBlank()) { "EnvironmentPath.path must not be blank" }
        require('\u0000' !in path) { "EnvironmentPath.path must not contain NUL characters" }
    }
}

/**
 * Session grouping key combining the bound [environmentId] and optional working directory [cwd].
 *
 * Two sessions with identical [cwd] strings on different environments always produce distinct keys.
 */
@Serializable
public data class SessionGroupKey(
    public val environmentId: EnvironmentId,
    public val cwd: String?,
)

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
 * Checks whether [left] and [right] refer to the same lexical path within the same environment.
 *
 * Always returns `false` if [left] and [right] belong to different environments or platforms.
 * Compares normalized paths case-insensitively on [OsPlatform.Windows] and case-sensitively on
 * [OsPlatform.Linux] and [OsPlatform.Macos].
 */
public expect fun arePathsEquivalent(left: EnvironmentPath, right: EnvironmentPath): Boolean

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
