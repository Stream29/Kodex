@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.acp.contract.AcpRunningPhase
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.app.acp.*
import io.github.stream29.kodex.cli.app.ApplicationMenuEntry
import io.github.stream29.kodex.cli.history.HistoryDisclosureState
import io.github.stream29.kodex.cli.history.HistoryTextStyle
import kotlin.time.Duration

@Composable
internal fun AcpHistoryRow(
    item: AcpHistoryItem,
    widget: ComposeAcpSessionState,
    elapsed: Duration? = null,
    suppressAssistantHeading: Boolean = false,
) {
    val history = rememberComposeHistoryContentRenderer(elapsed)
    val colors = MaterialTheme.colorScheme
    when (item) {
        is AcpHistoryItem.User -> Surface(
            Modifier.fillMaxWidth(), shape = RoundedCornerShape(8.dp), color = colors.surfaceContainerLow,
            border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = .65f)),
        ) {
            Column(Modifier.padding(vertical = 6.dp)) {
                history.Heading("User", HistoryTextStyle.Bold)
                if (item.text.isNotBlank()) history.Text(item.text, HistoryTextStyle.Normal)
                if (item.imageCount > 0) {
                    history.RecordedMetadata("${item.imageCount} ${if (item.imageCount == 1) "image" else "images"}", HistoryTextStyle.Dim)
                }
            }
        }
        is AcpHistoryItem.Assistant -> Column {
            AcpAssistantMessage(item.text, elapsed, suppressAssistantHeading, widget.rawAssistantRows[item.commitIndex] == true) {
                if (widget.rawAssistantRows[item.commitIndex] == true) widget.rawAssistantRows.remove(item.commitIndex)
                else widget.rawAssistantRows[item.commitIndex] = true
            }
            item.turnDuration?.let { AcpTurnMarker(listOf("Worked for ${it.formatWebDuration()}")) }
        }
        is AcpHistoryItem.Plan -> Column {
            history.Heading("Plan", HistoryTextStyle.Bold)
            item.entries.forEach { history.Text(it.checklistLabel, HistoryTextStyle.Normal) }
        }
        is AcpHistoryItem.AskUser -> Column(Modifier.fillMaxWidth()) {
            history.Heading("Questionnaire", HistoryTextStyle.Bold)
            Box(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) { AcpAnsweredForm(item.entry) }
        }
        is AcpHistoryItem.Error -> Column {
            Text("Error", Modifier.padding(horizontal = 8.dp), color = colors.error, style = MaterialTheme.typography.titleSmall)
            history.RecordedError(item.message, HistoryTextStyle.Normal)
        }
        is AcpHistoryItem.Stopped -> AcpTurnMarker(listOf("Stopped"))
        is AcpHistoryItem.TurnDivider -> {
            val reason = when (val stop = item.stopReason) {
                "cancelled", "canceled" -> "Cancelled"
                null, "end_turn" -> null
                else -> stop.replace('_', ' ').replaceFirstChar { it.uppercase() }
            }
            val duration = item.turnDuration?.let { "Worked for ${it.formatWebDuration()}" }
            AcpTurnMarker(listOfNotNull(duration, reason).ifEmpty { listOf("Turn ended") })
        }
        is AcpReasoningItem -> {
            if (item.text.isBlank()) history.Heading("Think", HistoryTextStyle.Dim)
            else {
                val expanded by item.expanded.collectAsState()
                Column {
                    ComposeReasoningHeading(expanded, item::toggleExpanded) {
                        history.Heading("Think", HistoryTextStyle.Dim)
                    }
                    if (expanded) Box(Modifier.padding(start = 20.dp)) { history.Text(item.text, HistoryTextStyle.Dim) }
                }
            }
        }
        is AcpToolItem -> AcpToolRow(item.action, elapsed)
        is AcpWorkGroupItem -> {
            val state by item.state.collectAsState()
            val disclosure = when (state) {
                is AcpWorkGroupState.Expanded -> HistoryDisclosureState.Expanded
                is AcpWorkGroupState.Expanding -> HistoryDisclosureState.Loading
                else -> HistoryDisclosureState.Collapsed
            }
            val label = "Take ${item.itemCount} ${if (item.itemCount == 1) "action" else "actions"}"
            Column {
                AcpDisclosure(label, state.elapsed.formatWebElapsedSuffix(), disclosure, item::toggleExpanded)
                when (val current = state) {
                    is AcpWorkGroupState.Expanded -> Column(Modifier.padding(start = 16.dp)) {
                        for (index in current.children.indices.reversed()) {
                            val child = current.children[index]
                            val childElapsed = current.children.getOrNull(index + 1)?.let {
                                (child.createdAt - it.createdAt).coerceAtLeast(Duration.ZERO)
                            }
                            key(child.commitIndex) { AcpHistoryRow(child, widget, childElapsed) }
                        }
                    }
                    is AcpWorkGroupState.Failed -> history.RecordedError(current.message, HistoryTextStyle.Dim)
                    else -> Unit
                }
            }
        }
    }
}

@Composable
private fun AcpTurnMarker(labels: List<String>) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        for (label in labels) {
            Text(label, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}

@Composable
private fun AcpToolRow(action: AcpToolAction, elapsed: Duration?) {
    val colors = MaterialTheme.colorScheme
    val color = when (action.status) {
        "failed" -> colors.error
        "running", "in_progress" -> colors.tertiary
        else -> colors.onSurface
    }
    var expanded by remember(action.seq) { mutableStateOf(false) }
    val history = rememberComposeHistoryContentRenderer()
    Column(Modifier.fillMaxWidth()) {
        AcpDisclosure(
            "${action.statusMark} ${action.displayLabel}", action.elapsedLabel ?: elapsed?.formatWebElapsedSuffix(),
            if (expanded) HistoryDisclosureState.Expanded else HistoryDisclosureState.Collapsed,
            { expanded = !expanded }, action.status, color, tool = true,
        )
        if (expanded) Column(Modifier.padding(start = 20.dp, end = 8.dp)) {
            action.inputSummary?.let { history.Text(it, HistoryTextStyle.Dim) }
            action.detailJson?.let { history.RecordedJson(it, HistoryTextStyle.Normal) }
            if (action.inputSummary == null && action.detailJson == null) history.Text("No details recorded", HistoryTextStyle.Dim)
        }
    }
}

@Composable
private fun AcpDisclosure(
    label: String,
    elapsedLabel: String?,
    disclosure: HistoryDisclosureState,
    onToggle: () -> Unit,
    status: String? = null,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    tool: Boolean = false,
) {
    CompactTextButton(
        onToggle,
        Modifier.fillMaxWidth().semantics {
            stateDescription = if (status == null) disclosure.name else "$status; ${disclosure.name}"
        },
        colors = ButtonDefaults.textButtonColors(contentColor = color),
    ) {
        if (tool) HistoryToolDisclosureMark(disclosure) else HistoryDisclosureIndicator(disclosure)
        Text(label, Modifier.weight(1f).padding(start = 4.dp, end = 8.dp),
            style = if (tool) historyToolTitleStyle() else MaterialTheme.typography.bodyLarge,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (elapsedLabel != null) {
            Text(elapsedLabel, style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, softWrap = false)
        }
    }
}

@Composable
private fun AcpAssistantMessage(
    text: String, elapsed: Duration?, suppressHeading: Boolean, raw: Boolean, onToggleRaw: () -> Unit,
) {
    val history = rememberComposeHistoryContentRenderer(elapsed)
    val renderer = rememberComposeApplicationMenuRenderer()
    val origin = remember { ComposeMenuOrigin() }
    val requester = remember { FocusRequester() }
    var opening by remember { mutableStateOf<ComposeHistoryMenuPlacement?>(null) }
    DisposableEffect(origin) { onDispose { origin.bounds = null } }
    fun close() {
        opening = null
        if (origin.isPlaced) requester.requestFocus()
    }
    Column(
        Modifier.fillMaxWidth().semantics { contentDescription = "ACP assistant message" }
            .onGloballyPositioned { origin.bounds = it.boundsInWindow() }
            .onPointerEvent(PointerEventType.Press, pass = PointerEventPass.Initial) { event ->
                if (event.buttons.isSecondaryPressed) origin.bounds?.let {
                    event.changes.forEach { change -> change.consume() }
                    opening = ComposeHistoryMenuPlacement(origin, it, event.changes.firstOrNull()?.position)
                }
            }
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && (event.key == Key.Menu || event.key == Key.F10 && event.isShiftPressed)) {
                    origin.bounds?.let { opening = ComposeHistoryMenuPlacement(origin, it, null) }
                    true
                } else false
            }
            .focusRequester(requester).focusable(),
    ) {
        if (!suppressHeading) history.Heading("Assistant", HistoryTextStyle.Bold)
        CompositionLocalProvider(LocalAssistantMarkdownRaw provides raw) { history.AssistantText(text) }
    }
    opening?.let { pending ->
        if (renderer.isHistoryPlaced(pending)) {
            renderer.History(
                pending, listOf(ApplicationMenuEntry.Action("markdown", if (raw) "Show rendered" else "Show raw") {
                    if (opening === pending && renderer.isHistoryPlaced(pending)) {
                        onToggleRaw()
                        close()
                    }
                }), ::close,
            )
        } else LaunchedEffect(pending) { if (opening === pending) opening = null }
    }
}

@Composable
internal fun AcpLiveTail(model: AcpHistoryViewModel, running: AcpSessionStateValue.Running, suppressAssistantHeading: Boolean) =
    key(running.turnId) {
        val thought by model.liveThoughtText.collectAsState()
        val message by model.liveMessageText.collectAsState()
        val calls by model.activeToolCalls.collectAsState()
        val history = rememberComposeHistoryContentRenderer()
        val colors = MaterialTheme.colorScheme
        var raw by remember { mutableStateOf(false) }
        Column(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (thought.isNotEmpty()) {
                Column {
                    history.Heading("Think", HistoryTextStyle.Dim)
                    history.Text(thought, HistoryTextStyle.Dim)
                }
            }
            calls.forEach { call ->
                key(call.toolCallId) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            CompositionLocalProvider(LocalContentColor provides colors.tertiary) { RunningSpinner() }
                            Text("→ ${call.title}", style = historyToolTitleStyle(), color = colors.tertiary)
                        }
                        call.inputSummary?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.tertiary) }
                    }
                }
            }
            if (message.isNotEmpty()) {
                AcpAssistantMessage(message, null, suppressAssistantHeading && thought.isEmpty() && calls.isEmpty(), raw) { raw = !raw }
            }
            Row(Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                CompositionLocalProvider(LocalContentColor provides colors.tertiary) { RunningSpinner() }
                Text(if (running.phase == AcpRunningPhase.Cancelling) "Cancelling…" else "Running…",
                    style = MaterialTheme.typography.labelMedium, color = colors.tertiary)
            }
        }
    }
