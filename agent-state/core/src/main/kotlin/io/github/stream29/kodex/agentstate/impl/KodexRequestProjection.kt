package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.openai.CodexResponsesClientMetadata
import io.github.stream29.kodex.openai.CodexResponsesMetadata
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ToolSpec
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec

internal fun KodexAgentSettings.toResponsesApiRequest(
    input: List<ResponseItem>,
    clientMetadata: CodexResponsesClientMetadata,
    tools: List<ToolSpec>,
    previousResponseId: String?,
): ResponsesApiRequest {
    val responses = requireNotNull(runner as? AgentRunnerSettings.Responses) {
        "Cannot build a ResponsesApiRequest for non-Responses runner: ${runner::class.simpleName}."
    }
    return ResponsesApiRequest(
        model = responses.providerConfig.model,
        input = input,
        instructions = instructions,
        store = false,
        previousResponseId = previousResponseId,
        tools = tools,
        toolChoice = responses.toolChoice,
        parallelToolCalls = responses.parallelToolCalls,
        reasoning = responses.reasoning,
        include = responses.include,
        serviceTier = responses.providerConfig.serviceTier,
        promptCacheKey = responses.promptCacheKey ?: clientMetadata.threadId,
        text = responses.text,
        clientMetadata = clientMetadata,
    )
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
