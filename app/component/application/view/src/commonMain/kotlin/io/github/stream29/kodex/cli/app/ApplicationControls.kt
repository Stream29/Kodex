package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import io.github.stream29.kodex.app.session.contract.AcpNewSessionConfiguration
import io.github.stream29.kodex.app.session.contract.NewSessionViewModel
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.UiTextRole
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceTarget
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.app.application.contract.SidebarSettingsViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.app.session.contract.NewSessionDraftSettings
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor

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
            renderer.Workspace(environment?.displayName, settings.cwd.path, environment?.status, onBrowseWorkingDirectory)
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
    acpOptions: @Composable (AcpNewSessionConfiguration, onOverride: (String, String?) -> Unit) -> Unit,
) {
    val workspace = viewModel.workspace?.collectAsState()?.value
    val id = workspace?.environmentId ?: viewModel.environmentId.collectAsState().value
    val target = workspace?.selectedTarget ?: WorkspaceTarget.BuiltIn(id)
    val cwd = workspace?.directory ?: viewModel.settings.collectAsState().value.cwd.path
    val targets = viewModel.workspaceTargets.collectAsState().value
    val option = targets.firstOrNull { it.target == target }
    val config = viewModel.acpConfiguration.collectAsState().value
    renderer.Frame(
        regular = {
            when (target) {
                is WorkspaceTarget.BuiltIn -> renderer.Configuration(viewModel.runtimeConfiguration)
                is WorkspaceTarget.AcpClient -> config?.takeIf { it.target == target }?.let {
                    acpOptions(it) { configId, value -> viewModel.setAcpConfigOverride(target, configId, value) }
                }
            }
            val status = when (option?.online) {
                true -> EnvironmentStatus.Online
                false -> EnvironmentStatus.Offline
                null -> null
            }
            renderer.Workspace(option?.label ?: id.takeIf(String::isNotBlank), cwd, status, onBrowseWorkingDirectory)
        },
        settings = { renderer.Settings(onOpenSettings) },
    )
}

@Composable
public actual fun NewSessionAcpOptionSummary(configuration: AcpNewSessionConfiguration) {
    val error = configuration.probeError
    when {
        !configuration.online -> UiText("Offline", UiTextRole.Supporting)
        configuration.probingOptions -> UiText("Loading client options…", UiTextRole.Supporting)
        error != null -> UiText(error, UiTextRole.Error)
        else -> configuration.configOptions.forEach { option ->
            UiText("${option.name}: ${configuration.effectiveValue(option)}", UiTextRole.Supporting)
        }
    }
}
