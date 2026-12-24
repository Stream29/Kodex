package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption

public class AcpClientConfigConflict(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

public data class AcpLaunchKey(
    public val environmentId: String,
    public val command: String,
    public val args: List<String>,
)

public fun AcpClientConfig.launchKey(): AcpLaunchKey = AcpLaunchKey(environmentId, command, args)

public fun acpEnvironmentChangeConflict(configId: String): AcpClientConfigConflict =
    AcpClientConfigConflict(
        "Changing the environment of ACP client '$configId' requires creating a new ACP client configuration.",
    )

/** Persistent catalog of registered ACP client executables and their cached options. */
public interface AcpClientConfigStore {
    public suspend fun listClientConfigs(): List<AcpClientConfig>

    public suspend fun getClientConfig(id: String): AcpClientConfig?

    public suspend fun upsertClientConfig(
        id: String?,
        name: String,
        environmentId: String,
        command: String,
        args: List<String>,
        defaults: Map<String, String>,
    ): AcpClientConfig

    public suspend fun deleteClientConfig(id: String): Boolean

    /** Updates cached config options only if the launch identity is still unchanged. */
    public suspend fun cacheClientConfigOptions(
        observed: AcpClientConfig,
        options: List<AcpConfigOption>,
    ): AcpClientConfig?
}
