package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentstate.contract.GeminiExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.Reasoning
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.TextControls
import io.github.stream29.kodex.openai.TextFormat
import io.github.stream29.kodex.openai.ToolChoice
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.collectResponseEvents
import io.github.stream29.kodex.openai.client.toFailureDiagnostic
import io.github.stream29.kodex.provider.llm.gemini.GeminiInteractionsClient
import io.github.stream29.kodex.provider.llm.gemini.GeminiInteractionsErrorKind
import io.github.stream29.kodex.provider.llm.gemini.GeminiInteractionsException
import io.github.stream29.kodex.provider.llm.gemini.GeminiInteractionsStatus
import io.github.stream29.kodex.provider.llm.gemini.GeminiInteractionsWire
import io.github.stream29.kodex.provider.llm.gemini.geminiObjects
import io.github.stream29.kodex.provider.llm.gemini.geminiString
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

public actual fun createStructuredOutput(
    client: OpenAiClient,
    providerResolver: suspend (String) -> ProviderExecutionTarget?,
    geminiProviderResolver: suspend (String) -> GeminiExecutionTarget?,
): StructuredOutput = StructuredOutputImpl(
    client = client,
    providerResolver = providerResolver,
    geminiProviderResolver = geminiProviderResolver,
)

private class StructuredOutputImpl(
    private val client: OpenAiClient,
    private val providerResolver: suspend (String) -> ProviderExecutionTarget?,
    private val geminiProviderResolver: suspend (String) -> GeminiExecutionTarget?,
) : StructuredOutput {
    private val geminiClient = GeminiInteractionsClient()

    override suspend fun <T : Any> structuredOutput(
        config: LlmConfig.Structured,
        instructions: String,
        input: String,
        schemaName: String,
        schema: JsonObject,
        decode: (String) -> T?,
        beforeSend: suspend () -> Unit,
    ): T? = when (config) {
        is LlmConfig.Codex -> structuredResponses(
            config = config,
            instructions = instructions,
            input = input,
            schemaName = schemaName,
            schema = schema,
            decode = decode,
            beforeSend = beforeSend,
            serviceTier = config.tier,
            isCodex = true,
        )
        is LlmConfig.DeepSeek -> {
            if (config.effort == ReasoningEffort.None || config.effort == ReasoningEffort.Auto) {
                null
            } else {
                structuredResponses(
                    config = config,
                    instructions = instructions,
                    input = input,
                    schemaName = schemaName,
                    schema = schema,
                    decode = decode,
                    beforeSend = beforeSend,
                    serviceTier = null,
                    isCodex = false,
                )
            }
        }
        is LlmConfig.Gemini -> structuredGemini(
            config = config,
            instructions = instructions,
            input = input,
            schema = schema,
            decode = decode,
            beforeSend = beforeSend,
        )
    }

    @OptIn(ExperimentalUuidApi::class)
    private suspend fun <T : Any> structuredResponses(
        config: LlmConfig.Responses,
        instructions: String,
        input: String,
        schemaName: String,
        schema: JsonObject,
        decode: (String) -> T?,
        beforeSend: suspend () -> Unit,
        serviceTier: ServiceTier?,
        isCodex: Boolean,
    ): T? {
        val resolved = providerResolver(config.providerId) ?: return null
        if (resolved.providerId != config.providerId) return null
        val protocolMatches = if (isCodex) {
            resolved.protocol == OpenAiResponsesProtocol.ChatGptOAuth ||
                resolved.protocol == OpenAiResponsesProtocol.CodexApi
        } else {
            resolved.protocol == OpenAiResponsesProtocol.DeepSeekResponses
        }
        if (!protocolMatches) return null

        val threadId = if (isCodex) Uuid.generateV7().toString() else null
        val turnId = if (isCodex) Uuid.generateV7().toString() else null
        val windowId = threadId?.let { "$it:0" }
        val threadSource = if (isCodex) StructuredOutputThreadSource else null

        var terminal: ResponsesStructuredTerminal = ResponsesStructuredTerminal.Open
        client.createResponse(
            model = config.model,
            input = listOf(
                ResponseItem.Message(
                    role = MessageRole.User,
                    content = listOf(ContentItem.InputText(input)),
                ),
            ),
            instructions = instructions,
            store = false,
            previousResponseId = null,
            tools = emptyList(),
            toolChoice = ToolChoice.Auto,
            parallelToolCalls = false,
            reasoning = Reasoning(effort = config.effort),
            include = emptySet(),
            serviceTier = serviceTier,
            promptCacheKey = null,
            text = TextControls(
                format = TextFormat(
                    name = schemaName,
                    schema = schema,
                ),
            ),
            threadId = threadId,
            turnId = turnId,
            windowId = windowId,
            threadSource = threadSource,
            target = resolved.target,
            beforeSend = beforeSend,
        ).collectResponseEvents(resolved.protocol) { observed ->
            if (terminal !== ResponsesStructuredTerminal.Open) return@collectResponseEvents
            when (val event = observed.event) {
                is ResponsesStreamEvent.Completed -> {
                    terminal = if (event.toFailureDiagnostic() == null) {
                        ResponsesStructuredTerminal.Completed(event.response)
                    } else {
                        ResponsesStructuredTerminal.Rejected
                    }
                }
                is ResponsesStreamEvent.Error,
                is ResponsesStreamEvent.Failed,
                is ResponsesStreamEvent.Incomplete,
                -> terminal = ResponsesStructuredTerminal.Rejected
                else -> Unit
            }
        }

        val completed = (terminal as? ResponsesStructuredTerminal.Completed)?.response ?: return null
        if (completed.output.any { it is ResponseItem.ToolCall }) return null
        val rawText = completed.output
            .joinToString(separator = "") { item -> item.outputTextOrNull().orEmpty() }
            .ifBlank { completed.outputText.orEmpty() }
        if (rawText.isBlank()) return null
        return decode(rawText)
    }

    private suspend fun <T : Any> structuredGemini(
        config: LlmConfig.Gemini,
        instructions: String,
        input: String,
        schema: JsonObject,
        decode: (String) -> T?,
        beforeSend: suspend () -> Unit,
    ): T? {
        val resolved = geminiProviderResolver(config.providerId) ?: return null
        if (resolved.providerId != config.providerId) return null

        var beforeSendFailed = false
        val response = try {
            geminiClient.create(
                apiKey = resolved.apiKey,
                model = config.model.value,
                input = listOf(GeminiInteractionsWire.userInput(listOf(GeminiInteractionsWire.text(input)))),
                previousInteractionId = null,
                store = false,
                systemInstruction = instructions.takeIf(String::isNotEmpty),
                tools = emptyList(),
                generationConfig = buildJsonObject {
                    config.thinkingLevel?.let { put("thinking_level", it.wireName) }
                },
                responseFormat = buildJsonObject {
                    put("type", "text")
                    put("mime_type", "application/json")
                    put("schema", schema)
                },
                stream = false,
                beforeSend = {
                    try {
                        beforeSend()
                    } catch (failure: Throwable) {
                        beforeSendFailed = true
                        throw failure
                    }
                },
            )
        } catch (failure: GeminiInteractionsException) {
            if (
                !beforeSendFailed &&
                failure.kind == GeminiInteractionsErrorKind.REQUEST_REJECTED &&
                failure.httpStatus == null &&
                failure.transient == null &&
                failure.cause == null
            ) {
                return null
            }
            throw failure
        }

        if (response.status != GeminiInteractionsStatus.COMPLETED) return null
        if (response.steps.any { it.geminiString("type") == "function_call" }) return null
        val rawText = buildString {
            for (step in response.steps) {
                if (step.geminiString("type") != "model_output") continue
                for (part in step.geminiObjects("content").orEmpty()) {
                    if (part.geminiString("type") != "text") continue
                    part.geminiString("text")?.let(::append)
                }
            }
        }
        if (rawText.isBlank()) return null
        return decode(rawText)
    }
}

private fun ResponseItem.outputTextOrNull(): String? =
    (this as? ResponseItem.Message)
        ?.takeIf { message -> message.role == MessageRole.Assistant }
        ?.content
        ?.filterIsInstance<ContentItem.OutputText>()
        ?.joinToString(separator = "") { item -> item.text }
        ?.takeIf(String::isNotEmpty)

private sealed interface ResponsesStructuredTerminal {
    data object Open : ResponsesStructuredTerminal
    data class Completed(val response: Response) : ResponsesStructuredTerminal
    data object Rejected : ResponsesStructuredTerminal
}

private const val StructuredOutputThreadSource: String = "thread_title"
