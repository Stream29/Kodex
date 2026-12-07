package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import androidx.compose.runtime.Composable
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.formatWorkspaceDirectory
import io.github.stream29.kodex.rpc.models.AgentStateValue
import kotlinx.io.files.Path
import kotlin.time.Duration

/** Text shared by the rendered status and its precomputed terminal row count. */
public expect fun agentCoreSyncStatusLabel(sync: AgentCoreSyncState): String?

/** Read-only status bar snapshot of an Agent's bound execution environment. */
public data class AgentEnvironmentStatus(
    public val environmentId: String,
    public val displayName: String,
    public val status: EnvironmentStatus?,
)

/** Geometry and widgets only; the common composition owns control admission and commands. */
public interface AgentStatusRenderer {
    @Composable public fun Frame(regular: @Composable () -> Unit, settings: @Composable () -> Unit)
    @Composable public fun Text(value: String)
    @Composable public fun Metrics(metrics: AgentStatusMetrics) { Text(metrics.fullLabel()) }
    @Composable public fun Action(label: String, enabled: Boolean, onClick: () -> Unit)
    @Composable public fun Configuration(viewModel: RuntimeConfigurationViewModel)
    @Composable public fun Environment(environment: AgentEnvironmentStatus)
    @Composable public fun EnvironmentSelector(
        selectedEnvironmentId: String,
        environments: List<EnvironmentDescriptor>,
        onSelectEnvironment: (String) -> Unit,
    )
    @Composable public fun Directory(directory: String, onBrowse: () -> Unit)
    @Composable public fun Workspace(
        environmentName: String?, directory: String, status: EnvironmentStatus?, onBrowse: () -> Unit,
    ) {
        Directory(formatWorkspaceDirectory(environmentName, directory).ifBlank { "Select directory" }, onBrowse)
    }
    @Composable public fun Settings(onOpen: () -> Unit)
}

/** Borrows this exact Agent; unmounting never closes it or its configuration child. */
@Composable
public expect fun AgentRuntimeStatusContent(
    viewModel: AgentViewModel,
    state: AgentStateValue,
    running: Boolean,
    settings: KodexAgentSettings,
    metrics: AgentStatusMetrics?,
    renderer: AgentStatusRenderer,
    onBrowseWorkingDirectory: () -> Unit,
    onOpenSettings: () -> Unit,
    environmentId: String = viewModel.environmentId.value,
    environment: EnvironmentDescriptor? = viewModel.environment.value,
    coreSync: AgentCoreSyncState? = null,
): Unit

public expect fun compactVisible(running: Boolean): Boolean

public interface AgentHistorySeparatorRenderer {
    @Composable
    public fun Separator(label: String?, showScrollToLatest: Boolean, onScrollToLatest: () -> Unit)
}

@Composable
public expect fun AgentHistorySeparatorContent(
    liveDuration: Duration?,
    showScrollToLatest: Boolean,
    onScrollToLatest: () -> Unit,
    renderer: AgentHistorySeparatorRenderer,
): Unit

public expect fun liveTurnDurationLabel(duration: Duration): String
