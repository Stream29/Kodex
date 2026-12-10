package io.github.stream29.kodex.cli.history

import androidx.compose.runtime.*
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.app.history.contract.HistoryStreamingKind
import io.github.stream29.kodex.app.ui.UiColumn
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Protocol-neutral renderer-local replay accumulator result, not a ViewModel projection or RPC DTO. */
internal data class StreamingResponseSnapshot(
    val messageRole: String? = null,
    val agentAuthor: String? = null,
    val agentRecipient: String? = null,
    val toolCallId: String? = null,
    val toolName: String? = null,
    val toolKind: String? = null,
    val toolSummary: String? = null,
    val toolStatus: String? = null,
    val messageParts: List<StreamingTextPart> = emptyList(),
    val reasoningSummaryParts: List<StreamingTextPart> = emptyList(),
    val toolInputParts: List<StreamingTextPart> = emptyList(),
    val unknownDiagnostic: String? = null,
)

internal data class StreamingTextPart(
    val key: String,
    val text: String,
    val isText: Boolean = true,
)

@Composable
public actual fun HistoryStreamingTextContent(
    kind: HistoryStreamingKind,
    events: SharedFlow<AgentStreamEvent>,
    onContentChange: () -> Unit,
    heading: @Composable (String, supporting: Boolean) -> Unit,
    body: @Composable (String, supporting: Boolean) -> Unit,
    assistantBody: @Composable (String) -> Unit,
    assistantEligibility: @Composable (Boolean?) -> Unit,
) {
    require(
        kind == HistoryStreamingKind.Message ||
            kind == HistoryStreamingKind.AgentMessage ||
            kind == HistoryStreamingKind.Reasoning,
    )
    val snapshot = rememberStreamingSnapshot(events, onContentChange)
    val eligibility = if (kind != HistoryStreamingKind.Message) {
        false
    } else {
        when (snapshot.messageRole) {
            null -> null
            "assistant" -> true
            else -> false
        }
    }
    val assistantMessage = eligibility == true
    assistantEligibility(eligibility)
    val supporting = kind == HistoryStreamingKind.Reasoning
    val header = when (kind) {
        HistoryStreamingKind.Message -> "Assistant responding"
        HistoryStreamingKind.AgentMessage ->
            if (!snapshot.agentAuthor.isNullOrBlank() && !snapshot.agentRecipient.isNullOrBlank()) {
                "Sending message: ${snapshot.agentAuthor} → ${snapshot.agentRecipient}"
            } else {
                "Sending an agent message"
            }

        HistoryStreamingKind.Reasoning -> "Thinking"
    }
    UiColumn {
        heading(header, supporting)
        val parts = if (supporting) snapshot.reasoningSummaryParts else snapshot.messageParts
        parts.forEach { part ->
            key(part.key) {
                if (assistantMessage && part.isText) assistantBody(part.text)
                else body(part.text, supporting)
            }
        }
    }
}

/** One replay collector per stream identity, with conflated 50ms visual updates and no event loss. */
@Composable
internal fun rememberStreamingSnapshot(
    events: SharedFlow<AgentStreamEvent>,
    onContentChange: () -> Unit = {},
): StreamingResponseSnapshot {
    var snapshot by remember(events) { mutableStateOf(StreamingResponseSnapshot()) }
    val latestOnContentChange = rememberUpdatedState(onContentChange)
    LaunchedEffect(events) {
        coroutineScope {
            val pendingSnapshots = Channel<StreamingResponseSnapshot>(Channel.CONFLATED)
            launch {
                var accumulated = StreamingResponseSnapshot()
                events.collect { event ->
                    val updated = accumulated.reduce(event)
                    if (updated != accumulated) {
                        accumulated = updated
                        pendingSnapshots.trySend(updated)
                    }
                }
            }
            while (isActive) {
                delay(50)
                val updated = pendingSnapshots.tryReceive().getOrNull() ?: continue
                if (updated != snapshot) {
                    latestOnContentChange.value()
                    snapshot = updated
                }
            }
        }
    }
    return snapshot
}

internal fun StreamingResponseSnapshot.reduce(event: AgentStreamEvent): StreamingResponseSnapshot = when (event) {
    is AgentStreamEvent.MessageStarted -> copy(
        messageRole = event.role,
        messageParts = emptyList(),
        reasoningSummaryParts = emptyList(),
        toolInputParts = emptyList(),
    )

    is AgentStreamEvent.AgentMessageStarted -> copy(
        agentAuthor = event.author,
        agentRecipient = event.recipient,
        messageParts = emptyList(),
        reasoningSummaryParts = emptyList(),
        toolInputParts = emptyList(),
    )

    is AgentStreamEvent.ReasoningStarted -> copy(
        reasoningSummaryParts = event.initialSummary
            ?.takeIf(String::isNotBlank)
            ?.let { listOf(StreamingTextPart("0", it)) }
            ?: emptyList(),
    )

    is AgentStreamEvent.ToolCallStarted -> copy(
        toolCallId = event.callId,
        toolName = event.name,
        toolKind = event.kind,
        toolSummary = event.summary,
        toolStatus = event.status,
        toolInputParts = event.initialInput
            ?.takeIf(String::isNotBlank)
            ?.let { listOf(StreamingTextPart(event.callId ?: "0", it)) }
            ?: emptyList(),
    )

    is AgentStreamEvent.TextDelta -> copy(
        messageParts = messageParts.append(event.slot, event.delta),
    )

    is AgentStreamEvent.TextReplace -> copy(
        messageParts = messageParts.replace(event.slot, event.text, event.isText),
    )

    is AgentStreamEvent.ReasoningDelta -> copy(
        reasoningSummaryParts = reasoningSummaryParts.append(event.slot, event.delta),
    )

    is AgentStreamEvent.ReasoningReplace -> copy(
        reasoningSummaryParts = reasoningSummaryParts.replace(event.slot, event.text),
    )

    is AgentStreamEvent.ToolInputDelta -> copy(
        toolInputParts = toolInputParts.append(event.slot, event.delta),
    )

    is AgentStreamEvent.ToolStatusChanged -> copy(
        toolStatus = event.status,
        toolSummary = event.summary ?: toolSummary,
    )

    is AgentStreamEvent.UnknownItem -> copy(
        unknownDiagnostic = event.diagnostic,
    )

    AgentStreamEvent.PartEnded -> this
}

private fun List<StreamingTextPart>.append(key: String, delta: String): List<StreamingTextPart> =
    replace(key, (firstOrNull { it.key == key }?.text ?: "") + delta)

private fun List<StreamingTextPart>.replace(key: String, text: String, isText: Boolean = true): List<StreamingTextPart> {
    val replacement = StreamingTextPart(key, text, isText)
    val index = indexOfFirst { it.key == key }
    return if (index < 0) this + replacement else mapIndexed { at, part -> if (at == index) replacement else part }
}
