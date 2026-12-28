package io.github.stream29.kodex.provider.llm.responses

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.codexRequestWindowId
import io.github.stream29.kodex.openai.CodexResponsesClientMetadata
import io.github.stream29.kodex.openai.CodexResponsesMetadata
import io.github.stream29.kodex.openai.CodexResponsesRequestKind
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ToolSpec
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.openai.toOpenAiRequestReasoning

internal fun KodexAgentSettings.toResponsesApiRequest(
    config: LlmConfig.Responses,
    input: List<ResponseItem>,
    clientMetadata: CodexResponsesClientMetadata,
    tools: List<ToolSpec>,
    previousResponseId: String?,
): ResponsesApiRequest {
    val responses = requireResponsesRunner()
    when (val recorded = responses.providerConfig) {
        is Recorded.Current -> require(recorded.value == config) {
            "Validated Responses config does not match settings providerConfig."
        }
        is Recorded.Legacy -> {
            require(recorded.value.providerId == config.providerId && recorded.value.model == config.model) {
                "Validated Responses config does not match legacy settings providerConfig."
            }
            require(recorded.value.tier == (config as? LlmConfig.Codex)?.tier) {
                "Validated Responses service tier does not match legacy settings providerConfig."
            }
        }
    }
    return ResponsesApiRequest(
        model = config.model,
        input = input,
        instructions = instructions,
        store = false,
        previousResponseId = previousResponseId,
        tools = tools,
        toolChoice = responses.toolChoice,
        parallelToolCalls = responses.parallelToolCalls,
        reasoning = responses.reasoning.copy(effort = config.effort).toOpenAiRequestReasoning(),
        include = responses.include,
        serviceTier = (config as? LlmConfig.Codex)?.tier,
        promptCacheKey = responses.promptCacheKey ?: clientMetadata.threadId,
        text = responses.text,
        clientMetadata = clientMetadata,
    )
}

/** Cache routing belongs to the settings snapshot, independently of continuation validity. */
internal fun KodexAgentSettings.toResponsesMetadata(
    requestKind: CodexResponsesRequestKind,
    fallbackThreadId: String,
    threadSource: String? = null,
    turnTrigger: String? = null,
): CodexResponsesMetadata {
    val responses = requireResponsesRunner()
    val routingThreadId = threadId.ifBlank { firstWindowId.ifBlank { fallbackThreadId } }
    return CodexResponsesMetadata(
        installationId = responses.installationId,
        sessionId = responses.sessionId,
        threadId = routingThreadId,
        turnId = turnId,
        windowId = codexRequestWindowId(routingThreadId),
        requestKind = requestKind,
        threadSource = threadSource,
        turnTrigger = turnTrigger,
    )
}

private fun KodexAgentSettings.requireResponsesRunner(): AgentRunnerSettings.Responses =
    requireNotNull(runner as? AgentRunnerSettings.Responses) {
        "Cannot project a Responses request for non-Responses runner: ${runner::class.simpleName}."
    }

internal fun CodexResponsesMetadata.toCodexClientMetadata(): CodexResponsesClientMetadata =
    CodexResponsesClientMetadata(
        installationId = installationId,
        sessionId = sessionId,
        threadId = threadId,
        turnId = turnId,
        windowId = windowId,
        turnMetadata = OpenAiJsonCodec.encodeToString(
            CodexResponsesMetadata.serializer(),
            this,
        ),
    )
