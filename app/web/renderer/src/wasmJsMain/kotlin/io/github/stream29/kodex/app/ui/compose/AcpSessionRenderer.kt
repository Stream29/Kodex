package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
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
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.UiTextInput
import io.github.stream29.kodex.app.ui.UiTextRole
import io.github.stream29.kodex.app.ui.browser.browserMonospaceFontFamily
import io.github.stream29.kodex.cli.history.HistoryDisclosureState
import io.github.stream29.kodex.cli.history.HistoryTextStyle
import io.github.stream29.kodex.cli.runtimeconfiguration.RuntimeMenuEntry
import io.github.stream29.kodex.cli.settings.NewLineKey

@Composable
internal fun ComposeAcpSession(
    viewModel: AcpSessionTabViewModel,
    scroll: LazyListState,
    newLineKey: NewLineKey,
    onOpenSettings: () -> Unit,
) {
    AcpSessionContent(viewModel) { state, model, submit ->
        val session = state.session
        val question = session?.state as? AcpSessionStateValue.AwaitingAnswer
        val running = session?.state as? AcpSessionStateValue.Running
        val canSend = session?.online == true && !state.submitting
        val messages = state.timeline
        val latestWorkGroupSeq = messages.lastOrNull { it is AcpTimelineItem.ToolGroup }?.seq
        // Keep the last visible entry anchored unless the reader is already following the tail.
        val tail = messages.lastOrNull()
        val hasLiveTail = running != null
        val following = remember(scroll, tail, hasLiveTail) { !scroll.canScrollBackward }
        LaunchedEffect(scroll, tail, hasLiveTail) {
            if (following && (tail != null || hasLiveTail)) scroll.requestScrollToItem(0)
        }
        BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            val questionHeight = minOf(420.dp, maxHeight * 0.55f)
            val editorLines = if (maxHeight < 300.dp) 2 else 6
            Column(
                Modifier.widthIn(max = 1040.dp).fillMaxSize().padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                LazyColumn(
                    Modifier.fillMaxWidth().weight(1f).semantics { contentDescription = "ACP session history" },
                    state = scroll, reverseLayout = true, verticalArrangement = Arrangement.Top,
                ) {
                    if (running != null) {
                        item(key = "acp-live-running") { AcpLiveTail(state, running) }
                    }
                    items(messages.asReversed(), key = { it.seq }) {
                        Box(Modifier.padding(bottom = 8.dp)) {
                            AcpTimelineRow(it, expandWorkGroup = it is AcpTimelineItem.ToolGroup && it.seq == latestWorkGroupSeq)
                        }
                    }
                }
                val notice = state.actionError ?: state.streamError ?: when {
                    session == null -> "Loading session…"
                    !session.online -> "Environment offline · read only"
                    session.pendingInputCount > 0 -> "Queued (${session.pendingInputCount})"
                    else -> null
                }
                notice?.let {
                    UiText(it, if (state.actionError != null) UiTextRole.Error else UiTextRole.Supporting, maximumLines = 2)
                }
                if (question != null) {
                    key(question) {
                        AcpQuestionBar(question, canSend, Modifier.heightIn(max = questionHeight)) { answer ->
                            model.answerOption(question, answer)
                        }
                    }
                }
                ComposeComposerCard(
                    variant = ComposerCardVariant.Docked,
                    editor = {
                        val draft = state.draft
                        var cursor by remember { mutableIntStateOf(draft.text.length) }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Bottom) {
                            Box(Modifier.weight(1f).semantics { contentDescription = if (question != null) "ACP answer" else "ACP message" }) {
                                UiEditor(
                                    text = draft.text, cursorOffset = cursor.coerceIn(0, draft.text.length), revision = draft.revision,
                                    readOnly = !canSend, maximumLines = editorLines, submitKey = newLineKey.submitKey,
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
                            if (question != null) {
                                CompactSubmitAction("Answer", canSend && draft.text.isNotBlank(), onClick = submit)
                            }
                        }
                    },
                )
                // Keep the same narrow, horizontally scrolling control row at every viewport size.
                AcpStatusBar(state, model, onOpenSettings)
            }
        }
    }
}

internal fun AcpSessionTabViewModel.answerOption(question: AcpSessionStateValue.AwaitingAnswer, answer: String) {
    val before = state.value
    val session = before.session ?: return
    if (answer.isBlank() || before.submitting || !session.online || session.state != question) return
    setDraftText(answer)
    setDraftImages(emptyList())
    submitPrompt(state.value.draft.revision, question)
    // submitPrompt captures the exact revision synchronously. Preserve any unsent prompt.
    if (before.draft.text.isNotBlank() && before.draft.text != answer) setDraftText(before.draft.text)
    if (before.draft.images.isNotEmpty()) setDraftImages(before.draft.images)
}

@Composable
private fun AcpQuestionBar(
    question: AcpSessionStateValue.AwaitingAnswer, enabled: Boolean, modifier: Modifier, onAnswer: (String) -> Unit,
) {
    val selectedOptions = remember(question) { mutableStateMapOf<Int, Set<String>>() }
    val otherSelected = remember(question) { mutableStateMapOf<Int, Boolean>() }
    val otherTexts = remember(question) { mutableStateMapOf<Int, String>() }

    fun answerFor(index: Int): String {
        val entry = question.questions[index]
        val parts = mutableListOf<String>()
        val picked = selectedOptions[index].orEmpty()
        for (opt in entry.options) {
            if (opt in picked) parts += opt
        }
        if (otherSelected[index] == true) {
            otherTexts[index]?.trim()?.takeIf { it.isNotEmpty() }?.let { parts += it }
        }
        return parts.joinToString("; ")
    }

    val allAnswered = question.questions.indices.all { answerFor(it).isNotBlank() }

    Surface(
        modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)),
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            question.questions.forEachIndexed { index, entry ->
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val prefix = if (question.questions.size > 1) "${index + 1}. " else ""
                    val suffix = if (entry.isMultiSelect) " (multi-select)" else ""
                    UiText("$prefix${entry.question}$suffix", UiTextRole.Title)
                    val picked = selectedOptions[index].orEmpty()
                    val isOther = otherSelected[index] == true
                    entry.options.distinct().forEach { option ->
                        val isSelected = option in picked
                        UserInputChoiceRow(
                            label = option,
                            description = "",
                            selected = isSelected,
                            enabled = enabled,
                            onClick = {
                                if (entry.isMultiSelect) {
                                    selectedOptions[index] = if (isSelected) picked - option else picked + option
                                } else {
                                    selectedOptions[index] = setOf(option)
                                    otherSelected[index] = false
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    UserInputChoiceRow(
                        label = "Other",
                        description = "",
                        selected = isOther,
                        enabled = enabled,
                        onClick = {
                            if (entry.isMultiSelect) {
                                otherSelected[index] = !isOther
                            } else {
                                selectedOptions[index] = emptySet()
                                otherSelected[index] = true
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (isOther) {
                        UiTextInput(
                            text = otherTexts[index].orEmpty(),
                            onChange = { otherTexts[index] = it },
                            label = "Custom answer",
                            enabled = enabled,
                        )
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                CompactSubmitAction(
                    label = if (question.questions.size > 1) "Submit answers" else "Submit answer",
                    enabled = enabled && allAnswered,
                    onClick = {
                        val formatted = if (question.questions.size == 1) {
                            answerFor(0)
                        } else {
                            question.questions.mapIndexed { idx, entry ->
                                "${idx + 1}. ${entry.question}\nAnswer: ${answerFor(idx)}"
                            }.joinToString("\n\n")
                        }
                        if (formatted.isNotBlank()) onAnswer(formatted)
                    },
                )
            }
        }
    }
}

@Composable
private fun AcpStatusBar(state: AcpSessionTabState, model: AcpSessionTabViewModel, onOpenSettings: () -> Unit) {
    val status = rememberComposeAgentStatusRenderer()
    val session = state.session
    val running = session?.state as? AcpSessionStateValue.Running
    val canConfigure = session?.online == true && session.state != AcpSessionStateValue.Attaching && !state.configuring
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            status.Text(session?.usage?.let { "${it.used}/${it.size} tokens" } ?: "— tokens")
            if (running != null) {
                status.Action("Stop", !state.stopping && running.phase != AcpRunningPhase.Cancelling, model::stopSession)
            }
            CompositionLocalProvider(LocalFlatStatusControls provides true) {
                for (option in session?.configOptions.orEmpty()) {
                    key(option.id) {
                        val label = option.options.firstOrNull { it.value == option.currentValue }?.name
                            ?: option.currentValue.ifBlank { option.name }
                        RuntimeMenuButton(
                            option.name, label,
                            option.options.map { choice ->
                                RuntimeMenuEntry.Command(choice.value, choice.name, choice.value == option.currentValue) {
                                    model.setSessionConfig(option.id, choice.value)
                                }
                            },
                            canConfigure, Modifier.widthIn(max = 180.dp),
                        )
                    }
                }
            }
            if (session != null) {
                ToolWindowTooltip("Working directory: ${session.cwd}") {
                    Text(
                        session.cwd, Modifier.widthIn(max = 220.dp).semantics { contentDescription = "Working directory: ${session.cwd}" },
                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        status.Settings(onOpenSettings)
    }
}

@Composable
private fun AcpLiveTail(state: AcpSessionTabState, running: AcpSessionStateValue.Running) {
    val history = rememberComposeHistoryContentRenderer()
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (state.liveThoughtText.isNotEmpty()) {
            Column {
                AcpHistoryHeader("• Think", null, color = colors.onSurfaceVariant)
                history.Text(state.liveThoughtText, HistoryTextStyle.Dim)
            }
        }
        running.activeToolCalls.forEach { call ->
            key(call.toolCallId) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        CompositionLocalProvider(LocalContentColor provides colors.tertiary) { RunningSpinner() }
                        Text("→ ${call.title}", style = historyToolTitleStyle(), color = colors.tertiary)
                    }
                    call.inputSummary?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = colors.tertiary)
                    }
                }
            }
        }
        if (state.liveMessageText.isNotEmpty()) {
            Column {
                AcpHistoryHeader("Assistant", null)
                history.AssistantText(state.liveMessageText)
            }
        }
        Row(
            Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CompositionLocalProvider(LocalContentColor provides colors.tertiary) { RunningSpinner() }
            Text(
                if (running.phase == AcpRunningPhase.Cancelling) "Cancelling…" else "Running…",
                style = MaterialTheme.typography.labelMedium,
                color = colors.tertiary,
            )
        }
    }
}

@Composable
internal fun AcpTimelineRow(item: AcpTimelineItem, expandWorkGroup: Boolean = false) {
    val history = rememberComposeHistoryContentRenderer()
    val colors = MaterialTheme.colorScheme
    when (item) {
        is AcpTimelineItem.User -> Surface(
            Modifier.fillMaxWidth(), shape = RoundedCornerShape(8.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)),
        ) {
            Column(Modifier.padding(vertical = 6.dp)) {
                AcpHistoryHeader("User", item.elapsedLabel, color = colors.primary)
                if (item.text.isNotBlank()) history.Text(item.text, HistoryTextStyle.Normal)
                if (item.imageCount > 0) history.RecordedMetadata(
                    if (item.imageCount == 1) "1 image" else "${item.imageCount} images", HistoryTextStyle.Dim,
                )
            }
        }
        is AcpTimelineItem.Assistant -> Column {
            AcpHistoryHeader("Assistant", item.elapsedLabel)
            history.AssistantText(item.text)
        }
        is AcpTimelineItem.Thought -> AcpDisclosure("• Think", item.elapsedLabel) {
            history.Text(item.text, HistoryTextStyle.Dim)
        }
        is AcpTimelineItem.ToolGroup -> AcpDisclosure(
            acpToolGroupLabel(item), item.elapsedLabel, defaultExpanded = expandWorkGroup,
        ) {
            for (action in item.actions) {
                key(action.seq) { AcpToolRow(action) }
            }
        }
        is AcpTimelineItem.Plan -> Column {
            AcpHistoryHeader("Plan", item.elapsedLabel)
            for (entry in item.entries) {
                history.Text(entry.checklistLabel, HistoryTextStyle.Normal)
            }
        }
        is AcpTimelineItem.Error -> Column {
            AcpHistoryHeader("Error", item.elapsedLabel, color = colors.error)
            history.RecordedError(item.message, HistoryTextStyle.Normal)
        }
        is AcpTimelineItem.TurnDivider -> Column(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(item.durationLabel, style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant)
            HorizontalDivider(color = colors.outlineVariant)
        }
    }
}

@Composable
private fun AcpHistoryHeader(
    label: String,
    elapsedLabel: String?,
    color: Color = MaterialTheme.colorScheme.onSurface,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Bold, color = color)
        AcpElapsedLabel(elapsedLabel)
    }
}

@Composable
private fun AcpElapsedLabel(label: String?) {
    if (label == null) return
    Text(
        label, style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, softWrap = false,
    )
}

@Composable
private fun AcpToolRow(action: AcpToolAction) {
    val colors = MaterialTheme.colorScheme
    val color = when (action.status) {
        "failed" -> colors.error
        "running", "in_progress" -> colors.tertiary
        else -> colors.onSurface
    }
    AcpDisclosure(
        "${action.statusMark} ${action.displayLabel}", action.elapsedLabel, status = action.status,
        color = color, tool = true,
    ) {
        val details = listOfNotNull(action.inputSummary, action.detailJson).ifEmpty { listOf("No details recorded") }
        val style = MaterialTheme.typography.bodySmall.copy(fontFamily = browserMonospaceFontFamily())
        for (detail in details) {
            Text(detail, Modifier.fillMaxWidth().padding(end = 8.dp, top = 2.dp, bottom = 2.dp), style = style)
        }
    }
}

@Composable
private fun AcpDisclosure(
    label: String,
    elapsedLabel: String?,
    defaultExpanded: Boolean = false,
    status: String? = null,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    tool: Boolean = false,
    content: @Composable () -> Unit,
) {
    var userExpanded by remember { mutableStateOf<Boolean?>(null) }
    val expanded = userExpanded ?: defaultExpanded
    val disclosure = if (expanded) HistoryDisclosureState.Expanded else HistoryDisclosureState.Collapsed
    Column(Modifier.fillMaxWidth()) {
        CompactTextButton(
            { userExpanded = !expanded }, Modifier.fillMaxWidth().semantics {
                stateDescription = if (status == null) disclosure.name else "$status; ${disclosure.name}"
            },
            colors = ButtonDefaults.textButtonColors(contentColor = color),
        ) {
            if (tool) HistoryToolDisclosureMark(disclosure) else HistoryDisclosureIndicator(disclosure)
            Text(
                label, Modifier.weight(1f).padding(start = 4.dp, end = 8.dp),
                style = if (tool) historyToolTitleStyle() else MaterialTheme.typography.bodyLarge,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            AcpElapsedLabel(elapsedLabel)
        }
        if (expanded) Column(Modifier.padding(start = 20.dp)) { content() }
    }
}
