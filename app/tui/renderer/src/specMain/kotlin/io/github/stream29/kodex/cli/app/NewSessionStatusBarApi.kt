package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.app.session.contract.NewSessionViewModel

import androidx.compose.runtime.Composable
import com.jakewharton.mosaic.ui.BoxScope
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.cli.runtimeconfiguration.RuntimeConfigurationDropdowns
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor

/** Native status geometry; borrows the draft's configuration child without owning its state. */
@Composable
public expect fun NewSessionStatusBar(
    columns: Int,
    settings: KodexAgentSettings,
    runtimeConfiguration: RuntimeConfigurationViewModel,
    dropdowns: RuntimeConfigurationDropdowns,
    onBrowseWorkingDirectory: () -> Unit,
    onOpenSettings: () -> Unit,
    selectedEnvironmentId: String = "",
    environments: List<EnvironmentDescriptor> = emptyList(),
    onSelectEnvironment: (String) -> Unit = {},
): Unit

public expect fun newSessionStatusBarRows(
    columns: Int,
    settings: KodexAgentSettings,
    selectedEnvironmentId: String = "",
    environments: List<EnvironmentDescriptor> = emptyList(),
): Int

/** Direct child of TuiPopupHost rendering the interactive NewSession environment dropdown. */
@Composable
public expect fun BoxScope.NewSessionEnvironmentMenu(
    selectedEnvironmentId: String,
    environments: List<EnvironmentDescriptor>,
    dropdowns: RuntimeConfigurationDropdowns,
    onSelectEnvironment: (String) -> Unit,
): Unit
@Composable
public expect fun NewSessionStatusBar(
    columns: Int,
    viewModel: NewSessionViewModel,
    dropdowns: RuntimeConfigurationDropdowns,
    onBrowseWorkingDirectory: () -> Unit,
    onOpenSettings: () -> Unit,
)
