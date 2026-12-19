package io.github.stream29.kodex.cli.history

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.app.history.contract.item.*

@Composable
public actual fun HistoryItemContent(
    item: HistoryItemViewModel, renderer: HistoryItemRenderer,
) {
    when (item) {
        is WorkGroupHistoryItemViewModel -> WorkGroupContent(item, renderer)
        else -> renderer.Entry(item, item.storageIndex()) { StoredContent(item, renderer) }
    }
}

@Composable
private fun WorkGroupContent(
    group: WorkGroupHistoryItemViewModel, renderer: HistoryItemRenderer,
) {
    val state by group.state.collectAsState()
    val current = state
    val elapsed = when (current) {
        is WorkGroupHistoryItemState.Collapsed -> current.elapsed
        is WorkGroupHistoryItemState.Expanding -> current.elapsed
        is WorkGroupHistoryItemState.Expanded -> current.elapsed
        is WorkGroupHistoryItemState.Failed -> current.elapsed
    }
    renderer.Frame {
        renderer.GroupHeading(
            group, workGroupTitle(group.itemCount),
            elapsed,
            when (current) {
                is WorkGroupHistoryItemState.Collapsed -> HistoryDisclosureState.Collapsed
                is WorkGroupHistoryItemState.Expanding -> HistoryDisclosureState.Loading
                is WorkGroupHistoryItemState.Expanded,
                is WorkGroupHistoryItemState.Failed,
                    -> HistoryDisclosureState.Expanded
            },
            if (current is WorkGroupHistoryItemState.Collapsed) group::expand else group::collapse,
        )
        when (current) {
            is WorkGroupHistoryItemState.Expanded -> renderer.NestedItems {
                for (index in current.children.indices.reversed()) key(current.childKeys[index]) {
                    HistoryItemContent(current.children[index], renderer)
                }
            }
            is WorkGroupHistoryItemState.Failed -> renderer.Error(
                "Could not load work group: ${current.failure.message}",
                onRetry = group::expand,
            )
            is WorkGroupHistoryItemState.Collapsed,
            is WorkGroupHistoryItemState.Expanding,
                -> Unit
        }
    }
}

internal fun workGroupTitle(itemCount: Int): String =
    "Take $itemCount ${if (itemCount == 1) "action" else "actions"}"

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
                    val excerpt = item.summary.lineSequence().firstOrNull(String::isNotBlank)?.trim().orEmpty()
                    val title = if (expanded || excerpt.isEmpty()) "Think" else "Think: " +
                        if (excerpt.length > 120) excerpt.take(117) + "..." else excerpt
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
        is NoticeHistoryItemViewModel -> renderer.Event(item.event, item.elapsed, null)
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
        is MessageHistoryItemViewModel -> HistoryMessageRow(
            item,
            heading = { text, elapsed, role -> renderer.ItemHeading(text, elapsed, HistoryTextStyle.Bold, role) },
            body = { text, supporting -> renderer.Text(text, if (supporting) HistoryTextStyle.Dim else HistoryTextStyle.Normal) },
            turnMarker = { renderer.TurnMarker(it) },
            assistantBody = { renderer.AssistantText(it) },
            renderer = renderer,
        )
        is RequestUserInputHistoryItemViewModel -> {
            val state by item.state.collectAsState()
            when (val current = state) {
                is RequestUserInputHistoryItemState.Failed -> renderer.Error("Could not load input request: ${current.failure.message}")
                is RequestUserInputHistoryItemState.Ready -> renderer.Frame {
                    renderer.Text("Ask ${current.agentId.value}:${current.event.askId.value}", HistoryTextStyle.Dim)
                    renderer.Event(current.event, current.elapsed, null)
                }
            }
        }
        is PlanUpdateHistoryItemViewModel -> {
            val state by item.state.collectAsState()
            when (val current = state) {
                is PlanUpdateHistoryItemState.Failed -> renderer.Error("Could not load plan update: ${current.failure.message}")
                is PlanUpdateHistoryItemState.Ready -> renderer.Event(current.event, current.elapsed, null)
            }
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
    }
}

@Composable
private fun ToolCollapsed(
    header: ToolHistoryItemHeader, onClick: () -> Unit, renderer: HistoryItemRenderer,
) {
    when (header) {
        is ToolHistoryItemHeader.Summary -> renderer.Collapsed(
            header.acpTitle?.display(LocalHistoryCwd.current) ?: header.summary, header.status, header.elapsed, onClick,
        )
        is ToolHistoryItemHeader.SpawnTerminal -> renderer.Collapsed(header.intentName, header.status(), header.elapsed, onClick)
    }
}

private fun ToolHistoryItemHeader.SpawnTerminal.status(): String = when (val result = result) {
    SpawnTerminalHistoryResult.Failure -> "failed"
    is SpawnTerminalHistoryResult.Output -> when (result.exitCode) {
        0 -> "succeeded"
        null -> "completed"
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
    PatchHistoryItemStatus.Completed -> "completed"
    PatchHistoryItemStatus.Failed -> "failed"
}

private fun HistoryItemViewModel.storageIndex(): Long = when (this) {
    is MessageHistoryItemViewModel -> index
    is ReasoningHistoryItemViewModel -> index
    is ToolHistoryItemViewModel -> index
    is RequestUserInputHistoryItemViewModel -> index
    is PatchHistoryItemViewModel -> index
    is PlanUpdateHistoryItemViewModel -> index
    is ContextCompactionHistoryItemViewModel -> index
    is TurnStatusHistoryItemViewModel -> index
    is NoticeHistoryItemViewModel -> index
    is WorkEventHistoryItemViewModel -> index
    is WorkGroupHistoryItemViewModel -> error("A virtual history item has no context-menu storage index")
}
