package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentstate.contract.GeminiExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import kotlinx.serialization.json.JsonObject

/**
 * One-shot schema-constrained generation over a non-ACP [LlmConfig.Structured] selection.
 *
 * Returns `null` when no target is available, the resolved protocol does not match [config],
 * no successful terminal output text is produced, or [decode] rejects the output text.
 * Transport failures, cancellation, and exceptions thrown by [beforeSend] propagate.
 */
public interface StructuredOutput {
    public suspend fun <T : Any> structuredOutput(
        config: LlmConfig.Structured,
        instructions: String,
        input: String,
        schemaName: String,
        schema: JsonObject,
        decode: (String) -> T?,
        beforeSend: suspend () -> Unit,
    ): T?
}

/** Creates a [StructuredOutput] backed by [client] and caller-prepared target resolvers. */
public expect fun createStructuredOutput(
    client: OpenAiClient,
    providerResolver: suspend (String) -> ProviderExecutionTarget?,
    geminiProviderResolver: suspend (String) -> GeminiExecutionTarget?,
): StructuredOutput
