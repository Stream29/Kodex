package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import com.jakewharton.mosaic.layout.background
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.Text as MosaicText
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfiguration
import io.github.stream29.kodex.cli.runtimeconfiguration.RuntimeConfigurationDropdowns
import io.github.stream29.kodex.cli.runtimeconfiguration.RuntimeConfigurationStatusItemsWithoutSpacing
import io.github.stream29.kodex.cli.runtimeconfiguration.runtimeConfigurationButtonWidths
import io.github.stream29.kodex.cli.agent.runtimeControl
import io.github.stream29.kodex.cli.agent.label
import io.github.stream29.kodex.cli.components.SessionButtonBackground
import io.github.stream29.kodex.cli.components.SessionButtonForeground
import io.github.stream29.kodex.cli.components.SettingsLabel
import io.github.stream29.kodex.cli.components.SettingsStatusButton
import io.github.stream29.kodex.cli.components.StatusBarLayout
import io.github.stream29.kodex.cli.components.TuiButton
import io.github.stream29.kodex.cli.components.TuiDropdownTrigger
import io.github.stream29.kodex.cli.components.TuiTheme
import io.github.stream29.kodex.cli.components.WorkingDirectoryStatusButton
import io.github.stream29.kodex.cli.components.buttonWidth
import io.github.stream29.kodex.cli.components.ellipsizeToTerminalWidth
import io.github.stream29.kodex.cli.components.statusBarLayoutPlan
import io.github.stream29.kodex.cli.components.statusBarWidth
import io.github.stream29.kodex.cli.components.workingDirectoryStatusLabel
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.env.protocol.BuiltInLocalEnvironmentIdValue
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.utils.terminaltext.terminalCellWidth

internal class MosaicAgentStatusRenderer(
    private val columns: Int,
    private val dropdowns: RuntimeConfigurationDropdowns,
) : AgentStatusRenderer {
    @Composable
    override fun Frame(regular: @Composable () -> Unit, settings: @Composable () -> Unit) {
        StatusBarLayout(columns = columns, regularContent = regular, settingsContent = settings)
    }

    @Composable
    override fun Text(value: String) { MosaicText(value) }

    @Composable
    override fun Action(label: String, enabled: Boolean, onClick: () -> Unit) {
        TuiButton(
            label = label,
            modifier = Modifier.background(SessionButtonBackground),
            color = SessionButtonForeground,
            enabled = enabled,
            onClick = onClick,
        )
    }

    @Composable
    override fun Configuration(viewModel: io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel) {
        RuntimeConfigurationStatusItemsWithoutSpacing(viewModel, dropdowns)
    }

    @Composable
    override fun Environment(environment: AgentEnvironmentStatus) {
        val label = agentEnvironmentBadgeText(environment, columns)
        val isWarning = environment.status == EnvironmentStatus.Offline ||
            environment.status == EnvironmentStatus.Revoked
        val colors = TuiTheme.colorScheme
        val bg = if (isWarning) colors.error else colors.secondaryContainer
        val fg = if (isWarning) colors.onError else colors.onSecondaryContainer
        MosaicText(
            value = " $label ",
            modifier = Modifier.background(bg),
            color = fg,
        )
    }

    @Composable
    override fun EnvironmentSelector(
        selectedEnvironmentId: String,
        environments: List<EnvironmentDescriptor>,
        onSelectEnvironment: (String) -> Unit,
    ) {
        TuiDropdownTrigger(
            dropdownState = dropdowns.environment,
            label = newSessionEnvironmentStatusLabel(selectedEnvironmentId, environments, columns),
            modifier = Modifier.background(SessionButtonBackground),
            color = SessionButtonForeground,
            enabled = environments.isNotEmpty(),
        )
    }

    @Composable
    override fun Directory(directory: kotlinx.io.files.Path, onBrowse: () -> Unit) {
        WorkingDirectoryStatusButton(columns, directory, enabled = true, onBrowse = onBrowse)
    }

    @Composable
    override fun Settings(onOpen: () -> Unit) { SettingsStatusButton(onOpen) }
}

internal fun agentEnvironmentBadgeText(
    environment: AgentEnvironmentStatus,
    columns: Int,
): String {
    val statusSuffix = when (environment.status) {
        EnvironmentStatus.Offline -> " (offline)"
        EnvironmentStatus.Revoked -> " (revoked)"
        EnvironmentStatus.Online, null -> ""
    }
    val name = if (columns < 72) {
        environment.environmentId.ellipsizeToTerminalWidth(12)
    } else {
        environment.displayName.ellipsizeToTerminalWidth(20)
    }
    return "env: $name$statusSuffix"
}

internal fun agentRuntimeStatusBarRows(
    columns: Int,
    state: AgentStateValue,
    running: Boolean,
    settings: KodexAgentSettings,
    tokenCount: Long?,
    environmentId: String = BuiltInLocalEnvironmentIdValue,
    environment: EnvironmentDescriptor? = null,
): Int {
    val resolvedEnvironmentId = environmentId.trim().ifEmpty { BuiltInLocalEnvironmentIdValue }
    val environmentStatus = AgentEnvironmentStatus(
        environmentId = resolvedEnvironmentId,
        displayName = environment?.displayName?.takeIf(String::isNotBlank) ?: resolvedEnvironmentId,
        status = environment?.status ?: if (resolvedEnvironmentId == BuiltInLocalEnvironmentIdValue) {
            EnvironmentStatus.Online
        } else {
            null
        },
    )
    val badgeWidth = " ${agentEnvironmentBadgeText(environmentStatus, columns)} ".terminalCellWidth()
    val configuration = RuntimeConfiguration(
        model = settings.model,
        reasoning = settings.reasoning.effort,
        tier = settings.serviceTier,
        requestUserInputMode = settings.requestUserInputMode,
    )
    val widths = buildList {
        tokenCount?.let { add("${it}t".terminalCellWidth()) }
        add(buttonWidth(state.runtimeControl(running).label()))
        if (compactVisible(running)) add(buttonWidth("Compact"))
        addAll(runtimeConfigurationButtonWidths(configuration))
        add(badgeWidth)
        add(buttonWidth(workingDirectoryStatusLabel(settings.cwd, columns)))
    }
    return statusBarLayoutPlan(
        width = statusBarWidth(columns),
        itemWidths = widths,
        settingsWidth = buttonWidth(SettingsLabel),
    ).rowCount
}
