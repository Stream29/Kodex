package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SidebarSettingsViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.NewSessionDraftSettings
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.NewSessionViewModel

/** Shared draft status order, borrowing the exact configuration child; geometry stays in the renderer. */
@Composable
public expect fun ApplicationDraftStatusContent(
    settings: NewSessionDraftSettings, runtimeConfiguration: RuntimeConfigurationViewModel,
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
): Unit

/** The argument is logical columns, never an unconverted renderer pixel width. */
public expect suspend fun resizeApplicationSidebar(
    owner: SidebarSettingsViewModel, side: SessionSidebarSide, columns: Int,
): Unit
