package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.app.agent.contract.AgentTimelineControlFeedback
import io.github.stream29.kodex.app.agent.contract.AgentTimelineControlKind
import io.github.stream29.kodex.app.agent.contract.AgentTimelineControlOutcome
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.cli.agent.AgentRuntimeControl
import io.github.stream29.kodex.cli.agent.label
import io.github.stream29.kodex.cli.agent.runtimeControls
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@Composable
public actual fun AgentRuntimeStatusContent(
    viewModel: AgentViewModel,
    state: AgentStateSnapshot,
    turnState: TurnState,
    settings: KodexAgentSettings,
    metrics: AgentStatusMetrics?,
    renderer: AgentStatusRenderer,
    onBrowseWorkingDirectory: () -> Unit,
    onOpenSettings: () -> Unit,
    environmentId: String,
    environment: EnvironmentDescriptor?,
    coreSync: AgentCoreSyncState?,
) {
    renderAgentRuntimeStatus(
        viewModel, state.runtimeControls(turnState), viewModel.timelineControlFeedback.collectAsState().value?.statusLabel(),
        settings, metrics, renderer, onBrowseWorkingDirectory, onOpenSettings, environmentId, environment,
        coreSync ?: viewModel.coreSync.collectAsState().value,
    )
}

@Composable
internal fun renderAgentRuntimeStatus(
    viewModel: AgentViewModel,
    actions: List<AgentRuntimeControl>,
    feedback: String?,
    settings: KodexAgentSettings,
    metrics: AgentStatusMetrics?,
    renderer: AgentStatusRenderer,
    onBrowseWorkingDirectory: () -> Unit,
    onOpenSettings: () -> Unit,
    environmentId: String,
    environment: EnvironmentDescriptor?,
    coreSync: AgentCoreSyncState,
) {
    val pending = viewModel.pendingWorkspace.collectAsState().value
    val resolvedEnvironmentId = pending?.environmentId ?: environmentId.trim()
    val descriptor = environment?.takeIf { it.environmentId.value == resolvedEnvironmentId }
    renderer.Frame(
        regular = {
            val reconnecting = agentCoreSyncStatusLabel(coreSync)
            if (reconnecting != null) renderer.Text(reconnecting)
            else metrics?.let { renderer.Metrics(it) }
            actions.forEach { control ->
                renderer.Action(control.label(), coreSync == AgentCoreSyncState.Ready) {
                    when (control) {
                        AgentRuntimeControl.Stop -> viewModel.cancel()
                        AgentRuntimeControl.ClearPending -> viewModel.clearPending()
                        AgentRuntimeControl.Resume -> viewModel.resume()
                        AgentRuntimeControl.Compact -> viewModel.forceCompact()
                    }
                }
            }
            feedback?.let { renderer.Text(it) }
            renderer.Configuration(viewModel.runtimeConfiguration)
            renderer.Workspace(descriptor?.displayName ?: pending?.environmentId,
                pending?.path ?: settings.cwd.path, descriptor?.status, onBrowseWorkingDirectory)
        },
        settings = { renderer.Settings(onOpenSettings) },
    )
}

public actual fun agentCoreSyncStatusLabel(sync: AgentCoreSyncState): String? = when (sync) {
    AgentCoreSyncState.Reconnecting -> "Reconnecting…"
    AgentCoreSyncState.Busy -> "Backend busy; reconnecting…"
    AgentCoreSyncState.Ready -> null
}

internal fun AgentTimelineControlFeedback.statusLabel(): String? {
    val action = when (kind) {
        AgentTimelineControlKind.Revert -> "Revert"
        AgentTimelineControlKind.ClearPending -> "Clear pending"
        AgentTimelineControlKind.Compact -> "Compact"
    }
    return when (this) {
        is AgentTimelineControlFeedback.Accepted -> "$action submitted."
        is AgentTimelineControlFeedback.Settled -> when (val result = outcome) {
            is AgentTimelineControlOutcome.Applied -> null
            is AgentTimelineControlOutcome.Rejected -> "$action rejected: ${result.error.message}"
            AgentTimelineControlOutcome.Unknown -> "$action outcome unknown."
        }
    }
}

@Composable
public actual fun AgentHistorySeparatorContent(
    liveDuration: Duration?,
    showScrollToLatest: Boolean,
    onScrollToLatest: () -> Unit,
    renderer: AgentHistorySeparatorRenderer,
) {
    renderer.Separator(liveDuration?.let(::liveTurnDurationLabel), showScrollToLatest, onScrollToLatest)
}

public actual fun liveTurnDurationLabel(duration: Duration): String = "Worked for ${duration.roundToSeconds()}"

internal fun Duration.roundToSeconds(): Duration {
    if (!isFinite()) return this
    val truncatedSeconds = inWholeSeconds
    val remainder = this - truncatedSeconds.seconds
    val roundedSeconds = when {
        remainder >= 500.milliseconds -> truncatedSeconds + 1
        remainder <= (-500).milliseconds -> truncatedSeconds - 1
        else -> truncatedSeconds
    }
    return roundedSeconds.seconds
}
