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
    val first = presentation.rows.firstOrNull { it.focusForFilter }?.key
    val firstFocus = remember(first) { FocusRequester() }
    LaunchedEffect(presentation.listingIdentity) { list.requestScrollToStart() }
    LaunchedEffect(presentation.filter, first) {
        if (presentation.filter.isNotEmpty()) {
            list.requestScrollToStart()
            if (first != null) { withFrameNanos { }; firstFocus.requestFocus() }
        }
    }
    val width = (terminal.size.columns - 4).coerceIn(1, 84)
    val listRows = (terminal.size.rows - 9).coerceIn(1, 16)
    val choices = presentation.environmentChoices
    val manageClients = presentation.onManageAcpClients
    val chooseEnvironment = presentation.onChooseEnvironment?.takeIf { choices.isNotEmpty() || manageClients != null }
    val environmentDropdown = if (chooseEnvironment != null) rememberTuiDropdownState() else null
    val selectFocus = remember { FocusRequester() }
    val envBadge = presentation.environmentLabel?.takeIf(String::isNotBlank)
        ?: presentation.environmentId.takeIf(String::isNotBlank)
    LaunchedEffect(environmentDropdown?.expanded, presentation.selectionEnabled) {
        if (environmentDropdown?.expanded == false && presentation.selectionEnabled) {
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
                    !event.ctrl && !event.alt && event.key.length == 1 && event.key.single().isLetter() -> {
                        onFilterLetter(event.key); true
                    }
                    else -> false
                }
            }
            .onPreviewPointerEvent { event ->
                if (event.type == MouseEvent.Type.Press && event.button == MouseEvent.Button.Button8) {
                    onNavigateUp(); true
                } else false
            },
    ) {
        Column(Modifier.fillMaxWidth().background(DirectoryBackground)) {
            val headerBackground = TuiTheme.colorScheme.primary
            val headerForeground = TuiTheme.colorScheme.onPrimary
            if (environmentDropdown != null) {
                val label = envBadge ?: choices.firstOrNull { it.selected }?.label ?: "Environment"
                Row(Modifier.fillMaxWidth().background(headerBackground)) {
                    if (width >= 8) {
                        EllipsizedText("Select directory", Modifier.weight(1f),
                            color = headerForeground, textStyle = TuiTheme.typography.headline)
                    }
                    val budget = width - if (width >= 32) 17 else if (width >= 8) 3 else 0
                    val trigger = if (budget >= 5) "${label.visiblePathText().ellipsizeToTerminalWidth(budget - 4)} ▾" else "▾"
                    TuiDropdownTrigger(environmentDropdown, trigger, color = headerForeground)
                }
            } else {
                val headerTitle = if (envBadge != null) "Select directory [$envBadge]" else presentation.title
                Text(
                    headerTitle.ellipsizeToTerminalWidth(width),
                    Modifier.fillMaxWidth().background(headerBackground),
                    color = headerForeground, textStyle = TuiTheme.typography.headline,
                )
            }
            Text(presentation.directory.ellipsizeToTerminalWidth(width), Modifier.fillMaxWidth().background(DirectoryBackground), color = DirectoryForeground)
            Text(
                "Filter: ${presentation.filter.ifEmpty { "type letters" }}".ellipsizeToTerminalWidth(width),
                Modifier.fillMaxWidth().background(DirectoryBackground), color = DirectoryForeground,
            )
            Row(Modifier.fillMaxWidth().background(TuiTheme.colorScheme.primary)) {
                TuiButton(
                    presentation.selectLabel, color = TuiTheme.colorScheme.onPrimary,
                    enabled = presentation.selectionEnabled, focusRequester = selectFocus, autoFocus = true, onClick = onConfirm,
                )
            }
            Box(Modifier.fillMaxWidth().height(listRows).background(DirectoryBackground)) {
                LazyColumn(state = list, modifier = Modifier.fillMaxWidth().height(listRows)) {
                    items(presentation.rows, key = DirectoryPickerRow::key) { row ->
                        when (row.role) {
                            DirectoryPickerRowRole.Parent, DirectoryPickerRowRole.Directory -> TuiButton(
                                label = if (row.role == DirectoryPickerRowRole.Parent) row.label
                                    else row.label.ellipsizeToTerminalWidth((width - 2).coerceAtLeast(1)),
                                modifier = Modifier.fillMaxWidth().background(DirectoryBackground), color = DirectoryForeground,
                                focusRequester = if (row.focusForFilter) firstFocus else null,
                                onClick = { row.onActivate?.invoke() },
                            )
                            DirectoryPickerRowRole.Text -> Text(row.label, color = DirectoryForeground)
                            DirectoryPickerRowRole.Error -> Text(row.label.ellipsizeToTerminalWidth(width), color = DirectoryForeground)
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
                ) { Text(option.label.visiblePathText()) }
            }
            if (manageClients != null) TuiPopupMenuItem(key = "manage-acp-clients", onClick = {
                environmentDropdown.dismiss()
                manageClients()
            }) { Text("Manage ACP clients in Settings…") }
        }
    }
}

private val DirectoryBackground: Color
    @Composable @ReadOnlyComposable get() = TuiTheme.colorScheme.surfaceContainer
private val DirectoryForeground: Color
    @Composable @ReadOnlyComposable get() = TuiTheme.colorScheme.onSurface
