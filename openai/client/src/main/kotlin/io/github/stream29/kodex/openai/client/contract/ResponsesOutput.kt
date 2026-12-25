package io.github.stream29.kodex.openai.client.contract

import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.ReasoningItemContent
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.isSuccessfulCompletion
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.takeWhile

/** Real transports own the stream boundary, including WebSocket reuse and HTTP fallback. */
internal interface TransportResponseStream : OpenAiResponseObservationSource

internal fun ResponsesStreamEvent.isResponseTerminal(): Boolean =
    this is ResponsesStreamEvent.Completed || this is ResponsesStreamEvent.Incomplete ||
        this is ResponsesStreamEvent.Failed || this is ResponsesStreamEvent.Error

/**
 * Delivers one observed stream. Only a successful Completed event contains authoritative output.
 * EOF is not a terminal event: consumers retain their operation-specific missing-terminal
 * diagnostics and retry policy. A WebSocket consumer also sees any duplicate terminal.
 */
public suspend fun Flow<ResponsesStreamEvent>.collectResponseEvents(
    protocol: OpenAiResponsesProtocol = OpenAiResponsesProtocol.Unknown,
    isWebSocket: () -> Boolean = { false },
    onEvent: suspend (ObservedResponseEvent) -> Unit,
) {
    val done = mutableMapOf<Long, ResponseItem>()
    val slots = if (protocol == OpenAiResponsesProtocol.DeepSeekResponses) DeepSeekSlots() else null
    var conflict = false
    withReadObservations().takeWhile { observed ->
        val event = observed.event
        slots?.observe(event)
        if (event is ResponsesStreamEvent.OutputItemDone) {
            val previous = done.put(event.outputIndex, event.item)
            if (previous != null && previous != event.item) conflict = true
        }
        if (event is ResponsesStreamEvent.Completed) {
            val response = event.response
            if (response.isSuccessfulCompletion()) {
                val merged = mergeCompletedOutputs(done, response.output, conflict, protocol)
                slots?.verify(merged.output)
                onEvent(observed.copy(
                    event = event.copy(response = response.copy(output = merged.output)),
                    outputAligned = observed.outputAligned && merged.outputAligned,
                ))
            } else {
                onEvent(observed.copy(completion = null, outputAligned = false))
            }
        } else {
            onEvent(observed)
        }
        // TransportResponseStream terminates before the idle timer and reports normal
        // completion to telemetry. Apply the same boundary to external clients and fakes.
        this@collectResponseEvents is TransportResponseStream || !event.isResponseTerminal() || isWebSocket()
    }.collect()
}

/** [outputAligned] requires exact wire indices, not just enough evidence to recover history. */
public data class MergedResponseOutput(
    public val output: List<ResponseItem>,
    public val outputAligned: Boolean,
)

/** Merge the two final snapshots. Never infer a new slot from a conflicting item. */
public fun mergeCompletedOutputs(
    done: Map<Long, ResponseItem>,
    completedOutput: List<ResponseItem>,
    hadOutputConflict: Boolean = false,
    protocol: OpenAiResponsesProtocol = OpenAiResponsesProtocol.Unknown,
): MergedResponseOutput {
    val ordered = completedOutput.ifEmpty { done.toSortedMap().values.toList() }
    val aligned = !hadOutputConflict && done.all { (index, item) ->
        index >= 0 && index < ordered.size && ordered[index.toInt()] == item
    } && ordered.all { it is ResponseItem.HistoryItem }
    if (protocol != OpenAiResponsesProtocol.DeepSeekResponses) return MergedResponseOutput(ordered, aligned)

    check(!hadOutputConflict) { "Conflicting output_item.done frames." }
    val merged = if (aligned) ordered else if (matchesReissuedIds(done, completedOutput)) {
        List(completedOutput.size) { done.getValue(it.toLong()) }
    } else {
        // A compacted completed list may omit a slot. Only an exact id match can
        // move a completed item away from its listed index.
        val indices = mutableMapOf<String, Long>()
        for ((index, item) in done) {
            item.identityKey()?.let { check(indices.put(it, index) == null) { "Repeated output identity." } }
        }
        val union = done.toMutableMap()
        var previous = -1L
        for ((position, item) in completedOutput.withIndex()) {
            val index = item.identityKey()?.let(indices::get) ?: position.toLong()
            check(index >= position && index > previous) { "Ambiguous response output order." }
            val existing = union.put(index, item)
            check(existing == null || existing == item) { "Conflicting response output at index $index." }
            previous = index
        }
        List(union.size) { index -> checkNotNull(union[index.toLong()]) { "Missing response output at index $index." } }
    }
    val ids = mutableSetOf<String>()
    val calls = mutableSetOf<String>()
    for ((index, item) in merged.withIndex()) {
        item.itemId()?.let { check(it.isNotBlank() && ids.add(it)) { "Invalid response item id at index $index." } }
        if (item is ResponseItem.ToolCall) {
            check(item.callId.isNotBlank() && calls.add(item.callId)) { "Invalid tool call id at index $index." }
        }
        check(when (item) {
            is ResponseItem.Message -> item.role == MessageRole.Assistant
            is ResponseItem.Reasoning -> true
            is ResponseItem.FunctionCall -> item.namespace == null && item.name.isNotBlank()
            is ResponseItem.CustomToolCall -> item.namespace == null && item.name == "apply_patch" &&
                (item.status == null || item.status == "completed")
            else -> false
        }) { "Unsupported or incomplete DeepSeek response item at index $index." }
    }
    return MergedResponseOutput(merged, aligned)
}

// Both snapshots must bind each ID to a single slot, even across snapshots.
private fun matchesReissuedIds(done: Map<Long, ResponseItem>, completed: List<ResponseItem>): Boolean {
    if (done.size != completed.size) return false
    val slots = mutableMapOf<String, Int>()
    for ((index, item) in completed.withIndex()) {
        val original = done[index.toLong()] ?: return false
        for (id in listOf(original.itemId(), item.itemId())) {
            if (id.isNullOrBlank() || slots.getOrPut(id) { index } != index) return false
        }
        val restored = when {
            item is ResponseItem.Reasoning && original is ResponseItem.Reasoning -> item.copy(id = original.id)
            item is ResponseItem.Message && original is ResponseItem.Message -> item.copy(id = original.id)
            item is ResponseItem.FunctionCall && original is ResponseItem.FunctionCall -> item.copy(id = original.id)
            item is ResponseItem.CustomToolCall && original is ResponseItem.CustomToolCall -> item.copy(id = original.id)
            else -> return false
        }
        if (restored != original) return false
    }
    return true
}

private fun ResponseItem.itemId(): String? = when (this) {
    is ResponseItem.Reasoning -> id?.value
    is ResponseItem.Message -> id?.value
    is ResponseItem.FunctionCall -> id?.value
    is ResponseItem.CustomToolCall -> id?.value
    else -> null
}

private fun ResponseItem.identityKey(): String? = itemId()?.let { "item:$it" }
    ?: (this as? ResponseItem.ToolCall)?.let { "call:${it.callId}" }

/** Retain identities and final replacements only; partial buffers belong to stream renderers. */
private class DeepSeekSlots {
    private class Slot(val type: Class<*>) {
        var itemId: String? = null
        var callId: String? = null
        var name: String? = null
        var input: String? = null
        val texts = mutableMapOf<Long, String>()
    }

    private val slots = mutableMapOf<Long, Slot>()
    private val byItem = mutableMapOf<String, Long>()
    private val byCall = mutableMapOf<String, Long>()

    private fun bind(index: Long?, itemId: String?, callId: String?, type: Class<*>): Slot {
        val position = index ?: byItem[itemId] ?: byCall[callId] ?: error("Unbound response fragment.")
        check(position >= 0) { "Negative response output index." }
        val slot = slots.getOrPut(position) { Slot(type) }
        check(slot.type == type) { "Conflicting response item type at index $position." }
        if (itemId != null) {
            check(itemId.isNotBlank() && (slot.itemId == null || slot.itemId == itemId) &&
                byItem.getOrPut(itemId) { position } == position) { "Conflicting item id at index $position." }
            slot.itemId = itemId
        }
        if (callId != null) {
            check(callId.isNotBlank() && (slot.callId == null || slot.callId == callId) &&
                byCall.getOrPut(callId) { position } == position) { "Conflicting call id at index $position." }
            slot.callId = callId
        }
        return slot
    }

    private fun item(index: Long, item: ResponseItem): Slot {
        val slot = bind(index, item.itemId(), (item as? ResponseItem.ToolCall)?.callId, item.javaClass)
        val name = when (item) {
            is ResponseItem.FunctionCall -> item.name
            is ResponseItem.CustomToolCall -> item.name
            else -> null
        }
        check(slot.name == null || slot.name == name) { "Conflicting tool name at index $index." }
        slot.name = name
        return slot
    }

    private fun Slot.finishInput(value: String) {
        check(input == null || input == value) { "Conflicting final tool input." }
        input = value
    }

    private fun Slot.finishText(index: Long, value: String) {
        check(index >= 0 && texts.getOrPut(index) { value } == value) { "Conflicting final output text." }
    }

    fun observe(event: ResponsesStreamEvent) {
        when (event) {
            is ResponsesStreamEvent.OutputItemAdded -> item(event.outputIndex, event.item)
            is ResponsesStreamEvent.OutputItemDone -> item(event.outputIndex, event.item)
            is ResponsesStreamEvent.OutputTextDelta ->
                bind(event.outputIndex, event.itemId, null, ResponseItem.Message::class.java)
            is ResponsesStreamEvent.OutputTextDone ->
                bind(event.outputIndex, event.itemId, null, ResponseItem.Message::class.java)
                    .finishText(event.contentIndex, event.text)
            is ResponsesStreamEvent.ReasoningTextDelta ->
                bind(event.outputIndex, event.itemId, null, ResponseItem.Reasoning::class.java)
            is ResponsesStreamEvent.ReasoningTextDone ->
                bind(event.outputIndex, event.itemId, null, ResponseItem.Reasoning::class.java)
                    .finishText(event.contentIndex, event.text)
            is ResponsesStreamEvent.FunctionCallArgumentsDelta ->
                bind(event.outputIndex, event.itemId, event.callId, ResponseItem.FunctionCall::class.java)
            is ResponsesStreamEvent.FunctionCallArgumentsDone ->
                bind(event.outputIndex, event.itemId, event.callId, ResponseItem.FunctionCall::class.java)
                    .finishInput(event.arguments)
            is ResponsesStreamEvent.ToolCallInputDelta ->
                bind(event.outputIndex, event.itemId, event.callId, ResponseItem.CustomToolCall::class.java)
            is ResponsesStreamEvent.ToolCallInputDone ->
                bind(event.outputIndex, event.itemId, event.callId, ResponseItem.CustomToolCall::class.java)
                    .finishInput(event.input)
            else -> Unit
        }
    }

    fun verify(output: List<ResponseItem>) {
        for ((index, value) in output.withIndex()) {
            val slot = item(index.toLong(), value)
            check(slot.itemId == value.itemId()) { "Missing final item id at index $index." }
            val input = when (value) {
                is ResponseItem.FunctionCall -> value.arguments
                is ResponseItem.CustomToolCall -> value.input
                else -> null
            }
            check(slot.input == null || slot.input == input) { "Conflicting tool input at index $index." }
            for ((part, text) in slot.texts) {
                check(part <= Int.MAX_VALUE) { "Invalid content index." }
                val actual = when (value) {
                    is ResponseItem.Message -> (value.content.getOrNull(part.toInt()) as? ContentItem.OutputText)?.text
                    is ResponseItem.Reasoning -> when (val content = value.content?.getOrNull(part.toInt())) {
                        is ReasoningItemContent.ReasoningText -> content.text
                        is ReasoningItemContent.Text -> content.text
                        null -> null
                    }
                    else -> null
                }
                check(actual == text) { "Conflicting response text at output index $index." }
            }
        }
        check(slots.size == output.size) { "Response completed with unresolved output slots." }
    }
}
