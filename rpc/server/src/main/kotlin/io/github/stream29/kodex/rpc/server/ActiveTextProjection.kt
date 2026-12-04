package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ReasoningItemReasoningSummary
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.rpc.models.ActiveTextMaxFieldBytes
import io.github.stream29.kodex.rpc.models.ActiveTextMaxFields
import io.github.stream29.kodex.rpc.models.ActiveTextMaxOutputBytes
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.OutputPart
import io.github.stream29.kodex.rpc.models.OutputPresentation
import io.github.stream29.kodex.rpc.models.OutputSlot
import io.github.stream29.kodex.rpc.models.OutputToolKind
import io.github.stream29.kodex.rpc.models.TextKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.security.SecureRandom
import kotlin.io.encoding.Base64

public sealed interface ActiveTextInitResult {
    public data object Initialized : ActiveTextInitResult
    public data object Collision : ActiveTextInitResult
    public data object Rejected : ActiveTextInitResult
}

public sealed interface ActiveTextAppendResult {
    public data class Appended(public val newOffset: Long) : ActiveTextAppendResult
    public data object Rejected : ActiveTextAppendResult
}

/**
 * Storage sink for bounded, append-only UTF-8 active output fields.
 * Implementations must not hold business state locks and must never resurrect a failed key.
 */
public interface ActiveTextSink {
    public suspend fun initPart(
        agentId: AgentId,
        nonce: Long,
        ownerEpoch: Long,
        textKey: TextKey,
        initialUtf8: ByteArray,
    ): ActiveTextInitResult

    public suspend fun appendPart(
        agentId: AgentId,
        nonce: Long,
        ownerEpoch: Long,
        textKey: TextKey,
        expectedOffset: Long,
        deltaUtf8: ByteArray,
    ): ActiveTextAppendResult

    public suspend fun deactivatePart(
        agentId: AgentId,
        nonce: Long,
        ownerEpoch: Long,
        textKey: TextKey,
    )
}

/**
 * Runtime projection port exposing atomic [AgentStateSnapshot] state and sink attachment
 * without disturbing the legacy [io.github.stream29.kodex.rpc.contract.AgentRuntimeRpc] contract.
 */
public interface ActiveTextRuntime {
    public fun attachActiveTextSink(sink: ActiveTextSink)
    public suspend fun getStateSnapshot(agentId: AgentId): AgentStateSnapshot
    public fun getStateSnapshotFlow(agentId: AgentId): Flow<AgentStateSnapshot>
}

internal fun KodexAgentStateValue.toNonOutputSnapshot(): AgentStateSnapshot = when (this) {
    KodexAgentStateValue.Empty -> AgentStateSnapshot.Empty
    KodexAgentStateValue.UserMessage -> AgentStateSnapshot.UserMessage
    KodexAgentStateValue.AssistantMessage -> AgentStateSnapshot.AssistantMessage
    KodexAgentStateValue.ToolCompleted -> AgentStateSnapshot.ToolCompleted
    KodexAgentStateValue.ExternalWrite -> AgentStateSnapshot.ExternalWrite
    KodexAgentStateValue.Compacting -> AgentStateSnapshot.Compacting
    is KodexAgentStateValue.ToolPending -> AgentStateSnapshot.ToolPending(events)
    KodexAgentStateValue.RequestResponse.Started -> AgentStateSnapshot.RequestStarted
    else -> error("Expected a non-output state, got $this")
}

internal fun KodexAgentStateValue.initialActiveSnapshot(nonce: Long): AgentStateSnapshot.ActiveOutput = when (this) {
    is KodexAgentStateValue.RequestResponse.Message -> AgentStateSnapshot.ActiveOutput.Message(
        nonce = nonce,
        presentation = OutputPresentation.Message(role = null),
        parts = emptyList(),
    )
    is KodexAgentStateValue.RequestResponse.AgentMessage -> AgentStateSnapshot.ActiveOutput.AgentMessage(
        nonce = nonce,
        presentation = OutputPresentation.AgentMessage(author = null, recipient = null),
        parts = emptyList(),
    )
    is KodexAgentStateValue.RequestResponse.Reasoning -> AgentStateSnapshot.ActiveOutput.Reasoning(
        nonce = nonce,
        presentation = OutputPresentation.Reasoning,
        parts = emptyList(),
    )
    is KodexAgentStateValue.RequestResponse.ToolCall -> AgentStateSnapshot.ActiveOutput.ToolCall(
        nonce = nonce,
        presentation = OutputPresentation.Tool(
            kind = OutputToolKind.Other,
            identity = null,
            rawName = null,
            summary = null,
            status = null,
        ),
        parts = emptyList(),
    )
    is KodexAgentStateValue.RequestResponse.Unknown -> AgentStateSnapshot.ActiveOutput.Unknown(
        nonce = nonce,
        presentation = OutputPresentation.Unknown(diagnostic = null),
        parts = emptyList(),
    )
    else -> error("Expected an output stream state, got $this")
}

internal class ActiveTextOutputProjector(
    private val agentId: AgentId,
    private val nonce: Long,
    private val ownerEpoch: Long,
    private val kindState: KodexAgentStateValue,
    source: SharedFlow<ResponsesStreamEvent>,
    private val sinkProvider: () -> ActiveTextSink?,
    scope: CoroutineScope,
    private val onSnapshot: (AgentStateSnapshot.ActiveOutput) -> Unit,
) {
    private sealed interface SlotEntry {
        class Text(
            var textKey: TextKey,
            var byteOffset: Long,
            val text: StringBuilder,
            var pendingHighSurrogate: Char? = null,
        ) : SlotEntry

        data object ImagePlaceholder : SlotEntry
        data object EncryptedPlaceholder : SlotEntry
        data object Unavailable : SlotEntry
    }

    private var item: ResponseItem? = null
    private var webSearchStatus: String? = null
    private var unknownPayload: JsonElement? = null
    private val slots = LinkedHashMap<OutputSlot, SlotEntry>()
    private var totalOutputBytes: Long = 0L
    @Volatile
    private var closed: Boolean = false

    private val job: Job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        source.collect { event ->
            if (closed) return@collect
            processEvent(event)
            if (event is ResponsesStreamEvent.OutputItemDone) {
                // OutputItemDone ends this item's event consumption; runtime state transitions next.
                return@collect
            }
        }
    }

    fun close() {
        closed = true
        job.cancel()
    }

    private suspend fun processEvent(event: ResponsesStreamEvent) {
        when (event) {
            is ResponsesStreamEvent.OutputItemAdded -> {
                item = event.item
                publishSnapshot()
                applyInitialItemParts(event.item)
            }
            is ResponsesStreamEvent.ContentPartAdded -> {
                applyContentItem(messageContentSlot(event.contentIndex), event.part)
            }
            is ResponsesStreamEvent.ContentPartDone -> {
                applyContentItem(messageContentSlot(event.contentIndex), event.part)
            }
            is ResponsesStreamEvent.OutputTextDelta -> {
                appendText(messageContentSlot(event.contentIndex), event.delta)
            }
            is ResponsesStreamEvent.OutputTextDone -> {
                setOrAppendText(messageContentSlot(event.contentIndex), event.text)
            }
            is ResponsesStreamEvent.ReasoningSummaryPartAdded -> {
                val summary = event.part as? ReasoningItemReasoningSummary.SummaryText ?: return
                setOrAppendText(OutputSlot.ReasoningSummary(event.summaryIndex), summary.text)
            }
            is ResponsesStreamEvent.ReasoningSummaryTextDelta -> {
                appendText(OutputSlot.ReasoningSummary(event.summaryIndex), event.delta)
            }
            is ResponsesStreamEvent.ReasoningSummaryTextDone -> {
                setOrAppendText(OutputSlot.ReasoningSummary(event.summaryIndex), event.text)
            }
            is ResponsesStreamEvent.ToolCallInputDelta -> {
                val key = item.streamingToolInputKey() ?: event.callId ?: event.itemId ?: return
                appendText(OutputSlot.ToolInput(key), event.delta)
            }
            is ResponsesStreamEvent.WebSearchCallInProgress -> {
                webSearchStatus = "starting"
                publishSnapshot()
            }
            is ResponsesStreamEvent.WebSearchCallSearching -> {
                webSearchStatus = "searching"
                publishSnapshot()
            }
            is ResponsesStreamEvent.WebSearchCallCompleted -> {
                webSearchStatus = "completed"
                publishSnapshot()
            }
            is ResponsesStreamEvent.Other -> {
                unknownPayload = event.payload
                publishSnapshot()
            }
            is ResponsesStreamEvent.ReasoningTextDelta,
            is ResponsesStreamEvent.ReasoningTextDone,
            is ResponsesStreamEvent.Created,
            is ResponsesStreamEvent.InProgress,
            is ResponsesStreamEvent.Metadata,
            is ResponsesStreamEvent.OutputItemDone,
            is ResponsesStreamEvent.Completed,
            is ResponsesStreamEvent.Failed,
            is ResponsesStreamEvent.Incomplete -> Unit
        }
    }

    private fun messageContentSlot(contentIndex: Long): OutputSlot = when (kindState) {
        is KodexAgentStateValue.RequestResponse.AgentMessage -> OutputSlot.AgentMessageContent(contentIndex)
        else -> OutputSlot.MessageContent(contentIndex)
    }

    private suspend fun applyInitialItemParts(added: ResponseItem) {
        when (added) {
            is ResponseItem.Message -> {
                added.content.forEachIndexed { index, part ->
                    val slot = OutputSlot.MessageContent(index.toLong())
                    when (part) {
                        is ContentItem.InputText -> if (part.text.isNotBlank()) setOrAppendText(slot, part.text)
                        is ContentItem.OutputText -> if (part.text.isNotBlank()) setOrAppendText(slot, part.text)
                        is ContentItem.InputImage -> {
                            slots[slot] = SlotEntry.ImagePlaceholder
                            publishSnapshot()
                        }
                    }
                }
            }
            is ResponseItem.AgentMessage -> {
                added.content.forEachIndexed { index, part ->
                    val slot = OutputSlot.AgentMessageContent(index.toLong())
                    when (part) {
                        is AgentMessageInputContent.InputText -> if (part.text.isNotBlank()) setOrAppendText(slot, part.text)
                        is AgentMessageInputContent.EncryptedContent -> {
                            slots[slot] = SlotEntry.EncryptedPlaceholder
                            publishSnapshot()
                        }
                    }
                }
            }
            is ResponseItem.Reasoning -> {
                added.summary.forEachIndexed { index, part ->
                    val summary = part as? ReasoningItemReasoningSummary.SummaryText ?: return@forEachIndexed
                    if (summary.text.isNotBlank()) {
                        setOrAppendText(OutputSlot.ReasoningSummary(index.toLong()), summary.text)
                    }
                }
            }
            else -> {
                val input = when (added) {
                    is ResponseItem.FunctionCall -> added.arguments
                    is ResponseItem.CustomToolCall -> added.input
                    is ResponseItem.ClientToolSearchCall -> added.arguments.toString()
                    is ResponseItem.ServerToolSearchCall -> added.arguments.toString()
                    else -> null
                }?.takeIf(String::isNotBlank) ?: return
                val key = added.streamingToolInputKey() ?: return
                setOrAppendText(OutputSlot.ToolInput(key), input)
            }
        }
    }

    private suspend fun applyContentItem(slot: OutputSlot, part: ContentItem) {
        when (part) {
            is ContentItem.InputImage -> {
                val previous = slots[slot] as? SlotEntry.Text
                slots[slot] = SlotEntry.ImagePlaceholder
                publishSnapshot()
                if (previous != null) deactivateQuietly(previous.textKey)
            }
            is ContentItem.InputText -> setOrAppendText(slot, part.text)
            is ContentItem.OutputText -> setOrAppendText(slot, part.text)
        }
    }

    private suspend fun appendText(slot: OutputSlot, delta: String) {
        val existing = slots[slot]
        if (existing === SlotEntry.Unavailable) return

        val pending = (existing as? SlotEntry.Text)?.pendingHighSurrogate
        val combined = if (pending != null) "$pending$delta" else delta
        if (existing is SlotEntry.Text) existing.pendingHighSurrogate = null

        val trailingSurrogate = combined.lastOrNull()?.takeIf { it.isHighSurrogate() }
        val completeText = if (trailingSurrogate != null) combined.dropLast(1) else combined

        val utf8 = encodeStrictUtf8(completeText)
        if (utf8 == null) {
            failSlot(slot, (existing as? SlotEntry.Text)?.textKey)
            return
        }

        if (existing !is SlotEntry.Text) {
            val initialized = initNewSlot(slot, completeText, utf8, trailingSurrogate)
            if (!initialized) failSlot(slot, null)
            return
        }

        existing.pendingHighSurrogate = trailingSurrogate
        if (utf8.isEmpty()) return

        val newFieldBytes = existing.byteOffset + utf8.size.toLong()
        val newTotalBytes = totalOutputBytes + utf8.size.toLong()
        if (newFieldBytes > ActiveTextMaxFieldBytes.toLong() || newTotalBytes > ActiveTextMaxOutputBytes.toLong()) {
            failSlot(slot, existing.textKey)
            return
        }

        val sink = sinkProvider()
        if (sink == null) {
            failSlot(slot, existing.textKey)
            return
        }

        val result = try {
            sink.appendPart(
                agentId = agentId,
                nonce = nonce,
                ownerEpoch = ownerEpoch,
                textKey = existing.textKey,
                expectedOffset = existing.byteOffset,
                deltaUtf8 = utf8,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            ActiveTextAppendResult.Rejected
        }

        if (closed) return
        if (result !is ActiveTextAppendResult.Appended || result.newOffset != newFieldBytes) {
            failSlot(slot, existing.textKey)
            return
        }

        existing.byteOffset = result.newOffset
        existing.text.append(completeText)
        totalOutputBytes = newTotalBytes
    }

    private suspend fun setOrAppendText(slot: OutputSlot, newText: String) {
        val existing = slots[slot]
        if (existing === SlotEntry.Unavailable) return

        val fullUtf8 = encodeStrictUtf8(newText)
        if (fullUtf8 == null) {
            failSlot(slot, (existing as? SlotEntry.Text)?.textKey)
            return
        }

        if (existing is SlotEntry.Text) {
            val currentText = existing.text.toString()
            if (existing.pendingHighSurrogate == null && newText == currentText) return
            if (newText.startsWith(currentText) && (currentText.isEmpty() || !currentText.last().isHighSurrogate())) {
                existing.pendingHighSurrogate = null
                val suffix = newText.substring(currentText.length)
                appendText(slot, suffix)
                return
            }
            // Prefix modified or replaced: withdraw old TextKey and publish a brand-new TextKey.
            val oldKey = existing.textKey
            if (fullUtf8.size > ActiveTextMaxFieldBytes || totalOutputBytes + fullUtf8.size > ActiveTextMaxOutputBytes) {
                failSlot(slot, oldKey)
                return
            }
            val replaced = initNewSlot(slot, newText, fullUtf8, pendingSurrogate = null, oldKeyToDeactivate = oldKey)
            if (!replaced) failSlot(slot, oldKey)
            return
        }

        if (fullUtf8.size > ActiveTextMaxFieldBytes || totalOutputBytes + fullUtf8.size > ActiveTextMaxOutputBytes) {
            failSlot(slot, null)
            return
        }
        val initialized = initNewSlot(slot, newText, fullUtf8, pendingSurrogate = null)
        if (!initialized) failSlot(slot, null)
    }

    private suspend fun initNewSlot(
        slot: OutputSlot,
        initialText: String,
        initialUtf8: ByteArray,
        pendingSurrogate: Char?,
        oldKeyToDeactivate: TextKey? = null,
    ): Boolean {
        if (slots[slot] == null && slots.size >= ActiveTextMaxFields) return false
        if (initialUtf8.size > ActiveTextMaxFieldBytes || totalOutputBytes + initialUtf8.size > ActiveTextMaxOutputBytes) {
            return false
        }
        val sink = sinkProvider() ?: return false
        if (oldKeyToDeactivate != null) {
            deactivateQuietly(oldKeyToDeactivate)
        }
        repeat(4) {
            if (closed) return false
            val candidateKey = newTextKey()
            val result = try {
                sink.initPart(
                    agentId = agentId,
                    nonce = nonce,
                    ownerEpoch = ownerEpoch,
                    textKey = candidateKey,
                    initialUtf8 = initialUtf8,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                ActiveTextInitResult.Rejected
            }
            when (result) {
                ActiveTextInitResult.Initialized -> {
                    if (closed) {
                        deactivateQuietly(candidateKey)
                        return false
                    }
                    totalOutputBytes += initialUtf8.size.toLong()
                    slots[slot] = SlotEntry.Text(
                        textKey = candidateKey,
                        byteOffset = initialUtf8.size.toLong(),
                        text = StringBuilder(initialText),
                        pendingHighSurrogate = pendingSurrogate,
                    )
                    publishSnapshot()
                    return true
                }
                ActiveTextInitResult.Collision -> Unit
                ActiveTextInitResult.Rejected -> return false
            }
        }
        return false
    }

    private suspend fun failSlot(slot: OutputSlot, oldKey: TextKey?) {
        (slots[slot] as? SlotEntry.Text)?.text?.clear()
        slots[slot] = SlotEntry.Unavailable
        publishSnapshot()
        if (oldKey != null) deactivateQuietly(oldKey)
    }

    private suspend fun deactivateQuietly(textKey: TextKey) {
        val sink = sinkProvider() ?: return
        withContext(NonCancellable) {
            runCatching { sink.deactivatePart(agentId, nonce, ownerEpoch, textKey) }
        }
    }

    private fun publishSnapshot() {
        if (closed) return
        onSnapshot(buildSnapshot())
    }

    private fun buildSnapshot(): AgentStateSnapshot.ActiveOutput {
        val parts = slots.entries.map { (slot, entry) ->
            when (entry) {
                is SlotEntry.Text -> OutputPart.Text(slot, entry.textKey)
                SlotEntry.ImagePlaceholder -> OutputPart.ImagePlaceholder(slot)
                SlotEntry.EncryptedPlaceholder -> OutputPart.EncryptedPlaceholder(slot)
                SlotEntry.Unavailable -> OutputPart.TextUnavailable(slot)
            }
        }
        return when (kindState) {
            is KodexAgentStateValue.RequestResponse.Message -> AgentStateSnapshot.ActiveOutput.Message(
                nonce = nonce,
                presentation = OutputPresentation.Message(role = (item as? ResponseItem.Message)?.role),
                parts = parts,
            )
            is KodexAgentStateValue.RequestResponse.AgentMessage -> AgentStateSnapshot.ActiveOutput.AgentMessage(
                nonce = nonce,
                presentation = (item as? ResponseItem.AgentMessage)
                    ?.let { OutputPresentation.AgentMessage(it.author, it.recipient) }
                    ?: OutputPresentation.AgentMessage(author = null, recipient = null),
                parts = parts,
            )
            is KodexAgentStateValue.RequestResponse.Reasoning -> AgentStateSnapshot.ActiveOutput.Reasoning(
                nonce = nonce,
                presentation = OutputPresentation.Reasoning,
                parts = parts,
            )
            is KodexAgentStateValue.RequestResponse.ToolCall -> AgentStateSnapshot.ActiveOutput.ToolCall(
                nonce = nonce,
                presentation = item.toToolPresentation(webSearchStatus),
                parts = parts,
            )
            is KodexAgentStateValue.RequestResponse.Unknown -> AgentStateSnapshot.ActiveOutput.Unknown(
                nonce = nonce,
                presentation = OutputPresentation.Unknown(
                    diagnostic = unknownPayload?.let { OutputPresentation.UnknownDiagnostic(it) },
                ),
                parts = parts,
            )
            else -> error("Expected an output stream state, got $kindState")
        }
    }
}

private val textKeyRandom = SecureRandom()

private fun newTextKey(): TextKey {
    val bytes = ByteArray(16)
    textKeyRandom.nextBytes(bytes)
    return TextKey(Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(bytes))
}

private fun encodeStrictUtf8(text: String): ByteArray? = try {
    text.encodeToByteArray(throwOnInvalidSequence = true)
} catch (_: CharacterCodingException) {
    null
}

private fun ResponseItem?.streamingToolInputKey(): String? = when (this) {
    is ResponseItem.ToolCall -> callId
    is ResponseItem.LocalShellCall -> callId ?: id?.value
    is ResponseItem.ServerToolSearchCall -> id?.value
    is ResponseItem.WebSearchCall -> id?.value
    is ResponseItem.ImageGenerationCall -> id?.value
    else -> null
}

private fun ResponseItem?.toToolPresentation(webSearchStatus: String?): OutputPresentation.Tool = when (this) {
    is ResponseItem.FunctionCall -> OutputPresentation.Tool(
        kind = OutputToolKind.Function,
        identity = callId,
        rawName = qualifiedStreamingName(name, namespace),
        summary = functionToolOngoingSummary(name, namespace),
        status = "streaming",
    )
    is ResponseItem.CustomToolCall -> OutputPresentation.Tool(
        kind = OutputToolKind.Custom,
        identity = callId,
        rawName = qualifiedStreamingName(name, namespace),
        summary = customToolOngoingSummary(name, namespace, input),
        status = status ?: "streaming",
    )
    is ResponseItem.ClientToolSearchCall -> OutputPresentation.Tool(
        kind = OutputToolKind.ClientToolSearch,
        identity = callId,
        rawName = "tool_search",
        summary = "Searching available tools",
        status = status ?: "streaming",
    )
    is ResponseItem.ServerToolSearchCall -> OutputPresentation.Tool(
        kind = OutputToolKind.ServerToolSearch,
        identity = id?.value,
        rawName = "server_tool_search",
        summary = arguments.ongoingServerToolSearchSummary(),
        status = status ?: "streaming",
    )
    is ResponseItem.LocalShellCall -> OutputPresentation.Tool(
        kind = OutputToolKind.LocalShell,
        identity = callId ?: id?.value,
        rawName = "shell",
        summary = "Running a command",
        status = status.name.lowercase(),
    )
    is ResponseItem.WebSearchCall -> OutputPresentation.Tool(
        kind = OutputToolKind.WebSearch,
        identity = id?.value,
        rawName = "hosted_web_search",
        summary = "Searching the web",
        status = webSearchStatus ?: status ?: "streaming",
    )
    is ResponseItem.ImageGenerationCall -> OutputPresentation.Tool(
        kind = OutputToolKind.ImageGeneration,
        identity = id?.value,
        rawName = "hosted_image_generation",
        summary = "Generating an image",
        status = status,
    )
    is ResponseItem.FunctionCallOutput -> OutputPresentation.Tool(
        kind = OutputToolKind.FunctionOutput,
        identity = callId,
        rawName = null,
        summary = "Receiving a tool result",
        status = "streaming",
    )
    is ResponseItem.McpToolCallOutput -> OutputPresentation.Tool(
        kind = OutputToolKind.McpOutput,
        identity = callId,
        rawName = null,
        summary = "Receiving an MCP tool result",
        status = "streaming",
    )
    is ResponseItem.CustomToolCallOutput -> OutputPresentation.Tool(
        kind = OutputToolKind.CustomOutput,
        identity = callId,
        rawName = null,
        summary = "Receiving a tool result",
        status = "streaming",
    )
    is ResponseItem.ClientToolSearchOutput -> OutputPresentation.Tool(
        kind = OutputToolKind.ClientToolSearchOutput,
        identity = callId,
        rawName = null,
        summary = "Receiving available tools",
        status = status,
    )
    is ResponseItem.ServerToolSearchOutput -> OutputPresentation.Tool(
        kind = OutputToolKind.ServerToolSearchOutput,
        identity = id?.value,
        rawName = null,
        summary = "Receiving available tools",
        status = status,
    )
    is ResponseItem.AdditionalTools -> OutputPresentation.Tool(
        kind = OutputToolKind.AdditionalTools,
        identity = id?.value,
        rawName = null,
        summary = "Updating the available tool catalog",
        status = "streaming",
    )
    null -> OutputPresentation.Tool(
        kind = OutputToolKind.Other,
        identity = null,
        rawName = null,
        summary = null,
        status = null,
    )
    else -> OutputPresentation.Tool(
        kind = OutputToolKind.Other,
        identity = null,
        rawName = null,
        summary = "Running a tool",
        status = "streaming",
    )
}

private fun qualifiedStreamingName(name: String, namespace: String?): String =
    namespace?.takeIf(String::isNotBlank)?.let { "$it.$name" } ?: name

private fun functionToolOngoingSummary(name: String, namespace: String?): String = when (qualifiedStreamingName(name, namespace)) {
    "await_event" -> "Waiting for events"
    "exec_command" -> "Run a command"
    "shell.run" -> "Running a command"
    "write_stdin" -> "Interacting with a terminal session"
    "read_media" -> "Reading media"
    "view_image" -> "Viewing an image"
    "image_gen.imagegen",
    "hosted_image_generation",
        -> "Generating an image"
    "request_user_input" -> "Waiting for user input"
    "tool_search",
    "server_tool_search",
        -> "Searching available tools"
    "web.run",
    "hosted_web_search",
        -> "Searching the web"
    "spawn_agent" -> "Starting an agent"
    "send_message" -> "Sending a message to an agent"
    "followup_task" -> "Resuming an agent task"
    "wait_agent" -> "Waiting for an agent"
    "interrupt_agent" -> "Interrupting an agent"
    "list_agents" -> "Listing agents"
    "update_plan" -> "Updating the plan"
    "get_context_remaining" -> "Checking remaining context"
    "clock.curr_time" -> "Checking the current time"
    else -> "Running ${qualifiedStreamingName(name, namespace)}"
}

private val ProjectionJson = Json { ignoreUnknownKeys = true }

private fun customToolOngoingSummary(name: String, namespace: String?, input: String): String {
    if (qualifiedStreamingName(name, namespace) != "web.run") {
        return functionToolOngoingSummary(name, namespace)
    }
    val commands = runCatching {
        ProjectionJson.decodeFromString(SearchCommands.serializer(), input)
    }.getOrNull()
    return commands?.ongoingToolSummary() ?: "Searching the web"
}

private fun SearchCommands.ongoingToolSummary(): String = when {
    !searchQuery.isNullOrEmpty() -> searchQuery.orEmpty().first().q.singleLineSummary()
        .takeIf(String::isNotBlank)
        ?.let { query -> "Searching the web: $query" }
        ?: "Searching the web"
    !imageQuery.isNullOrEmpty() -> imageQuery.orEmpty().first().q.singleLineSummary()
        .takeIf(String::isNotBlank)
        ?.let { query -> "Searching images: $query" }
        ?: "Searching images"
    !open.isNullOrEmpty() -> "Opening a web page"
    !click.isNullOrEmpty() -> "Following a web link"
    !find.isNullOrEmpty() -> "Searching a web page for text"
    !screenshot.isNullOrEmpty() -> "Capturing a web page"
    !finance.isNullOrEmpty() -> "Looking up market data"
    !weather.isNullOrEmpty() -> "Checking the weather"
    !sports.isNullOrEmpty() -> "Checking sports information"
    !time.isNullOrEmpty() -> "Checking the time"
    else -> "Using web search"
}

private fun JsonElement.ongoingServerToolSearchSummary(): String {
    val paths = ((this as? JsonObject)?.get("paths") as? JsonArray)
        ?.mapNotNull { value -> (value as? JsonPrimitive)?.contentOrNull }
        ?.map(String::singleLineSummary)
        ?.filter(String::isNotBlank)
        .orEmpty()
    return paths.takeIf(List<String>::isNotEmpty)
        ?.joinToString(prefix = "Searching cloud tools: ")
        ?: "Searching cloud tools"
}

private fun String.singleLineSummary(): String =
    lineSequence()
        .map { it.trim() }
        .filter(String::isNotEmpty)
        .joinToString(" ")
