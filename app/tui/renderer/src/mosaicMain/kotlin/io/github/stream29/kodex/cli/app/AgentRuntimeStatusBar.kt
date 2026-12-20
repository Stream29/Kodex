package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import com.jakewharton.mosaic.layout.background
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.Text as MosaicText
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationState
import io.github.stream29.kodex.app.settings.contract.ExecutionUnavailableReason
import io.github.stream29.kodex.cli.runtimeconfiguration.RuntimeConfigurationDropdowns
import io.github.stream29.kodex.cli.runtimeconfiguration.RuntimeConfigurationStatusItemsWithoutSpacing
import io.github.stream29.kodex.cli.runtimeconfiguration.runtimeConfigurationButtonWidths
import io.github.stream29.kodex.cli.runtimeconfiguration.withExecutionUnavailable
import io.github.stream29.kodex.cli.agent.AgentIdleControl
import io.github.stream29.kodex.cli.agent.idleControls
import io.github.stream29.kodex.cli.agent.label
import io.github.stream29.kodex.cli.components.SessionButtonBackground
import io.github.stream29.kodex.cli.components.SessionButtonForeground
import io.github.stream29.kodex.cli.components.SettingsLabel
import io.github.stream29.kodex.cli.components.SettingsStatusButton
import io.github.stream29.kodex.cli.components.StatusBarLayout
import io.github.stream29.kodex.cli.components.TuiButton
import io.github.stream29.kodex.cli.components.TuiTheme
import io.github.stream29.kodex.cli.components.buttonWidth
import io.github.stream29.kodex.cli.components.ellipsizeToTerminalWidth
import io.github.stream29.kodex.cli.components.statusBarLayoutPlan
import io.github.stream29.kodex.cli.components.statusBarWidth
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.UnknownEnvironmentLabel
import io.github.stream29.kodex.cli.workingdirectory.workspaceDirectoryButtonLabel
import io.github.stream29.kodex.utils.terminaltext.takeLastFittingTerminalWidth
import io.github.stream29.kodex.utils.terminaltext.terminalCellWidth

internal val LocalStatusMetricsActionWidths = compositionLocalOf<List<Int>> { emptyList() }
internal class MosaicAgentStatusRenderer(
    private val columns: Int,
    private val dropdowns: RuntimeConfigurationDropdowns,
    private val executionUnavailable: ExecutionUnavailableReason? = null,
) : AgentStatusRenderer {
    @Composable
    override fun Frame(regular: @Composable () -> Unit, settings: @Composable () -> Unit) {
        StatusBarLayout(columns = columns, regularContent = regular, settingsContent = settings)
    }

    @Composable
    override fun Text(value: String) {
        val rendered = statusBarSingleLineText(value, statusBarWidth(columns))
        if (rendered.isNotEmpty()) MosaicText(rendered)
    }

    @Composable
    override fun Metrics(metrics: AgentStatusMetrics) {
        val label = terminalStatusMetricsLabel(
            metrics, statusBarWidth(columns), LocalStatusMetricsActionWidths.current, buttonWidth(SettingsLabel),
        )
        if (label.isNotEmpty()) MosaicText(label)
    }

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
    override fun Configuration(
        viewModel: io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel,
        enabled: Boolean,
    ) {
        RuntimeConfigurationStatusItemsWithoutSpacing(
            viewModel = viewModel,
            dropdowns = dropdowns,
            enabled = enabled,
            executionUnavailable = executionUnavailable,
        )
    }

    @Composable
    override fun Workspace(
        environmentName: String?, directory: String, status: EnvironmentStatus?, enabled: Boolean, onBrowse: () -> Unit,
    ) {
        val warning = status == EnvironmentStatus.Offline ||
            status == EnvironmentStatus.Revoked
        val colors = TuiTheme.colorScheme
        TuiButton(
            label = workspaceButtonLabel(environmentName, directory, columns),
            modifier = Modifier.background(if (warning) colors.error else SessionButtonBackground),
            color = if (warning) colors.onError else SessionButtonForeground,
            enabled = enabled,
            onClick = onBrowse,
        )
    }

    @Composable
    override fun Settings(onOpen: () -> Unit) { SettingsStatusButton(onOpen) }
}

internal fun agentStatusActionWidths(
    turnState: TurnState,
    idleControls: List<AgentIdleControl>,
    canStopParked: Boolean = false,
): List<Int> =
    if (turnState is TurnState.Active || canStopParked) listOf(buttonWidth("Stop")) else idleControls.map { buttonWidth(it.label()) }

/** Preserve space for the actions and Settings before selecting the longest fitting metrics label. */
internal fun terminalStatusMetricsLabel(
    metrics: AgentStatusMetrics,
    width: Int,
    actionWidths: List<Int>,
    settingsWidth: Int,
): String {
    // One cell separates the metric from each neighboring control. Below this budget,
    // retain a one-cell fallback and let the Agent footer wrap / the ACP footer scroll.
    val budget = (width - settingsWidth - 1 - actionWidths.sumOf { it + 1 }).coerceAtLeast(1)
    var shortest = ""
    for (format in AgentStatusMetricsFormat.entries) {
        val label = metrics.label(format)
        if (label.isEmpty()) continue
        if (label.terminalCellWidth() <= budget) return label
        shortest = label
    }
    return shortest.ellipsizeToTerminalWidth(budget)
}

internal fun agentRuntimeStatusBarRows(
    columns: Int,
    state: AgentStateSnapshot,
    turnState: TurnState,
    settings: KodexAgentSettings,
    metrics: AgentStatusMetrics?,
    environmentId: String = "",
    environment: EnvironmentDescriptor? = null,
    coreSync: AgentCoreSyncState = AgentCoreSyncState.Ready,
    runtimeState: RuntimeConfigurationState? = null,
    executionUnavailable: ExecutionUnavailableReason? = null,
    pendingWorkspace: io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd? = null,
    canStopParked: Boolean = false,
): Int = agentRuntimeStatusBarRows(
    columns = columns,
    turnState = turnState,
    idleControls = if (turnState == TurnState.NotActive && !canStopParked) state.idleControls() else emptyList(),
    settings = settings,
    metrics = metrics,
    environmentId = environmentId,
    environment = environment,
    coreSync = coreSync,
    runtimeState = runtimeState,
    executionUnavailable = executionUnavailable,
    pendingWorkspace = pendingWorkspace,
    canStopParked = canStopParked,
)

internal fun agentRuntimeStatusBarRows(
    columns: Int,
    turnState: TurnState,
    idleControls: List<AgentIdleControl>,
    settings: KodexAgentSettings,
    metrics: AgentStatusMetrics?,
    environmentId: String = "",
    environment: EnvironmentDescriptor? = null,
    coreSync: AgentCoreSyncState = AgentCoreSyncState.Ready,
    runtimeState: RuntimeConfigurationState? = null,
    executionUnavailable: ExecutionUnavailableReason? = null,
    pendingWorkspace: io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd? = null,
    canStopParked: Boolean = false,
): Int {
    val resolvedEnvironmentId = (pendingWorkspace ?: settings.cwd).environmentId
    val width = statusBarWidth(columns)
    val settingsWidth = buttonWidth(SettingsLabel)
    val descriptor = environment?.takeIf { it.environmentId.value == resolvedEnvironmentId }
    val configurationWidths = if (runtimeState != null) {
        runtimeConfigurationButtonWidths(runtimeState.withExecutionUnavailable(executionUnavailable))
    } else {
        runtimeConfigurationButtonWidths(settings)
    }
    val actionWidths = agentStatusActionWidths(turnState, idleControls, canStopParked)
    val widths = buildList {
        if (coreSync == AgentCoreSyncState.Ready) {
            metrics?.let {
                val label = terminalStatusMetricsLabel(it, width, actionWidths, settingsWidth)
                if (label.isNotEmpty()) add(label.terminalCellWidth())
            }
        }
        addAll(actionWidths)
        addAll(configurationWidths)
        add(
            buttonWidth(
                workspaceButtonLabel(
                    descriptor?.displayName?.takeIf(String::isNotBlank) ?: UnknownEnvironmentLabel,
                    pendingWorkspace?.path ?: settings.cwd.path,
                    columns,
                ),
            ),
        )
    }
    return statusBarLayoutPlan(
        width = width,
        itemWidths = widths,
        settingsWidth = settingsWidth,
    ).rowCount
}

private fun statusBarSingleLineText(value: String, width: Int): String =
    value.replace('\r', ' ').replace('\n', ' ').ellipsizeToTerminalWidth(width)

internal fun workspaceButtonLabel(environmentName: String?, directory: String, columns: Int): String {
    val workspace = workspaceDirectoryButtonLabel(environmentName, directory)
    val maximum = (statusBarWidth(columns) - buttonWidth("")).coerceAtLeast(1)
    if (workspace.isBlank() || maximum <= 4) return "cwd".ellipsizeToTerminalWidth(maximum)
    if (workspace.terminalCellWidth() <= maximum) return workspace
    val name = environmentName?.takeIf(String::isNotBlank).orEmpty()
    val prefix = if (name.isEmpty()) "" else name.ellipsizeToTerminalWidth((maximum / 2).coerceAtLeast(1)) + ":"
    return prefix + "…" + directory.takeLastFittingTerminalWidth(maximum - prefix.terminalCellWidth() - 1)
}
