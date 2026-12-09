package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.openai.MessageRole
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
import kotlinx.serialization.json.JsonElement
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
    source: SharedFlow<AgentStreamEvent>,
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

    private var messageRole: MessageRole? = null
    private var agentAuthor: String? = null
    private var agentRecipient: String? = null
    private var toolPresentation: OutputPresentation.Tool = OutputPresentation.Tool(
        kind = OutputToolKind.Other,
        identity = null,
        rawName = null,
        summary = null,
        status = null,
    )
    private var unknownDiagnostic: String? = null
    private val slots = LinkedHashMap<OutputSlot, SlotEntry>()
    private var totalOutputBytes: Long = 0L

    @Volatile
    private var closed: Boolean = false

    private val job: Job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        source.collect { event ->
            if (closed) return@collect
            processEvent(event)
        }
    }

    fun close() {
        closed = true
        job.cancel()
    }

    private suspend fun processEvent(event: AgentStreamEvent) {
        when (event) {
            is AgentStreamEvent.MessageStarted -> {
                messageRole = when (event.role.lowercase()) {
                    "user" -> MessageRole.User
                    "developer" -> MessageRole.Developer
                    else -> MessageRole.Assistant
                }
                publishSnapshot()
            }
            is AgentStreamEvent.AgentMessageStarted -> {
                agentAuthor = event.author
                agentRecipient = event.recipient
                publishSnapshot()
            }
            is AgentStreamEvent.ReasoningStarted -> {
                val initial = event.initialSummary
                if (!initial.isNullOrBlank()) {
                    setOrAppendText(OutputSlot.ReasoningSummary(0L), initial)
                } else {
                    publishSnapshot()
                }
            }
            is AgentStreamEvent.ToolCallStarted -> {
                toolPresentation = OutputPresentation.Tool(
                    kind = event.kind?.toOutputToolKind() ?: OutputToolKind.Other,
                    identity = event.callId,
                    rawName = event.name,
                    summary = event.summary,
                    status = event.status,
                )
                publishSnapshot()
                val initialInput = event.initialInput
                if (!initialInput.isNullOrBlank()) {
                    val key = event.callId ?: event.name
                    setOrAppendText(OutputSlot.ToolInput(key), initialInput)
                }
            }
            is AgentStreamEvent.TextDelta -> {
                appendText(messageContentSlot(event.slot.toLongOrNull() ?: 0L), event.delta)
            }
            is AgentStreamEvent.TextReplace -> {
                val slot = messageContentSlot(event.slot.toLongOrNull() ?: 0L)
                if (!event.isText) {
                    val previous = slots[slot] as? SlotEntry.Text
                    slots[slot] = if (event.text.contains("encrypted", ignoreCase = true)) {
                        SlotEntry.EncryptedPlaceholder
                    } else {
                        SlotEntry.ImagePlaceholder
                    }
                    publishSnapshot()
                    if (previous != null) deactivateQuietly(previous.textKey)
                } else {
                    setOrAppendText(slot, event.text)
                }
            }
            is AgentStreamEvent.ReasoningDelta -> {
                appendText(OutputSlot.ReasoningSummary(event.slot.toLongOrNull() ?: 0L), event.delta)
            }
            is AgentStreamEvent.ReasoningReplace -> {
                setOrAppendText(OutputSlot.ReasoningSummary(event.slot.toLongOrNull() ?: 0L), event.text)
            }
            is AgentStreamEvent.ToolInputDelta -> {
                appendText(OutputSlot.ToolInput(event.slot), event.delta)
            }
            is AgentStreamEvent.ToolStatusChanged -> {
                toolPresentation = toolPresentation.copy(
                    status = event.status,
                    summary = event.summary ?: toolPresentation.summary,
                )
                publishSnapshot()
            }
            is AgentStreamEvent.UnknownItem -> {
                unknownDiagnostic = event.diagnostic
                publishSnapshot()
            }
        }
    }

    private fun messageContentSlot(contentIndex: Long): OutputSlot = when (kindState) {
        is KodexAgentStateValue.RequestResponse.AgentMessage -> OutputSlot.AgentMessageContent(contentIndex)
        else -> OutputSlot.MessageContent(contentIndex)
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
                presentation = OutputPresentation.Message(role = messageRole),
                parts = parts,
            )
            is KodexAgentStateValue.RequestResponse.AgentMessage -> AgentStateSnapshot.ActiveOutput.AgentMessage(
                nonce = nonce,
                presentation = OutputPresentation.AgentMessage(author = agentAuthor, recipient = agentRecipient),
                parts = parts,
            )
            is KodexAgentStateValue.RequestResponse.Reasoning -> AgentStateSnapshot.ActiveOutput.Reasoning(
                nonce = nonce,
                presentation = OutputPresentation.Reasoning,
                parts = parts,
            )
            is KodexAgentStateValue.RequestResponse.ToolCall -> AgentStateSnapshot.ActiveOutput.ToolCall(
                nonce = nonce,
                presentation = toolPresentation,
                parts = parts,
            )
            is KodexAgentStateValue.RequestResponse.Unknown -> AgentStateSnapshot.ActiveOutput.Unknown(
                nonce = nonce,
                presentation = OutputPresentation.Unknown(
                    diagnostic = unknownDiagnostic?.let {
                        OutputPresentation.UnknownDiagnostic(kotlinx.serialization.json.JsonPrimitive(it))
                    },
                ),
                parts = parts,
            )
            else -> error("Expected an output stream state, got $kindState")
        }
    }
}

private fun String.toOutputToolKind(): OutputToolKind = when (this) {
    "function" -> OutputToolKind.Function
    "custom" -> OutputToolKind.Custom
    "client_tool_search" -> OutputToolKind.ClientToolSearch
    "server_tool_search" -> OutputToolKind.ServerToolSearch
    "local_shell" -> OutputToolKind.LocalShell
    "web_search" -> OutputToolKind.WebSearch
    "image_generation" -> OutputToolKind.ImageGeneration
    "function_output" -> OutputToolKind.FunctionOutput
    "mcp_output" -> OutputToolKind.McpOutput
    "custom_output" -> OutputToolKind.CustomOutput
    "client_tool_search_output" -> OutputToolKind.ClientToolSearchOutput
    "server_tool_search_output" -> OutputToolKind.ServerToolSearchOutput
    "additional_tools" -> OutputToolKind.AdditionalTools
    else -> OutputToolKind.Other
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
