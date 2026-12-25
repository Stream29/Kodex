package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.frontend.component.agent.contract.AgentCoreSyncState
import androidx.compose.runtime.Composable
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.frontend.component.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import kotlin.time.Duration

/** Text shared by the rendered status and its precomputed terminal row count. */
public const val AwaitingParentReplyLabel: String = "Awaiting parent reply"

/** Geometry and widgets only; the common composition owns control admission and commands. */
public interface AgentStatusRenderer {
    @Composable public fun Frame(regular: @Composable () -> Unit, settings: @Composable () -> Unit)
    @Composable public fun Text(value: String)
    @Composable public fun Metrics(metrics: AgentStatusMetrics) { Text(metrics.fullLabel()) }
    @Composable public fun Action(label: String, enabled: Boolean, onClick: () -> Unit)
    @Composable public fun Configuration(viewModel: RuntimeConfigurationViewModel, enabled: Boolean = true)
    @Composable public fun Workspace(
        environmentName: String?, directory: String, status: EnvironmentStatus?, enabled: Boolean, onBrowse: () -> Unit,
    )
    @Composable public fun Settings(onOpen: () -> Unit)
}

/** Borrows this exact Agent; unmounting never closes it or its configuration child. */
@Composable
public expect fun AgentRuntimeStatusContent(
    viewModel: AgentViewModel,
    state: AgentStateSnapshot,
    turnState: TurnState,
    settings: KodexAgentSettings,
    metrics: AgentStatusMetrics?,
    renderer: AgentStatusRenderer,
    onBrowseWorkingDirectory: () -> Unit,
    onOpenSettings: () -> Unit,
    awaitingParentReply: Boolean,
    environment: EnvironmentDescriptor? = viewModel.environment.value,
    coreSync: AgentCoreSyncState? = null,
): Unit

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
