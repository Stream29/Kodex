package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.settings.contract.SharedPreferencesViewModel
import io.github.stream29.kodex.frontend.component.widgets.ui.SettingsRenderer

@Composable
public expect fun SharedPreferencesContent(
    viewModel: SharedPreferencesViewModel,
    scope: SettingsScope,
    editable: Boolean,
    renderer: SettingsRenderer,
): Unit
