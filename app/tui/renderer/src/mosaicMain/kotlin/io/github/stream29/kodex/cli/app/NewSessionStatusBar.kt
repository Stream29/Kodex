package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.Text
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfiguration
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.app.session.contract.AcpNewSessionConfiguration
import io.github.stream29.kodex.app.session.contract.NewSessionViewModel
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceTarget
import io.github.stream29.kodex.cli.runtimeconfiguration.RuntimeConfigurationDropdowns
import io.github.stream29.kodex.cli.runtimeconfiguration.RuntimeConfigurationMenus
import io.github.stream29.kodex.cli.runtimeconfiguration.runtimeConfigurationButtonWidths
import io.github.stream29.kodex.cli.components.SettingsLabel
import io.github.stream29.kodex.cli.components.TuiDropdownMenu
import io.github.stream29.kodex.cli.components.TuiDropdownTrigger
import io.github.stream29.kodex.cli.components.TuiPopupHost
import io.github.stream29.kodex.cli.components.TuiPopupMenuItem
import io.github.stream29.kodex.cli.components.TuiTheme
import io.github.stream29.kodex.cli.components.buttonWidth
import io.github.stream29.kodex.cli.components.ellipsizeToTerminalWidth
import io.github.stream29.kodex.cli.components.rememberTuiDropdownState
import io.github.stream29.kodex.cli.components.statusBarLayoutPlan
import io.github.stream29.kodex.cli.components.statusBarWidth
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.cli.sessioncatalog.visiblePathText
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.utils.terminaltext.terminalCellWidth

@Composable
public actual fun MosaicNewSessionPage(
    columns: Int,
    rows: Int,
    viewModel: NewSessionViewModel,
    newLineKey: NewLineKey,
    onSubmit: (Long) -> Unit,
    onBrowseWorkingDirectory: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    if (columns <= 0 || rows <= 0) return
    val workspace = viewModel.workspace?.collectAsState()?.value
    val environmentId = workspace?.environmentId ?: viewModel.environmentId.collectAsState().value
    val target = workspace?.selectedTarget ?: WorkspaceTarget.BuiltIn(environmentId)
    val settings by viewModel.settings.collectAsState()
    val targets by viewModel.workspaceTargets.collectAsState()
    val configuration by viewModel.acpConfiguration.collectAsState()
    val runtime by viewModel.runtimeConfiguration.state.collectAsState()
    val acp = configuration?.takeIf { it.target == target }
    val acpWorkspace = if (target is WorkspaceTarget.AcpClient) {
        val environment = targets.firstOrNull { it.target == WorkspaceTarget.BuiltIn(environmentId) }
        "${environment?.label ?: environmentId} (acp)"
    } else null
    val workspaceName = acpWorkspace ?: targets.firstOrNull { it.target == target }?.label
        ?: environmentId.takeIf(String::isNotBlank)
    val cwd = workspace?.directory ?: settings.cwd
    val dropdowns = RuntimeConfigurationDropdowns.remember(viewModel.runtimeConfiguration)
    val options = acp?.configOptions.orEmpty()
    val menus = options.associate { option -> key(target, option.id) { option.id to rememberTuiDropdownState() } }
    TuiPopupHost(Modifier.width(columns).height(rows)) {
        NewSessionScreen(viewModel, columns, rows, newLineKey, statusBarRows = { width ->
            val parameterWidths = when (target) {
                is WorkspaceTarget.BuiltIn -> if (runtime.closed) emptyList()
                    else runtimeConfigurationButtonWidths(runtime.configuration)
                is WorkspaceTarget.AcpClient -> acp?.notice()?.let {
                    listOf(it.ellipsizeToTerminalWidth(statusBarWidth(width)).terminalCellWidth())
                } ?: if (acp == null) emptyList() else options.map { option ->
                    val label = acp.label(option, width)
                    if (option.editable) buttonWidth(label) else label.terminalCellWidth()
                }
            }
            draftStatusRows(width, parameterWidths, workspaceName, cwd)
        }, onSubmit = onSubmit, onOpenSettings = onOpenSettings) { width ->
            NewSessionStatusContent(
                viewModel, MosaicAgentStatusRenderer(width, dropdowns, workspaceNameOverride = acpWorkspace),
                onBrowseWorkingDirectory, onOpenSettings,
            ) { config, _ ->
                val notice = config.notice()
                if (notice != null) Text(notice.ellipsizeToTerminalWidth(statusBarWidth(width)))
                else for (option in config.configOptions) {
                    key(option.id) {
                        val menu = menus[option.id]
                        if (option.editable && menu != null) {
                            TuiDropdownTrigger(menu, config.label(option, width))
                        } else Text(config.label(option, width))
                    }
                }
            }
        }
        if (target is WorkspaceTarget.BuiltIn) {
            RuntimeConfigurationMenus(viewModel.runtimeConfiguration, dropdowns)
        } else if (acp != null && acp.notice() == null) {
            for (option in options.filter { it.editable }) key(target, option.id) {
                TuiDropdownMenu(
                    dropdownState = menus.getValue(option.id),
                    backgroundColor = TuiTheme.colorScheme.surfaceContainer,
                ) {
                    for (choice in option.options) {
                        TuiPopupMenuItem(
                            key = choice.value,
                            selected = choice.value == acp.effectiveValue(option),
                            onClick = { viewModel.setAcpConfigOverride(acp.target, option.id, choice.value) },
                        ) { Text(choice.name.ifBlank { choice.value }.visiblePathText()) }
                    }
                }
            }
        }
    }
}

private val AcpConfigOption.editable: Boolean get() = type == "select" && options.isNotEmpty()

private fun AcpNewSessionConfiguration.notice(): String? = when {
    !online -> "Offline"
    probingOptions -> "Loading client options…"
    else -> probeError?.takeIf(String::isNotBlank)?.visiblePathText()
}

private fun AcpNewSessionConfiguration.label(option: AcpConfigOption, columns: Int): String {
    val value = effectiveValue(option)
    val name = option.options.firstOrNull { it.value == value }?.name?.ifBlank { value } ?: value
    val budget = (statusBarWidth(columns) - if (option.editable) buttonWidth("") else 0).coerceAtLeast(1)
    return "${option.name}: $name".visiblePathText().ellipsizeToTerminalWidth(budget)
}

@Composable
public actual fun NewSessionStatusBar(
    columns: Int,
    settings: KodexAgentSettings,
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
    settings: KodexAgentSettings,
    selectedEnvironmentId: String,
    environments: List<EnvironmentDescriptor>,
): Int {
    val configuration = RuntimeConfiguration(
        model = settings.model,
        reasoning = settings.reasoning.effort,
        tier = settings.serviceTier,
        requestUserInputMode = settings.requestUserInputMode,
    )
    val environmentName = environments.firstOrNull { it.environmentId.value == selectedEnvironmentId }?.displayName
    return draftStatusRows(columns, runtimeConfigurationButtonWidths(configuration), environmentName, settings.cwd)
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
