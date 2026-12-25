package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import io.github.stream29.kodex.app.applicationpreferences.ApplicationPreferencesViewModel
import io.github.stream29.kodex.frontend.component.widgets.ui.SettingsRenderer
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActionRole
import io.github.stream29.kodex.frontend.component.widgets.ui.UiChoiceOption
import io.github.stream29.kodex.frontend.component.widgets.ui.UiColumn

@Composable
public actual fun ApplicationPreferencesContent(
    viewModel: ApplicationPreferencesViewModel,
    renderer: SettingsRenderer,
    showSidebarWidths: Boolean,
) {
    val state by viewModel.state.collectAsState()
    if (state.closed) return
    key(viewModel) { UiColumn {
        if (showSidebarWidths) {
            renderer.Section(title = "Sidebars") {
                PreferencesWidthItem(renderer, "Left sidebar width", state.leftWidth, viewModel::setLeftWidth)
                PreferencesWidthItem(renderer, "Right sidebar width", state.rightWidth, viewModel::setRightWidth)
            }
        }
        renderer.Section(title = "Input") {
            renderer.Choice(
                fieldKey = PreferencesChoiceField.InputKeys.name, label = "Send and new line",
                options = NewLineKey.entries.map { UiChoiceOption(it.name, it.preferencesLabel()) },
                selectedKey = state.newLineKey.name,
                onSelect = { selected -> NewLineKey.entries.firstOrNull { it.name == selected }?.let(viewModel::setNewLineKey) },
                enabled = true, supportingText = null,
            )
        }
        LocalBrowserPushSettings.current?.let { push ->
            LaunchedEffect(push) { push.refresh() }
            val status by push.state.collectAsState()
            renderer.Section(title = "Notifications") {
                renderer.Toggle(
                    label = "Pending questions on this browser", checked = status.enabled,
                    onChange = push::setEnabled, enabled = status.canEnable || status.enabled && status.canDisable,
                    supportingText = status.message,
                )
                if (!status.busy && !status.enabled && (status.canDisable || !status.canEnable)) {
                    renderer.Item(label = "Browser subscription", supportingText = null, enabled = true) {
                        if (status.canDisable) renderer.Action(
                            label = "Stop sending", enabled = true, onClick = { push.setEnabled(false) },
                            autoFocus = false, role = UiActionRole.Normal,
                        )
                        renderer.Action(
                            label = "Check again", enabled = true, onClick = push::refresh,
                            autoFocus = false, role = UiActionRole.Normal,
                        )
                    }
                }
            }
        }
    } }
}

@Composable
private fun PreferencesWidthItem(renderer: SettingsRenderer, label: String, columns: Int, onChange: (Int) -> Unit) {
    renderer.Item(label = label, supportingText = "$columns columns", enabled = true) {
        renderer.Action(
            label = "-", enabled = columns > MinimumSidebarWidthColumns,
            onClick = { onChange(columns - 1) }, autoFocus = false, role = UiActionRole.Normal,
        )
        renderer.Action(
            label = "+", enabled = columns < Int.MAX_VALUE,
            onClick = { onChange(columns + 1) }, autoFocus = false, role = UiActionRole.Normal,
        )
    }
}

private fun NewLineKey.preferencesLabel(): String {
    val send = when (submitKey) {
        SubmitKey.Enter -> "Enter"
        SubmitKey.CtrlEnter -> "Ctrl+Enter"
    }
    val newline = when (this) {
        NewLineKey.ShiftEnter -> "Shift+Enter"
        NewLineKey.Enter -> "Enter"
    }
    return "$send sends; $newline adds a new line"
}
