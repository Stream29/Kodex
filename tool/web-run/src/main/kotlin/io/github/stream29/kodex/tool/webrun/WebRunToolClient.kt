package io.github.stream29.kodex.tool.webrun

import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResponseResult
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.SearchRequest
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.openai.SearchSettings
import io.github.stream29.kodex.openai.client.contract.OpenAiClient

public const val WebRunDefaultMaxOutputTokens: Long = 10_000L

/** Typed backend facade over the Codex web-search endpoint used by `AgentRuntimeRpc.runWebSearch` and `kodex search`. */
public class WebRunToolClient(
    private val client: OpenAiClient,
    private val sessionId: String,
    private val modelProvider: suspend () -> OpenAiModelId,
    private val settings: SearchSettings = SearchSettings(),
    private val maxOutputTokens: Long = WebRunDefaultMaxOutputTokens,
    private val targetProvider: suspend () -> ProviderTarget? = { null },
) {
    public suspend fun run(commands: SearchCommands): OpenAiResponseResult<SearchResponse> =
        client.search(
            request = SearchRequest(
                id = sessionId,
                model = modelProvider(),
                commands = commands,
                settings = settings,
                maxOutputTokens = maxOutputTokens,
            ),
            target = targetProvider(),
        )
}
