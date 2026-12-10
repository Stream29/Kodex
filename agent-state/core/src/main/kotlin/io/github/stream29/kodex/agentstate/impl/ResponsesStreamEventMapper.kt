package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstate.contract.AgentStreamKind
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ReasoningItemReasoningSummary
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import kotlinx.serialization.json.JsonPrimitive

internal fun ResponseItem.toAgentStreamKind(): AgentStreamKind = when (this) {
    is ResponseItem.Message -> AgentStreamKind.Message
    is ResponseItem.AgentMessage -> AgentStreamKind.AgentMessage
    is ResponseItem.Reasoning -> AgentStreamKind.Reasoning
    is ResponseItem.ToolCall,
    is ResponseItem.ToolCallOutput,
    is ResponseItem.LocalShellCall,
    is ResponseItem.ServerToolSearchCall,
    is ResponseItem.ServerToolSearchOutput,
    is ResponseItem.WebSearchCall,
    is ResponseItem.ImageGenerationCall,
    -> AgentStreamKind.ToolCall
    else -> AgentStreamKind.Unknown
}

internal fun ResponseItem.toInitialAgentStreamEvents(): List<AgentStreamEvent> = buildList {
    when (this@toInitialAgentStreamEvents) {
        is ResponseItem.Message -> {
            add(AgentStreamEvent.MessageStarted(role = role.name.lowercase()))
            content.forEachIndexed { index, part ->
                val text = part.streamingTextOrNull()
                if (!text.isNullOrBlank()) {
                    add(AgentStreamEvent.TextReplace(index.toString(), text, isText = part !is ContentItem.InputImage))
                }
            }
        }
        is ResponseItem.AgentMessage -> {
            add(AgentStreamEvent.AgentMessageStarted(author = author, recipient = recipient))
            content.forEachIndexed { index, part ->
                val text = when (part) {
                    is AgentMessageInputContent.InputText -> part.text
                    is AgentMessageInputContent.EncryptedContent -> "[encrypted content]"
                }
                if (text.isNotBlank()) {
                    add(AgentStreamEvent.TextReplace(
                        index.toString(), text, isText = part is AgentMessageInputContent.InputText,
                    ))
                }
            }
        }
        is ResponseItem.Reasoning -> {
            add(AgentStreamEvent.ReasoningStarted())
            summary.forEachIndexed { index, part ->
                val text = (part as? ReasoningItemReasoningSummary.SummaryText)?.text
                if (!text.isNullOrBlank()) {
                    add(AgentStreamEvent.ReasoningReplace(index.toString(), text))
                }
            }
        }
        is ResponseItem.FunctionCall -> {
            add(
                AgentStreamEvent.ToolCallStarted(
                    callId = callId,
                    name = namespace?.let { "$it.$name" } ?: name,
                    kind = "function",
                    initialInput = arguments.takeIf(String::isNotBlank),
                ),
            )
        }
        is ResponseItem.CustomToolCall -> {
            add(
                AgentStreamEvent.ToolCallStarted(
                    callId = callId,
                    name = namespace?.let { "$it.$name" } ?: name,
                    kind = "custom",
                    initialInput = input.takeIf(String::isNotBlank),
                ),
            )
        }
        is ResponseItem.ClientToolSearchCall -> {
            add(
                AgentStreamEvent.ToolCallStarted(
                    callId = callId,
                    name = "tool_search",
                    kind = "client_tool_search",
                    initialInput = arguments.toString().takeIf(String::isNotBlank),
                ),
            )
        }
        is ResponseItem.ServerToolSearchCall -> {
            add(
                AgentStreamEvent.ToolCallStarted(
                    callId = id?.value,
                    name = "tool_search",
                    kind = "server_tool_search",
                    status = status,
                    initialInput = arguments.toString().takeIf(String::isNotBlank),
                ),
            )
        }
        is ResponseItem.WebSearchCall -> {
            add(
                AgentStreamEvent.ToolCallStarted(
                    callId = id?.value,
                    name = "web_search",
                    kind = "web_search",
                    status = status,
                ),
            )
        }
        is ResponseItem.ImageGenerationCall -> {
            add(
                AgentStreamEvent.ToolCallStarted(
                    callId = id?.value,
                    name = "image_generation",
                    kind = "image_generation",
                    status = status,
                ),
            )
        }
        is ResponseItem.LocalShellCall -> {
            add(
                AgentStreamEvent.ToolCallStarted(
                    callId = callId ?: id?.value,
                    name = "local_shell",
                    kind = "local_shell",
                    status = status.name.lowercase(),
                ),
            )
        }
        else -> add(AgentStreamEvent.UnknownItem(this@toInitialAgentStreamEvents::class.simpleName))
    }
}

internal fun ResponsesStreamEvent.toAgentStreamEvents(currentToolKey: String?): List<AgentStreamEvent> = when (this) {
    is ResponsesStreamEvent.OutputItemAdded -> item.toInitialAgentStreamEvents()
    is ResponsesStreamEvent.ContentPartAdded -> part.streamingTextOrNull()?.let {
        listOf(AgentStreamEvent.TextReplace(contentIndex.toString(), it, isText = part !is ContentItem.InputImage))
    }.orEmpty()
    is ResponsesStreamEvent.ContentPartDone -> part.streamingTextOrNull()?.let {
        listOf(AgentStreamEvent.TextReplace(contentIndex.toString(), it, isText = part !is ContentItem.InputImage))
    }.orEmpty()
    is ResponsesStreamEvent.OutputTextDelta -> listOf(AgentStreamEvent.TextDelta(contentIndex.toString(), delta))
    is ResponsesStreamEvent.OutputTextDone -> listOf(AgentStreamEvent.TextReplace(contentIndex.toString(), text))
    is ResponsesStreamEvent.ReasoningSummaryTextDelta -> listOf(AgentStreamEvent.ReasoningDelta(summaryIndex.toString(), delta))
    is ResponsesStreamEvent.ReasoningSummaryTextDone -> listOf(AgentStreamEvent.ReasoningReplace(summaryIndex.toString(), text))
    is ResponsesStreamEvent.ReasoningSummaryPartAdded -> (part as? ReasoningItemReasoningSummary.SummaryText)?.let {
        listOf(AgentStreamEvent.ReasoningReplace(summaryIndex.toString(), it.text))
    }.orEmpty()
    is ResponsesStreamEvent.ToolCallInputDelta -> {
        val slot = currentToolKey ?: callId ?: itemId ?: "0"
        listOf(AgentStreamEvent.ToolInputDelta(slot, delta))
    }
    is ResponsesStreamEvent.WebSearchCallInProgress -> listOf(AgentStreamEvent.ToolStatusChanged("starting"))
    is ResponsesStreamEvent.WebSearchCallSearching -> listOf(AgentStreamEvent.ToolStatusChanged("searching"))
    is ResponsesStreamEvent.WebSearchCallCompleted -> listOf(AgentStreamEvent.ToolStatusChanged("completed"))
    is ResponsesStreamEvent.Other -> listOf(AgentStreamEvent.UnknownItem(
        (payload as? JsonPrimitive)?.takeIf { it.isString }?.content ?: payload.toString(),
    ))
    else -> emptyList()
}

internal fun ResponseItem.streamingToolInputKey(): String? = when (this) {
    is ResponseItem.ToolCall -> callId
    is ResponseItem.LocalShellCall -> callId ?: id?.value
    is ResponseItem.ServerToolSearchCall -> id?.value
    is ResponseItem.WebSearchCall -> id?.value
    is ResponseItem.ImageGenerationCall -> id?.value
    else -> null
}

private fun ContentItem.streamingTextOrNull(): String? = when (this) {
    is ContentItem.InputText -> text
    is ContentItem.OutputText -> text
    is ContentItem.InputImage -> "[image]"
}
