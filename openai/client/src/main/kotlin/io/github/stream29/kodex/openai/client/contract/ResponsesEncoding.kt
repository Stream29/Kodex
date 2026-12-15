package io.github.stream29.kodex.openai.client.contract

import io.github.stream29.kodex.openai.FreeformTool
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.OpenAiVerbosity
import io.github.stream29.kodex.openai.Reasoning
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ReasoningItemContent
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesApiTool
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.TextControls
import io.github.stream29.kodex.openai.ToolChoice
import io.github.stream29.kodex.openai.ToolSpec
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.openai.normalizeEffort
import io.github.stream29.kodex.openai.toOpenAiRequestReasoning
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.encoding.Encoder

/** Encoded tool array for context estimation; an absent tool list contributes no text. */
public fun encodeResponsesTools(protocol: OpenAiResponsesProtocol, tools: List<ToolSpec>): String {
    if (tools.isEmpty()) return ""
    val serializer = if (protocol == OpenAiResponsesProtocol.DeepSeekResponses) DeepSeekTools
        else ListSerializer(ToolSpec.serializer())
    return OpenAiJsonCodec.encodeToString(serializer, tools)
}

internal fun OpenAiResponsesProtocol.wireReasoning(reasoning: Reasoning): Reasoning {
    if (this != OpenAiResponsesProtocol.DeepSeekResponses) {
        return reasoning.copy(effort = normalizeEffort(reasoning.effort)).toOpenAiRequestReasoning()
    }
    val effort = reasoning.effort
    require(effort is ReasoningEffort.Known && effort != ReasoningEffort.None && effort != ReasoningEffort.Auto) {
        "Unsupported DeepSeek reasoning effort."
    }
    return Reasoning(effort)
}

internal fun ResponsesApiRequest.encodeResponsesBody(protocol: OpenAiResponsesProtocol?): ByteArray {
    if (protocol != OpenAiResponsesProtocol.DeepSeekResponses) {
        return OpenAiJsonCodec.encodeToString(ResponsesApiRequest.serializer(), this).encodeToByteArray()
    }
    require(!store && previousResponseId == null) { "DeepSeek requires stateless full requests." }
    require(include.isEmpty()) { "DeepSeek does not support response expansions." }
    require(serviceTier == ServiceTier.Default) { "DeepSeek does not support service tiers." }
    require(text.verbosity == OpenAiVerbosity.Medium) { "DeepSeek does not support text verbosity." }
    require(toolChoice == ToolChoice.Auto || tools.isNotEmpty() && toolChoice == ToolChoice.None) {
        "Unsupported DeepSeek tool choice."
    }
    val wire = DeepSeekRequest(
        model = model,
        input = input,
        reasoning = reasoning,
        instructions = instructions.takeIf { it.isNotEmpty() },
        tools = tools.takeIf { it.isNotEmpty() },
        toolChoice = toolChoice.takeIf { tools.isNotEmpty() },
        text = text.takeIf { it.format != null },
    )
    return OpenAiJsonCodec.encodeToString(DeepSeekRequest.serializer(), wire).encodeToByteArray()
}

/** A positive field list keeps Codex defaults out even when the shared codec encodes defaults. */
@Serializable
private data class DeepSeekRequest(
    val model: OpenAiModelId,
    @Serializable(with = DeepSeekInput::class)
    val input: List<ResponseItem>,
    val reasoning: Reasoning,
    val instructions: String?,
    @Serializable(with = DeepSeekTools::class)
    val tools: List<ToolSpec>?,
    @SerialName("tool_choice")
    val toolChoice: ToolChoice?,
    val text: TextControls?,
    val stream: Boolean = true,
)

@Serializable
private data class PlainReasoning(val content: List<ReasoningItemContent>, val type: String = "reasoning")

private object DeepSeekInput : KSerializer<List<ResponseItem>> by ListSerializer(
    object : KSerializer<ResponseItem> by ResponseItem.serializer() {
        override fun serialize(encoder: Encoder, value: ResponseItem) {
            when (value) {
                is ResponseItem.Reasoning -> {
                    val content = requireNotNull(value.content)
                    require(content.isNotEmpty() && content.all { it is ReasoningItemContent.ReasoningText }) {
                        "DeepSeek requires projected plaintext reasoning."
                    }
                    PlainReasoning.serializer().serialize(encoder, PlainReasoning(content))
                }
                is ResponseItem.Message,
                is ResponseItem.FunctionCall,
                is ResponseItem.CustomToolCall,
                is ResponseItem.FunctionCallOutput,
                is ResponseItem.CustomToolCallOutput ->
                    encoder.encodeSerializableValue(ResponseItem.Known.serializer(), value as ResponseItem.Known)
                else -> throw IllegalArgumentException("Unsupported DeepSeek input item.")
            }
        }
    },
)

@Serializable
private data class CustomToolName(val name: String, val type: String = "custom")

private object DeepSeekTools : KSerializer<List<ToolSpec>> by ListSerializer(
    object : KSerializer<ToolSpec> by ToolSpec.serializer() {
        override fun serialize(encoder: Encoder, value: ToolSpec) {
            when (value) {
                is ResponsesApiTool -> {
                    require(value.deferLoading != true) { "DeepSeek does not support deferred tools." }
                    encoder.encodeSerializableValue(ToolSpec.serializer(), value.copy(deferLoading = null))
                }
                is FreeformTool -> {
                    require(value.name == "apply_patch") { "Unsupported DeepSeek custom tool." }
                    CustomToolName.serializer().serialize(encoder, CustomToolName(value.name))
                }
                else -> throw IllegalArgumentException("Unsupported DeepSeek tool.")
            }
        }
    },
)
