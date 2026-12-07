package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberUpdatedState
import com.jakewharton.mosaic.ui.BoxScope
import com.jakewharton.mosaic.ui.Text
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfiguration
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.cli.runtimeconfiguration.RuntimeConfigurationDropdowns
import io.github.stream29.kodex.cli.runtimeconfiguration.runtimeConfigurationButtonWidths
import io.github.stream29.kodex.cli.components.SettingsLabel
import io.github.stream29.kodex.cli.components.TuiDropdownMenu
import io.github.stream29.kodex.cli.components.TuiPopupMenuItem
import io.github.stream29.kodex.cli.components.buttonWidth
import io.github.stream29.kodex.cli.components.ellipsizeToTerminalWidth
import io.github.stream29.kodex.cli.components.statusBarLayoutPlan
import io.github.stream29.kodex.cli.components.statusBarWidth
import io.github.stream29.kodex.cli.settings.PopupMenuBackground
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.app.session.contract.NewSessionViewModel

@Composable
public actual fun NewSessionStatusBar(
    columns: Int,
    viewModel: NewSessionViewModel,
    dropdowns: RuntimeConfigurationDropdowns,
    onBrowseWorkingDirectory: () -> Unit,
    onOpenSettings: () -> Unit,
): Unit = NewSessionStatusContent(viewModel, MosaicAgentStatusRenderer(columns, dropdowns), onBrowseWorkingDirectory, onOpenSettings)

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
    onSelectEnvironment: (String) -> Unit,
) {
    ApplicationDraftStatusContent(
        settings, runtimeConfiguration, MosaicAgentStatusRenderer(columns, dropdowns),
        onBrowseWorkingDirectory, onOpenSettings,
        selectedEnvironmentId = selectedEnvironmentId,
        environments = environments,
        onSelectEnvironment = onSelectEnvironment,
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
    val widths = runtimeConfigurationButtonWidths(configuration) +
        buttonWidth(workspaceButtonLabel(environmentName, settings.cwd, columns))
    return statusBarLayoutPlan(
        width = statusBarWidth(columns),
        itemWidths = widths,
        settingsWidth = buttonWidth(SettingsLabel),
    ).rowCount
}

@Composable
public actual fun BoxScope.NewSessionEnvironmentMenu(
    selectedEnvironmentId: String,
    environments: List<EnvironmentDescriptor>,
    dropdowns: RuntimeConfigurationDropdowns,
    onSelectEnvironment: (String) -> Unit,
) {
    val online = environments.filter { it.status == EnvironmentStatus.Online }
    val currentOnline = rememberUpdatedState(online)
    val currentSelect = rememberUpdatedState(onSelectEnvironment)
    if (online.isEmpty()) return
    val resolvedId = selectedEnvironmentId.trim()
    TuiDropdownMenu(
        dropdownState = dropdowns.environment,
        backgroundColor = PopupMenuBackground,
    ) {
        online.forEach { env ->
            val envId = env.environmentId.value
            TuiPopupMenuItem(
                key = envId,
                selected = envId == resolvedId,
                onClick = {
                    if (currentOnline.value.any { it.environmentId.value == envId }) currentSelect.value(envId)
                },
            ) {
                Text(environmentMenuOptionLabel(env))
            }
        }
    }
}

internal fun newSessionEnvironmentStatusLabel(
    selectedEnvironmentId: String,
    environments: List<EnvironmentDescriptor>,
    columns: Int,
): String {
    val resolvedId = selectedEnvironmentId.trim()
    if (resolvedId.isEmpty()) return "No daemon"
    val descriptor = environments.firstOrNull { it.environmentId.value == resolvedId }
    val statusSuffix = when (descriptor?.status) {
        EnvironmentStatus.Offline -> " (offline)"
        EnvironmentStatus.Revoked -> " (revoked)"
        EnvironmentStatus.Online -> ""
        null -> " (unknown)"
    }
    if (columns < EnvironmentExpandedLabelMinimumColumns) {
        return "env:${resolvedId.ellipsizeToTerminalWidth(12)}$statusSuffix"
    }
    val rawName = descriptor?.displayName?.takeIf(String::isNotBlank) ?: resolvedId
    return "env: ${rawName.ellipsizeToTerminalWidth(20)}$statusSuffix"
}

internal fun environmentMenuOptionLabel(env: EnvironmentDescriptor): String {
    val name = env.displayName.ifBlank { env.environmentId.value }
    val os = when (env.osPlatform) {
        OsPlatform.Linux -> "Linux"
        OsPlatform.Macos -> "macOS"
        OsPlatform.Windows -> "Windows"
    }
    val status = when (env.status) {
        EnvironmentStatus.Online -> "Online"
        EnvironmentStatus.Offline -> "Offline"
        EnvironmentStatus.Revoked -> "Revoked"
    }
    return buildList {
        add(name)
        add(os)
        if (env.hostname.isNotBlank() && !name.contains(env.hostname)) add(env.hostname)
        add(status)
    }.joinToString(" · ")
}

private const val EnvironmentExpandedLabelMinimumColumns: Int = 72
