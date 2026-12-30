package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.NewSessionViewModel
import io.github.stream29.kodex.app.tui.renderer.runtimeconfiguration.RuntimeConfigurationDropdowns
import io.github.stream29.kodex.app.tui.renderer.runtimeconfiguration.runtimeConfigurationButtonWidths
import io.github.stream29.kodex.app.tui.components.SettingsLabel
import io.github.stream29.kodex.app.tui.components.buttonWidth
import io.github.stream29.kodex.app.tui.components.statusBarLayoutPlan
import io.github.stream29.kodex.app.tui.components.statusBarWidth
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.NewSessionDraftSettings
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.UnknownEnvironmentLabel

@Composable
public actual fun MosaicNewSessionPage(
    columns: Int,
    rows: Int,
    viewModel: NewSessionViewModel,
    newLineKey: NewLineKey,
    dropdowns: RuntimeConfigurationDropdowns,
    onSubmit: (Long) -> Unit,
    onBrowseWorkingDirectory: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    if (columns <= 0 || rows <= 0) return
    val settings by viewModel.settings.collectAsState()
    val environmentId = settings.cwd?.environmentId ?: viewModel.environmentId.collectAsState().value
    val environments by viewModel.environments.collectAsState()
    val runtimeConfiguration = viewModel.runtimeConfiguration
    val runtimeControls = key(runtimeConfiguration) { runtimeConfiguration.controls.collectAsState().value }
    val environment = environments.firstOrNull { it.environmentId.value == environmentId }
    val workspaceName = environment?.displayName?.takeIf(String::isNotBlank)
        ?: UnknownEnvironmentLabel.takeIf { environmentId.isNotBlank() }
    val cwd = settings.cwd?.path.orEmpty()
    NewSessionScreen(viewModel, columns, rows, newLineKey, statusBarRows = { width ->
        draftStatusRows(width, runtimeConfigurationButtonWidths(runtimeControls), workspaceName, cwd)
    }, onSubmit = onSubmit, onOpenSettings = onOpenSettings) { width ->
        NewSessionStatusContent(
            viewModel,
            MosaicAgentStatusRenderer(
                columns = width,
                dropdowns = dropdowns,
                runtimeControlsOwner = runtimeConfiguration,
                runtimeControls = runtimeControls,
            ),
            onBrowseWorkingDirectory, onOpenSettings,
        )
    }
}

@Composable
public actual fun NewSessionStatusBar(
    columns: Int,
    settings: NewSessionDraftSettings,
    runtimeConfiguration: RuntimeConfigurationViewModel,
    dropdowns: RuntimeConfigurationDropdowns,
    onBrowseWorkingDirectory: () -> Unit,
    onOpenSettings: () -> Unit,
    selectedEnvironmentId: String,
    environments: List<EnvironmentDescriptor>,
) {
    val runtimeControls = key(runtimeConfiguration) { runtimeConfiguration.controls.collectAsState().value }
    ApplicationDraftStatusContent(
        settings,
        runtimeConfiguration,
        MosaicAgentStatusRenderer(
            columns = columns,
            dropdowns = dropdowns,
            runtimeControlsOwner = runtimeConfiguration,
            runtimeControls = runtimeControls,
        ),
        onBrowseWorkingDirectory, onOpenSettings,
        selectedEnvironmentId = selectedEnvironmentId,
        environments = environments,
    )
}

public actual fun newSessionStatusBarRows(
    columns: Int,
    settings: NewSessionDraftSettings,
    selectedEnvironmentId: String,
    environments: List<EnvironmentDescriptor>,
): Int {
    val environmentName = environments.firstOrNull { it.environmentId.value == selectedEnvironmentId }
        ?.displayName?.takeIf(String::isNotBlank) ?: UnknownEnvironmentLabel.takeIf { selectedEnvironmentId.isNotBlank() }
    return draftStatusRows(columns, runtimeConfigurationButtonWidths(settings), environmentName, settings.cwd?.path.orEmpty())
}

private fun draftStatusRows(
    columns: Int,
    parameterWidths: List<Int>,
    environmentName: String?,
    directory: String,
): Int = statusBarLayoutPlan(
    width = statusBarWidth(columns),
    itemWidths = parameterWidths + buttonWidth(workspaceButtonLabel(environmentName, directory, columns)),
    settingsWidth = buttonWidth(SettingsLabel),
).rowCount
