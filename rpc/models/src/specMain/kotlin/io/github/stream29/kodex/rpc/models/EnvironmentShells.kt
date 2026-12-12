package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.utils.shellclient.ShellKind
import io.github.stream29.kodex.utils.shellclient.ShellLaunchSpec
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Origin of a shell entry in an environment's shell catalog. */
@Serializable
public enum class EnvironmentShellSource {
    @SerialName("auto_detected") AutoDetected,
    @SerialName("registered") Registered,
}

/** One auto-detected or user-registered shell entry in an environment catalog. */
@Serializable
public data class EnvironmentShellDescriptor(
    public val name: String,
    public val kind: ShellKind,
    public val source: EnvironmentShellSource,
    public val spec: ShellLaunchSpec,
    public val version: String? = null,
    public val description: String = "",
    public val isDefault: Boolean = false,
    public val available: Boolean = true,
    public val unavailableReason: String? = null,
)

/** Per-environment shell catalog sub-resource served by G110-G114. */
@Serializable
public data class EnvironmentShellCatalog(
    public val environmentId: EnvironmentId,
    public val osPlatform: OsPlatform,
    public val defaultShell: String? = null,
    public val hostDefaultShell: String? = null,
    public val defaultShellOverride: String? = null,
    public val shells: List<EnvironmentShellDescriptor> = emptyList(),
)

/** Strict create-vs-update precondition for registering a shell entry. */
@Serializable
public enum class UpsertEnvironmentShellMode {
    @SerialName("create_only") CreateOnly,
    @SerialName("update_only") UpdateOnly,
}

/** Request payload for G111 (`POST /environments/shells`). */
@Serializable
public data class UpsertEnvironmentShellRequest(
    public val environmentId: EnvironmentId,
    public val name: String,
    public val kind: ShellKind,
    public val spec: ShellLaunchSpec,
    public val description: String = "",
    public val mode: UpsertEnvironmentShellMode,
)

/** Request payload for G112 (`POST /environments/shells/delete`). */
@Serializable
public data class DeleteEnvironmentShellRequest(
    public val environmentId: EnvironmentId,
    public val name: String,
)

/** Request payload for G113 (`POST /environments/shells/set-default`). Null [name] resets to host default. */
@Serializable
public data class SetEnvironmentDefaultShellRequest(
    public val environmentId: EnvironmentId,
    public val name: String? = null,
)
