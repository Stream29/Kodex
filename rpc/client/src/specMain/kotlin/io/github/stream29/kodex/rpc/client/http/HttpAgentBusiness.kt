package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.TextKey
import kotlinx.coroutines.flow.Flow

/** FHP-07 plugs in exact state and text readers here. History never reads this port. */
public interface HttpAgentPreview {
    public suspend fun getState(agentId: AgentId): AgentStateSnapshot
    public fun getStateFlow(agentId: AgentId): Flow<AgentStateSnapshot>
    public fun followText(agentId: AgentId, nonce: Long, textKey: TextKey, offset: UInt): Flow<String>
}

/** Non-owning domain adapter. Tie waits/collections to the current view Job; non-replayable
 * commands never become reads or accept a replacement target when the receipt is lost. */
public expect fun httpAgentBusiness(client: BusinessHttpClient, preview: HttpAgentPreview): AgentBusiness

/**
 * Use single attempts for A03/A04/A05/A07/A10/A13/A18/A33 on the HTTP domain adapter.
 * The built-in Session page owns recovery of these calls; other adapters retain their own behavior.
 * [onStreamHealthy] reports the route ID when a validated frame proves continued observation.
 */
public expect fun builtInSessionObservations(
    runtime: AgentBusiness, onStreamHealthy: (String) -> Unit = {},
): AgentBusiness
