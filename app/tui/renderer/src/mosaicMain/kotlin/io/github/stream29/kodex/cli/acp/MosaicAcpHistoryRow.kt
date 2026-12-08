package io.github.stream29.kodex.cli.acp

import androidx.compose.runtime.*
import com.jakewharton.mosaic.focus.FocusRequester
import com.jakewharton.mosaic.layout.fillMaxWidth
import com.jakewharton.mosaic.layout.padding
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.Arrangement
import com.jakewharton.mosaic.ui.Color
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Row
import com.jakewharton.mosaic.ui.Text
import com.jakewharton.mosaic.ui.TextStyle
import io.github.stream29.kodex.acp.contract.AcpAskUserEntry
import io.github.stream29.kodex.app.acp.*
import io.github.stream29.kodex.cli.components.*
import io.github.stream29.kodex.cli.history.*

@Composable
internal fun MosaicAcpLiveHistory(model: AcpHistoryViewModel, runningLabel: String, consecutiveAssistant: Boolean) {
    val thought by model.liveThoughtText.collectAsState()
    val message by model.liveMessageText.collectAsState()
    val activeTools by model.activeToolCalls.collectAsState()
    val renderer = remember { MosaicHistoryContentRenderer() }
    val colors = TuiTheme.colorScheme
    Column(Modifier.fillMaxWidth()) {
        if (thought.isNotBlank()) {
            AcpHistoryHeader("Think", TextStyle.Dim, color = colors.onSurfaceVariant)
            renderer.Text(thought, HistoryTextStyle.Dim)
        }
        activeTools.forEach { call ->
            key(call.toolCallId) {
                AcpHistoryHeader("→ ${call.title}", TextStyle.Bold, color = colors.success)
                call.inputSummary?.let { WrappedHistoryText(it, textStyle = TextStyle.Dim, color = colors.success) }
            }
        }
        if (message.isNotEmpty()) {
            if (!consecutiveAssistant || thought.isNotBlank() || activeTools.isNotEmpty()) {
                AcpHistoryHeader("Assistant", TextStyle.Bold)
            }
            renderer.AssistantText(message)
        }
        AcpHistoryHeader(runningLabel, TextStyle.Dim, color = colors.success)
    }
}

@Composable
internal fun MosaicAcpHistoryRow(
    item: AcpHistoryItem,
    consecutiveAssistant: Boolean = false,
    focusRequester: FocusRequester? = null,
) {
    val renderer = remember { MosaicHistoryContentRenderer() }
    when (item) {
        is AcpWorkGroupItem -> AcpWorkGroup(item, focusRequester)
        is AcpReasoningItem -> {
            val expanded by item.expanded.collectAsState()
            if (item.text.isBlank()) TuiPressable({}, Modifier.fillMaxWidth(), focusRequester = focusRequester) { _, _, _ ->
                AcpHistoryHeader("Think", TextStyle.Dim)
            }
            else AcpDisclosure("Think", expanded, item::toggleExpanded, focusRequester = focusRequester) {
                renderer.Text(item.text, HistoryTextStyle.Dim)
            }
        }
        is AcpToolItem -> AcpToolRow(item.action, focusRequester)
        else -> TuiPressable(onClick = {}, modifier = Modifier.fillMaxWidth(), focusRequester = focusRequester) { _, _, _ ->
            Column(Modifier.fillMaxWidth()) {
                when (item) {
                    is AcpHistoryItem.User -> {
                        AcpHistoryHeader("User", TextStyle.Bold)
                        if (item.text.isNotEmpty()) renderer.Text(item.text, HistoryTextStyle.Normal)
                        if (item.imageCount > 0) renderer.Text(
                            if (item.imageCount == 1) "1 image" else "${item.imageCount} images", HistoryTextStyle.Dim,
                        )
                    }
                    is AcpHistoryItem.Assistant -> {
                        if (!consecutiveAssistant) AcpHistoryHeader("Assistant", TextStyle.Bold)
                        renderer.AssistantText(item.text)
                        item.turnDuration?.let { HistoryTurnTimeMarkerRow(it) }
                    }
                    is AcpHistoryItem.Plan -> {
                        AcpHistoryHeader("Plan", TextStyle.Bold)
                        item.entries.forEach { renderer.Text(it.checklistLabel, HistoryTextStyle.Normal) }
                    }
                    is AcpHistoryItem.AskUser -> AcpAnsweredForm(item.entry, renderer)
                    is AcpHistoryItem.Error -> {
                        val color = TuiTheme.colorScheme.error
                        AcpHistoryHeader("Error", TextStyle.Bold, color = color)
                        WrappedHistoryText(item.message, color = color)
                    }
                    is AcpHistoryItem.TurnDivider -> {
                        AcpHistoryMarkerText(if (item.stopReason == "cancelled" || item.stopReason == "canceled") "Cancelled" else "Interrupted")
                        item.turnDuration?.let { HistoryTurnTimeMarkerRow(it) }
                    }
                    is AcpHistoryItem.Stopped -> AcpHistoryMarkerText(when (item.reason) {
                        "user_stop" -> "Stopped by user"
                        "stopped", "" -> "Stopped"
                        else -> "Stopped: ${item.reason}"
                    })
                    is AcpWorkItem, is AcpWorkGroupItem -> error("Work history owns its disclosure")
                }
            }
        }
    }
}

@Composable
private fun AcpAnsweredForm(entry: AcpAskUserEntry, renderer: HistoryFormRenderer) {
    val questions = remember(entry) { acpAnsweredQuestions(entry) }
    renderer.Frame {
        renderer.Row(RequestUserInputHistoryRowModel("Ask User", RequestUserInputHistoryRowRole.Header))
        for (question in questions) {
            if (question.header.isNotBlank()) renderer.Row(
                RequestUserInputHistoryRowModel(question.header, RequestUserInputHistoryRowRole.Header),
            )
            if (question.question.isNotBlank() && question.question != question.header) renderer.Row(
                RequestUserInputHistoryRowModel(question.question, RequestUserInputHistoryRowRole.Body),
            )
            for (answer in question.answers) {
                renderer.Row(RequestUserInputHistoryRowModel(
                    answer.label, RequestUserInputHistoryRowRole.Body,
                    if (answer.isOther || answer.isSecret || answer.description == null) {
                        HistoryFormValueKind.FreeText
                    } else HistoryFormValueKind.SelectedOption,
                ))
                answer.description?.takeIf(String::isNotBlank)?.let {
                    renderer.Row(RequestUserInputHistoryRowModel(
                        it, RequestUserInputHistoryRowRole.Supporting, HistoryFormValueKind.OptionDescription,
                    ))
                }
            }
        }
    }
}

@Composable
private fun AcpWorkGroup(group: AcpWorkGroupItem, focusRequester: FocusRequester?) {
    val state by group.state.collectAsState()
    val current = state
    val label = "Take ${group.itemCount} ${if (group.itemCount == 1) "action" else "actions"}"
    AcpDisclosure(
        label = label,
        expanded = current is AcpWorkGroupState.Expanded || current is AcpWorkGroupState.Expanding,
        toggle = group::toggleExpanded,
        elapsedLabel = current.elapsed.historyElapsedSuffix().trimStart(),
        focusRequester = focusRequester,
    ) {
        when (current) {
            is AcpWorkGroupState.Expanded -> current.children.asReversed().forEach { child ->
                key(child.commitIndex) { MosaicAcpHistoryRow(child) }
            }
            is AcpWorkGroupState.Expanding -> AcpHistoryMarkerText("Loading work…")
            is AcpWorkGroupState.Collapsed, is AcpWorkGroupState.Failed -> Unit
        }
    }
    if (current is AcpWorkGroupState.Failed) AcpHistoryMarkerText(current.message, failed = true)
}

@Composable
private fun AcpToolRow(action: AcpToolAction, focusRequester: FocusRequester?) {
    val color = when (action.status) {
        "failed" -> TuiTheme.colorScheme.error
        "running", "in_progress" -> TuiTheme.colorScheme.success
        else -> TuiTheme.colorScheme.onSurface
    }
    var expanded by remember(action.seq) { mutableStateOf(false) }
    AcpDisclosure(
        action.terminalHeader(), expanded, { expanded = !expanded },
        action.elapsedLabel, color, focusRequester,
    ) {
        val details = listOfNotNull(action.inputSummary, action.detailJson).ifEmpty { listOf("No details recorded") }
        details.forEach { WrappedHistoryText(it) }
    }
}

private fun AcpToolAction.terminalHeader(): String = buildString {
    val heading = title.lineSequence().first()
    val operation = (kind ?: toolName)?.lineSequence()?.first()?.takeIf { it != heading }
    val input = inputSummary?.lineSequence()?.first()?.takeIf { it != heading && it != operation }
    append(statusMark).append(' ').append(heading)
    if (!operation.isNullOrBlank()) append(" (").append(operation).append(')')
    if (!input.isNullOrBlank()) append(": ").append(input)
}

@Composable
private fun AcpDisclosure(
    label: String,
    expanded: Boolean,
    toggle: () -> Unit,
    elapsedLabel: String? = null,
    color: Color = TuiTheme.colorScheme.onSurfaceVariant,
    focusRequester: FocusRequester? = null,
    content: @Composable () -> Unit,
) {
    TuiPressable(toggle, Modifier.fillMaxWidth(), focusRequester = focusRequester) { focused, hovered, pressed ->
        AcpHistoryHeader(
            "${if (expanded) "▾" else "▸"} $label",
            tuiInteractionTextStyle(selected = focused, hovered = hovered, pressed = pressed), elapsedLabel, color,
        )
    }
    if (expanded) Column(Modifier.fillMaxWidth().padding(left = 2)) { content() }
}

@Composable
private fun AcpHistoryHeader(label: String, style: TextStyle, elapsedLabel: String? = null, color: Color = Color.Unspecified) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(1)) {
        EllipsizedText(label.lineSequence().first(), Modifier.weight(1f), color = color, textStyle = style)
        elapsedLabel?.let { Text(it, color = TuiTheme.colorScheme.onSurfaceVariant, textStyle = TextStyle.Dim) }
    }
}

@Composable
internal fun AcpHistoryMarkerText(text: String, failed: Boolean = false) {
    WrappedHistoryText(text, TextStyle.Dim, color = if (failed) TuiTheme.colorScheme.error else TuiTheme.colorScheme.onSurfaceVariant)
}
