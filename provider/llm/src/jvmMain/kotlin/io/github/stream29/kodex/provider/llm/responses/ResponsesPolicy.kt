package io.github.stream29.kodex.provider.llm.responses

import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.provider.llm.openai.OpenAiResponses
import io.github.stream29.kodex.provider.llm.deepseek.DeepSeekResponses
import io.github.stream29.kodex.provider.llm.selectResponsesLlm
import io.github.stream29.kodex.provider.llm.renderHandoffs

internal val OpenAiResponsesProtocol.policy: ResponsesPolicy
    get() = selectResponsesLlm(OpenAiResponses, DeepSeekResponses)

internal interface ResponsesPolicy {
    val nativeCompaction: Boolean
    fun model(target: ProviderExecutionTarget, catalog: List<ModelInfo>, config: AgentProviderConfig.Responses): ModelInfo
    fun supports(runner: AgentRunnerSettings.Responses, tools: List<ToolSpec>): Boolean
    fun project(commits: List<AgentCommit>, model: OpenAiModelId, agentId: AgentId?, epoch: Long): List<ResponseItem.HistoryItem>
    fun estimateSuffix(prepared: List<AgentCommit>, agentId: AgentId?, epoch: Long): Long
    fun canReplayPruned(candidate: CompactionPoint.Pruned, model: OpenAiModelId): Boolean
    fun output(item: ResponseItem.HistoryItem, index: Int, tools: List<ToolSpec>): ResponseItem.HistoryItem
}

internal fun estimateResponsesSuffixTokens(
    commits: List<AgentCommit>,
    protocol: OpenAiResponsesProtocol,
    agentId: AgentId? = null,
    revertClock: Long = 0L,
): Long {
    val prepared = if (agentId != null) {
        commits.renderHandoffs(agentId, revertClock)
    } else {
        commits.withoutHandoffs()
    }
    return protocol.policy.estimateSuffix(prepared, agentId, revertClock)
}
