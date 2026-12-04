package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.application.contract.SidebarSettingsViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor

@Composable
@Suppress("UNUSED_PARAMETER")
public actual fun ApplicationDraftStatusContent(
    settings: KodexAgentSettings, runtimeConfiguration: RuntimeConfigurationViewModel,
    renderer: AgentStatusRenderer, onBrowseWorkingDirectory: () -> Unit, onOpenSettings: () -> Unit,
    selectedEnvironmentId: String,
    environments: List<EnvironmentDescriptor>,
    onSelectEnvironment: (String) -> Unit,
) {
    renderer.Frame(
        regular = {
            renderer.Configuration(runtimeConfiguration)
            val environment = environments.firstOrNull { it.environmentId.value == selectedEnvironmentId }
            renderer.Workspace(environment?.displayName, settings.cwd, environment?.status, onBrowseWorkingDirectory)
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
