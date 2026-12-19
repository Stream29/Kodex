package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.backend.http.globalRejection

import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeKey
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.backend.http.BusinessErrorCode

internal fun KodexAgentSettings.acpBridgeKey(agentId: AgentId): AcpBridgeKey? =
    (runner.providerConfig as? AgentProviderConfig.Acp)?.let { AcpBridgeKey(agentId, cwd, it.clientConfigId) }

internal sealed interface AcpClientBinding {
    data class Valid(val config: AcpClientConfig) : AcpClientBinding
    data class Unknown(val id: String) : AcpClientBinding {
        val message: String get() = "ACP client profile '$id' does not exist."
    }
    data class EnvironmentMismatch(val config: AcpClientConfig, val environmentId: String) : AcpClientBinding {
        val message: String
            get() = "ACP client profile '${config.name}' is bound to environment '${config.environmentId}', not '$environmentId'."
    }
    data object Unavailable : AcpClientBinding {
        const val message = "ACP client profiles are not available."
    }

    fun configForSpawn(): AcpClientConfig? = when (this) {
        is Valid -> config
        is Unknown, is EnvironmentMismatch -> null
        Unavailable -> throw globalRejection(BusinessErrorCode.UNAVAILABLE, Unavailable.message)
    }
}

internal suspend fun AcpClientConfigService?.resolveBinding(clientConfigId: String, environmentId: String): AcpClientBinding {
    if (this == null) return AcpClientBinding.Unavailable
    val config = getClientConfig(clientConfigId) ?: return AcpClientBinding.Unknown(clientConfigId)
    return if (config.environmentId == environmentId) AcpClientBinding.Valid(config)
    else AcpClientBinding.EnvironmentMismatch(config, environmentId)
}

internal fun AcpClientConfigService?.requireAcpClientConfigService(): AcpClientConfigService =
    this ?: throw globalRejection(BusinessErrorCode.UNAVAILABLE, AcpClientBinding.Unavailable.message)
