package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.settings.contract.SharedPreferencesViewModel
import io.github.stream29.kodex.identity.UserContext

@Composable
public expect fun SharedPreferencesContent(
    viewModel: SharedPreferencesViewModel,
    scope: SettingsScope,
    editable: Boolean,
    root: SettingsRootRenderer,
    switchScope: () -> Unit,
    caller: UserContext,
    directoryBrowsing: Boolean = true,
): Unit
