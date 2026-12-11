package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import com.jakewharton.mosaic.layout.background
import com.jakewharton.mosaic.layout.heightIn
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.Box
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Text as MosaicText
import com.jakewharton.mosaic.ui.TextStyle
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.app.agent.contract.AgentWorkspaceSyncState
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationState
import io.github.stream29.kodex.app.settings.contract.ExecutionUnavailableReason
import io.github.stream29.kodex.cli.runtimeconfiguration.RuntimeConfigurationDropdowns
import io.github.stream29.kodex.cli.runtimeconfiguration.RuntimeConfigurationStatusItemsWithoutSpacing
import io.github.stream29.kodex.cli.runtimeconfiguration.runtimeConfigurationButtonWidths
import io.github.stream29.kodex.cli.runtimeconfiguration.withExecutionUnavailable
import io.github.stream29.kodex.cli.agent.AgentRuntimeControl
import io.github.stream29.kodex.cli.agent.label
import io.github.stream29.kodex.cli.agent.runtimeControls
import io.github.stream29.kodex.cli.components.SessionButtonBackground
import io.github.stream29.kodex.cli.components.SessionButtonForeground
import io.github.stream29.kodex.cli.components.SettingsLabel
import io.github.stream29.kodex.cli.components.SettingsStatusButton
import io.github.stream29.kodex.cli.components.StatusBarLayout
import io.github.stream29.kodex.cli.components.TuiButton
import io.github.stream29.kodex.cli.components.TuiTheme
import io.github.stream29.kodex.cli.components.TuiDialog
import io.github.stream29.kodex.cli.components.rememberScrollState
import io.github.stream29.kodex.cli.components.verticalScroll
import io.github.stream29.kodex.cli.components.wrapToTerminalWidth
import io.github.stream29.kodex.cli.components.WorkingDirectoryStatusButton
import io.github.stream29.kodex.cli.components.buttonWidth
import io.github.stream29.kodex.cli.components.ellipsizeToTerminalWidth
import io.github.stream29.kodex.cli.components.statusBarLayoutPlan
import io.github.stream29.kodex.cli.components.statusBarWidth
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.cli.workingdirectory.workspaceDirectoryButtonLabel
import io.github.stream29.kodex.utils.terminaltext.takeLastFittingTerminalWidth
import io.github.stream29.kodex.utils.terminaltext.terminalCellWidth

internal val LocalStatusMetricsActionWidths = compositionLocalOf<List<Int>> { emptyList() }
private val LocalOpenWorkspaceDiagnostic = compositionLocalOf<() -> Unit> { {} }

internal class MosaicAgentStatusRenderer(
    private val columns: Int,
    private val dropdowns: RuntimeConfigurationDropdowns,
    private val workspaceSyncState: AgentWorkspaceSyncState = AgentWorkspaceSyncState.Synced,
    private val onRetryWorkspaceSync: () -> Unit = {},
    private val executionUnavailable: ExecutionUnavailableReason? = null,
    private val rows: Int = 16,
) : AgentStatusRenderer {
    @Composable
    override fun Frame(regular: @Composable () -> Unit, settings: @Composable () -> Unit) {
        val details = (workspaceSyncState as? AgentWorkspaceSyncState.Unsynced)?.detail
        val showing = remember(details) { mutableStateOf(false) }
        Box {
            CompositionLocalProvider(LocalOpenWorkspaceDiagnostic provides { showing.value = true }) {
                StatusBarLayout(columns = columns, regularContent = regular, settingsContent = settings)
            }
            if (showing.value && details != null) {
                val width = columns.coerceIn(1, 96)
                val close = { showing.value = false }
                val colors = TuiTheme.colorScheme
                TuiDialog(onDismissRequest = close, modifier = Modifier.width(width).background(colors.surfaceContainer)) {
                    Column {
                        MosaicText("Workspace sync failure", color = colors.error)
                        Column(Modifier.heightIn(max = (rows / 2).coerceAtLeast(1)).verticalScroll(rememberScrollState())) {
                            details.wrapToTerminalWidth(width).forEach { MosaicText(it, color = colors.onSurface) }
                        }
                        TuiButton("Close", autoFocus = true, onClick = close)
                    }
                }
            }
        }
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
    override fun Configuration(viewModel: io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel) {
        RuntimeConfigurationStatusItemsWithoutSpacing(
            viewModel = viewModel,
            dropdowns = dropdowns,
            executionUnavailable = executionUnavailable,
        )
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
    ) = Unit // The draft chooses its target only inside Workspace.

    @Composable
    override fun Directory(directory: String, onBrowse: () -> Unit) {
        val browseEnabled = workspaceSyncState is AgentWorkspaceSyncState.Synced
        WorkingDirectoryStatusButton(
            columns = columns,
            workingDirectory = directory,
            enabled = browseEnabled,
            onBrowse = { if (browseEnabled) onBrowse() },
        )
    }

    @Composable
    override fun Workspace(
        environmentName: String?, directory: String, status: EnvironmentStatus?, onBrowse: () -> Unit,
    ) {
        val syncState = workspaceSyncState
        val browseEnabled = syncState is AgentWorkspaceSyncState.Synced
        val warning = status == EnvironmentStatus.Offline ||
            status == EnvironmentStatus.Revoked ||
            syncState is AgentWorkspaceSyncState.Unsynced
        val colors = TuiTheme.colorScheme
        TuiButton(
            label = workspaceButtonLabel(environmentName, directory, columns),
            modifier = Modifier.background(if (warning) colors.error else SessionButtonBackground),
            color = if (warning) colors.onError else SessionButtonForeground,
            enabled = browseEnabled,
            onClick = { if (browseEnabled) onBrowse() },
        )
        when (syncState) {
            AgentWorkspaceSyncState.Synced -> Unit
            AgentWorkspaceSyncState.Refreshing -> {
                workspaceSyncStatusLabel(syncState, columns)?.let { label ->
                    MosaicText(
                        value = label,
                        color = colors.onSurfaceVariant,
                        textStyle = TextStyle.Dim,
                    )
                }
            }
            is AgentWorkspaceSyncState.Unsynced -> {
                workspaceSyncStatusLabel(syncState, columns)?.let { label ->
                    TuiButton(
                        label = label.trim(),
                        modifier = Modifier.background(colors.error),
                        color = colors.onError,
                        onClick = LocalOpenWorkspaceDiagnostic.current,
                    )
                }
                TuiButton(
                    label = WorkspaceSyncRetryLabel,
                    modifier = Modifier.background(SessionButtonBackground),
                    color = SessionButtonForeground,
                    enabled = true,
                    onClick = onRetryWorkspaceSync,
                )
            }
        }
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
        EnvironmentStatus.Online -> ""
        null -> " (unknown)"
    }
    val name = if (columns < 72) {
        environment.environmentId.ellipsizeToTerminalWidth(12)
    } else {
        environment.displayName.ellipsizeToTerminalWidth(20)
    }
    return "env: $name$statusSuffix"
}

internal fun agentStatusActionWidths(actions: List<AgentRuntimeControl>): List<Int> =
    actions.map { buttonWidth(it.label()) }

internal fun agentStatusActionWidths(state: AgentStateSnapshot, turnState: TurnState): List<Int> =
    agentStatusActionWidths(state.runtimeControls(turnState))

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
    workspaceSyncState: AgentWorkspaceSyncState = AgentWorkspaceSyncState.Synced,
    coreSync: AgentCoreSyncState = AgentCoreSyncState.Ready,
    runtimeState: RuntimeConfigurationState? = null,
    executionUnavailable: ExecutionUnavailableReason? = null,
    pendingWorkspace: io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd? = null,
    timelineControlFeedback: String? = null,
): Int = agentRuntimeStatusBarRows(
    columns = columns,
    actions = state.runtimeControls(turnState),
    settings = settings,
    metrics = metrics,
    environmentId = environmentId,
    environment = environment,
    workspaceSyncState = workspaceSyncState,
    coreSync = coreSync,
    runtimeState = runtimeState,
    executionUnavailable = executionUnavailable,
    pendingWorkspace = pendingWorkspace,
    timelineControlFeedback = timelineControlFeedback,
)

internal fun agentRuntimeStatusBarRows(
    columns: Int,
    actions: List<AgentRuntimeControl>,
    settings: KodexAgentSettings,
    metrics: AgentStatusMetrics?,
    environmentId: String = "",
    environment: EnvironmentDescriptor? = null,
    workspaceSyncState: AgentWorkspaceSyncState = AgentWorkspaceSyncState.Synced,
    coreSync: AgentCoreSyncState = AgentCoreSyncState.Ready,
    runtimeState: RuntimeConfigurationState? = null,
    executionUnavailable: ExecutionUnavailableReason? = null,
    pendingWorkspace: io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd? = null,
    timelineControlFeedback: String? = null,
): Int {
    val resolvedEnvironmentId = pendingWorkspace?.environmentId ?: environmentId.trim()
    val width = statusBarWidth(columns)
    val settingsWidth = buttonWidth(SettingsLabel)
    val descriptor = environment?.takeIf { it.environmentId.value == resolvedEnvironmentId }
    val configurationWidths = if (runtimeState != null) {
        runtimeConfigurationButtonWidths(runtimeState.withExecutionUnavailable(executionUnavailable))
    } else {
        runtimeConfigurationButtonWidths(settings)
    }
    val actionWidths = agentStatusActionWidths(actions)
    val widths = buildList {
        val reconnecting = agentCoreSyncStatusLabel(coreSync)
        if (reconnecting != null) {
            val label = statusBarSingleLineText(reconnecting, width)
            if (label.isNotEmpty()) add(label.terminalCellWidth())
        } else {
            metrics?.let {
                val label = terminalStatusMetricsLabel(it, width, actionWidths, settingsWidth)
                if (label.isNotEmpty()) add(label.terminalCellWidth())
            }
        }
        addAll(actionWidths)
        timelineControlFeedback?.let {
            val label = statusBarSingleLineText(it, width)
            if (label.isNotEmpty()) add(label.terminalCellWidth())
        }
        addAll(configurationWidths)
        add(
            buttonWidth(
                workspaceButtonLabel(
                    descriptor?.displayName ?: pendingWorkspace?.environmentId,
                    pendingWorkspace?.path ?: settings.cwd.path,
                    columns,
                ),
            ),
        )
        workspaceSyncStatusLabel(workspaceSyncState, columns)?.let { label ->
            add(if (workspaceSyncState is AgentWorkspaceSyncState.Unsynced) buttonWidth(label.trim()) else label.terminalCellWidth())
        }
        if (workspaceSyncState is AgentWorkspaceSyncState.Unsynced) {
            add(buttonWidth(WorkspaceSyncRetryLabel))
        }
    }
    return statusBarLayoutPlan(
        width = width,
        itemWidths = widths,
        settingsWidth = settingsWidth,
    ).rowCount
}

private fun statusBarSingleLineText(value: String, width: Int): String =
    value.replace('\r', ' ').replace('\n', ' ').ellipsizeToTerminalWidth(width)

internal const val WorkspaceSyncRetryLabel: String = "Retry"

internal fun workspaceSyncStatusLabel(
    syncState: AgentWorkspaceSyncState,
    columns: Int,
): String? {
    val maximum = statusBarWidth(columns)
    return when (syncState) {
        AgentWorkspaceSyncState.Synced -> null
        AgentWorkspaceSyncState.Refreshing ->
            "Syncing workspace...".ellipsizeToTerminalWidth(maximum)
        is AgentWorkspaceSyncState.Unsynced -> {
            val metadata = buildList {
                syncState.errorCode.sanitizeStatusToken()?.let(::add)
                syncState.requestId.sanitizeStatusToken()?.let(::add)
            }
            val core = if (metadata.isEmpty()) {
                "Workspace unsynced"
            } else {
                "Workspace unsynced (${metadata.joinToString(", ")})"
            }
            if (maximum <= 2) {
                core.ellipsizeToTerminalWidth(maximum)
            } else {
                " ${core.ellipsizeToTerminalWidth(maximum - 2)} "
            }
        }
    }
}

private fun String?.sanitizeStatusToken(): String? =
    this?.replace(Regex("\\s+"), " ")?.trim()?.takeIf(String::isNotBlank)

internal fun workspaceButtonLabel(environmentName: String?, directory: String, columns: Int): String {
    val workspace = workspaceDirectoryButtonLabel(environmentName, directory)
    val maximum = (statusBarWidth(columns) - buttonWidth("")).coerceAtLeast(1)
    if (workspace.isBlank() || maximum <= 4) return "cwd".ellipsizeToTerminalWidth(maximum)
    if (workspace.terminalCellWidth() <= maximum) return workspace
    val name = environmentName?.takeIf(String::isNotBlank).orEmpty()
    val prefix = if (name.isEmpty()) "" else name.ellipsizeToTerminalWidth((maximum / 2).coerceAtLeast(1)) + ":"
    return prefix + "…" + directory.takeLastFittingTerminalWidth(maximum - prefix.terminalCellWidth() - 1)
}
