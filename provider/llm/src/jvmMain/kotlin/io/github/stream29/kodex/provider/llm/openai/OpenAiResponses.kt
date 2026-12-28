package io.github.stream29.kodex.provider.llm.openai

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.provider.llm.responses.ResponsesPolicy
import io.github.stream29.kodex.provider.llm.responses.ModelHistoryProjection

internal object OpenAiResponses : ResponsesPolicy {
    override val nativeCompaction = true

    override fun supports(runner: AgentRunnerSettings.Responses, tools: List<ToolSpec>) = true

    override fun project(commits: List<AgentCommit>, model: OpenAiModelId, agentId: AgentId?, revertClock: Long) =
        ModelHistoryProjection(agentId, revertClock).project(commits)

    override fun estimateSuffix(prepared: List<AgentCommit>, agentId: AgentId?, revertClock: Long) =
        estimateHistoryItemsTokens(ModelHistoryProjection(agentId, revertClock).project(prepared))

    override fun canReplayPruned(candidate: CompactionPoint.Pruned, model: OpenAiModelId) = true

    override fun output(item: ResponseItem.HistoryItem, index: Int, tools: List<ToolSpec>) =
        if (item is ResponseItem.Reasoning) item.copy(encryptedContent = item.encryptedContent?.takeIf { it.isNotBlank() })
        else item
}
