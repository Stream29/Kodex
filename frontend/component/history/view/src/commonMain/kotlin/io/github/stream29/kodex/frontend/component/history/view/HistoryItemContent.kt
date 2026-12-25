package io.github.stream29.kodex.frontend.component.history.view

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.app.history.contract.item.*
import io.github.stream29.kodex.frontend.component.widgets.ui.readSummary
import kotlin.time.Duration

@Composable
public actual fun HistoryItemContent(
    item: HistoryItemViewModel, renderer: HistoryItemRenderer,
) {
    when (item) {
        is WorkGroupHistoryItemViewModel -> WorkGroupContent(item, renderer)
        is ProgressNoteHistoryItemViewModel -> ProgressNoteContent(item, renderer)
        else -> renderer.Entry(item, item.storageIndex()) { StoredContent(item, renderer) }
    }
}

@Composable
private fun WorkGroupContent(
    group: WorkGroupHistoryItemViewModel, renderer: HistoryItemRenderer,
) {
    val state by group.state.collectAsState()
    val current = state
    val (actionCount, noteCount, elapsed) = when (current) {
        is WorkGroupHistoryItemState.Open -> Triple(
            current.committedWorkCount + current.pendingWorkCount,
            current.progressNoteCount,
            current.elapsed,
        )
        is WorkGroupHistoryItemState.Collapsed -> Triple(group.itemCount, group.progressNoteCount, current.elapsed)
        is WorkGroupHistoryItemState.Expanding -> Triple(group.itemCount, group.progressNoteCount, current.elapsed)
        is WorkGroupHistoryItemState.Expanded -> Triple(group.itemCount, group.progressNoteCount, current.elapsed)
        is WorkGroupHistoryItemState.Failed -> Triple(group.itemCount, group.progressNoteCount, current.elapsed)
    }
    val disclosure = when (current) {
        is WorkGroupHistoryItemState.Open ->
            if (current.expanded) HistoryDisclosureState.Expanded else HistoryDisclosureState.Collapsed
        is WorkGroupHistoryItemState.Collapsed -> HistoryDisclosureState.Collapsed
        is WorkGroupHistoryItemState.Expanding -> HistoryDisclosureState.Loading
        is WorkGroupHistoryItemState.Expanded,
        is WorkGroupHistoryItemState.Failed,
            -> HistoryDisclosureState.Expanded
    }
    val onClick: () -> Unit = when (current) {
        is WorkGroupHistoryItemState.Open -> if (current.expanded) group::collapse else group::expand
        is WorkGroupHistoryItemState.Collapsed -> group::expand
        is WorkGroupHistoryItemState.Expanding,
        is WorkGroupHistoryItemState.Expanded,
        is WorkGroupHistoryItemState.Failed,
            -> group::collapse
    }
    renderer.Frame {
        renderer.GroupHeading(group, workGroupTitle(actionCount, noteCount), elapsed, disclosure, onClick)
        if (current is WorkGroupHistoryItemState.Failed) {
            renderer.Error("Could not load work group: ${current.failure.message}", onRetry = group::expand)
        }
    }
}

internal fun workGroupTitle(itemCount: Int, progressNoteCount: Int = 0): String =
    if (itemCount > 0) "$itemCount ${if (itemCount == 1) "action" else "actions"}"
    else "$progressNoteCount ${if (progressNoteCount == 1) "commit" else "commits"}"

@Composable
private fun ProgressNoteContent(
    item: ProgressNoteHistoryItemViewModel, renderer: HistoryItemRenderer,
) {
    val state by item.state.collectAsState()
    val current = state
    renderer.Frame {
        // Only the heading owns this menu anchor; work rows have their own anchors.
        renderer.Entry(item, item.storageIndex()) {
            renderer.ProgressNoteHeading(
                item,
                when (current) {
                    ProgressNoteHistoryItemState.Leaf -> null
                    ProgressNoteHistoryItemState.Collapsed,
                    is ProgressNoteHistoryItemState.Failed,
                        -> HistoryDisclosureState.Collapsed
                    is ProgressNoteHistoryItemState.Expanding -> HistoryDisclosureState.Loading
                    is ProgressNoteHistoryItemState.Expanded -> HistoryDisclosureState.Expanded
                },
                item::toggle,
            )
            if (current is ProgressNoteHistoryItemState.Failed) {
                renderer.Error("Could not load progress note actions: ${current.failure.message}", onRetry = item::toggle)
            }
        }
    }
}

@Composable
public actual fun progressNoteMetadata(
    item: ProgressNoteHistoryItemViewModel,
    formatElapsed: (Duration) -> String,
): String {
    val state by item.state.collectAsState()
    return progressNoteMetadata(state, item.workItemCount, item.elapsed, formatElapsed)
}

internal fun progressNoteMetadata(
    state: ProgressNoteHistoryItemState,
    workItemCount: Int,
    elapsed: Duration,
    formatElapsed: (Duration) -> String = Duration::historyElapsedSuffix,
): String {
    if (state == ProgressNoteHistoryItemState.Leaf || workItemCount == 0) return ""
    val elapsedSuffix = formatElapsed(elapsed)
    return "$workItemCount ${if (workItemCount == 1) "action" else "actions"}$elapsedSuffix"
}

@Composable
private fun StoredContent(
    item: HistoryItemViewModel, renderer: HistoryItemRenderer,
) {
    when (item) {
        is ReasoningHistoryItemViewModel -> {
            if (item.summary.isBlank()) {
                renderer.ItemHeading("Think", item.elapsed, HistoryTextStyle.Dim, HistoryHeadingRole.Reasoning)
            } else {
                val expanded by item.expanded.collectAsState()
                renderer.Frame {
                    val title = if (expanded) {
                        "Think"
                    } else {
                        val excerpt = item.summary.lineSequence().firstOrNull(String::isNotBlank)?.trim().orEmpty()
                        if (excerpt.isEmpty()) "Think" else "Think: " +
                            if (excerpt.length > 120) {
                                val end = 117
                                excerpt.take(if (excerpt.hasSurrogatePairAt(end - 1)) end - 1 else end) + "..."
                            } else excerpt
                    }
                    renderer.ReasoningHeading(title, item.summary, item.elapsed, expanded, item::toggleExpanded)
                    if (expanded) renderer.ReasoningDetail(item.summary)
                }
            }
        }
        is ContextCompactionHistoryItemViewModel -> {
            val summary = item.summary?.takeIf(String::isNotBlank)
            if (summary == null) {
                renderer.ItemHeading("Context compacted", item.elapsed, HistoryTextStyle.Dim)
            } else {
                var expanded by remember(item) { mutableStateOf(false) }
                renderer.Frame {
                    renderer.CompactionHeading(
                        title = "Context compacted",
                        elapsed = item.elapsed,
                        expanded = expanded,
                        onClick = { expanded = !expanded },
                    )
                    if (expanded) renderer.Text(summary, HistoryTextStyle.Dim)
                }
            }
        }
        is NoticeHistoryItemViewModel -> {
            val event = item.event
            if (event is IndexEvent.NoSteer.ProgressNote) {
                renderer.ItemHeading(event.message, item.elapsed, HistoryTextStyle.Dim)
            } else {
                renderer.Event(event, item.elapsed, null)
            }
        }
        is TurnStatusHistoryItemViewModel -> {
            val title = item.event.historyTitle()
            val detail = item.event.historyDetail()
            if (item.event.isHistoryAlert()) {
                renderer.Alert(title, isError = false) { detail?.let { renderer.Text(it, HistoryTextStyle.Normal) } }
            } else if (detail == null) {
                renderer.ItemHeading(title, item.elapsed, HistoryTextStyle.Dim)
            } else {
                renderer.Frame {
                    renderer.ItemHeading(title, item.elapsed, HistoryTextStyle.Dim)
                    if (item.event.abortReason == TurnAbortReason.Failed) {
                        renderer.RecordedError(detail, HistoryTextStyle.Dim)
                    } else {
                        renderer.Text(detail, HistoryTextStyle.Dim)
                    }
                }
            }
        }
        is WorkEventHistoryItemViewModel -> renderer.Event(item.event, item.elapsed, null)
        is SubagentEventHistoryItemViewModel -> {
            val event = item.event
            val name = if (event is StableSubagentCompletedEvent) readSummary(event.childAgentId)?.name?.value else null
            SubagentEventContent(event, renderer, item.elapsed, item.rowKey, name)
        }
        is MessageHistoryItemViewModel -> HistoryMessageRow(
            item,
            heading = { text, elapsed, role -> renderer.ItemHeading(text, elapsed, HistoryTextStyle.Bold, role) },
            body = { text, supporting -> renderer.Text(text, if (supporting) HistoryTextStyle.Dim else HistoryTextStyle.Normal) },
            turnMarker = { renderer.TurnMarker(it) },
            assistantBody = { renderer.AssistantText(it) },
            renderer = renderer,
        )
        is RequestUserInputHistoryItemViewModel -> renderer.Frame {
            renderer.Text("Ask ${item.agentId.value}:${item.event.askId.value}", HistoryTextStyle.Dim)
            renderer.Event(item.event, item.elapsed, null)
        }
        is ToolHistoryItemViewModel -> {
            val state by item.state.collectAsState()
            when (val current = state) {
                is ToolHistoryItemState.Failed -> renderer.Error("Could not load tool entry: ${current.failure.message}")
                is ToolHistoryItemState.Collapsed -> ToolCollapsed(current.header, item::expand, renderer)
                is ToolHistoryItemState.Expanded -> renderer.Event(current.event, current.header.elapsed, item::collapse)
            }
        }
        is PatchHistoryItemViewModel -> {
            val state by item.state.collectAsState()
            when (val current = state) {
                is PatchHistoryItemState.Failed -> renderer.Error("Could not load patch: ${current.failure.message}")
                is PatchHistoryItemState.Collapsed -> renderer.Collapsed(
                    current.header.summary(), current.header.status.historyStatus(), current.header.elapsed,
                    item::expand,
                )
                is PatchHistoryItemState.Expanded -> renderer.Event(current.event, current.header.elapsed, item::collapse)
            }
        }
        is WorkGroupHistoryItemViewModel -> error("WorkGroup content must use its owning branch")
        is ProgressNoteHistoryItemViewModel -> error("ProgressNote content must use its owning branch")
    }
}

@Composable
private fun ToolCollapsed(
    header: ToolHistoryItemHeader, onClick: () -> Unit, renderer: HistoryItemRenderer,
) {
    when (header) {
        is ToolHistoryItemHeader.Summary -> renderer.Collapsed(
            header.acpTitle?.display(LocalHistoryCwd.current) ?: header.summary,
            header.status.historyToolDisplayStatus(),
            header.elapsed,
            onClick,
        )
        is ToolHistoryItemHeader.SpawnTerminal -> renderer.Collapsed(header.intentName, header.status(), header.elapsed, onClick)
    }
}

private fun ToolHistoryItemHeader.SpawnTerminal.status(): String = when (val result = result) {
    SpawnTerminalHistoryResult.Failure -> "failed"
    is SpawnTerminalHistoryResult.Output -> when (result.exitCode) {
        0, null -> ""
        else -> "failed"
    }
}

private fun PatchHistoryItemHeader.summary(): String {
    val verb = when (status) {
        PatchHistoryItemStatus.Completed -> "Edit"
        PatchHistoryItemStatus.Failed -> "Failed to edit"
    }
    return when (val target = target) {
        is PatchHistoryItemTarget.SingleFile -> "$verb ${target.filename}"
        is PatchHistoryItemTarget.FileCount -> "$verb ${target.count} ${if (target.count == 1) "file" else "files"}"
    }
}

private fun PatchHistoryItemStatus.historyStatus(): String = when (this) {
    PatchHistoryItemStatus.Completed -> ""
    PatchHistoryItemStatus.Failed -> "failed"
}

private fun HistoryItemViewModel.storageIndex(): Long = when (this) {
    is MessageHistoryItemViewModel -> index
    is ProgressNoteHistoryItemViewModel -> commitIndex
    is ReasoningHistoryItemViewModel -> index
    is ToolHistoryItemViewModel -> index
    is RequestUserInputHistoryItemViewModel -> index
    is PatchHistoryItemViewModel -> index
    is ContextCompactionHistoryItemViewModel -> index
    is TurnStatusHistoryItemViewModel -> index
    is NoticeHistoryItemViewModel -> index
    is WorkEventHistoryItemViewModel -> index
    is SubagentEventHistoryItemViewModel -> index
    is WorkGroupHistoryItemViewModel -> error("A virtual history item has no context-menu storage index")
}
