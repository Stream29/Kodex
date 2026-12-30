package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.key
import com.jakewharton.mosaic.layout.background
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.Text as MosaicText
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.frontend.component.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationState
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuControl
import io.github.stream29.kodex.app.tui.renderer.runtimeconfiguration.RuntimeConfigurationDropdowns
import io.github.stream29.kodex.app.tui.renderer.runtimeconfiguration.RuntimeConfigurationStatusItemsWithoutSpacing
import io.github.stream29.kodex.app.tui.renderer.runtimeconfiguration.runtimeConfigurationButtonWidths
import io.github.stream29.kodex.frontend.component.agent.view.agent.AgentCompactControl
import io.github.stream29.kodex.frontend.component.agent.view.agent.AgentIdleControl
import io.github.stream29.kodex.frontend.component.agent.view.agent.label
import io.github.stream29.kodex.app.tui.components.SessionButtonBackground
import io.github.stream29.kodex.app.tui.components.SessionButtonForeground
import io.github.stream29.kodex.app.tui.components.SettingsLabel
import io.github.stream29.kodex.app.tui.components.StatusBarLayout
import io.github.stream29.kodex.app.tui.components.TuiButton
import io.github.stream29.kodex.app.tui.components.TuiTheme
import io.github.stream29.kodex.app.tui.components.buttonWidth
import io.github.stream29.kodex.app.tui.components.ellipsizeToTerminalWidth
import io.github.stream29.kodex.app.tui.components.statusBarLayoutPlan
import io.github.stream29.kodex.app.tui.components.statusBarWidth
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.UnknownEnvironmentLabel
import io.github.stream29.kodex.frontend.component.pathpicker.view.workingdirectory.workspaceDirectoryButtonLabel
import io.github.stream29.kodex.utils.terminaltext.takeLastFittingTerminalWidth
import io.github.stream29.kodex.utils.terminaltext.terminalCellWidth

internal const val SessionConfigLabel = "Session config"
internal val LocalStatusMetricsFollowingWidths = compositionLocalOf<List<Int>> { emptyList() }
internal class MosaicAgentStatusRenderer(
    private val columns: Int,
    private val dropdowns: RuntimeConfigurationDropdowns,
    private val settingsLabel: String = SettingsLabel,
    private val settingsEnabled: Boolean = true,
    private val runtimeControlsOwner: io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel? = null,
    private val runtimeControls: List<RuntimeMenuControl>? = null,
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
            metrics, statusBarWidth(columns), LocalStatusMetricsFollowingWidths.current, buttonWidth(settingsLabel),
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
        if (runtimeControls != null && (runtimeControlsOwner == null || runtimeControlsOwner === viewModel)) {
            key(viewModel) {
                RuntimeConfigurationStatusItemsWithoutSpacing(
                    controls = runtimeControls,
                    dropdowns = dropdowns,
                    enabled = enabled,
                )
            }
        } else {
            RuntimeConfigurationStatusItemsWithoutSpacing(
                viewModel = viewModel,
                dropdowns = dropdowns,
                enabled = enabled,
            )
        }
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
    override fun Settings(onOpen: () -> Unit) { Action(settingsLabel, settingsEnabled, onOpen) }
}

internal fun statusMetricsFollowingWidths(
    columns: Int,
    awaitingParentReply: Boolean,
    turnState: TurnState,
    idleControls: List<AgentIdleControl>,
    canStopParked: Boolean,
): List<Int> = buildList {
    if (awaitingParentReply) {
        val rendered = statusBarSingleLineText(AwaitingParentReplyLabel, statusBarWidth(columns))
        if (rendered.isNotEmpty()) add(rendered.terminalCellWidth())
    }
    if (turnState is TurnState.Active || canStopParked) {
        add(buttonWidth("Stop"))
        add(buttonWidth(AgentCompactControl.CompactPreserve.label()))
    } else idleControls.forEach { add(buttonWidth(it.label())) }
}

/** Reserve the reply label, actions and Settings before choosing the metrics format. */
internal fun terminalStatusMetricsLabel(
    metrics: AgentStatusMetrics,
    width: Int,
    followingWidths: List<Int>,
    settingsWidth: Int,
): String {
    // One cell separates the metric from each neighboring control. Below this budget,
    // retain a one-cell fallback and let the Agent footer wrap / the ACP footer scroll.
    val budget = (width - settingsWidth - 1 - followingWidths.sumOf { it + 1 }).coerceAtLeast(1)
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
    awaitingParentReply: Boolean,
    turnState: TurnState,
    idleControls: List<AgentIdleControl>,
    settings: KodexAgentSettings,
    metrics: AgentStatusMetrics?,
    environmentId: String = "",
    environment: EnvironmentDescriptor? = null,
    coreSync: AgentCoreSyncState = AgentCoreSyncState.Ready,
    runtimeState: RuntimeConfigurationState? = null,
    runtimeControls: List<RuntimeMenuControl>? = null,
    pendingWorkspace: io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd? = null,
    canStopParked: Boolean = false,
): Int {
    val resolvedEnvironmentId = (pendingWorkspace ?: settings.cwd).environmentId
    val width = statusBarWidth(columns)
    val settingsWidth = buttonWidth(SessionConfigLabel)
    val descriptor = environment?.takeIf { it.environmentId.value == resolvedEnvironmentId }
    val configurationWidths = when {
        runtimeControls != null -> runtimeConfigurationButtonWidths(runtimeControls)
        runtimeState != null -> runtimeConfigurationButtonWidths(runtimeState)
        else -> runtimeConfigurationButtonWidths(settings)
    }
    val followingWidths = statusMetricsFollowingWidths(columns, awaitingParentReply, turnState, idleControls, canStopParked)
    val widths = buildList {
        if (coreSync == AgentCoreSyncState.Ready) {
            metrics?.let {
                val label = terminalStatusMetricsLabel(it, width, followingWidths, settingsWidth)
                if (label.isNotEmpty()) add(label.terminalCellWidth())
            }
        }
        addAll(followingWidths)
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
