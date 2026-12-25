package io.github.stream29.kodex.provider.llm.responses

import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ReasoningItemContent
import io.github.stream29.kodex.openai.ReasoningItemReasoningSummary
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesStreamEvent

/** Translates one Responses attempt into the provider host's ordered output stream. */
internal class ResponsesStreamEventMapper {
    private enum class TextKind { Message, Summary, Reasoning }
    private data class TextPart(val outputIndex: Long, val kind: TextKind, val index: Long)

    private sealed interface ItemEntry {
        data object Unknown : ItemEntry

        sealed class Known(
            val outputIndex: Long,
            var itemId: String?,
            var closed: Boolean = false,
        ) : ItemEntry

        class Message(outputIndex: Long, itemId: String?) : Known(outputIndex, itemId)
        class AgentMessage(outputIndex: Long, itemId: String?) : Known(outputIndex, itemId)
        class Reasoning(outputIndex: Long, itemId: String?) : Known(outputIndex, itemId)
        class Tool(
            outputIndex: Long,
            itemId: String?,
            val callId: String?,
            val kind: String,
            var input: StringBuilder?,
        ) : Known(outputIndex, itemId)
    }

    private data class ToolDescriptor(
        val itemId: String?,
        val kind: String,
        val start: AgentStreamEvent.ToolCallStarted,
    )

    private val textSlots = mutableMapOf<TextPart, String>()
    private val items = mutableMapOf<Long, ItemEntry>()

    fun hasOpenItems(): Boolean = items.values.any { it is ItemEntry.Known && !it.closed }

    fun map(event: ResponsesStreamEvent): List<AgentStreamEvent> = when (event) {
        is ResponsesStreamEvent.OutputItemAdded -> mapItem(event.outputIndex, event.item, done = false)
        is ResponsesStreamEvent.OutputItemDone -> mapItem(event.outputIndex, event.item, done = true)
        is ResponsesStreamEvent.ContentPartAdded ->
            if (!acceptFragment(event.outputIndex, event.itemId) { it is ItemEntry.Message }) emptyList()
            else listOf(messagePart(event.outputIndex, event.contentIndex, event.part))
        is ResponsesStreamEvent.ContentPartDone ->
            if (!acceptFragment(event.outputIndex, event.itemId) { it is ItemEntry.Message }) emptyList()
            else listOf(messagePart(event.outputIndex, event.contentIndex, event.part))
        is ResponsesStreamEvent.OutputTextDelta ->
            if (!acceptFragment(event.outputIndex, event.itemId) { it is ItemEntry.Message || it is ItemEntry.AgentMessage }) emptyList()
            else listOf(
                AgentStreamEvent.TextDelta(
                    slot(event.outputIndex, TextKind.Message, event.contentIndex),
                    event.delta,
                    outputIndex = event.outputIndex,
                ),
            )
        is ResponsesStreamEvent.OutputTextDone ->
            if (!acceptFragment(event.outputIndex, event.itemId) { it is ItemEntry.Message || it is ItemEntry.AgentMessage }) emptyList()
            else listOf(
                AgentStreamEvent.TextReplace(
                    slot(event.outputIndex, TextKind.Message, event.contentIndex),
                    event.text,
                    outputIndex = event.outputIndex,
                ),
            )
        is ResponsesStreamEvent.ReasoningSummaryTextDelta ->
            if (!acceptFragment(event.outputIndex, event.itemId) { it is ItemEntry.Reasoning }) emptyList()
            else listOf(
                AgentStreamEvent.ReasoningDelta(
                    slot(event.outputIndex, TextKind.Summary, event.summaryIndex),
                    event.delta,
                    outputIndex = event.outputIndex,
                ),
            )
        is ResponsesStreamEvent.ReasoningSummaryTextDone ->
            if (!acceptFragment(event.outputIndex, event.itemId) { it is ItemEntry.Reasoning }) emptyList()
            else listOf(
                AgentStreamEvent.ReasoningReplace(
                    slot(event.outputIndex, TextKind.Summary, event.summaryIndex),
                    event.text,
                    outputIndex = event.outputIndex,
                ),
            )
        is ResponsesStreamEvent.ReasoningSummaryPartAdded ->
            if (!acceptFragment(event.outputIndex, event.itemId) { it is ItemEntry.Reasoning }) emptyList()
            else listOf(summaryPart(event.outputIndex, event.summaryIndex, event.part))
        is ResponsesStreamEvent.ReasoningTextDelta ->
            if (!acceptFragment(event.outputIndex, event.itemId) { it is ItemEntry.Reasoning }) emptyList()
            else listOf(
                AgentStreamEvent.ReasoningDelta(
                    slot(event.outputIndex, TextKind.Reasoning, event.contentIndex),
                    event.delta,
                    outputIndex = event.outputIndex,
                ),
            )
        is ResponsesStreamEvent.ReasoningTextDone ->
            if (!acceptFragment(event.outputIndex, event.itemId) { it is ItemEntry.Reasoning }) emptyList()
            else listOf(
                AgentStreamEvent.ReasoningReplace(
                    slot(event.outputIndex, TextKind.Reasoning, event.contentIndex),
                    event.text,
                    outputIndex = event.outputIndex,
                ),
            )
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
        else -> emptyList()
    }

    private fun mapItem(outputIndex: Long, item: ResponseItem, done: Boolean): List<AgentStreamEvent> {
        val existing = items[outputIndex]
        if (existing is ItemEntry.Unknown) return emptyList()
        if (existing is ItemEntry.Known && existing.closed) return emptyList()

        return buildList {
            when (item) {
                is ResponseItem.Message -> {
                    val itemId = item.id?.value
                    val entry = if (existing == null) {
                        ItemEntry.Message(outputIndex, itemId).also {
                            items[outputIndex] = it
                            add(
                                AgentStreamEvent.MessageStarted(
                                    role = item.role.name.lowercase(),
                                    phase = item.phase,
                                    outputIndex = outputIndex,
                                ),
                            )
                        }
                    } else {
                        if (existing !is ItemEntry.Message || !canAcceptItemId(existing, itemId)) return emptyList()
                        bindItemId(existing, itemId)
                        existing
                    }
                    item.content.forEachIndexed { index, part ->
                        add(messagePart(outputIndex, index.toLong(), part))
                    }
                    if (done) {
                        entry.closed = true
                        add(AgentStreamEvent.ItemEnded(outputIndex))
                    }
                }
                is ResponseItem.AgentMessage -> {
                    val itemId = item.id?.value
                    val entry = if (existing == null) {
                        ItemEntry.AgentMessage(outputIndex, itemId).also {
                            items[outputIndex] = it
                            add(
                                AgentStreamEvent.AgentMessageStarted(
                                    author = item.author,
                                    recipient = item.recipient,
                                    outputIndex = outputIndex,
                                ),
                            )
                        }
                    } else {
                        if (existing !is ItemEntry.AgentMessage || !canAcceptItemId(existing, itemId)) return emptyList()
                        bindItemId(existing, itemId)
                        existing
                    }
                    item.content.forEachIndexed { index, part ->
                        add(agentMessagePart(outputIndex, index.toLong(), part))
                    }
                    if (done) {
                        entry.closed = true
                        add(AgentStreamEvent.ItemEnded(outputIndex))
                    }
                }
                is ResponseItem.Reasoning -> {
                    val itemId = item.id?.value
                    val entry = if (existing == null) {
                        ItemEntry.Reasoning(outputIndex, itemId).also {
                            items[outputIndex] = it
                            add(AgentStreamEvent.ReasoningStarted(outputIndex = outputIndex))
                        }
                    } else {
                        if (existing !is ItemEntry.Reasoning || !canAcceptItemId(existing, itemId)) return emptyList()
                        bindItemId(existing, itemId)
                        existing
                    }
                    item.summary.forEachIndexed { index, part ->
                        add(summaryPart(outputIndex, index.toLong(), part))
                    }
                    item.content.orEmpty().forEachIndexed { index, part ->
                        add(reasoningContentPart(outputIndex, index.toLong(), part))
                    }
                    if (done) {
                        entry.closed = true
                        add(AgentStreamEvent.ItemEnded(outputIndex))
                    }
                }
                else -> {
                    val tool = item.toTool(outputIndex)
                    if (tool == null) {
                        if (existing == null) {
                            items[outputIndex] = ItemEntry.Unknown
                            if (!done) add(AgentStreamEvent.UnknownItem(item::class.simpleName))
                        }
                        return@buildList
                    }
                    if (existing == null) {
                        items[outputIndex] = ItemEntry.Tool(
                            outputIndex = outputIndex,
                            itemId = tool.itemId,
                            callId = tool.start.callId,
                            kind = tool.kind,
                            input = if (done) null else StringBuilder(tool.start.initialInput.orEmpty()),
                        ).apply { closed = done }
                        add(tool.start)
                        if (done) add(AgentStreamEvent.ItemEnded(outputIndex))
                    } else {
                        if (existing !is ItemEntry.Tool || existing.kind != tool.kind) return emptyList()
                        if (existing.callId != null && tool.start.callId != null && existing.callId != tool.start.callId) {
                            return emptyList()
                        }
                        if (!canAcceptItemId(existing, tool.itemId)) return emptyList()
                        bindItemId(existing, tool.itemId)
                        if (done) {
                            val liveInput = existing.input
                            val finalInput = tool.start.initialInput
                            val callId = existing.callId
                            if (callId != null &&
                                tool.start.callId == callId &&
                                liveInput != null &&
                                finalInput != null &&
                                finalInput.length > liveInput.length &&
                                finalInput.startsWith(liveInput)
                            ) {
                                add(
                                    AgentStreamEvent.ToolInputDelta(
                                        callId,
                                        finalInput.substring(liveInput.length),
                                        outputIndex = outputIndex,
                                    ),
                                )
                            }
                            existing.input = null
                            existing.closed = true
                            add(AgentStreamEvent.ItemEnded(outputIndex))
                        }
                    }
                }
            }
        }
    }

    private fun acceptFragment(
        outputIndex: Long,
        itemId: String,
        accepts: (ItemEntry.Known) -> Boolean,
    ): Boolean {
        val existing = items[outputIndex] ?: return true
        if (existing !is ItemEntry.Known || existing.closed || !accepts(existing)) return false
        if (!canAcceptItemId(existing, itemId)) return false
        bindItemId(existing, itemId)
        return true
    }

    private fun canAcceptItemId(entry: ItemEntry.Known, itemId: String?): Boolean {
        if (itemId == null) return true
        val known = entry.itemId
        if (known != null) return known == itemId
        return items.values.none { it !== entry && it is ItemEntry.Known && it.itemId == itemId }
    }

    private fun bindItemId(entry: ItemEntry.Known, itemId: String?) {
        if (entry.itemId == null && itemId != null) {
            entry.itemId = itemId
        }
    }

    private fun slot(outputIndex: Long, kind: TextKind, index: Long): String =
        textSlots.getOrPut(TextPart(outputIndex, kind, index)) { textSlots.size.toString() }

    private fun messagePart(outputIndex: Long, index: Long, part: ContentItem): AgentStreamEvent.TextReplace {
        val key = slot(outputIndex, TextKind.Message, index)
        return when (part) {
            is ContentItem.InputText -> AgentStreamEvent.TextReplace(key, part.text, outputIndex = outputIndex)
            is ContentItem.OutputText -> AgentStreamEvent.TextReplace(key, part.text, outputIndex = outputIndex)
            is ContentItem.InputImage -> AgentStreamEvent.TextReplace(key, "[image]", isText = false, outputIndex = outputIndex)
        }
    }

    private fun agentMessagePart(
        outputIndex: Long,
        index: Long,
        part: AgentMessageInputContent,
    ): AgentStreamEvent.TextReplace {
        val key = slot(outputIndex, TextKind.Message, index)
        return when (part) {
            is AgentMessageInputContent.InputText -> AgentStreamEvent.TextReplace(key, part.text, outputIndex = outputIndex)
            is AgentMessageInputContent.EncryptedContent ->
                AgentStreamEvent.TextReplace(key, "[encrypted content]", isText = false, outputIndex = outputIndex)
        }
    }

    private fun summaryPart(
        outputIndex: Long,
        index: Long,
        part: ReasoningItemReasoningSummary,
    ): AgentStreamEvent.ReasoningReplace =
        when (part) {
            is ReasoningItemReasoningSummary.SummaryText ->
                AgentStreamEvent.ReasoningReplace(
                    slot(outputIndex, TextKind.Summary, index),
                    part.text,
                    outputIndex = outputIndex,
                )
        }

    private fun reasoningContentPart(
        outputIndex: Long,
        index: Long,
        part: ReasoningItemContent,
    ): AgentStreamEvent.ReasoningReplace {
        val text = when (part) {
            is ReasoningItemContent.ReasoningText -> part.text
            is ReasoningItemContent.Text -> part.text
        }
        return AgentStreamEvent.ReasoningReplace(
            slot(outputIndex, TextKind.Reasoning, index),
            text,
            outputIndex = outputIndex,
        )
    }

    private fun mapToolInput(
        itemId: String?,
        callId: String?,
        delta: String,
        outputIndex: Long?,
        kind: String,
        done: Boolean = false,
    ): List<AgentStreamEvent> {
        if (outputIndex == null && itemId == null && callId == null) return emptyList()
        val tool = if (outputIndex != null) {
            items[outputIndex] as? ItemEntry.Tool
        } else {
            items.values.filterIsInstance<ItemEntry.Tool>().singleOrNull { candidate ->
                if (callId != null) {
                    candidate.callId == callId && (itemId == null || candidate.itemId == null || candidate.itemId == itemId)
                } else {
                    candidate.itemId == itemId
                }
            }
        } ?: return emptyList()
        if (tool.closed) return emptyList()
        val key = tool.callId ?: return emptyList()
        if (tool.kind != kind) return emptyList()
        if (callId != null && callId != key) return emptyList()
        if (!canAcceptItemId(tool, itemId)) return emptyList()
        val input = tool.input ?: return emptyList()
        bindItemId(tool, itemId)
        val suffix = if (done) {
            if (!delta.startsWith(input)) return emptyList()
            delta.substring(input.length)
        } else delta
        if (suffix.isEmpty()) return emptyList()
        input.append(suffix)
        return listOf(AgentStreamEvent.ToolInputDelta(key, suffix, outputIndex = tool.outputIndex))
    }

    // The host event has no status slot, so only emit when there is no competing open tool.
    private fun webSearchStatus(outputIndex: Long, itemId: String, status: String): List<AgentStreamEvent> {
        val tool = (items[outputIndex] as? ItemEntry.Tool)?.takeIf { !it.closed } ?: return emptyList()
        val openToolsCount = items.values.count { it is ItemEntry.Tool && !it.closed }
        if (openToolsCount != 1 || tool.kind != "web_search" || !canAcceptItemId(tool, itemId)) return emptyList()
        bindItemId(tool, itemId)
        return listOf(AgentStreamEvent.ToolStatusChanged(status))
    }

    private fun ResponseItem.toTool(outputIndex: Long): ToolDescriptor? = when (this) {
        is ResponseItem.FunctionCall -> ToolDescriptor(
            id?.value,
            "function",
            AgentStreamEvent.ToolCallStarted(
                callId,
                qualifiedName(namespace, name),
                "function",
                initialInput = arguments.takeIf(String::isNotEmpty),
                outputIndex = outputIndex,
            ),
        )
        is ResponseItem.CustomToolCall -> ToolDescriptor(
            id?.value,
            "custom",
            AgentStreamEvent.ToolCallStarted(
                callId,
                qualifiedName(namespace, name),
                "custom",
                status = status,
                initialInput = input.takeIf(String::isNotEmpty),
                outputIndex = outputIndex,
            ),
        )
        is ResponseItem.ClientToolSearchCall -> ToolDescriptor(
            id?.value,
            "client_tool_search",
            AgentStreamEvent.ToolCallStarted(
                callId,
                "tool_search",
                "client_tool_search",
                status = status,
                initialInput = arguments.toString(),
                outputIndex = outputIndex,
            ),
        )
        is ResponseItem.ServerToolSearchCall -> ToolDescriptor(
            id?.value,
            "server_tool_search",
            AgentStreamEvent.ToolCallStarted(
                id?.value,
                "tool_search",
                "server_tool_search",
                status = status,
                initialInput = arguments.toString(),
                outputIndex = outputIndex,
            ),
        )
        is ResponseItem.WebSearchCall -> ToolDescriptor(
            id?.value,
            "web_search",
            AgentStreamEvent.ToolCallStarted(
                id?.value,
                "web_search",
                "web_search",
                status = status,
                outputIndex = outputIndex,
            ),
        )
        is ResponseItem.ImageGenerationCall -> ToolDescriptor(
            id?.value,
            "image_generation",
            AgentStreamEvent.ToolCallStarted(
                id?.value,
                "image_generation",
                "image_generation",
                status = status,
                outputIndex = outputIndex,
            ),
        )
        is ResponseItem.LocalShellCall -> ToolDescriptor(
            id?.value,
            "local_shell",
            AgentStreamEvent.ToolCallStarted(
                callId ?: id?.value,
                "local_shell",
                "local_shell",
                status = status.name.lowercase(),
                outputIndex = outputIndex,
            ),
        )
        else -> null
    }

    private fun qualifiedName(namespace: String?, name: String): String = namespace?.let { "$it.$name" } ?: name
}
