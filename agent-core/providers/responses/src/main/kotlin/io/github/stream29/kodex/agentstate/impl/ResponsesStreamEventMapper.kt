package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ReasoningItemContent
import io.github.stream29.kodex.openai.ReasoningItemReasoningSummary
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import kotlinx.serialization.json.JsonPrimitive

/** Translates one Responses attempt into the provider host's ordered output stream. */
internal class ResponsesStreamEventMapper {
    private enum class TextKind { Message, Summary, Reasoning }
    private data class TextPart(val outputIndex: Long, val kind: TextKind, val index: Long)
    private class Tool(var itemId: String?, val start: AgentStreamEvent.ToolCallStarted) {
        val input = StringBuilder(start.initialInput.orEmpty())
    }

    private val textSlots = mutableMapOf<TextPart, String>()
    private val startedItems = mutableSetOf<Long>()
    private val tools = mutableMapOf<Long, Tool>()

    fun map(event: ResponsesStreamEvent): List<AgentStreamEvent> = when (event) {
        is ResponsesStreamEvent.OutputItemAdded -> mapItem(event.outputIndex, event.item, done = false)
        is ResponsesStreamEvent.OutputItemDone -> mapItem(event.outputIndex, event.item, done = true)
        is ResponsesStreamEvent.ContentPartAdded -> listOf(messagePart(event.outputIndex, event.contentIndex, event.part))
        is ResponsesStreamEvent.ContentPartDone -> listOf(messagePart(event.outputIndex, event.contentIndex, event.part))
        is ResponsesStreamEvent.OutputTextDelta ->
            listOf(AgentStreamEvent.TextDelta(slot(event.outputIndex, TextKind.Message, event.contentIndex), event.delta))
        is ResponsesStreamEvent.OutputTextDone ->
            listOf(AgentStreamEvent.TextReplace(slot(event.outputIndex, TextKind.Message, event.contentIndex), event.text))
        is ResponsesStreamEvent.ReasoningSummaryTextDelta ->
            listOf(AgentStreamEvent.ReasoningDelta(slot(event.outputIndex, TextKind.Summary, event.summaryIndex), event.delta))
        is ResponsesStreamEvent.ReasoningSummaryTextDone ->
            listOf(AgentStreamEvent.ReasoningReplace(slot(event.outputIndex, TextKind.Summary, event.summaryIndex), event.text))
        is ResponsesStreamEvent.ReasoningSummaryPartAdded ->
            listOf(summaryPart(event.outputIndex, event.summaryIndex, event.part))
        is ResponsesStreamEvent.ReasoningTextDelta ->
            listOf(AgentStreamEvent.ReasoningDelta(slot(event.outputIndex, TextKind.Reasoning, event.contentIndex), event.delta))
        is ResponsesStreamEvent.ReasoningTextDone ->
            listOf(AgentStreamEvent.ReasoningReplace(slot(event.outputIndex, TextKind.Reasoning, event.contentIndex), event.text))
        is ResponsesStreamEvent.ToolCallInputDelta ->
            mapToolInput(event.itemId, event.callId, event.delta, event.outputIndex, "custom")
        is ResponsesStreamEvent.FunctionCallArgumentsDelta ->
            mapToolInput(event.itemId, event.callId, event.delta, event.outputIndex, "function")
        is ResponsesStreamEvent.ToolCallInputDone ->
            mapToolInput(event.itemId, event.callId, event.input, event.outputIndex, "custom", done = true)
        is ResponsesStreamEvent.FunctionCallArgumentsDone ->
            mapToolInput(event.itemId, event.callId, event.arguments, event.outputIndex, "function", done = true)
        is ResponsesStreamEvent.WebSearchCallInProgress -> webSearchStatus(event.outputIndex, event.itemId, "starting")
        is ResponsesStreamEvent.WebSearchCallSearching -> webSearchStatus(event.outputIndex, event.itemId, "searching")
        is ResponsesStreamEvent.WebSearchCallCompleted -> webSearchStatus(event.outputIndex, event.itemId, "completed")
        is ResponsesStreamEvent.Other -> mapOther(event)
        else -> emptyList()
    }

    private fun mapItem(outputIndex: Long, item: ResponseItem, done: Boolean): List<AgentStreamEvent> = buildList {
        val first = startedItems.add(outputIndex)
        when (item) {
            is ResponseItem.Message -> {
                if (first) add(AgentStreamEvent.MessageStarted(role = item.role.name.lowercase(), phase = item.phase))
                item.content.forEachIndexed { index, part -> add(messagePart(outputIndex, index.toLong(), part)) }
            }
            is ResponseItem.AgentMessage -> {
                if (first) add(AgentStreamEvent.AgentMessageStarted(item.author, item.recipient))
                item.content.forEachIndexed { index, part ->
                    val key = slot(outputIndex, TextKind.Message, index.toLong())
                    add(when (part) {
                        is AgentMessageInputContent.InputText -> AgentStreamEvent.TextReplace(key, part.text)
                        is AgentMessageInputContent.EncryptedContent ->
                            AgentStreamEvent.TextReplace(key, "[encrypted content]", isText = false)
                    })
                }
            }
            is ResponseItem.Reasoning -> {
                if (first) add(AgentStreamEvent.ReasoningStarted())
                item.summary.forEachIndexed { index, part -> add(summaryPart(outputIndex, index.toLong(), part)) }
                item.content.orEmpty().forEachIndexed { index, part ->
                    val text = when (part) {
                        is ReasoningItemContent.ReasoningText -> part.text
                        is ReasoningItemContent.Text -> part.text
                    }
                    add(AgentStreamEvent.ReasoningReplace(slot(outputIndex, TextKind.Reasoning, index.toLong()), text))
                }
            }
            else -> {
                val tool = item.toTool()
                if (tool != null && first) {
                    add(tool.start)
                    if (!done) tools[outputIndex] = tool
                } else if (tool != null && done) {
                    val live = tools.remove(outputIndex)
                    val finalInput = tool.start.initialInput
                    val callId = tool.start.callId
                    if (callId != null && live != null && live.start.callId == callId &&
                        finalInput != null && finalInput.length > live.input.length && finalInput.startsWith(live.input)
                    ) {
                        add(AgentStreamEvent.ToolInputDelta(callId, finalInput.substring(live.input.length)))
                    }
                } else if (first && !done) {
                    add(AgentStreamEvent.UnknownItem(item::class.simpleName))
                }
            }
        }
    }

    private fun slot(outputIndex: Long, kind: TextKind, index: Long): String =
        textSlots.getOrPut(TextPart(outputIndex, kind, index)) { textSlots.size.toString() }

    private fun messagePart(outputIndex: Long, index: Long, part: ContentItem): AgentStreamEvent.TextReplace {
        val key = slot(outputIndex, TextKind.Message, index)
        return when (part) {
            is ContentItem.InputText -> AgentStreamEvent.TextReplace(key, part.text)
            is ContentItem.OutputText -> AgentStreamEvent.TextReplace(key, part.text)
            is ContentItem.InputImage -> AgentStreamEvent.TextReplace(key, "[image]", isText = false)
        }
    }

    private fun summaryPart(outputIndex: Long, index: Long, part: ReasoningItemReasoningSummary) =
        when (part) {
            is ReasoningItemReasoningSummary.SummaryText ->
                AgentStreamEvent.ReasoningReplace(slot(outputIndex, TextKind.Summary, index), part.text)
        }

    private fun mapToolInput(
        itemId: String?,
        callId: String?,
        delta: String,
        outputIndex: Long?,
        kind: String,
        done: Boolean = false,
    ): List<AgentStreamEvent> {
        if (itemId == null && callId == null && outputIndex == null) return emptyList()
        val tool = (if (outputIndex != null) tools[outputIndex] else tools.values.singleOrNull {
            if (callId != null) it.start.callId == callId else it.itemId == itemId
        }) ?: return emptyList()
        val key = tool.start.callId ?: return emptyList()
        if (tool.start.kind != kind) return emptyList()
        if (callId != null && callId != key) return emptyList()
        if (itemId != null) {
            val knownItemId = tool.itemId
            if (knownItemId != null && knownItemId != itemId) return emptyList()
            if (knownItemId == null) {
                if (tools.values.any { it.itemId == itemId }) return emptyList()
                tool.itemId = itemId
            }
        }
        val suffix = if (done) {
            if (!delta.startsWith(tool.input)) return emptyList()
            delta.substring(tool.input.length)
        } else delta
        if (suffix.isEmpty()) return emptyList()
        tool.input.append(suffix)
        return listOf(AgentStreamEvent.ToolInputDelta(key, suffix))
    }

    // The host event has no status slot, so only emit when there is no competing tool.
    private fun webSearchStatus(outputIndex: Long, itemId: String, status: String): List<AgentStreamEvent> {
        val tool = tools[outputIndex] ?: return emptyList()
        if (tools.size != 1 || tool.start.kind != "web_search" || tool.itemId?.let { it != itemId } == true) return emptyList()
        return listOf(AgentStreamEvent.ToolStatusChanged(status))
    }

    private fun mapOther(event: ResponsesStreamEvent.Other): List<AgentStreamEvent> {
        val payload = event.payload
        return listOf(AgentStreamEvent.UnknownItem((payload as? JsonPrimitive)?.takeIf { it.isString }?.content ?: payload.toString()))
    }

    private fun ResponseItem.toTool(): Tool? = when (this) {
        is ResponseItem.FunctionCall -> Tool(id?.value, AgentStreamEvent.ToolCallStarted(
            callId, qualifiedName(namespace, name), "function", initialInput = arguments.takeIf(String::isNotEmpty),
        ))
        is ResponseItem.CustomToolCall -> Tool(id?.value, AgentStreamEvent.ToolCallStarted(
            callId, qualifiedName(namespace, name), "custom", status = status, initialInput = input.takeIf(String::isNotEmpty),
        ))
        is ResponseItem.ClientToolSearchCall -> Tool(id?.value, AgentStreamEvent.ToolCallStarted(
            callId, "tool_search", "client_tool_search", status = status, initialInput = arguments.toString(),
        ))
        is ResponseItem.ServerToolSearchCall -> Tool(id?.value, AgentStreamEvent.ToolCallStarted(
            id?.value, "tool_search", "server_tool_search", status = status, initialInput = arguments.toString(),
        ))
        is ResponseItem.WebSearchCall -> Tool(id?.value,
            AgentStreamEvent.ToolCallStarted(id?.value, "web_search", "web_search", status = status))
        is ResponseItem.ImageGenerationCall -> Tool(id?.value,
            AgentStreamEvent.ToolCallStarted(id?.value, "image_generation", "image_generation", status = status))
        is ResponseItem.LocalShellCall -> Tool(id?.value,
            AgentStreamEvent.ToolCallStarted(callId ?: id?.value, "local_shell", "local_shell", status = status.name.lowercase()))
        else -> null
    }

    private fun qualifiedName(namespace: String?, name: String): String = namespace?.let { "$it.$name" } ?: name
}
