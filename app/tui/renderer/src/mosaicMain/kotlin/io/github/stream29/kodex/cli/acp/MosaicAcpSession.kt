package io.github.stream29.kodex.cli.acp

import androidx.compose.runtime.*
import com.jakewharton.mosaic.layout.*
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.Arrangement
import com.jakewharton.mosaic.ui.Box
import com.jakewharton.mosaic.ui.Color
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Row
import com.jakewharton.mosaic.ui.Text
import com.jakewharton.mosaic.ui.TextStyle
import io.github.stream29.kodex.acp.contract.AcpRunningPhase
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.app.acp.AcpSessionTabState
import io.github.stream29.kodex.app.acp.AcpSessionTabViewModel
import io.github.stream29.kodex.app.acp.AcpTimelineItem
import io.github.stream29.kodex.app.acp.AcpToolAction
import io.github.stream29.kodex.app.acp.checklistLabel
import io.github.stream29.kodex.app.acp.displayLabel
import io.github.stream29.kodex.app.acp.statusMark
import io.github.stream29.kodex.app.acp.view.AcpSessionContent
import io.github.stream29.kodex.app.acp.view.acpToolGroupLabel
import io.github.stream29.kodex.app.ui.UiEditor
import io.github.stream29.kodex.cli.components.*
import io.github.stream29.kodex.cli.history.HistoryTextStyle
import io.github.stream29.kodex.cli.history.MosaicHistoryContentRenderer
import io.github.stream29.kodex.cli.history.WrappedHistoryText
import io.github.stream29.kodex.cli.settings.NewLineKey

@Composable
public actual fun MosaicAcpSession(
    viewModel: AcpSessionTabViewModel,
    history: LazyListState,
    columns: Int,
    rows: Int,
    newLineKey: NewLineKey,
    onOpenSettings: () -> Unit,
) {
    if (columns <= 0 || rows <= 0) return
    AcpSessionContent(viewModel) { state, model, submit ->
        val session = state.session
        val question = session?.state as? AcpSessionStateValue.AwaitingAnswer
        val running = session?.state as? AcpSessionStateValue.Running
        val canSend = session?.online == true && !state.submitting
        val hasDraft = state.draft.text.isNotBlank() || state.draft.images.isNotEmpty()
        val canConfigure = session?.online == true && session.state != AcpSessionStateValue.Attaching && !state.configuring
        val choices = session?.configOptions.orEmpty().filter { it.type == "select" && it.options.isNotEmpty() }.map { option ->
            key(option.id) { option to rememberTuiDropdownState() }
        }
        val tail = state.timeline.lastOrNull()
        val latestWorkGroupSeq = state.timeline.lastOrNull { it is AcpTimelineItem.ToolGroup }?.seq
        val hasLiveTail = running != null
        // Capture the old viewport before a new keyed row moves its anchor away from the tail.
        val following = remember(history, tail, hasLiveTail) {
            history.firstVisibleItemIndex == 0 && history.firstVisibleItemScrollOffset == 0
        }
        LaunchedEffect(history, tail, hasLiveTail) {
            if (following && (tail != null || hasLiveTail)) history.requestScrollToStart()
        }
        TuiPopupHost(Modifier.width(columns).height(rows)) {
            Column(Modifier.fillMaxSize()) {
                if (rows >= 3) {
                    LazyColumn(Modifier.fillMaxWidth().weight(1f), state = history, reverseLayout = true) {
                        if (running != null) {
                            item(key = "acp-live-running") { MosaicAcpLiveTail(state, running) }
                        }
                        items(state.timeline.asReversed(), key = { it.seq }) {
                            MosaicAcpTimelineRow(it, expandWorkGroup = it is AcpTimelineItem.ToolGroup && it.seq == latestWorkGroupSeq)
                        }
                    }
                }
                val error = state.actionError ?: state.streamError
                val notice = error ?: when {
                    session == null -> "Loading session…"
                    !session.online -> "Environment offline · read only"
                    session.pendingInputCount > 0 -> "Queued (${session.pendingInputCount})"
                    else -> null
                }
                if (rows >= 4 && notice != null) {
                    Text(notice.ellipsizeToTerminalWidth(columns), color = if (error != null) TuiTheme.colorScheme.error else TuiTheme.colorScheme.onSurfaceVariant)
                }
                if (rows >= 4 && question != null) {
                    key(question) {
                        AcpQuestionPanel(question, canSend, (rows / 4).coerceAtLeast(1)) { answer ->
                            // A stale option must not overwrite a draft after the question changed.
                            if (model.state.value.session?.state == question && !model.state.value.submitting) {
                                model.setDraftText(answer)
                            }
                        }
                    }
                }
                if (rows >= 2) {
                    var cursor by remember { mutableIntStateOf(state.draft.text.length) }
                    UiEditor(
                        text = state.draft.text,
                        cursorOffset = cursor.coerceIn(0, state.draft.text.length),
                        revision = state.draft.revision,
                        readOnly = !canSend,
                        autoFocus = true,
                        maximumLines = (rows / 4).coerceIn(1, 6),
                        submitKey = newLineKey.submitKey,
                        onChange = { text, offset ->
                            cursor = offset
                            model.setDraftText(text)
                            model.state.value.draft.revision
                        },
                        onSubmit = { text, _ ->
                            val current = model.state.value
                            if (canSend && current.draft.text == text) model.submitPrompt(current.draft.revision, question)
                        },
                    )
                }
                Row(
                    Modifier.fillMaxWidth().height(1).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(1),
                ) {
                    TuiButton(if (question != null) "Answer" else "Submit", enabled = canSend && hasDraft, onClick = submit)
                    Text(session?.usage?.let { "${it.used}/${it.size} tokens" } ?: "— tokens")
                    if (running != null || (session?.pendingInputCount ?: 0) > 0) {
                        TuiButton(
                            "Stop", enabled = session?.online == true && !state.stopping &&
                                (running?.phase != AcpRunningPhase.Cancelling || session.pendingInputCount > 0),
                            onClick = model::stopSession,
                        )
                    }
                    for ((option, dropdown) in choices) {
                        key(option.id) {
                            val value = option.options.firstOrNull { it.value == option.currentValue }?.name ?: option.currentValue
                            TuiDropdownTrigger(dropdown, "${option.name}: $value".ellipsizeToTerminalWidth(24), enabled = canConfigure)
                        }
                    }
                    if (session != null) Text(session.cwd.ellipsizeToTerminalWidth(24), textStyle = TuiTheme.typography.supporting)
                    TuiButton("Settings", onClick = onOpenSettings)
                }
            }
            for ((option, dropdown) in choices) {
                key(option.id) {
                    TuiDropdownMenu(dropdown, backgroundColor = TuiTheme.colorScheme.surfaceContainer) {
                        option.options.forEach { choice ->
                            TuiPopupMenuItem(
                                choice.value, { model.setSessionConfig(option.id, choice.value) },
                                enabled = canConfigure, selected = choice.value == option.currentValue,
                            ) { Text(choice.name) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AcpQuestionPanel(
    state: AcpSessionStateValue.AwaitingAnswer,
    enabled: Boolean,
    rows: Int,
    useAnswer: (String) -> Unit,
) {
    val multiple = state.questions.size > 1 || state.questions.any { it.isMultiSelect }
    val selected = remember { mutableStateMapOf<Int, Set<String>>() }
    Column(Modifier.fillMaxWidth().heightIn(max = rows).verticalScroll(rememberScrollState())) {
        state.questions.forEachIndexed { index, question ->
            WrappedHistoryText(question.question, textStyle = TuiTheme.typography.title)
            question.options.distinct().forEach { option ->
                val picked = selected[index].orEmpty()
                TuiButton(option, enabled = enabled, selected = option in picked) {
                    when {
                        !multiple -> useAnswer(option)
                        option in picked -> selected[index] = picked - option
                        question.isMultiSelect -> selected[index] = picked + option
                        else -> selected[index] = setOf(option)
                    }
                }
            }
        }
        if (multiple && state.questions.any { it.options.isNotEmpty() }) {
            TuiButton("Use choices", enabled = enabled && selected.values.any { it.isNotEmpty() }) {
                useAnswer(state.questions.mapIndexedNotNull { index, question ->
                    val options = question.options.distinct().filter { it in selected[index].orEmpty() }
                    options.takeIf { it.isNotEmpty() }?.joinToString(", ")?.let { "${question.question}: $it" }
                }.joinToString("\n"))
            }
        }
    }
}

@Composable
private fun MosaicAcpLiveTail(state: AcpSessionTabState, running: AcpSessionStateValue.Running) {
    val history = remember { MosaicHistoryContentRenderer() }
    val colors = TuiTheme.colorScheme
    Column(Modifier.fillMaxWidth()) {
        if (state.liveThoughtText.isNotEmpty()) {
            AcpHistoryHeader("• Think", null, TextStyle.Dim, colors.onSurfaceVariant)
            history.Text(state.liveThoughtText, HistoryTextStyle.Dim)
        }
        running.activeToolCalls.forEach { call ->
            key(call.toolCallId) {
                AcpHistoryHeader("→ ${call.title}", null, TextStyle.Bold, colors.success)
                call.inputSummary?.let { WrappedHistoryText(it, textStyle = TextStyle.Dim, color = colors.success) }
            }
        }
        if (state.liveMessageText.isNotEmpty()) {
            AcpHistoryHeader("Assistant", null, TextStyle.Bold)
            history.AssistantText(state.liveMessageText)
        }
        AcpHistoryHeader(
            if (running.phase == AcpRunningPhase.Cancelling) "Cancelling…" else "Running…",
            null, TextStyle.Dim, colors.success,
        )
    }
}

@Composable
internal fun MosaicAcpTimelineRow(item: AcpTimelineItem, expandWorkGroup: Boolean = false) {
    val history = remember { MosaicHistoryContentRenderer() }
    Column(Modifier.fillMaxWidth()) {
        when (item) {
            is AcpTimelineItem.User -> {
                AcpHistoryHeader("User", item.elapsedLabel, TextStyle.Bold)
                if (item.text.isNotEmpty()) history.Text(item.text, HistoryTextStyle.Normal)
                if (item.imageCount > 0) history.Text(
                    if (item.imageCount == 1) "1 image" else "${item.imageCount} images", HistoryTextStyle.Dim,
                )
            }
            is AcpTimelineItem.Assistant -> {
                AcpHistoryHeader("Assistant", item.elapsedLabel, TextStyle.Bold)
                history.Text(item.text, HistoryTextStyle.Normal)
            }
            is AcpTimelineItem.Thought -> AcpDisclosure("• Think", item.elapsedLabel) {
                history.Text(item.text, HistoryTextStyle.Dim)
            }
            is AcpTimelineItem.ToolGroup -> AcpDisclosure(
                acpToolGroupLabel(item), item.elapsedLabel, defaultExpanded = expandWorkGroup,
            ) {
                item.actions.forEach { action -> key(action.seq) { AcpToolRow(action) } }
            }
            is AcpTimelineItem.Plan -> {
                AcpHistoryHeader("Plan", item.elapsedLabel, TextStyle.Bold)
                item.entries.forEach { history.Text(it.checklistLabel, HistoryTextStyle.Normal) }
            }
            is AcpTimelineItem.Error -> {
                val color = TuiTheme.colorScheme.error
                AcpHistoryHeader("Error", item.elapsedLabel, TextStyle.Bold, color)
                WrappedHistoryText(item.message, color = color)
            }
            is AcpTimelineItem.TurnDivider -> {
                val color = TuiTheme.colorScheme.onSurfaceVariant
                AcpHistoryHeader(item.durationLabel, null, TextStyle.Dim, color)
                Box(Modifier.fillMaxWidth().height(1).drawBehind {
                    drawText(0, 0, "─".repeat(width), foreground = color, textStyle = TextStyle.Dim)
                })
            }
        }
    }
}

@Composable
private fun AcpHistoryHeader(
    label: String,
    elapsedLabel: String?,
    style: TextStyle,
    color: Color = Color.Unspecified,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(1)) {
        EllipsizedText(label, Modifier.weight(1f), color = color, textStyle = style)
        elapsedLabel?.let {
            Text(it, color = TuiTheme.colorScheme.onSurfaceVariant, textStyle = TextStyle.Dim)
        }
    }
}

@Composable
private fun AcpToolRow(action: AcpToolAction) {
    val color = when (action.status) {
        "failed" -> TuiTheme.colorScheme.error
        "running", "in_progress" -> TuiTheme.colorScheme.success
        else -> TuiTheme.colorScheme.onSurface
    }
    AcpDisclosure("${action.statusMark} ${action.displayLabel}", action.elapsedLabel, color = color) {
        val details = listOfNotNull(action.inputSummary, action.detailJson).ifEmpty { listOf("No details recorded") }
        details.forEach { WrappedHistoryText(it) }
    }
}

@Composable
private fun AcpDisclosure(
    label: String,
    elapsedLabel: String?,
    defaultExpanded: Boolean = false,
    color: Color = TuiTheme.colorScheme.onSurfaceVariant,
    content: @Composable () -> Unit,
) {
    var userExpanded by remember { mutableStateOf<Boolean?>(null) }
    val expanded = userExpanded ?: defaultExpanded
    TuiPressable({ userExpanded = !expanded }, Modifier.fillMaxWidth()) { _, hovered, pressed ->
        AcpHistoryHeader(
            "${if (expanded) "▾" else "▸"} $label", elapsedLabel,
            tuiInteractionTextStyle(hovered = hovered, pressed = pressed), color,
        )
    }
    if (expanded) Column(Modifier.fillMaxWidth().padding(left = 2)) { content() }
}
