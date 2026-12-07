package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.application.contract.SidebarSettingsViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.app.session.contract.AcpNewSessionConfiguration
import io.github.stream29.kodex.app.session.contract.NewSessionViewModel

/** Shared draft status order, borrowing the exact configuration child; geometry stays in the renderer. */
@Composable
public expect fun ApplicationDraftStatusContent(
    settings: KodexAgentSettings, runtimeConfiguration: RuntimeConfigurationViewModel,
    renderer: AgentStatusRenderer, onBrowseWorkingDirectory: () -> Unit, onOpenSettings: () -> Unit,
    selectedEnvironmentId: String = "",
    environments: List<EnvironmentDescriptor> = emptyList(),
    onSelectEnvironment: (String) -> Unit = {},
): Unit

/** One Workspace control and the parameter area for the committed target. */
@Composable
public expect fun NewSessionStatusContent(
    viewModel: NewSessionViewModel,
    renderer: AgentStatusRenderer,
    onBrowseWorkingDirectory: () -> Unit,
    onOpenSettings: () -> Unit,
    acpOptions: @Composable (AcpNewSessionConfiguration, onOverride: (String, String?) -> Unit) -> Unit =
        { configuration, _ -> NewSessionAcpOptionSummary(configuration) },
): Unit

/** Minimal read-only presentation; renderers can install their own editable controls in the slot. */
@Composable
public expect fun NewSessionAcpOptionSummary(configuration: AcpNewSessionConfiguration): Unit

/** The argument is logical columns, never an unconverted renderer pixel width. */
public expect suspend fun resizeApplicationSidebar(
    owner: SidebarSettingsViewModel, side: SessionSidebarSide, columns: Int,
): Unit
