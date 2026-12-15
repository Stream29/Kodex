package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResponseResult
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.Reasoning
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.SearchRequest
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.openai.SearchSettings
import io.github.stream29.kodex.openai.client.contract.OpenAiClient

public const val WebRunDefaultMaxOutputTokens: Long = 10_000L

/** One resolved Alpha Search destination for both global and Agent searches. */
public class WebRunToolClient(
    private val client: OpenAiClient,
    private val sessionId: String,
    private val model: OpenAiModelId,
    private val effort: ReasoningEffort.Known = ReasoningEffort.Medium,
    private val target: ProviderTarget? = null,
    private val settings: SearchSettings = SearchSettings(),
    private val maxOutputTokens: Long = WebRunDefaultMaxOutputTokens,
) {
    public suspend fun run(commands: SearchCommands): OpenAiResponseResult<SearchResponse> =
        client.search(
            request = SearchRequest(
                id = sessionId,
                model = model,
                reasoning = Reasoning(effort),
                commands = commands,
                settings = settings,
                maxOutputTokens = maxOutputTokens,
            ),
            target = target,
        )
}
