package io.github.stream29.kodex.provider.llm.deepseek

import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.provider.llm.responses.ResponsesPolicy
import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.provider.llm.ReplayProjectionFailure
import io.github.stream29.kodex.provider.llm.renderHandoffs
import io.github.stream29.kodex.provider.llm.responses.withoutHandoffs
import io.github.stream29.kodex.tool.applypatch.ApplyPatchTools

internal object DeepSeekResponses : ResponsesPolicy {
    override val nativeCompaction = false

    override fun model(target: ProviderExecutionTarget, catalog: List<ModelInfo>, config: AgentProviderConfig.Responses) = with(target) {
        val exact = exactModelOrNull(catalog, config.model, modelOverrides)
        if (exact == null || config.reasoningEffort !in exact.availableReasoningEfforts(protocol) ||
            config.serviceTier !in exact.availableServiceTiers(protocol)
        ) {
            throw ProviderUnavailableException(providerId, "The selected model, reasoning effort or service tier is unavailable.")
        }
        exact
    }

    override fun supports(
        runner: AgentRunnerSettings.Responses,
        tools: List<ToolSpec>,
    ): Boolean = runner.include.isEmpty() &&
        runner.text.verbosity == OpenAiVerbosity.Medium &&
        (runner.toolChoice == ToolChoice.Auto || runner.toolChoice == ToolChoice.None) &&
        tools.none { tool ->
            when (tool) {
                is ResponsesApiTool -> tool.deferLoading == true
                is FreeformTool -> tool.name != ApplyPatchTools.Name
                else -> true
            }
        }

    override fun project(commits: List<AgentCommit>, model: OpenAiModelId, agentId: AgentId?, epoch: Long) =
        projectDeepSeekHistory(commits.renderHandoffs(agentId, epoch), model)

    override fun estimateSuffix(prepared: List<AgentCommit>, agentId: AgentId?, epoch: Long) = estimateDeepSeekSuffix(prepared)

    override fun canReplayPruned(candidate: CompactionPoint.Pruned, model: OpenAiModelId): Boolean = try {
        projectDeepSeekHistory(listOf(candidate).withoutHandoffs(), model)
        true
    } catch (_: ReplayProjectionFailure) {
        false
    }

    override fun output(item: ResponseItem.HistoryItem, index: Int, tools: List<ToolSpec>): ResponseItem.HistoryItem {
        when (item) {
            is ResponseItem.ToolCall -> {
                item.checkDeepSeekCall(index)
                if (item is ResponseItem.CustomToolCall) {
                    require(tools.any { it is FreeformTool && it.name == item.name }) { "Unadvertised custom tool." }
                }
            }
            is ResponseItem.Reasoning -> return item.copy(encryptedContent = null)
            is ResponseItem.Message -> require(item.role == MessageRole.Assistant) { "Unexpected DeepSeek output role." }
            else -> error("Unsupported DeepSeek output at index $index.")
        }
        return item
    }
}
