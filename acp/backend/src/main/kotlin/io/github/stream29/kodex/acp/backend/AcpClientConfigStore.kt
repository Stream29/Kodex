package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.UserContext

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

/** Backend-only launch data. Public views must go through [AcpClientConfigService]. */
public interface AcpClientConfigStore {
    public suspend fun listClientConfigs(caller: UserContext): List<AcpClientConfig>

    /** Only visible registrations still bound to a compatible, non-revoked environment. */
    public suspend fun bindClientConfig(caller: UserContext, id: String): AcpClientConfig?

    public suspend fun upsertClientConfig(
        caller: UserContext,
        owner: ResourceOwner,
        id: String?,
        name: String,
        environmentId: String,
        command: String,
        args: List<String>,
        defaults: Map<String, String>,
    ): AcpClientConfig

    public suspend fun deleteClientConfig(caller: UserContext, owner: ResourceOwner, id: String): Boolean

    /** Updates cached config options only if the launch identity is still unchanged. */
    public suspend fun cacheClientConfigOptions(
        caller: UserContext,
        observed: AcpClientConfig,
        options: List<AcpConfigOption>,
    ): AcpClientConfig?

    /** Atomically switches an ACP client profile between the caller's private and tenant scopes. */
    public suspend fun transferClientConfigScope(
        caller: UserContext,
        id: String,
        targetScope: ResourceScope,
    ): AcpClientScopeTransferResult
}

public sealed interface AcpClientScopeTransferResult {
    public data class Transferred(public val owner: ResourceOwner, public val changed: Boolean) : AcpClientScopeTransferResult
    public data object NotFound : AcpClientScopeTransferResult
    public data object Forbidden : AcpClientScopeTransferResult
    public data object NameConflict : AcpClientScopeTransferResult
}
