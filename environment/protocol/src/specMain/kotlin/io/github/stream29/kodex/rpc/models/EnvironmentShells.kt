package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.utils.shellclient.ShellKind
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
public sealed interface EnvironmentShellSpec {
    @Serializable
    @SerialName("direct")
    public data class Direct(
        public val kind: ShellKind,
        public val executable: String,
        public val args: List<String> = emptyList(),
        public val version: String? = null,
    ) : EnvironmentShellSpec

    @Serializable
    @SerialName("derived")
    public data class Derived(
        public val base: String,
        public val script: String,
    ) : EnvironmentShellSpec
}

/** One auto-detected or user-registered shell entry in an environment catalog. */
@Serializable
public data class EnvironmentShellDescriptor(
    public val name: String,
    public val spec: EnvironmentShellSpec,
    public val description: String = "",
    public val isDefault: Boolean = false,
    public val available: Boolean = true,
    public val unavailableReason: String? = null,
)

/** Coarse ownership class of the initially selected environment, without exposing subject IDs. */
@Serializable
public enum class EnvironmentOwnerClass {
    @SerialName("user") User,
    @SerialName("tenant") Tenant,
    @SerialName("platform") Platform,
}

/** Host shells and user scripts for one environment. Only a direct shell can be the default. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
public data class EnvironmentShellCatalog(
    public val environmentId: EnvironmentId,
    public val osPlatform: OsPlatform,
    public val defaultShell: String? = null,
    public val shells: List<EnvironmentShellDescriptor> = emptyList(),
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val ownerClass: EnvironmentOwnerClass? = null,
)

/** Strict create-vs-update precondition for registering a shell entry. */
@Serializable
public enum class UpsertEnvironmentShellMode {
    @SerialName("create_only") CreateOnly,
    @SerialName("update_only") UpdateOnly,
}

/**
 * Request payload for G111 (`POST /environments/shells`).
 * [base], [script], and [description] are validated as required/defaulted on [UpsertEnvironmentShellMode.CreateOnly]
 * and optional on [UpsertEnvironmentShellMode.UpdateOnly] so omitted fields preserve stored values.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
public data class UpsertEnvironmentShellRequest(
    public val environmentId: EnvironmentId,
    public val name: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val base: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val script: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val description: String? = null,
    public val mode: UpsertEnvironmentShellMode,
    public val scope: ResourceScope? = null,
)

/** Request payload for G112 (`POST /environments/shells/delete`). */
@Serializable
public data class DeleteEnvironmentShellRequest(
    public val environmentId: EnvironmentId,
    public val name: String,
    public val scope: ResourceScope? = null,
)
