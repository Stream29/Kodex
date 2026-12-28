package io.github.stream29.kodex.app.tui.renderer.pathpicker

import io.github.stream29.kodex.frontend.component.pathpicker.view.pathpicker.DirectoryPickerEnvironmentOption
import io.github.stream29.kodex.frontend.component.pathpicker.view.pathpicker.DirectoryPickerPresentation
import io.github.stream29.kodex.frontend.component.pathpicker.view.pathpicker.DirectoryPickerRenderer
import io.github.stream29.kodex.frontend.component.pathpicker.view.pathpicker.DirectoryPickerRow
import io.github.stream29.kodex.frontend.component.pathpicker.view.pathpicker.DirectoryPickerRowRole
import io.github.stream29.kodex.frontend.component.pathpicker.view.pathpicker.detailLabel
import io.github.stream29.kodex.frontend.component.pathpicker.view.pathpicker.onlineEnvironmentChoices

import androidx.compose.runtime.*
import com.jakewharton.mosaic.LocalTerminalState
import com.jakewharton.mosaic.focus.*
import com.jakewharton.mosaic.layout.*
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.ui.*
import io.github.stream29.kodex.app.tui.components.*
import io.github.stream29.kodex.app.tui.renderer.components.*
import io.github.stream29.kodex.frontend.component.widgets.components.*
import io.github.stream29.kodex.app.tui.renderer.sessioncatalog.visiblePathText
import io.github.stream29.kodex.env.protocol.UnknownEnvironmentLabel

internal class MosaicDirectoryPickerRenderer(
    private val box: BoxScope,
    private val baseOverlayCount: Int = 0,
) : DirectoryPickerRenderer {
    @Composable
    override fun Dialog(
        presentation: DirectoryPickerPresentation, onDismiss: () -> Unit, onEscape: () -> Unit, onConfirm: () -> Unit,
        onNavigateUp: () -> Unit, onFilter: (String) -> Unit, onFilterLetter: (String) -> Unit, onBackspace: () -> Boolean,
    ) {
        with(box) {
            DirectoryDialog(
                presentation, onDismiss, onEscape, onConfirm, onFilterLetter, onBackspace, baseOverlayCount,
            )
        }
    }
}

@Composable
private fun BoxScope.DirectoryDialog(
    presentation: DirectoryPickerPresentation, onDismiss: () -> Unit, onEscape: () -> Unit, onConfirm: () -> Unit,
    onFilterLetter: (String) -> Unit, onBackspace: () -> Boolean, baseOverlayCount: Int,
) {
    val terminal = LocalTerminalState.current
    val list = rememberLazyListState()
    val unavailable = presentation.currentEnvironmentUnavailable
    val choices = presentation.environmentChoices
    val chooseEnvironment = presentation.onChooseEnvironment?.takeIf { choices.isNotEmpty() }
    val showEnvironment = choices.isNotEmpty() || unavailable
    val onlineChoices = if (unavailable) presentation.onlineEnvironmentChoices else emptyList()
    val width = (terminal.size.columns - 4).coerceIn(1, 84)
    val listRows = (terminal.size.rows - if (showEnvironment) 10 else 9).coerceIn(1, 16)
    val environmentDropdown = if (chooseEnvironment != null) rememberTuiDropdownState() else null
    val host = currentTuiPopupHostInteractionState()
    val enabled = presentation.selectionEnabled && !unavailable
    val query = presentation.filter
    val parent = presentation.rows.firstOrNull { it.role == DirectoryPickerRowRole.Parent }?.onActivate
    val rows = remember(presentation.rows, width) {
        buildList<DirectoryPickerRow> {
            for (row in presentation.rows) {
                if (row.role != DirectoryPickerRowRole.Error) add(row)
                else row.label.terminalDiagnosticText().wrapToTerminalWidth(width).forEachIndexed { i, line ->
                    add(row.copy(key = "${row.key}:$i", label = line.ifEmpty { " " }))
                }
            }
        }
    }
    val rowIndex = rows.indexOfFirst { it.focusForFilter }
    val target = rows.getOrNull(rowIndex)
    val index = onlineChoices.size + rowIndex
    val matches = if (query.isNotEmpty() && target != null) rows.count { it.role == DirectoryPickerRowRole.Directory } else null
    val placement = remember(presentation.requestKey, enabled) { PickerPlacement(query, enabled) }
    val selectFocus = remember(placement, query) { FocusRequester() }
    val headingFocus = remember { FocusRequester() }
    val firstFocus = remember(placement, query, target?.key, index) { FocusRequester() }
    var mounted by remember(firstFocus) { mutableStateOf(false) }
    val menuOpen = environmentDropdown?.expanded == true
    val expectedOverlays = baseOverlayCount + 1
    fun covered() = environmentDropdown?.expanded == true || (host?.activeInteractiveOverlays ?: expectedOverlays) > expectedOverlays
    val edit = placement.edit
    LaunchedEffect(placement, edit, query, index, firstFocus, width, listRows, menuOpen) {
        if (menuOpen) placement.cancel()
        // Input is drained before layout. Never use an old projection to finish a newer edit.
        while (placement.pending && placement.edit == edit && placement.expected == query) {
            if (covered()) {
                placement.cancel()
                break
            }
            val layout = list.layoutInfo
            if (target == null) {
                if (list.firstVisibleItemIndex != 0 || list.firstVisibleItemScrollOffset != 0) {
                    list.scrollToItem(0)
                } else if (query.isEmpty()) {
                    if (selectFocus.requestFocus()) placement.cancel()
                } else if (headingFocus.requestFocus()) {
                    // Loading may still produce a target. A user move cancels that transfer.
                    break
                }
            } else if (layout.visibleItemsInfo.any {
                    it.index == index && it.key == target.key && it.size > 0 &&
                        it.offset < layout.viewportEndOffset && it.offset + it.size > layout.viewportStartOffset
                }) {
                if (mounted && firstFocus.requestFocus()) placement.cancel()
            } else {
                list.scrollToItem(index)
            }
            if (placement.pending) withFrameNanos { }
        }
    }
    val dismiss = { placement.cancel(); onDismiss() }

    TuiDialog(
        onDismissRequest = dismiss, onEscapeRequest = {
            if (enabled && placement.expected.isNotEmpty()) placement.expect("") else placement.cancel()
            onEscape()
        },
        modifier = Modifier.width(width).background(DirectoryBackground)
            .onPreviewKeyEvent { event ->
                when {
                    covered() -> true
                    event.isActivation() -> placement.pending || placement.expected != query
                    event.isTraversalOrPage() -> { placement.cancel(); false }
                    event.key == "Backspace" && !event.ctrl && !event.alt -> onBackspace().also {
                        if (it) placement.expect(placement.expected.dropLast(1))
                    }
                    enabled && !event.ctrl && !event.alt &&
                        event.key.singleOrNull()?.let { it.isLetterOrDigit() || it == '.' || it == '-' } == true -> {
                        placement.expect(placement.expected + event.key)
                        onFilterLetter(event.key); true
                    }
                    else -> false
                }
            }
            .scrollablePaging(list, viewportSize = { list.layoutInfo.viewportSize })
            .onPreviewPointerEvent { event ->
                if (covered()) return@onPreviewPointerEvent true
                if (event.type != MouseEvent.Type.Press) return@onPreviewPointerEvent false
                when (event.button) {
                    MouseEvent.Button.Left, MouseEvent.Button.WheelUp, MouseEvent.Button.WheelDown -> {
                        placement.cancel()
                        false
                    }
                    MouseEvent.Button.Button8 -> if (enabled && parent != null) {
                        placement.cancel()
                        parent()
                        true
                    } else false
                    else -> false
                }
            },
    ) {
        Column(Modifier.fillMaxWidth().background(DirectoryBackground)) {
            val headerBackground = TuiTheme.colorScheme.primary
            val headerForeground = TuiTheme.colorScheme.onPrimary
            Text(
                presentation.title.ellipsizeToTerminalWidth(width),
                Modifier.fillMaxWidth().background(headerBackground),
                color = headerForeground, textStyle = TuiTheme.typography.headline,
            )
            if (showEnvironment) {
                val selected = choices.firstOrNull { it.selected }
                val name = presentation.environmentLabel ?: selected?.label ?: UnknownEnvironmentLabel
                val detail = presentation.currentEnvironmentStatusLabel ?: selected?.detailLabel
                val color = if (unavailable) TuiTheme.colorScheme.error else DirectoryForeground
                val fieldLabel = "Environment"
                val labelWidth = (width - 5).coerceIn(1, fieldLabel.length)
                Row(Modifier.fillMaxWidth().background(DirectoryBackground)) {
                    Text(fieldLabel.ellipsizeToTerminalWidth(labelWidth), color = DirectoryForeground)
                    Spacer(Modifier.width(1))
                    val budget = (width - labelWidth - 1).coerceAtLeast(1)
                    val label = detail?.let { "$name ($it)" } ?: name
                    if (environmentDropdown != null) {
                        val trigger = if (budget > 4) {
                            "${label.visiblePathText().ellipsizeToTerminalWidth(budget - 4)} ▾"
                        } else "▾"
                        TuiDropdownTrigger(environmentDropdown, trigger, color = color)
                    } else {
                        Text(label.visiblePathText().ellipsizeToTerminalWidth(budget), color = color)
                    }
                }
                Text("Directory".ellipsizeToTerminalWidth(width), color = DirectoryForeground)
                Row(Modifier.fillMaxWidth().background(DirectoryBackground)) {
                    val pathWidth = (width - presentation.selectLabel.length - 3).coerceAtLeast(1)
                    Text(presentation.directory.ellipsizeToTerminalWidth(pathWidth), Modifier.weight(1f), color = DirectoryForeground)
                    Spacer(Modifier.width(1))
                    DirectorySelect(presentation, selectFocus, onConfirm)
                }
                DirectoryListHeading(presentation, onlineChoices, width, matches, headingFocus)
            } else {
                Text(presentation.directory.ellipsizeToTerminalWidth(width), Modifier.fillMaxWidth().background(DirectoryBackground), color = DirectoryForeground)
                DirectoryListHeading(presentation, onlineChoices, width, matches, headingFocus)
                Row(Modifier.fillMaxWidth().background(headerBackground)) {
                    DirectorySelect(presentation, selectFocus, onConfirm)
                }
            }
            Box(Modifier.fillMaxWidth().height(listRows).background(DirectoryBackground)) {
                LazyColumn(state = list, modifier = Modifier.fillMaxWidth().height(listRows)) {
                    if (unavailable) items(onlineChoices, key = DirectoryPickerEnvironmentOption::id) { option ->
                        Row(Modifier.fillMaxWidth().background(DirectoryBackground)) {
                            Text("● ", color = TuiTheme.colorScheme.success)
                            val label = option.supportingLabel?.let { "${option.label} ($it)" } ?: option.label
                            TuiButton(
                                label.visiblePathText().ellipsizeToTerminalWidth((width - 4).coerceAtLeast(1)),
                                modifier = Modifier.weight(1f), color = DirectoryForeground,
                                enabled = option.enabled && chooseEnvironment != null,
                                onClick = { chooseEnvironment?.invoke(option.id) },
                            )
                        }
                    }
                    items(rows, key = DirectoryPickerRow::key) { row ->
                        val focus = if (row.focusForFilter) firstFocus else null
                        if (focus != null) DisposableEffect(focus) {
                            mounted = true
                            onDispose { mounted = false }
                        }
                        when (row.role) {
                            DirectoryPickerRowRole.Error -> Text(row.label, color = TuiTheme.colorScheme.error)
                            DirectoryPickerRowRole.Text -> if (focus == null) Text(row.label, color = DirectoryForeground)
                                else FilterText(row.label, focus)
                            else -> key(presentation.requestKey, query, row.key, row.gestureTarget()) {
                                val budget = (width - 2).coerceAtLeast(1)
                                val label = if (row.role == DirectoryPickerRowRole.Directory && enabled &&
                                    row.onActivate == null && budget < "Not readable: ...".length
                                ) if (budget == 1) "!" else "!${row.label.ellipsizeToTerminalWidth(budget - 1)}"
                                else row.label.ellipsizeToTerminalWidth(budget)
                                TuiButton(
                                    label, modifier = Modifier.fillMaxWidth().background(DirectoryBackground),
                                    color = DirectoryForeground, focusRequester = focus,
                                    enabled = row.onActivate != null, onClick = { row.onActivate?.invoke() },
                                )
                            }
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth().background(TuiTheme.colorScheme.primary)) {
                TuiButton(presentation.cancelLabel, color = TuiTheme.colorScheme.onPrimary, onClick = dismiss)
            }
        }
    }

    // A sibling above the modal is needed for the menu to receive clicks before the dialog barrier.
    if (environmentDropdown != null && chooseEnvironment != null) {
        TuiDropdownMenu(environmentDropdown) {
            for (option in choices) {
                TuiPopupMenuItem(
                    key = option.id, selected = option.selected, enabled = option.enabled,
                    onClick = {
                        environmentDropdown.dismiss()
                        chooseEnvironment(option.id)
                    },
                ) {
                    val label = option.detailLabel?.let { "${option.label} ($it)" } ?: option.label
                    Text(label.visiblePathText())
                }
            }
        }
    }
}

@Composable
private fun DirectorySelect(
    presentation: DirectoryPickerPresentation,
    focus: FocusRequester,
    onConfirm: () -> Unit,
) = key(presentation.requestKey, presentation.filter) {
    TuiButton(
        presentation.selectLabel,
        modifier = Modifier.background(TuiTheme.colorScheme.primary),
        color = TuiTheme.colorScheme.onPrimary,
        enabled = presentation.selectionEnabled,
        focusRequester = focus,
        autoFocus = presentation.filter.isEmpty(),
        onClick = onConfirm,
    )
}

@Composable
private fun DirectoryListHeading(
    presentation: DirectoryPickerPresentation,
    onlineChoices: List<DirectoryPickerEnvironmentOption>,
    width: Int,
    matches: Int?,
    focus: FocusRequester,
) {
    val label = if (presentation.currentEnvironmentUnavailable) {
        if (onlineChoices.isEmpty()) "No online environments" else "Online environments"
    } else if (matches != null) {
        val count = " ($matches)"
        if (width <= count.length) matches.toString()
        else {
            val budget = width - count.length
            val prefix = if (budget > 11) "Filter: " else ""
            (prefix + presentation.filter).ellipsizeToTerminalWidth(budget) + count
        }
    } else {
        "Filter: ${presentation.filter.ifEmpty { "type letters" }}"
    }
    val text = label.ellipsizeToTerminalWidth(width)
    if (presentation.filter.isNotEmpty() && presentation.selectionEnabled) FilterText(text, focus, autoFocus = true)
    else Text(text, Modifier.fillMaxWidth().background(DirectoryBackground), color = DirectoryForeground)
}

@Composable
private fun FilterText(label: String, focus: FocusRequester, autoFocus: Boolean = false) {
    var focused by remember { mutableStateOf(false) }
    Text(
        label,
        Modifier.fillMaxWidth().background(if (focused) DirectoryForeground else DirectoryBackground)
            .focusRequester(focus).onFocusChanged { focused = it.isFocused }
            .focusable(autoFocus = autoFocus).onKeyEvent { it.isActivation() },
        color = if (focused) DirectoryBackground else DirectoryForeground,
    )
}

// Parent and Retry can acquire a different guarded load within one navigation.
private fun DirectoryPickerRow.gestureTarget() = when (role) {
    DirectoryPickerRowRole.Parent, DirectoryPickerRowRole.Action -> onActivate
    else -> null
}

private class PickerPlacement(var expected: String, var pending: Boolean) {
    var edit by mutableIntStateOf(0)
        private set

    fun expect(query: String) {
        expected = query
        pending = true
        edit++
    }

    fun cancel() {
        pending = false
    }
}

private fun KeyEvent.isActivation() = this == KeyEvent("Enter") || this == KeyEvent(" ")

private fun KeyEvent.isTraversalOrPage() = !ctrl && !alt && (key == "Tab" || !shift && when (key) {
    "ArrowLeft", "ArrowRight", "ArrowUp", "ArrowDown", "PageUp", "PageDown" -> true
    else -> false
})

private val DirectoryBackground: Color
    @Composable @ReadOnlyComposable get() = TuiTheme.colorScheme.surfaceContainer
private val DirectoryForeground: Color
    @Composable @ReadOnlyComposable get() = TuiTheme.colorScheme.onSurface
