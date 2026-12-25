package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.NewSessionViewModel

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.app.tui.renderer.runtimeconfiguration.RuntimeConfigurationDropdowns
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.NewSessionDraftSettings
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.cli.settings.NewLineKey

/** Native status geometry; borrows the draft's configuration child without owning its state. */
@Composable
public expect fun NewSessionStatusBar(
    columns: Int,
    settings: NewSessionDraftSettings,
    runtimeConfiguration: RuntimeConfigurationViewModel,
    dropdowns: RuntimeConfigurationDropdowns,
    onBrowseWorkingDirectory: () -> Unit,
    onOpenSettings: () -> Unit,
    selectedEnvironmentId: String = "",
    environments: List<EnvironmentDescriptor> = emptyList(),
): Unit

public expect fun newSessionStatusBarRows(
    columns: Int,
    settings: NewSessionDraftSettings,
    selectedEnvironmentId: String = "",
    environments: List<EnvironmentDescriptor> = emptyList(),
): Int

/** Unified New Session composer, Workspace and target-specific parameter controls. */
@Composable
public expect fun MosaicNewSessionPage(
    columns: Int,
    rows: Int,
    viewModel: NewSessionViewModel,
    newLineKey: NewLineKey,
    dropdowns: RuntimeConfigurationDropdowns,
    onSubmit: (Long) -> Unit,
    onBrowseWorkingDirectory: () -> Unit,
    onOpenSettings: () -> Unit,
)
