package io.github.stream29.kodex.agentruntime.contract

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpOptionsRevision
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.flow.Flow

/** Launch authority travels with Turn work, never with the longer-lived transport scope. */
public class AcpTurn(public val agentId: AgentId, public val lease: TurnLeaseId) : AbstractCoroutineContextElement(Key) {
    public companion object Key : CoroutineContext.Key<AcpTurn>
}

public fun interface AcpRetirement {
    public suspend fun retire()
}

public fun interface AcpRetirementSource {
    public suspend fun captureRetirement(agentId: AgentId): AcpRetirement
}

/** The directory admission lock alone cannot fence another API replica. */
public interface RevalidatingDirectoryGuard : () -> Unit {
    public suspend fun revalidate()
}

/** Rebinding any of these values selects a different bridge; option overrides do not. */
public data class AcpBridgeKey(
    public val agentId: AgentId,
    public val cwd: AgentCwd,
    public val clientConfigId: String,
)

public data class LiveAcpAttachment(
    public val agentId: AgentId,
    public val invocationId: String,
    public val environmentId: String,
    public val connectionGeneration: Long,
    public val attachmentGeneration: Long,
)

/** Owns bridge lifetimes independently of resident Agent sessions. */
public interface AcpBridgeRegistry : AcpRetirementSource {
    public override suspend fun captureRetirement(agentId: AgentId): AcpRetirement =
        AcpRetirement { closeAgent(agentId) }

    /** Check the exact process invocation and device generation without attaching a bridge. */
    public suspend fun hasLiveBridge(agentId: AgentId, invocationId: String, envId: String, generation: Long): Boolean

    /** Return the current attachment only for the exact live invocation and connection generation. */
    public suspend fun currentLiveAttachment(
        agentId: AgentId,
        invocationId: String,
        envId: String,
        generation: Long,
    ): LiveAcpAttachment? = null

    /** Observe the last known options, then live updates, without requiring an active Turn. */
    public fun observeConfigOptions(key: AcpBridgeKey): Flow<List<AcpConfigOption>>

    /**
     * Observe the authoritative three-state ACP options revision (`Available(bridgeId, configRev)`,
     * `Unbound`, `Unavailable`) for [key] without falling back to cached `lastKnownConfigOptions`
     * or misclassifying temporary source absence/disconnection as [AcpOptionsRevision.Unbound] (§4.4).
     */
    public fun observeConfigOptionsRevision(key: AcpBridgeKey): Flow<AcpOptionsRevision>

    /** Retires only the disconnected generation; a replacement connection stays live. */
    public suspend fun onEnvironmentDisconnected(envId: String, generation: Long)

    /** Releases the Agent's bridges at retirement without clearing persisted continuation history. */
    public suspend fun closeAgent(agentId: AgentId)

    public suspend fun close()
}
