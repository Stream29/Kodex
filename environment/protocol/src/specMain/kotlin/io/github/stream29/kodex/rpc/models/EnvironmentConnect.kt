@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.identity.ResourceScope
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/**
 * Selects how the backend resolves the public base URL embedded in an environment connect command.
 * Arbitrary caller-supplied URLs are never accepted.
 */
@Serializable
public enum class EnvironmentConnectBaseUrlSource {
    /** Derive from the incoming HTTP request origin (or configured public base URL when set). */
    @SerialName("request_origin")
    RequestOrigin,

    /** Resolve from the backend's configured public URL or All-mode bound listener address; reject with UNAVAILABLE if absent. */
    @SerialName("backend_resolved")
    BackendResolved,
}

/** Operator request to issue a short-lived single-use environment onboarding command. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
public data class EnvironmentConnectRequest(
    public val displayName: String? = null,
    public val foreground: Boolean = false,
    public val scope: ResourceScope? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val baseUrlSource: EnvironmentConnectBaseUrlSource = EnvironmentConnectBaseUrlSource.RequestOrigin,
)

/** Copy-ready cross-platform bootstrap commands containing a single-use 15-minute enrollment token. */
@Serializable
public data class EnvironmentConnectCommand(
    public val unixCommand: String,
    public val windowsCommand: String,
    public val expiresAt: Instant,
    public val displayName: String? = null,
    public val foreground: Boolean = false,
) {
    override fun toString(): String =
        "EnvironmentConnectCommand(unixCommand=<redacted>, windowsCommand=<redacted>, expiresAt=$expiresAt, displayName=$displayName, foreground=$foreground)"
}
