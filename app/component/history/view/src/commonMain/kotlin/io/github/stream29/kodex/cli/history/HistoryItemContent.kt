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
import io.github.stream29.kodex.openai.StepStatus
import kotlin.time.Duration

@Composable
public actual fun HistoryItemContent(
    item: HistoryItemViewModel, renderer: HistoryItemRenderer,
) {
    when (item) {
        is WorkGroupHistoryItemViewModel -> WorkGroupContent(item, renderer)
        is MessageCommitHistoryItemViewModel -> MessageCommitContent(item, renderer)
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
            group, workGroupTitle(group.itemCount, group.messageCommitCount),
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

internal fun workGroupTitle(itemCount: Int, messageCommitCount: Int): String =
    if (itemCount > 0) "Take $itemCount ${if (itemCount == 1) "action" else "actions"}"
    else "$messageCommitCount ${if (messageCommitCount == 1) "commit" else "commits"}"

@Composable
private fun MessageCommitContent(
    item: MessageCommitHistoryItemViewModel, renderer: HistoryItemRenderer,
) {
    val state by item.state.collectAsState()
    val current = state
    renderer.Frame {
        // Only the heading owns this menu anchor; action rows have their own anchors.
        renderer.Entry(item, item.storageIndex()) {
            renderer.MessageCommitHeading(
                item,
                when (current) {
                    MessageCommitHistoryItemState.Leaf -> null
                    MessageCommitHistoryItemState.Collapsed, is MessageCommitHistoryItemState.Failed -> HistoryDisclosureState.Collapsed
                    is MessageCommitHistoryItemState.Expanding -> HistoryDisclosureState.Loading
                    is MessageCommitHistoryItemState.Expanded -> HistoryDisclosureState.Expanded
                    is MessageCommitHistoryItemState.Open ->
                        if (current.expanded) HistoryDisclosureState.Expanded else HistoryDisclosureState.Collapsed
                },
                item::toggle,
            )
            if (current is MessageCommitHistoryItemState.Failed) {
                renderer.Error("Could not load commit actions: ${current.failure.message}", onRetry = item::toggle)
            }
        }
        if (current.showsTodoBody) item.todo?.let { renderer.InlineTodo(it) }
        if (current is MessageCommitHistoryItemState.Expanded) renderer.NestedItems {
            for (index in current.children.indices.reversed()) key(current.childKeys[index]) {
                HistoryItemContent(current.children[index], renderer)
            }
        }
    }
}

private val MessageCommitHistoryItemState.showsTodoBody: Boolean
    get() = this == MessageCommitHistoryItemState.Leaf || this is MessageCommitHistoryItemState.Expanded ||
        (this is MessageCommitHistoryItemState.Open && expanded)

@Composable
public actual fun messageCommitMetadata(
    item: MessageCommitHistoryItemViewModel,
    formatElapsed: (Duration) -> String,
): String {
    val state by item.state.collectAsState()
    if (state == MessageCommitHistoryItemState.Leaf) return ""
    val open = state as? MessageCommitHistoryItemState.Open
    val committed = open?.committedWorkCount ?: item.workItemCount
    val count = committed.toLong() + (open?.pendingWorkCount ?: 0)
    val progress = if (state.showsTodoBody) null else item.todo?.let { steps ->
        if (steps.isEmpty()) TodoCleared else "${steps.count { it.status == StepStatus.Completed }}/${steps.size}"
    }
    if (count == 0L) return progress.orEmpty()
    val elapsed = if (committed > 0) formatElapsed(open?.elapsed ?: item.elapsed) else ""
    val actions = "$count ${if (count == 1L) "action" else "actions"}$elapsed"
    return if (progress == null) actions else "$progress $actions"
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
        is AgentLifecycleHistoryItemViewModel -> renderer.Event(item.event, item.elapsed, null)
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
        is ObservationHistoryItemViewModel -> {
            val attempt = item.retryAttempt
            if (attempt == null) {
                renderer.Alert("Execution error", isError = true) { renderer.Text(item.message, HistoryTextStyle.Normal) }
            } else {
                renderer.RetryObservation("Retry $attempt", item.message)
            }
        }
        is MessageHistoryItemViewModel -> HistoryMessageRow(
            item,
            heading = { text, elapsed, role -> renderer.ItemHeading(text, elapsed, HistoryTextStyle.Bold, role) },
            body = { text, supporting -> renderer.Text(text, if (supporting) HistoryTextStyle.Dim else HistoryTextStyle.Normal) },
            turnMarker = { renderer.TurnMarker(it) },
            assistantBody = { renderer.AssistantText(it) },
            renderer = renderer,
            renderEvent = { event, elapsed -> renderer.Event(event, elapsed, null) },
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
        is MessageCommitHistoryItemViewModel -> error("MessageCommit content must use its owning branch")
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

private fun HistoryItemViewModel.storageIndex(): Int = when (this) {
    is MessageHistoryItemViewModel -> index
    is ReasoningHistoryItemViewModel -> index
    is ToolHistoryItemViewModel -> index
    is RequestUserInputHistoryItemViewModel -> index
    is PatchHistoryItemViewModel -> index
    is PlanUpdateHistoryItemViewModel -> index
    is ContextCompactionHistoryItemViewModel -> index
    is TurnStatusHistoryItemViewModel -> index
    is AgentLifecycleHistoryItemViewModel -> index
    is ObservationHistoryItemViewModel -> index
    is MessageCommitHistoryItemViewModel -> commitIndex
    is WorkGroupHistoryItemViewModel -> error("A virtual history item has no context-menu storage index")
}
