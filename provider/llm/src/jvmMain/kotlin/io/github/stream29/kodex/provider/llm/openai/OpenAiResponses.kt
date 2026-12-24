package io.github.stream29.kodex.provider.llm.openai

import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.provider.llm.responses.ResponsesPolicy
import io.github.stream29.kodex.provider.llm.responses.ModelHistoryProjection

internal object OpenAiResponses : ResponsesPolicy {
    override val nativeCompaction = true

    override fun model(target: ProviderExecutionTarget, catalog: List<ModelInfo>, config: AgentProviderConfig.Responses) =
        resolveModelInfo(catalog, config.model, target.modelOverrides)

    override fun supports(runner: AgentRunnerSettings.Responses, tools: List<ToolSpec>) = true

    override fun project(commits: List<AgentCommit>, model: OpenAiModelId, agentId: AgentId?, epoch: Long) =
        ModelHistoryProjection(agentId, epoch).project(commits)

    override fun estimateSuffix(prepared: List<AgentCommit>, agentId: AgentId?, epoch: Long) =
        estimateHistoryItemsTokens(ModelHistoryProjection(agentId, epoch).project(prepared))

    override fun canReplayPruned(candidate: CompactionPoint.Pruned, model: OpenAiModelId) = true

    override fun output(item: ResponseItem.HistoryItem, index: Int, tools: List<ToolSpec>) =
        if (item is ResponseItem.Reasoning) item.copy(encryptedContent = item.encryptedContent?.takeIf { it.isNotBlank() })
        else item
}
