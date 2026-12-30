package io.github.stream29.kodex.frontend.component.history.view

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.*
import io.github.stream29.kodex.app.history.contract.*
import io.github.stream29.kodex.app.history.contract.item.*
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive

@Composable
public actual fun AgentHistoryContent(
    model: AgentHistoryViewModel, renderer: HistoryListRenderer,
) {
    val frame = model.presentation?.collectAsState()?.value
    val window = if (frame != null) frame.window else model.historyItems.collectAsState().value
    val load = model.loadState.collectAsState().value
    val pendingTools = frame?.pendingTools ?: model.pendingTools.collectAsState().value
    val pendingFailure = model.pendingToolsFailure?.collectAsState()?.value
    val streaming = if (frame != null) frame.streaming else model.streamingItem.collectAsState().value
    val collapsedStreamingWorkGroups = model.collapsedStreamingWorkGroups?.collectAsState()?.value ?: emptySet()
    val follows = model.followsLatest.collectAsState().value
    val effect = model.pendingScrollEffect.collectAsState().value
    // The live tail belongs after the newest committed item, not before a bounded
    // window whose newer pages have not been loaded yet.
    val showLiveTail = !window.hasNewer
    val tailState = if (showLiveTail) window.liveTailState else HistoryLiveTailState.Unowned
    val hideOwnedLiveTail = !tailState.visible
    val liveTailDepth = if (tailState.visible) tailState.depth else 0
    val visibleStreamingRows = projectVisibleStreamingRows(
        generation = window.generation,
        streaming = streaming,
        showLiveTail = showLiveTail,
        tailState = tailState,
        collapsedWorkGroups = collapsedStreamingWorkGroups,
    )
    val pending = if (showLiveTail && !hideOwnedLiveTail) pendingTools.asReversed() else emptyList()
    val visiblePendingFailure = pendingFailure.takeIf { showLiveTail }
    val pendingFailureKey = visiblePendingFailure?.let {
        HistoryMarkerKey(window.generation, HistoryMarker.PendingFailure)
    }
    val prefix = visibleStreamingRows.size +
        (if (pendingFailureKey == null) 0 else 1) +
        pending.size
    val loadFailureMessage = (load as? AgentHistoryLoadState.Failed)?.let { "History error: ${it.message}" }
    val pinnedFailure = loadFailureMessage?.takeIf { prefix > 0 || window.size > 0 }
    val marker = when (load) {
        AgentHistoryLoadState.Initializing -> HistoryMarker.Loading
        is AgentHistoryLoadState.Failed -> HistoryMarker.Failure
        AgentHistoryLoadState.Ready -> if (window.size == 0 && !window.hasOlder && !window.hasNewer) HistoryMarker.Empty else null
        else -> null
    }
    val markerKey = marker?.let { HistoryMarkerKey(window.generation, it) }
    val latestKey = visibleStreamingRows.firstOrNull()?.key
        ?: pendingFailureKey
        ?: pending.firstOrNull()?.let { PendingHistoryKey(window.generation, it.historyIdentity(0)) }
        ?: window.takeIf { it.size > 0 }?.peek(0)
        ?: markerKey
    val boundPresentation = BoundHistoryPresentation(
        model = model,
        presentation = frame ?: HistoryPresentation(window, streaming, pendingTools),
    )
    CompositionLocalProvider(LocalHistoryPresentation provides boundPresentation) {
        renderer.List(model, window, follows, effect, prefix, latestKey, pinnedFailure) { list, pinned ->
            visibleStreamingRows.forEach { row ->
                list.Row(row.key, row.contentType) {
                    when (row) {
                        is ProjectedStreamingRow.WorkGroupHeading -> renderer.StreamingWorkGroupHeading(
                            title = row.title,
                            expanded = row.expanded,
                            onToggle = { model.setStreamingWorkGroupCollapsed(row.groupKey, collapsed = row.expanded) },
                        )
                        is ProjectedStreamingRow.Segment -> renderer.NestedRow(row.depth) {
                            renderer.StreamingItem(model, window.generation, row.item) {
                                HistoryStreamingSegmentContent(row.segment, row.item, renderer) {
                                    renderer.streamingContentChanged(model)
                                }
                            }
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
                            HistoryEventContent(event, renderer)
                        }
                    }
                }
            }
            list.Committed(window, { it.historyContentType() }) { item ->
                renderer.StoredItem(item, window.generation)
            }
            when (load) {
                AgentHistoryLoadState.LoadingOlder, AgentHistoryLoadState.LoadingNewer -> Unit
                AgentHistoryLoadState.Initializing -> list.Row(checkNotNull(markerKey), HistoryContentType.Marker) {
                    renderer.Marker("Loading history…", false)
                }
                is AgentHistoryLoadState.Failed -> if (!pinned) {
                    list.Row(checkNotNull(markerKey), HistoryContentType.Marker) {
                        renderer.Marker(checkNotNull(loadFailureMessage), true, model::retry)
                    }
                }
                AgentHistoryLoadState.Ready -> if (visibleStreamingRows.isEmpty() && pending.isEmpty() && visiblePendingFailure == null &&
                    marker == HistoryMarker.Empty
                ) {
                    list.Row(checkNotNull(markerKey), HistoryContentType.Marker) {
                        renderer.Marker("No conversation history items", false)
                    }
                }
            }
        }
    }
}

private class BoundHistoryPresentation(
    val model: AgentHistoryViewModel,
    val presentation: HistoryPresentation,
) {
    override fun equals(other: Any?): Boolean =
        other is BoundHistoryPresentation &&
            model === other.model &&
            presentation.window === other.presentation.window &&
            presentation == other.presentation

    override fun hashCode(): Int {
        var result = model.hashCode()
        result = 31 * result + presentation.window.hashCode()
        result = 31 * result + presentation.hashCode()
        return result
    }
}

private val LocalHistoryPresentation = compositionLocalOf<BoundHistoryPresentation?> { null }

@Composable
public actual fun currentHistoryPresentation(
    model: AgentHistoryViewModel,
    window: HistoryItemWindow,
): HistoryPresentation? {
    val bound = LocalHistoryPresentation.current ?: return null
    return if (bound.model === model && bound.presentation.window === window) {
        bound.presentation
    } else {
        null
    }
}

@Composable
public actual fun rememberHistoryLatestReturn(
    model: AgentHistoryViewModel,
    window: HistoryItemWindow,
    effect: HistoryScrollEffect?,
    measuredAtLatest: () -> Boolean?,
): (towardLatest: Boolean) -> Unit {
    var pendingLatestReturn by remember(model, window.generation) { mutableStateOf(false) }
    val currentMeasuredAtLatest = rememberUpdatedState(measuredAtLatest)
    if (effect != null) {
        DisposableEffect(effect) {
            pendingLatestReturn = false
            onDispose {}
        }
    }
    val onInput: (towardLatest: Boolean) -> Unit = { towardLatest ->
        pendingLatestReturn = towardLatest && window.hasNewer &&
            model.pendingScrollEffect.value == null
    }
    if (pendingLatestReturn && !window.hasNewer && effect == null) {
        LaunchedEffect(model, window) {
            while (true) {
                model.loadState.first { it == AgentHistoryLoadState.Ready }
                val measured = snapshotFlow { currentMeasuredAtLatest.value() }
                    .filterNotNull()
                    .first()
                if (!isActive || !pendingLatestReturn) return@LaunchedEffect
                if (model.historyItems.value !== window || window.hasNewer) return@LaunchedEffect
                if (model.pendingScrollEffect.value != null) {
                    pendingLatestReturn = false
                    return@LaunchedEffect
                }
                if (model.loadState.value != AgentHistoryLoadState.Ready) continue
                pendingLatestReturn = false
                if (measured) model.setFollowsLatest(window, true)
                return@LaunchedEffect
            }
        }
    }
    return onInput
}

internal sealed interface ProjectedStreamingRow {
    val key: Any
    val contentType: Any
    val depth: Int

    data class WorkGroupHeading(
        override val key: Any,
        val groupKey: HistoryStreamingWorkGroupKey,
        val title: String,
        val expanded: Boolean,
    ) : ProjectedStreamingRow {
        override val contentType: Any = HistoryContentType.StreamingWorkGroupHeading
        override val depth: Int = 0
    }

    data class Segment(
        override val key: Any,
        override val contentType: Any,
        override val depth: Int,
        val segment: HistoryStreamingSegment,
        val item: HistoryStreamingItem,
    ) : ProjectedStreamingRow
}

/** Projects newest-first visible rows for reverse-layout lists without fabricating committed work groups. */
internal fun projectVisibleStreamingRows(
    generation: Long,
    streaming: HistoryStreamingItem?,
    showLiveTail: Boolean,
    tailState: HistoryLiveTailState,
    collapsedWorkGroups: Set<HistoryStreamingWorkGroupKey>,
): List<ProjectedStreamingRow> {
    if (!showLiveTail || streaming == null) return emptyList()
    val segments = streaming.projectSegments()
    if (segments.isEmpty()) return emptyList()
    return buildList {
        for (segment in segments.asReversed()) {
            when (segment) {
                is HistoryStreamingSegment.LeadingStatus -> {
                    if (tailState.visible) {
                        add(
                            ProjectedStreamingRow.Segment(
                                key = StreamingStatusRowKey(generation, segment.item),
                                contentType = HistoryContentType.StreamingStatus,
                                depth = tailState.depth,
                                segment = segment,
                                item = segment.item,
                            ),
                        )
                    }
                }
                is HistoryStreamingSegment.Work -> {
                    val output = streaming as HistoryStreamingItem.Output
                    val streamIdentity = output.streamingRowIdentity()
                    val segmentOutput = output.forWorkSegment(segment)
                    val groupKey = HistoryStreamingWorkGroupKey(generation, streamIdentity, segment.afterMessagePartIndex)
                    val attachesToCommittedOpenGroup = segment.afterMessagePartIndex == null && tailState.depth > 0
                    if (attachesToCommittedOpenGroup) {
                        if (tailState.visible) {
                            add(
                                ProjectedStreamingRow.Segment(
                                    key = StreamingWorkSegmentRowKey(groupKey),
                                    contentType = segmentOutput.historyContentType(),
                                    depth = tailState.depth,
                                    segment = segment,
                                    item = segmentOutput,
                                ),
                            )
                        }
                    } else {
                        val expanded = groupKey !in collapsedWorkGroups
                        if (expanded) {
                            add(
                                ProjectedStreamingRow.Segment(
                                    key = StreamingWorkSegmentRowKey(groupKey),
                                    contentType = segmentOutput.historyContentType(),
                                    depth = 1,
                                    segment = segment,
                                    item = segmentOutput,
                                ),
                            )
                        }
                        add(
                            ProjectedStreamingRow.WorkGroupHeading(
                                key = StreamingWorkGroupHeadingRowKey(groupKey),
                                groupKey = groupKey,
                                title = workGroupTitle(segment.parts.size.coerceAtLeast(1)),
                                expanded = expanded,
                            ),
                        )
                    }
                }
                is HistoryStreamingSegment.Message -> {
                    val output = streaming as HistoryStreamingItem.Output
                    val streamIdentity = output.streamingRowIdentity()
                    val segmentOutput = output.forMessageSegment(segment)
                    add(
                        ProjectedStreamingRow.Segment(
                            key = StreamingMessageRowKey(generation, streamIdentity, segment.part?.partIndex),
                            contentType = HistoryContentType.StreamingMessage,
                            depth = 0,
                            segment = segment,
                            item = segmentOutput,
                        ),
                    )
                }
            }
        }
    }
}

private fun HistoryStreamingItem.Output.streamingRowIdentity(): Any = typed?.stream ?: events

private fun HistoryStreamingItem.Output.forWorkSegment(
    segment: HistoryStreamingSegment.Work,
): HistoryStreamingItem.Output {
    val currentTyped = typed ?: return this
    val segmentTyped = currentTyped.copy(parts = segment.parts)
    return HistoryStreamingItem.Output(
        kind = segmentTyped.kind,
        events = events,
        typed = segmentTyped,
    )
}

private fun HistoryStreamingItem.Output.forMessageSegment(
    segment: HistoryStreamingSegment.Message,
): HistoryStreamingItem.Output {
    val part = segment.part ?: return this
    val currentTyped = typed ?: return this
    val segmentTyped = currentTyped.copy(parts = listOf(part))
    return HistoryStreamingItem.Output(
        kind = segmentTyped.kind,
        events = events,
        typed = segmentTyped,
    )
}

private fun HistoryItemViewModel.historyContentType(): HistoryContentType = when (this) {
    is MessageHistoryItemViewModel -> HistoryContentType.Message
    is ProgressNoteHistoryItemViewModel -> HistoryContentType.ProgressNote
    is ReasoningHistoryItemViewModel -> HistoryContentType.Reasoning
    is ToolHistoryItemViewModel, is RequestUserInputHistoryItemViewModel -> HistoryContentType.CompletedTool
    is PatchHistoryItemViewModel -> HistoryContentType.Patch
    is ContextCompactionHistoryItemViewModel -> HistoryContentType.Context
    is TurnStatusHistoryItemViewModel, is NoticeHistoryItemViewModel -> HistoryContentType.TurnStatus
    is WorkEventHistoryItemViewModel, is SubagentEventHistoryItemViewModel -> HistoryContentType.TurnStatus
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

private fun HistoryStreamingItem.historyContentType(): HistoryContentType = when (this) {
    HistoryStreamingItem.Started, HistoryStreamingItem.Compacting -> HistoryContentType.StreamingStatus
    is HistoryStreamingItem.Output -> when (kind) {
        HistoryStreamingKind.Message, HistoryStreamingKind.AgentMessage -> HistoryContentType.StreamingMessage
        HistoryStreamingKind.Reasoning -> HistoryContentType.StreamingReasoning
        HistoryStreamingKind.ToolCall, HistoryStreamingKind.Unknown -> HistoryContentType.StreamingTool
    }
}

private data class PendingHistoryKey(val generation: Long, val identity: String)
private data class StreamingStatusRowKey(val generation: Long, val item: HistoryStreamingItem)
private data class StreamingWorkGroupHeadingRowKey(val groupKey: HistoryStreamingWorkGroupKey)
private data class StreamingWorkSegmentRowKey(val groupKey: HistoryStreamingWorkGroupKey)
private data class StreamingMessageRowKey(val generation: Long, val streamIdentity: Any, val partIndex: UInt?)
private data class HistoryMarkerKey(val generation: Long, val marker: HistoryMarker)
private enum class HistoryMarker { Loading, Failure, PendingFailure, Empty }
private enum class HistoryContentType {
    StreamingStatus, StreamingWorkGroupHeading, StreamingMessage, StreamingReasoning, StreamingTool, Message, Reasoning,
    CompletedTool, PendingTool, Patch, Context, TurnStatus, WorkGroup, ProgressNote, Marker,
}
