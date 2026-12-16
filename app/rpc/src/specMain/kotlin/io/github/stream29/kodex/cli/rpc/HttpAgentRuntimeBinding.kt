package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.app.agent.contract.AgentTimelineControls
import io.github.stream29.kodex.app.session.contract.AgentSessionSubscriptions
import io.github.stream29.kodex.cli.history.HistoryProjectionPort
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.models.AgentSnapshotResult
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.AgentTurnError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/** Closing the binding ends its reads and local waits, never an admitted backend turn. */
public interface HttpAgentRuntimeBinding : AutoCloseable {
    public val agentId: AgentId
    public val projection: HistoryProjectionPort
    public val publishedCore: StateFlow<AgentSnapshotResult?>
    public val initialOpen: AgentSnapshotResult.Open
    public val subscriptions: AgentSessionSubscriptions
    public val state: StateFlow<AgentStateSnapshot>
    public val pendingSteer: StateFlow<List<AgentCommit.Steerable>>
    public val timelineControls: AgentTimelineControls

    /** Returns on admission. Execution and rejection are reported by the live subscriptions. */
    public suspend fun submit(content: List<ContentItem>)
    public suspend fun resume()
    public suspend fun stop()
}

/** Returns after Open; writes require synchronized subscriptions. [liveErrors] is borrowed. */
public expect suspend fun CoroutineScope.bindHttpAgentRuntime(
    agentId: AgentId,
    client: BusinessHttpClient,
    liveErrors: SharedFlow<AgentTurnError>? = null,
    onOwnerInvalid: (Throwable) -> Unit,
): HttpAgentRuntimeBinding
