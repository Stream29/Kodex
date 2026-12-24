package io.github.stream29.kodex.provider.llm.responses

import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ReasoningItemContent
import io.github.stream29.kodex.openai.ReasoningItemReasoningSummary
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesStreamEvent

/** Counts only visible strings from this attempt; never reads a persisted history window. */
internal class ResponseOutputEstimate {
    private val completedItems = mutableMapOf<Long, OutputLength>()
    private val parts = mutableMapOf<PartKey, PartLength>()

    fun observe(event: ResponsesStreamEvent) {
        when (event) {
            is ResponsesStreamEvent.OutputItemDone -> completedItems[event.outputIndex] = event.item.outputLength()
            is ResponsesStreamEvent.OutputTextDone ->
                record(event.outputIndex, event.contentIndex, PartKind.Message, event.text, done = true)
            is ResponsesStreamEvent.ContentPartDone -> {
                val part = event.part as? ContentItem.OutputText ?: return
                record(event.outputIndex, event.contentIndex, PartKind.Message, part.text, done = true)
            }
            is ResponsesStreamEvent.OutputTextDelta ->
                record(event.outputIndex, event.contentIndex, PartKind.Message, event.delta)
            is ResponsesStreamEvent.ReasoningTextDone ->
                record(event.outputIndex, event.contentIndex, PartKind.Reasoning, event.text, done = true)
            is ResponsesStreamEvent.ReasoningTextDelta ->
                record(event.outputIndex, event.contentIndex, PartKind.Reasoning, event.delta)
            is ResponsesStreamEvent.ReasoningSummaryTextDone ->
                record(event.outputIndex, event.summaryIndex, PartKind.Summary, event.text, done = true)
            is ResponsesStreamEvent.ReasoningSummaryTextDelta ->
                record(event.outputIndex, event.summaryIndex, PartKind.Summary, event.delta)
            else -> Unit
        }
    }

    fun estimatedTokens(response: Response): Long? {
        val items = completedItems.toMutableMap()
        for ((index, item) in response.output.withIndex()) {
            items[index.toLong()] = item.outputLength()
        }
        val streamed = parts.entries.groupBy { it.key.outputIndex }
        var messageChars: Long? = null
        var otherChars: Long? = null
        var hasStructuredMessage = false
        for (index in items.keys + streamed.keys) {
            val item = items[index]
            val itemParts = streamed[index].orEmpty()
            fun partLength(kind: PartKind): Long? =
                itemParts.filter { it.key.kind == kind }.takeIf { it.isNotEmpty() }?.sumOf { it.value.length }

            val message = item?.text ?: partLength(PartKind.Message)
            val reasoning = item?.reasoning ?: partLength(PartKind.Reasoning) ?: partLength(PartKind.Summary)
            if (item?.text != null) hasStructuredMessage = true
            if (message != null) messageChars = (messageChars ?: 0L) + message
            if (reasoning != null || item?.tool != null) {
                otherChars = (otherChars ?: 0L) + (reasoning ?: 0L) + (item?.tool ?: 0L)
            }
        }
        // The aggregate is an alternate representation, never added to individual text parts.
        val textLength = response.outputText?.length?.toLong()?.takeUnless { hasStructuredMessage } ?: messageChars
        if (textLength == null && otherChars == null) return null
        val chars = (textLength ?: 0L) + (otherChars ?: 0L)
        // Four UTF-16 code units per token, rounded up once over the whole output.
        return chars / 4 + if (chars % 4 == 0L) 0L else 1L
    }

    private fun record(outputIndex: Long, partIndex: Long, kind: PartKind, text: String, done: Boolean = false) {
        val key = PartKey(outputIndex, partIndex, kind)
        val previous = parts[key]
        if (done || previous?.done != true) {
            parts[key] = PartLength((if (done) 0L else previous?.length ?: 0L) + text.length, done)
        }
    }

    private enum class PartKind { Message, Reasoning, Summary }
    private data class PartKey(val outputIndex: Long, val partIndex: Long, val kind: PartKind)
    private data class PartLength(val length: Long, val done: Boolean)
}

private data class OutputLength(val text: Long? = null, val reasoning: Long? = null, val tool: Long? = null)

private fun ResponseItem.outputLength(): OutputLength = when (this) {
    is ResponseItem.Message -> if (role == MessageRole.Assistant) {
        val lengths = content.filterIsInstance<ContentItem.OutputText>().map { it.text.length.toLong() }
        OutputLength(text = lengths.takeUnless { it.isEmpty() }?.sum())
    } else {
        OutputLength()
    }
    is ResponseItem.FunctionCall -> OutputLength(tool = arguments.length.toLong())
    is ResponseItem.CustomToolCall -> OutputLength(tool = input.length.toLong())
    is ResponseItem.ClientToolSearchCall -> OutputLength(tool = arguments.toString().length.toLong())
    is ResponseItem.ServerToolSearchCall -> OutputLength(tool = arguments.toString().length.toLong())
    is ResponseItem.Reasoning -> OutputLength(reasoning = visibleReasoningLength())
    else -> OutputLength()
}

private fun ResponseItem.Reasoning.visibleReasoningLength(): Long? {
    val contents = content.orEmpty()
    return if (contents.isNotEmpty()) contents.sumOf {
        when (it) {
            is ReasoningItemContent.ReasoningText -> it.text.length.toLong()
            is ReasoningItemContent.Text -> it.text.length.toLong()
        }
    } else summary.takeUnless { it.isEmpty() }?.sumOf {
        when (it) {
            is ReasoningItemReasoningSummary.SummaryText -> it.text.length.toLong()
        }
    }
}
