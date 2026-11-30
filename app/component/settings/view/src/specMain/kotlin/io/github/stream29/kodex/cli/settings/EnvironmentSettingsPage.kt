package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.environmentsettings.EnvironmentSettingsViewModel
import io.github.stream29.kodex.app.ui.SettingsRenderer
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId

@Composable
public expect fun EnvironmentSettingsPage(
    viewModel: EnvironmentSettingsViewModel,
    renderer: SettingsRenderer,
)

@Composable
public expect fun EnvironmentSettingsContent(
    environments: List<EnvironmentDescriptor>,
    revokingEnvironmentIds: Set<EnvironmentId>,
    renderer: SettingsRenderer,
    onRevoke: (EnvironmentId) -> Unit,
)
