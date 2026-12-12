package io.github.stream29.kodex.cli.history

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import io.github.stream29.kodex.app.history.contract.HistoryStreamingItem
import io.github.stream29.kodex.app.history.contract.HistoryStreamingPart
import io.github.stream29.kodex.cli.history.HistoryTextStyle as TextStyle

@Composable
public actual fun HistoryStreamingContent(
    item: HistoryStreamingItem, renderer: HistoryContentRenderer, onContentChange: () -> Unit,
) {
    CompositionLocalProvider(LocalHistoryRenderer provides renderer) { with(item) { when (this) {
        HistoryStreamingItem.Started -> WrappedHistoryText("Starting response…", TextStyle.Dim)
        HistoryStreamingItem.Compacting -> WrappedHistoryText("Compacting context…", TextStyle.Dim)
        is HistoryStreamingItem.Output -> {
            val output = typed ?: return@with
            LaunchedEffect(output) { onContentChange() }
            output.parts.forEachIndexed { index, part ->
                key(output.stream, part.partIndex) {
                    when (part) {
                        is HistoryStreamingPart.Reasoning -> {
                            renderer.StreamingReasoningHeading("Thinking")
                            renderer.ReasoningDetail(part.text)
                        }
                        is HistoryStreamingPart.Message -> {
                            val previous = if (index > 0) output.parts[index - 1] else null
                            if (previous !is HistoryStreamingPart.Message) {
                                renderer.StreamingMessageHeading("Assistant")
                            }
                            renderer.AssistantText(part.text)
                        }
                        is HistoryStreamingPart.ToolCall -> if (isRedesignedInternalCall(part.toolName)) {
                            BuiltInToolEvent(
                                summary = functionToolOngoingSummary(part.toolName, null),
                                firstLine = part.toolName,
                                status = "streaming",
                                expansionKey = part.callId,
                            ) {
                                if (part.args.isNotEmpty()) {
                                    LocalHistoryRenderer.current.RecordedJson(part.args, TextStyle.Dim)
                                }
                            }
                        } else {
                            ToolEvent(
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
                }
            }
        }
    } } }
}
