package io.github.stream29.kodex.agentruntime.contract

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import kotlinx.coroutines.flow.Flow

/** Rebinding any of these values selects a different bridge; option overrides do not. */
public data class AcpBridgeKey(
    public val agentId: AgentId,
    public val cwd: AgentCwd,
    public val clientConfigId: String,
)

/** Owns bridge lifetimes independently of resident Agent sessions. */
public interface AcpBridgeRegistry {
    /** Check the exact process invocation and device generation without attaching a bridge. */
    public suspend fun hasLiveBridge(agentId: AgentId, invocationId: String, envId: String, generation: Long): Boolean

    /** Observe the last known options, then live updates, without requiring an active Turn. */
    public fun observeConfigOptions(key: AcpBridgeKey): Flow<List<AcpConfigOption>>

    /**
     * Serializes option updates for this binding. May attach on demand and must report an offline
     * device instead of accepting an unconfirmed value.
     */
    public suspend fun setConfigOption(key: AcpBridgeKey, configId: String, value: String): List<AcpConfigOption>

    /** Retires only the disconnected generation; a replacement connection stays live. */
    public suspend fun onEnvironmentDisconnected(envId: String, generation: Long)

    /** Releases the Agent's bridges at retirement without clearing persisted continuation history. */
    public suspend fun closeAgent(agentId: AgentId)

    public suspend fun close()
}
