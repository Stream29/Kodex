package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import io.github.stream29.kodex.app.applicationpreferences.ApplicationPreferencesViewModel
import io.github.stream29.kodex.app.ui.SettingsRenderer
import io.github.stream29.kodex.app.ui.UiActionRole
import io.github.stream29.kodex.app.ui.UiChoiceOption
import io.github.stream29.kodex.app.ui.UiColumn
import io.github.stream29.kodex.app.ui.UiProse
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.UiTextRole

@Composable
public actual fun ApplicationPreferencesContent(
    viewModel: ApplicationPreferencesViewModel,
    renderer: SettingsRenderer,
    showSidebarWidths: Boolean,
    onRequestClearLocalBrowserData: (() -> Unit)?,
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
        if (state.canClearLocalBrowserData) {
            renderer.Section(title = "Local browser data") {
                UiProse(
                    "Clear unsent drafts, open workspace tabs, new-session overrides, and UI layout preferences stored in this browser. Cloud sessions and backend settings are not affected.",
                    UiTextRole.Supporting,
                )
                state.clearLocalBrowserDataError?.let { UiProse(it, UiTextRole.Error) }
                if (state.clearLocalBrowserDataCompleted) {
                    UiText("Local browser data cleared.", UiTextRole.Supporting)
                }
                renderer.Action(
                    label = if (state.clearingLocalBrowserData) "Clearing local browser data…" else "Clear local browser data",
                    onClick = { onRequestClearLocalBrowserData?.invoke() ?: viewModel.clearLocalBrowserData() },
                    enabled = !state.clearingLocalBrowserData,
                    autoFocus = false,
                    role = UiActionRole.Destructive,
                )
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

private fun NewLineKey.preferencesLabel(): String = when (this) {
    NewLineKey.ShiftEnter -> "Enter sends; Shift+Enter adds a new line"
    NewLineKey.Enter -> "Ctrl+Enter sends; Enter adds a new line"
}
