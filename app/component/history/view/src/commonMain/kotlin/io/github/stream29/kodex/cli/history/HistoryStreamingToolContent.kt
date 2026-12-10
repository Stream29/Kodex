package io.github.stream29.kodex.cli.history

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.app.history.contract.HistoryStreamingItem
import io.github.stream29.kodex.app.history.contract.HistoryStreamingKind
import io.github.stream29.kodex.app.history.contract.HistoryStreamingPart
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.cli.history.HistoryTextStyle as TextStyle
import kotlinx.coroutines.flow.SharedFlow

@Composable
public actual fun HistoryStreamingContent(
    item: HistoryStreamingItem, renderer: HistoryContentRenderer, onContentChange: () -> Unit,
) {
    CompositionLocalProvider(LocalHistoryRenderer provides renderer) { with(item) { when (this) {
        HistoryStreamingItem.Started -> WrappedHistoryText("Starting response…", TextStyle.Dim)
        HistoryStreamingItem.Compacting -> WrappedHistoryText("Compacting context…", TextStyle.Dim)
        is HistoryStreamingItem.Output -> if (typed != null) {
            val output = checkNotNull(typed)
            LaunchedEffect(output) { onContentChange() }
            for (part in output.parts) key(output.stream, part.partIndex) {
                when (part) {
                    is HistoryStreamingPart.Reasoning -> {
                        WrappedHistoryText("Thinking", TextStyle.Dim)
                        renderer.Markdown(part.text)
                    }
                    is HistoryStreamingPart.Message -> {
                        val label = if (part.phase == MessagePhase.Commentary) "Commentary" else "Assistant"
                        WrappedHistoryText(label, TextStyle.Bold)
                        renderer.AssistantText(part.text)
                    }
                    is HistoryStreamingPart.ToolCall -> ToolEvent(
                        summary = functionToolOngoingSummary(part.toolName, null),
                        rawName = part.toolName,
                        status = "streaming",
                        expansionKey = part.callId,
                        detailStyle = TextStyle.Dim,
                    ) {
                        section("Input") { WrappedHistoryText(part.args, TextStyle.Dim) }
                    }
                }
            }
        } else when (kind) {
            HistoryStreamingKind.Message,
            HistoryStreamingKind.AgentMessage,
            HistoryStreamingKind.Reasoning -> HistoryStreamingTextContent(
                kind, events, onContentChange,
                heading = { text, supporting ->
                    WrappedHistoryText(text, if (supporting) TextStyle.Dim else TextStyle.Bold)
                },
                body = { text, supporting ->
                    WrappedHistoryText(text, if (supporting) TextStyle.Dim else TextStyle.Normal)
                },
                assistantBody = { renderer.AssistantText(it) },
                assistantEligibility = { renderer.AssistantStreamEligibility(it) },
            )
            HistoryStreamingKind.ToolCall -> StreamingToolCallTail(events, onContentChange)
            HistoryStreamingKind.Unknown -> StreamingUnknownTail(events, onContentChange)
        }
    } } }
}

@Composable
private fun StreamingToolCallTail(events: SharedFlow<AgentStreamEvent>, onContentChange: () -> Unit) {
    val snapshot = rememberStreamingSnapshot(events, onContentChange)
    val summary = snapshot.toolSummary?.takeIf(String::isNotBlank)
        ?: snapshot.toolName?.takeIf(String::isNotBlank)?.let { functionToolOngoingSummary(it, null) }
        ?: "Running a tool"
    val rawName = snapshot.toolName?.takeIf(String::isNotBlank)
        ?: snapshot.toolKind?.takeIf(String::isNotBlank)
    val status = snapshot.toolStatus?.takeIf(String::isNotBlank) ?: "streaming"
    ToolEvent(
        summary = summary,
        rawName = rawName,
        status = status,
        expansionKey = events,
        detailStyle = TextStyle.Dim,
    ) {
        section("Input") {
            snapshot.toolInputParts.forEach { part -> WrappedHistoryText("Input: ${part.text}", TextStyle.Dim) }
        }
    }
}

@Composable
private fun StreamingUnknownTail(events: SharedFlow<AgentStreamEvent>, onContentChange: () -> Unit) {
    val snapshot = rememberStreamingSnapshot(events, onContentChange)
    ToolEvent(
        summary = "Unknown",
        rawName = null,
        status = "streaming",
        expansionKey = events,
        detailStyle = TextStyle.Dim,
    ) {
        WrappedHistoryText(snapshot.unknownDiagnostic?.takeIf(String::isNotBlank) ?: "{}", TextStyle.Dim)
    }
}
