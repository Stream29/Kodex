package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.NewSessionViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SidebarSettingsViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.NewSessionDraftSettings
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.UnknownEnvironmentLabel
import io.github.stream29.kodex.frontend.component.widgets.ui.LocalAgentSummaryReader

@Composable
@Suppress("UNUSED_PARAMETER")
public actual fun ApplicationDraftStatusContent(
    settings: NewSessionDraftSettings, runtimeConfiguration: RuntimeConfigurationViewModel,
    renderer: AgentStatusRenderer, onBrowseWorkingDirectory: () -> Unit, onOpenSettings: () -> Unit,
    selectedEnvironmentId: String,
    environments: List<EnvironmentDescriptor>,
    onSelectEnvironment: (String) -> Unit,
) {
    renderer.Frame(
        regular = {
            renderer.Configuration(runtimeConfiguration)
            val environment = environments.firstOrNull { it.environmentId.value == selectedEnvironmentId }
            val name = environment?.displayName?.takeIf(String::isNotBlank)
                ?: UnknownEnvironmentLabel.takeIf { selectedEnvironmentId.isNotBlank() }
            renderer.Workspace(name, settings.cwd?.path.orEmpty(), environment?.status, true, onBrowseWorkingDirectory)
        },
        settings = { renderer.Settings(onOpenSettings) },
    )
}

public actual suspend fun resizeApplicationSidebar(owner: SidebarSettingsViewModel, side: SessionSidebarSide, columns: Int) {
    when (side) {
        SessionSidebarSide.Left -> owner.resizeLeft(columns)
        SessionSidebarSide.Right -> owner.resizeRight(columns)
    }
}

@Composable
public actual fun NewSessionStatusContent(
    viewModel: NewSessionViewModel,
    renderer: AgentStatusRenderer,
    onBrowseWorkingDirectory: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val settings = viewModel.settings.collectAsState().value
    val workspace = (LocalAgentSummaryReader.current as? ApplicationWorkspaceSnapshot)
        ?.takeIf { it.viewModel.newSession === viewModel }
    val environments = workspace?.environments ?: viewModel.environments.collectAsState().value
    ApplicationDraftStatusContent(
        settings, viewModel.runtimeConfiguration, renderer, onBrowseWorkingDirectory, onOpenSettings,
        settings.cwd?.environmentId ?: viewModel.environmentId.collectAsState().value,
        environments,
    )
}
