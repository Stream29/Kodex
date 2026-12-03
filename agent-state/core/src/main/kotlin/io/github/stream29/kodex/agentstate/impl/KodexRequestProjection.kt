package io.github.stream29.kodex.agentstate.impl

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
): ResponsesApiRequest {
    return ResponsesApiRequest(
        model = model,
        input = input,
        instructions = instructions,
        store = false,
        previousResponseId = previousResponseId,
        tools = tools,
        toolChoice = toolChoice,
        parallelToolCalls = parallelToolCalls,
        reasoning = reasoning,
        include = include,
        serviceTier = serviceTier,
        promptCacheKey = promptCacheKey ?: clientMetadata.threadId,
        text = text,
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
