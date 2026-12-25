@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.identity.ResourceScope
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/** Operator request to issue a short-lived single-use environment onboarding command. */
@Serializable
public data class EnvironmentConnectRequest(
    public val displayName: String? = null,
    public val foreground: Boolean = false,
    public val scope: ResourceScope? = null,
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
