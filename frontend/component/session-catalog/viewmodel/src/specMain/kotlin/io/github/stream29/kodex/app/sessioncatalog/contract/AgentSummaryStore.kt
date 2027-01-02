package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.rpc.models.SubagentSummary
import kotlinx.coroutines.flow.StateFlow

/**
 * Read-only projection view of the unified Agent summary table supplied by the workspace store.
 * Observers receive an initial synchronous replay and subsequent notifications only when the
 * projected table changes.
 */
public interface AgentSummaryStore {
    public val summaries: StateFlow<Map<AgentId, AgentSummary>>

    /**
     * Replays the current table synchronously before registration. Close the handle to unsubscribe.
     * @throws Throwable directly from initial replay, without registration or failure reporting.
     */
    public fun subscribe(observer: (Map<AgentId, AgentSummary>) -> Unit): AutoCloseable
}

public fun SubagentSummary.summary(lifecycle: SessionLifecycle? = null): AgentSummary = AgentSummary(
    agentId, rootAgentId, Known(parentAgentId), Known(name), Known(cwd),
    lifecycle = if (parentAgentId != null || lifecycle != null) Known(lifecycle) else null,
    running = running, durablePosition = state.durablePosition, hasPendingAsk = hasPendingAsk,
    runnerKind = providerConfig.runnerKind(),
    clientConfigId = Known(
        when (val config = providerConfig) {
            is Recorded.Current -> when (val value = config.value) {
                is LlmConfig.Acp -> value.clientConfigId
                is LlmConfig.Responses, is LlmConfig.Gemini -> null
            }
            is Recorded.Legacy -> null
        },
    ),
    updatedAt = Known(updatedAt), createdAt = Known(createdAt), online = online,
)
