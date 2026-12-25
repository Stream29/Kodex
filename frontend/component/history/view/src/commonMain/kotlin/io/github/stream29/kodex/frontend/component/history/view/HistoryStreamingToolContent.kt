package io.github.stream29.kodex.frontend.component.history.view

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import io.github.stream29.kodex.app.history.contract.HistoryStreamingItem
import io.github.stream29.kodex.app.history.contract.HistoryStreamingPart
import io.github.stream29.kodex.app.history.contract.HistoryStreamingSegment
import io.github.stream29.kodex.app.history.contract.projectSegments
import io.github.stream29.kodex.frontend.component.history.view.HistoryTextStyle as TextStyle

@Composable
public actual fun HistoryStreamingContent(
    item: HistoryStreamingItem, renderer: HistoryContentRenderer, onContentChange: () -> Unit,
) {
    val segments = item.projectSegments()
    if (segments.isEmpty()) return
    segments.forEach { segment ->
        key(segment.compositionKey()) {
            HistoryStreamingSegmentContent(segment, item, renderer, onContentChange)
        }
    }
}

@Composable
public actual fun HistoryStreamingSegmentContent(
    segment: HistoryStreamingSegment,
    item: HistoryStreamingItem,
    renderer: HistoryContentRenderer,
    onContentChange: () -> Unit,
) {
    CompositionLocalProvider(LocalHistoryRenderer provides renderer) {
        when (segment) {
            is HistoryStreamingSegment.LeadingStatus -> when (segment.item) {
                HistoryStreamingItem.Started -> WrappedHistoryText("Starting response…", TextStyle.Dim)
                HistoryStreamingItem.Compacting -> WrappedHistoryText("Compacting context…", TextStyle.Dim)
                is HistoryStreamingItem.Output -> Unit
            }
            is HistoryStreamingSegment.Work -> {
                val output = (item as? HistoryStreamingItem.Output)?.typed ?: return@CompositionLocalProvider
                val segmentOutput = output.copy(parts = segment.parts)
                LaunchedEffect(segmentOutput) { onContentChange() }
                segment.parts.forEach { part ->
                    key(output.stream, part.partIndex) {
                        StreamingWorkPartContent(part, renderer)
                    }
                }
            }
            is HistoryStreamingSegment.Message -> {
                val output = (item as? HistoryStreamingItem.Output)?.typed ?: return@CompositionLocalProvider
                val part = segment.part ?: return@CompositionLocalProvider
                val segmentOutput = output.copy(parts = listOf(part))
                LaunchedEffect(segmentOutput) { onContentChange() }
                key(output.stream, part.partIndex) {
                    if (segment.showHeading) {
                        renderer.StreamingMessageHeading("Assistant")
                    }
                    renderer.AssistantText(part.text)
                }
            }
        }
    }
}

@Composable
private fun StreamingWorkPartContent(
    part: HistoryStreamingPart,
    renderer: HistoryContentRenderer,
) {
    when (part) {
        is HistoryStreamingPart.Reasoning -> {
            renderer.StreamingReasoningHeading("Thinking")
            renderer.ReasoningDetail(part.text)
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
        is HistoryStreamingPart.Message -> Unit
    }
}

private fun HistoryStreamingSegment.compositionKey(): Any = when (this) {
    is HistoryStreamingSegment.LeadingStatus -> item
    is HistoryStreamingSegment.Work -> "work:${afterMessagePartIndex ?: "leading"}"
    is HistoryStreamingSegment.Message -> "message:${part?.partIndex ?: "legacy"}"
}
