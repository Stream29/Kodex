package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.cli.agent.AgentRuntimeControl
import io.github.stream29.kodex.cli.agent.label
import io.github.stream29.kodex.cli.agent.runtimeControls
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.UnknownEnvironmentLabel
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
    environment: EnvironmentDescriptor?,
    coreSync: AgentCoreSyncState?,
) {
    renderAgentRuntimeStatus(
        viewModel, state.runtimeControls(turnState), viewModel.timelineCommandInProgress.collectAsState().value,
        settings, metrics, renderer, onBrowseWorkingDirectory, onOpenSettings, environment,
        coreSync ?: viewModel.coreSync.collectAsState().value,
    )
}

@Composable
internal fun renderAgentRuntimeStatus(
    viewModel: AgentViewModel,
    actions: List<AgentRuntimeControl>,
    timelineCommandInProgress: Boolean,
    settings: KodexAgentSettings,
    metrics: AgentStatusMetrics?,
    renderer: AgentStatusRenderer,
    onBrowseWorkingDirectory: () -> Unit,
    onOpenSettings: () -> Unit,
    environment: EnvironmentDescriptor?,
    coreSync: AgentCoreSyncState,
) {
    val pending = viewModel.pendingWorkspace.collectAsState().value
    val resolvedEnvironmentId = (pending ?: settings.cwd).environmentId
    val descriptor = environment?.takeIf { it.environmentId.value == resolvedEnvironmentId }
    renderer.Frame(
        regular = {
            val ready = coreSync == AgentCoreSyncState.Ready
            if (ready) metrics?.let { renderer.Metrics(it) }
            actions.forEach { control ->
                renderer.Action(control.label(), ready && (control == AgentRuntimeControl.Stop || !timelineCommandInProgress)) {
                    if (viewModel.coreSync.value != AgentCoreSyncState.Ready ||
                        (control != AgentRuntimeControl.Stop && viewModel.timelineCommandInProgress.value)
                    ) return@Action
                    when (control) {
                        AgentRuntimeControl.Stop -> viewModel.cancel()
                        AgentRuntimeControl.ClearPending -> viewModel.clearPending()
                        AgentRuntimeControl.Resume -> viewModel.resume()
                        AgentRuntimeControl.Compact -> viewModel.forceCompact()
                    }
                }
            }
            renderer.Configuration(viewModel.runtimeConfiguration, ready)
            renderer.Workspace(
                descriptor?.displayName?.takeIf(String::isNotBlank) ?: UnknownEnvironmentLabel,
                pending?.path ?: settings.cwd.path,
                descriptor?.status,
                enabled = coreSync == AgentCoreSyncState.Ready,
            ) {
                if (viewModel.coreSync.value == AgentCoreSyncState.Ready) onBrowseWorkingDirectory()
            }
        },
        settings = { renderer.Settings(onOpenSettings) },
    )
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
