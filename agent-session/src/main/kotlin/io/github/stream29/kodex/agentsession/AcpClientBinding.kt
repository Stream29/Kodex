package io.github.stream29.kodex.agentsession

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeKey
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings

public fun KodexAgentSettings.acpBridgeKey(agentId: AgentId): AcpBridgeKey? =
    (runner as? AgentRunnerSettings.Acp)?.providerConfig?.value?.let { AcpBridgeKey(agentId, cwd, it.clientConfigId) }

public sealed interface AcpClientBinding {
    public data class Valid(public val config: AcpClientConfig) : AcpClientBinding
    public data class Unknown(public val id: String) : AcpClientBinding {
        public val message: String get() = "ACP client profile '$id' does not exist."
    }
    public data class EnvironmentMismatch(
        public val config: AcpClientConfig,
        public val environmentId: String,
    ) : AcpClientBinding {
        public val message: String
            get() = "ACP client profile '${config.name}' is bound to environment '${config.environmentId}', not '$environmentId'."
    }
    public data object Unavailable : AcpClientBinding {
        public const val message: String = "ACP client profiles are not available."
    }
}

public fun resolveAcpClientBinding(
    clientConfigId: String,
    environmentId: String,
    config: AcpClientConfig?,
): AcpClientBinding {
    if (config == null || config.id != clientConfigId) return AcpClientBinding.Unknown(clientConfigId)
    return if (config.environmentId == environmentId) AcpClientBinding.Valid(config)
    else AcpClientBinding.EnvironmentMismatch(config, environmentId)
}

public suspend fun AcpClientConfigLookup?.resolveBinding(
    clientConfigId: String,
    environmentId: String,
): AcpClientBinding {
    if (this == null) return AcpClientBinding.Unavailable
    return resolveAcpClientBinding(clientConfigId, environmentId, getClientConfig(clientConfigId))
}
