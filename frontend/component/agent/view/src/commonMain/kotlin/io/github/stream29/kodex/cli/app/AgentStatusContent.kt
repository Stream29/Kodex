package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.frontend.component.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.frontend.component.agent.contract.AgentViewModel
import io.github.stream29.kodex.frontend.component.requestuserinput.viewmodel.contract.RequestUserInputState
import io.github.stream29.kodex.frontend.component.agent.view.agent.AgentCompactControl
import io.github.stream29.kodex.frontend.component.agent.view.agent.AgentIdleControl
import io.github.stream29.kodex.frontend.component.agent.view.agent.canStopParkedAwait
import io.github.stream29.kodex.frontend.component.agent.view.agent.compactControls
import io.github.stream29.kodex.frontend.component.agent.view.agent.idleControls
import io.github.stream29.kodex.frontend.component.agent.view.agent.isCancelling
import io.github.stream29.kodex.frontend.component.agent.view.agent.label
import io.github.stream29.kodex.frontend.component.agent.view.agent.resumeIntent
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
    awaitingParentReply: Boolean,
    environment: EnvironmentDescriptor?,
    coreSync: AgentCoreSyncState?,
) {
    val pendingSnapshotIndex = viewModel.pendingSnapshotIndex.collectAsState().value
    val hasPendingAsk = viewModel.requestUserInput.state.collectAsState().value is RequestUserInputState.Pending
    val canStopParked = canStopParkedAwait(
        turnState = turnState,
        state = state.value,
        pendingSnapshotIndex = pendingSnapshotIndex,
        hasPendingAsk = hasPendingAsk,
    )
    val stoppable = turnState is TurnState.Active || canStopParked
    renderAgentRuntimeStatus(
        viewModel, turnState, if (!stoppable) state.idleControls() else emptyList(),
        viewModel.timelineCommandInProgress.collectAsState().value,
        settings, metrics, renderer, onBrowseWorkingDirectory, onOpenSettings, environment,
        coreSync ?: viewModel.coreSync.collectAsState().value,
        canStopParked = canStopParked,
        awaitingParentReply = awaitingParentReply,
        activeCompactControls = if (stoppable) state.compactControls(turnState, canStopParked) else emptyList(),
    )
}

@Composable
internal fun renderAgentRuntimeStatus(
    viewModel: AgentViewModel,
    turnState: TurnState,
    idleControls: List<AgentIdleControl>,
    timelineCommandInProgress: Boolean,
    settings: KodexAgentSettings,
    metrics: AgentStatusMetrics?,
    renderer: AgentStatusRenderer,
    onBrowseWorkingDirectory: () -> Unit,
    onOpenSettings: () -> Unit,
    environment: EnvironmentDescriptor?,
    coreSync: AgentCoreSyncState,
    awaitingParentReply: Boolean,
    canStopParked: Boolean = false,
    activeCompactControls: List<AgentCompactControl> = emptyList(),
) {
    val pending = viewModel.pendingWorkspace.collectAsState().value
    val resolvedEnvironmentId = (pending ?: settings.cwd).environmentId
    val descriptor = environment?.takeIf { it.environmentId.value == resolvedEnvironmentId }
    renderer.Frame(
        regular = {
            val ready = coreSync == AgentCoreSyncState.Ready
            if (ready) metrics?.let { renderer.Metrics(it) }
            if (awaitingParentReply) renderer.Text(AwaitingParentReplyLabel)
            if (turnState is TurnState.Active || canStopParked) {
                renderer.Action("Stop", ready && !turnState.isCancelling()) {
                    val liveTurn = viewModel.turnState.value
                    val liveCanStopLive = liveTurn is TurnState.Active && !liveTurn.isCancelling()
                    val liveCanStopParked = canStopParkedAwait(
                        turnState = liveTurn,
                        state = viewModel.state.value.value,
                        pendingSnapshotIndex = viewModel.pendingSnapshotIndex.value,
                        hasPendingAsk = viewModel.requestUserInput.state.value is RequestUserInputState.Pending,
                    )
                    if (viewModel.coreSync.value == AgentCoreSyncState.Ready &&
                        (liveCanStopLive || liveCanStopParked)
                    ) viewModel.cancel()
                }
                activeCompactControls.forEach { control ->
                    renderer.Action(control.label(), ready && !timelineCommandInProgress) {
                        if (viewModel.coreSync.value != AgentCoreSyncState.Ready ||
                            viewModel.timelineCommandInProgress.value
                        ) return@Action
                        viewModel.forceCompact(resume = control.resumeIntent())
                    }
                }
            } else {
                idleControls.forEach { control ->
                    renderer.Action(control.label(), ready && !timelineCommandInProgress) {
                        if (viewModel.coreSync.value != AgentCoreSyncState.Ready ||
                            viewModel.turnState.value != TurnState.NotActive ||
                            viewModel.timelineCommandInProgress.value ||
                            control !in viewModel.state.value.idleControls()
                        ) return@Action
                        when (control) {
                            AgentIdleControl.Resume -> viewModel.resume()
                            AgentIdleControl.Compact -> viewModel.forceCompact(resume = false)
                            AgentIdleControl.CompactAndResume -> viewModel.forceCompact(resume = true)
                        }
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
