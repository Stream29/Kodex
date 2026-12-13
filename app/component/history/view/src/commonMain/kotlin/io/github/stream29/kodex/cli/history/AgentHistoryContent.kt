package io.github.stream29.kodex.cli.history

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.*
import io.github.stream29.kodex.app.agent.contract.AgentShellSessionRegistry
import io.github.stream29.kodex.app.history.contract.*
import io.github.stream29.kodex.app.history.contract.item.*

@Composable
public actual fun AgentHistoryContent(
    model: AgentHistoryViewModel, renderer: HistoryListRenderer, shellSessions: AgentShellSessionRegistry?,
) {
    val frame = model.presentation?.collectAsState()?.value
    val window = if (frame != null) frame.window else model.historyItems.collectAsState().value
    val load = model.loadState.collectAsState().value
    val pendingTools = model.pendingTools.collectAsState().value
    val pendingFailure = model.pendingToolsFailure?.collectAsState()?.value
    val streaming = if (frame != null) frame.streaming else model.streamingItem.collectAsState().value
    val follows = model.followsLatest.collectAsState().value
    val effect = model.pendingScrollEffect.collectAsState().value
    // The live tail belongs after the newest committed item, not before a bounded
    // window whose newer pages have not been loaded yet.
    val showLiveTail = !window.hasNewer
    val tailState = if (showLiveTail) window.openMessageCommitTailState else OpenMessageCommitTailState.None
    val collapsed = tailState == OpenMessageCommitTailState.Collapsed
    val liveTailDepth = if (tailState == OpenMessageCommitTailState.Expanded) 1 else 0
    val ownedStream = streaming?.belongsToOpenMessageCommit() == true
    val visibleStreaming = streaming.takeIf { showLiveTail && !(collapsed && ownedStream) }
    val pending = if (showLiveTail && !collapsed) pendingTools.asReversed() else emptyList()
    val visiblePendingFailure = pendingFailure.takeIf { showLiveTail }
    val pendingFailureKey = visiblePendingFailure?.let {
        HistoryMarkerKey(window.generation, HistoryMarker.PendingFailure)
    }
    val prefix = pending.size + (if (visibleStreaming == null) 0 else 1) +
        (if (pendingFailureKey == null) 0 else 1)
    val marker = when (load) {
        AgentHistoryLoadState.Initializing -> HistoryMarker.Loading
        is AgentHistoryLoadState.Failed -> HistoryMarker.Failure
        AgentHistoryLoadState.Ready -> if (window.size == 0 && !window.hasOlder && !window.hasNewer) HistoryMarker.Empty else null
        else -> null
    }
    val markerKey = marker?.let { HistoryMarkerKey(window.generation, it) }
    val latestKey = visibleStreaming?.historyIdentity()
        ?: pendingFailureKey
        ?: pending.firstOrNull()?.let { PendingHistoryKey(window.generation, it.historyIdentity(0)) }
        ?: window.takeIf { it.size > 0 }?.peek(0)
        ?: markerKey
    renderer.List(model, window, follows, effect, prefix, latestKey) { list ->
        visibleStreaming?.let { output ->
            list.Row(output.historyIdentity(), output.historyContentType()) {
                renderer.NestedRow(if (ownedStream) liveTailDepth else 0) {
                    renderer.StreamingItem(model, window.generation, output) {
                        HistoryStreamingContent(output, renderer) { renderer.streamingContentChanged(model) }
                    }
                }
            }
        }
        if (visiblePendingFailure != null && pendingFailureKey != null) {
            list.Row(pendingFailureKey, HistoryContentType.Marker) {
                renderer.Marker("Could not read pending tools: ${visiblePendingFailure.message}", true, model::retry)
            }
        }
        pending.forEachIndexed { position, event ->
            list.Row(PendingHistoryKey(window.generation, event.historyIdentity(position)), event.historyContentType()) {
                val pendingExpansion = model.pendingAcpExpansion
                val disclosure = if (event is PendingAcpToolCall && pendingExpansion != null) {
                    val expanded = event.toolCallId in pendingExpansion.collectAsState().value
                    PendingAcpDisclosure(expanded) { model.setPendingAcpExpanded(window.generation, event.toolCallId, !expanded) }
                } else null
                renderer.NestedRow(liveTailDepth) {
                    CompositionLocalProvider(LocalPendingAcpDisclosure provides disclosure) {
                        HistoryEventContent(event, renderer, shellSessions)
                    }
                }
            }
        }
        list.Committed(window, { it.historyContentType() }) { item ->
            renderer.StoredItem(item, window.generation, shellSessions)
        }
        when (load) {
            AgentHistoryLoadState.LoadingOlder, AgentHistoryLoadState.LoadingNewer -> Unit
            AgentHistoryLoadState.Initializing -> list.Row(checkNotNull(markerKey), HistoryContentType.Marker) {
                renderer.Marker("Loading history…", false)
            }
            is AgentHistoryLoadState.Failed -> list.Row(checkNotNull(markerKey), HistoryContentType.Marker) {
                renderer.Marker("History error: ${load.message}", true, model::retry)
            }
            AgentHistoryLoadState.Ready -> if (visibleStreaming == null && pending.isEmpty() && visiblePendingFailure == null &&
                marker == HistoryMarker.Empty
            ) {
                list.Row(checkNotNull(markerKey), HistoryContentType.Marker) {
                    renderer.Marker("No conversation history items", false)
                }
            }
        }
    }
}

private fun HistoryItemViewModel.historyContentType(): HistoryContentType = when (this) {
    is MessageHistoryItemViewModel -> HistoryContentType.Message
    is MessageCommitHistoryItemViewModel -> HistoryContentType.MessageCommit
    is ReasoningHistoryItemViewModel -> HistoryContentType.Reasoning
    is ToolHistoryItemViewModel, is RequestUserInputHistoryItemViewModel,
    is PlanUpdateHistoryItemViewModel -> HistoryContentType.CompletedTool
    is PatchHistoryItemViewModel -> HistoryContentType.Patch
    is ContextCompactionHistoryItemViewModel -> HistoryContentType.Context
    is TurnStatusHistoryItemViewModel -> HistoryContentType.TurnStatus
    is ObservationHistoryItemViewModel -> HistoryContentType.TurnStatus
    is WorkGroupHistoryItemViewModel -> HistoryContentType.WorkGroup
}

private fun PendingRecord.historyContentType(): HistoryContentType = when (this) {
    is PendingPatch -> HistoryContentType.Patch
    else -> HistoryContentType.PendingTool
}

private fun PendingRecord.historyIdentity(position: Int): String = when (this) {
    is PendingToolCall -> "call:$callId"
    is PendingServerToolSearch -> "server:${call.id?.value ?: position}"
    is PendingAcpToolCall -> "acp:$toolCallId"
}

private fun HistoryStreamingItem.historyIdentity(): Any = when (this) {
    HistoryStreamingItem.Started -> StreamingStartedHistoryKey
    is HistoryStreamingItem.Output -> typed?.stream ?: StreamingHistoryKey(events)
    HistoryStreamingItem.Compacting -> CompactingHistoryKey
}

private fun HistoryStreamingItem.historyContentType(): HistoryContentType = when (this) {
    HistoryStreamingItem.Started, HistoryStreamingItem.Compacting -> HistoryContentType.StreamingStatus
    is HistoryStreamingItem.Output -> when (kind) {
        HistoryStreamingKind.Message, HistoryStreamingKind.AgentMessage -> HistoryContentType.StreamingMessage
        HistoryStreamingKind.Reasoning -> HistoryContentType.StreamingReasoning
        HistoryStreamingKind.ToolCall, HistoryStreamingKind.Unknown -> HistoryContentType.StreamingTool
    }
}

private data class PendingHistoryKey(val generation: Long, val identity: String)
private class StreamingHistoryKey(private val events: Any) {
    override fun equals(other: Any?): Boolean = other is StreamingHistoryKey && other.events === events
    override fun hashCode(): Int = 0
}
private data class HistoryMarkerKey(val generation: Long, val marker: HistoryMarker)
private data object StreamingStartedHistoryKey
private data object CompactingHistoryKey
private enum class HistoryMarker { Loading, Failure, PendingFailure, Empty }
private enum class HistoryContentType {
    StreamingStatus, StreamingMessage, StreamingReasoning, StreamingTool, Message, Reasoning,
    CompletedTool, PendingTool, Patch, Context, TurnStatus, WorkGroup, MessageCommit, Marker,
}
