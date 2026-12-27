package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import io.github.stream29.kodex.app.applicationpreferences.ApplicationPreferencesViewModel
import io.github.stream29.kodex.app.settings.contract.BrowserPushPhase
import io.github.stream29.kodex.app.settings.contract.BrowserPushState
import io.github.stream29.kodex.frontend.component.widgets.ui.SettingsRenderer
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActionRole
import io.github.stream29.kodex.frontend.component.widgets.ui.UiColumn
import kotlinx.coroutines.flow.onSubscription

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
    } }
}

@Composable
internal fun BrowserPushContent(renderer: SettingsRenderer) {
    UiColumn {
        val push = LocalBrowserPushSettings.current ?: return@UiColumn
        key(push) {
            /** Null until this visit has a displayable state; only manual refresh is available. */
            val status = produceState<BrowserPushState?>(initialValue = null) {
                val snapshot = push.state.value
                push.state.onSubscription { push.refresh() }.collect { next ->
                    // A synchronous refresh may already have replaced the entry snapshot.
                    value = next.takeUnless { it === snapshot && (it.canEnable || it.canDisable) }
                }
            }.value
            renderer.Section(title = "Web Push") {
                val label = "Pending questions on this browser"
                if (status?.phase == BrowserPushPhase.UpgradeRequired) {
                    renderer.Item(label = label, supportingText = status.message, enabled = false) {}
                    return@Section
                }
                val idle = status?.phase == BrowserPushPhase.Idle
                if (status != null) renderer.Toggle(
                    label = label, checked = status.enabled, onChange = push::setEnabled,
                    enabled = idle && (status.canEnable || status.enabled && status.canDisable),
                    supportingText = status.message,
                )
                if (status == null || idle && !status.enabled && (status.canDisable || !status.canEnable)) {
                    renderer.Item(label = "Browser subscription", supportingText = null, enabled = true) {
                        if (status?.canDisable == true) renderer.Action(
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
    }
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
