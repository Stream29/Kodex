package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.contract.ObservableKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.app.agent.contract.AgentTimelineControls
import io.github.stream29.kodex.app.session.contract.AgentSessionSubscriptions
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * One live-only A54 attempt. Call [onReady] after the backend has registered this
 * subscription, before delivering errors. A clean EOF ends the attempt, not the Agent.
 */
public fun interface TurnErrorSubscription {
    public fun observe(agentId: AgentId, onReady: () -> Unit): Flow<TurnError>
}

/** Closing the binding ends its reads and local waits, never an admitted backend turn. */
public interface HttpAgentRuntimeBinding : AutoCloseable {
    public val agentId: AgentId
    public val storage: ObservableKodexAgentStorage
    public val subscriptions: AgentSessionSubscriptions
    public val state: StateFlow<AgentStateSnapshot>
    public val pendingSteer: StateFlow<List<AgentCommit.Steerable>>
    public val timelineControls: AgentTimelineControls

    public suspend fun submit(content: List<ContentItem>, expectedInvocationId: String? = null)
    public suspend fun resume()
    public suspend fun stop()
    public suspend fun submitAskUserAnswer(askId: AskId, response: RequestUserInputResponse)
}

/** Opens the kernel subscriptions and waits for their initial snapshots and live A54 registration. */
public expect suspend fun CoroutineScope.bindHttpAgentRuntime(
    agentId: AgentId,
    client: BusinessHttpClient,
    turnErrors: TurnErrorSubscription,
    onOwnerInvalid: (Throwable) -> Unit,
): HttpAgentRuntimeBinding
