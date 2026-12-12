package io.github.stream29.kodex.cli.pathpicker

import androidx.compose.runtime.*
import com.jakewharton.mosaic.LocalTerminalState
import com.jakewharton.mosaic.focus.FocusRequester
import com.jakewharton.mosaic.layout.*
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.ui.*
import io.github.stream29.kodex.cli.components.*
import io.github.stream29.kodex.cli.sessioncatalog.visiblePathText
import io.github.stream29.kodex.env.protocol.UnknownEnvironmentLabel

internal class MosaicDirectoryPickerRenderer(private val box: BoxScope) : DirectoryPickerRenderer {
    @Composable
    override fun Dialog(
        presentation: DirectoryPickerPresentation, onDismiss: () -> Unit, onEscape: () -> Unit, onConfirm: () -> Unit,
        onNavigateUp: () -> Unit, onFilter: (String) -> Unit, onFilterLetter: (String) -> Unit, onBackspace: () -> Boolean,
    ) {
        with(box) { DirectoryDialog(presentation, onDismiss, onEscape, onConfirm, onNavigateUp, onFilterLetter, onBackspace) }
    }
}

@Composable
private fun BoxScope.DirectoryDialog(
    presentation: DirectoryPickerPresentation, onDismiss: () -> Unit, onEscape: () -> Unit, onConfirm: () -> Unit,
    onNavigateUp: () -> Unit, onFilterLetter: (String) -> Unit, onBackspace: () -> Boolean,
) {
    val terminal = LocalTerminalState.current
    val list = rememberLazyListState()
    val unavailable = presentation.currentEnvironmentUnavailable
    val choices = presentation.environmentChoices
    val chooseEnvironment = presentation.onChooseEnvironment?.takeIf { choices.isNotEmpty() }
    val showEnvironment = choices.isNotEmpty() || unavailable
    val onlineChoices = if (unavailable) presentation.onlineEnvironmentChoices else emptyList()
    val first = presentation.rows.firstOrNull { it.focusForFilter }?.key
    val noMatch = presentation.filter.isNotEmpty() && presentation.rows.any { it.key == "empty" }
    val firstFocus = remember(first) { FocusRequester() }
    LaunchedEffect(presentation.listingIdentity, unavailable) { list.requestScrollToStart() }
    LaunchedEffect(presentation.filter, first) {
        if (presentation.filter.isNotEmpty()) {
            list.requestScrollToStart()
            if (first != null) { withFrameNanos { }; firstFocus.requestFocus() }
        }
    }
    val width = (terminal.size.columns - 4).coerceIn(1, 84)
    val listRows = (terminal.size.rows - if (showEnvironment) 10 else 9).coerceIn(1, 16)
    val environmentDropdown = if (chooseEnvironment != null) rememberTuiDropdownState() else null
    val selectFocus = remember { FocusRequester() }
    LaunchedEffect(environmentDropdown?.expanded, presentation.selectionEnabled, presentation.listingIdentity, presentation.filter.isEmpty()) {
        if (environmentDropdown?.expanded != true && presentation.selectionEnabled && presentation.filter.isEmpty()) {
            repeat(3) {
                withFrameNanos { }
                if (selectFocus.requestFocus()) return@LaunchedEffect
            }
        }
    }

    TuiDialog(
        onDismissRequest = onDismiss, onEscapeRequest = onEscape,
        modifier = Modifier.width(width).background(DirectoryBackground)
            .onPreviewKeyEvent { event ->
                when {
                    event.key == "Backspace" && !event.ctrl && !event.alt -> onBackspace()
                    event.key == "Enter" && noMatch -> true
                    presentation.selectionEnabled && !event.ctrl && !event.alt &&
                        event.key.singleOrNull()?.let { it.isLetterOrDigit() || it == '.' || it == '-' } == true -> {
                        onFilterLetter(event.key); true
                    }
                    else -> false
                }
            }
            .onPreviewPointerEvent { event ->
                if (!unavailable && event.type == MouseEvent.Type.Press && event.button == MouseEvent.Button.Button8) {
                    onNavigateUp(); true
                } else false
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
                DirectoryListHeading(presentation, onlineChoices, width)
            } else {
                Text(presentation.directory.ellipsizeToTerminalWidth(width), Modifier.fillMaxWidth().background(DirectoryBackground), color = DirectoryForeground)
                DirectoryListHeading(presentation, onlineChoices, width)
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
                    for (row in presentation.rows) {
                        if (row.role == DirectoryPickerRowRole.Error) {
                            row.label.terminalDiagnosticText().wrapToTerminalWidth(width).forEachIndexed { index, line ->
                                item(key = "${row.key}:$index") { Text(line.ifEmpty { " " }, color = TuiTheme.colorScheme.error) }
                            }
                            continue
                        }
                        item(key = row.key) {
                            when (row.role) {
                                DirectoryPickerRowRole.Parent, DirectoryPickerRowRole.Directory -> TuiButton(
                                    label = if (row.role == DirectoryPickerRowRole.Parent) row.label
                                        else row.label.ellipsizeToTerminalWidth((width - 2).coerceAtLeast(1)),
                                    modifier = Modifier.fillMaxWidth().background(DirectoryBackground), color = DirectoryForeground,
                                    focusRequester = if (row.focusForFilter) firstFocus else null,
                                    enabled = row.onActivate != null,
                                    onClick = { row.onActivate?.invoke() },
                                )
                                DirectoryPickerRowRole.Text -> Text(row.label, color = DirectoryForeground)
                                DirectoryPickerRowRole.Action -> TuiButton(
                                    row.label, enabled = row.onActivate != null, onClick = { row.onActivate?.invoke() },
                                )
                                DirectoryPickerRowRole.Error -> Unit // Wrapped as individually scrollable rows above.
                            }
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth().background(TuiTheme.colorScheme.primary)) {
                TuiButton(presentation.cancelLabel, color = TuiTheme.colorScheme.onPrimary, onClick = onDismiss)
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
) {
    TuiButton(
        presentation.selectLabel,
        modifier = Modifier.background(TuiTheme.colorScheme.primary),
        color = TuiTheme.colorScheme.onPrimary,
        enabled = presentation.selectionEnabled,
        focusRequester = focus,
        autoFocus = true,
        onClick = onConfirm,
    )
}

@Composable
private fun DirectoryListHeading(
    presentation: DirectoryPickerPresentation,
    onlineChoices: List<DirectoryPickerEnvironmentOption>,
    width: Int,
) {
    val label = if (presentation.currentEnvironmentUnavailable) {
        if (onlineChoices.isEmpty()) "No online environments" else "Online environments"
    } else {
        "Filter: ${presentation.filter.ifEmpty { "type letters" }}"
    }
    Text(
        label.ellipsizeToTerminalWidth(width),
        Modifier.fillMaxWidth().background(DirectoryBackground), color = DirectoryForeground,
    )
}

private val DirectoryBackground: Color
    @Composable @ReadOnlyComposable get() = TuiTheme.colorScheme.surfaceContainer
private val DirectoryForeground: Color
    @Composable @ReadOnlyComposable get() = TuiTheme.colorScheme.onSurface
