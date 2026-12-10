package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.app.session.contract.NewSessionViewModel
import io.github.stream29.kodex.cli.runtimeconfiguration.RuntimeConfigurationDropdowns
import io.github.stream29.kodex.cli.runtimeconfiguration.RuntimeConfigurationMenus
import io.github.stream29.kodex.cli.runtimeconfiguration.runtimeConfigurationButtonWidths
import io.github.stream29.kodex.cli.components.SettingsLabel
import io.github.stream29.kodex.cli.components.TuiPopupHost
import io.github.stream29.kodex.cli.components.buttonWidth
import io.github.stream29.kodex.cli.components.statusBarLayoutPlan
import io.github.stream29.kodex.cli.components.statusBarWidth
import io.github.stream29.kodex.app.session.contract.NewSessionDraftSettings
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor

@Composable
public actual fun MosaicNewSessionPage(
    columns: Int,
    rows: Int,
    viewModel: NewSessionViewModel,
    newLineKey: NewLineKey,
    onSubmit: (Long) -> Unit,
    onBrowseWorkingDirectory: () -> Unit,
    onOpenSettings: () -> Unit,
    onOperationFailure: (Throwable) -> Unit,
    isConfigurationCurrent: () -> Boolean,
) {
    if (columns <= 0 || rows <= 0) return
    val settings by viewModel.settings.collectAsState()
    val environmentId = settings.cwd?.environmentId ?: viewModel.environmentId.collectAsState().value
    val environments by viewModel.environments.collectAsState()
    val runtime by viewModel.runtimeConfiguration.state.collectAsState()
    val environment = environments.firstOrNull { it.environmentId.value == environmentId }
    val workspaceName = environment?.displayName
        ?: environmentId.takeIf(String::isNotBlank)
    val cwd = settings.cwd?.path.orEmpty()
    val dropdowns = RuntimeConfigurationDropdowns.remember(viewModel.runtimeConfiguration)
    TuiPopupHost(Modifier.width(columns).height(rows)) {
        NewSessionScreen(viewModel, columns, rows, newLineKey, statusBarRows = { width ->
            draftStatusRows(width, runtimeConfigurationButtonWidths(runtime), workspaceName, cwd)
        }, onSubmit = onSubmit, onOpenSettings = onOpenSettings) { width ->
            NewSessionStatusContent(
                viewModel, MosaicAgentStatusRenderer(width, dropdowns),
                onBrowseWorkingDirectory, onOpenSettings,
            )
        }
        RuntimeConfigurationMenus(viewModel.runtimeConfiguration, dropdowns, onOperationFailure, isConfigurationCurrent)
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
    ApplicationDraftStatusContent(
        settings, runtimeConfiguration, MosaicAgentStatusRenderer(columns, dropdowns),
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
    val environmentName = environments.firstOrNull { it.environmentId.value == selectedEnvironmentId }?.displayName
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
