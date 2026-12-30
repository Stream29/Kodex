package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.*
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.frontend.component.agent.contract.*
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.requestuserinput.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.history.view.LocalHistoryCwd
import io.github.stream29.kodex.frontend.component.agent.view.agent.canStopParkedAwait
import io.github.stream29.kodex.frontend.component.agent.view.agent.compactControls
import io.github.stream29.kodex.frontend.component.agent.view.agent.idleControls
import io.github.stream29.kodex.frontend.component.agent.view.agent.AgentPageAskSession
import io.github.stream29.kodex.frontend.component.agent.view.agent.LocalAgentPageAskSession
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.rpc.models.AgentStateValue

public actual fun canEditHistory(
    coreSync: AgentCoreSyncState, turnState: TurnState, state: AgentStateValue,
): Boolean = io.github.stream29.kodex.frontend.component.agent.contract.canEditHistory(coreSync, turnState, state)

@Composable
public actual fun AgentPageContent(
    viewModel: AgentViewModel,
    newLineKey: NewLineKey,
    renderer: AgentPageRenderer,
    onBrowseWorkingDirectory: () -> Unit,
    onOpenSettings: () -> Unit,
    awaitingParentReply: Boolean,
) {
    key(AgentPageOwnerKey(viewModel)) {
        val state = viewModel.state.collectAsState().value
        val coreSync = viewModel.coreSync.collectAsState().value
        val coreReady = coreSync == AgentCoreSyncState.Ready
        val turnState = viewModel.turnState.collectAsState().value
        val timelineCommandInProgress = viewModel.timelineCommandInProgress.collectAsState().value
        val pendingSteer = viewModel.pendingSteer.collectAsState().value
        val pendingRequest = viewModel.requestUserInput.state.collectAsState().value as? RequestUserInputState.Pending
        val pendingSnapshotIndex = viewModel.pendingSnapshotIndex.collectAsState().value
        val canStopParked = canStopParkedAwait(
            turnState = turnState,
            state = state.value,
            pendingSnapshotIndex = pendingSnapshotIndex,
            hasPendingAsk = pendingRequest != null,
        )
        val stoppable = turnState is TurnState.Active || canStopParked
        val idleControls = if (!stoppable) state.idleControls() else emptyList()
        val activeCompactControls = if (stoppable) state.compactControls(turnState, canStopParked) else emptyList()
        val settings = viewModel.settings.collectAsState().value
        val pendingWorkspace = viewModel.pendingWorkspace.collectAsState().value
        val workspaceSnapshot = pendingWorkspace ?: settings.cwd
        val tokenCount = viewModel.tokenCount.collectAsState().value
        val llmRequestMeta = viewModel.llmRequestMeta.collectAsState().value
        val providerCatalog = viewModel.providerCatalog.collectAsState().value
        val latestResponseTpsSample = viewModel.latestResponseTpsSample.collectAsState().value
        val metrics = remember(tokenCount, llmRequestMeta, settings.runner, providerCatalog, latestResponseTpsSample) {
            agentPageStatusMetrics(tokenCount, settings.runner, latestResponseTpsSample, llmRequestMeta, providerCatalog)
        }
        val composer = viewModel.composer.state.collectAsState().value
        val duration = viewModel.history.activeTurnDuration.collectAsState().value
        val followsLatest = viewModel.history.followsLatest.collectAsState().value
        val environmentId = workspaceSnapshot.environmentId
        val effectiveSettings = if (workspaceSnapshot != settings.cwd) {
            settings.copy(cwd = workspaceSnapshot)
        } else {
            settings
        }
        val environment = viewModel.environment.collectAsState().value
        val inputs = AgentPageMeasureInputs(
            composer = composer,
            pendingSteer = pendingSteer,
            turnState = turnState,
            idleControls = idleControls,
            settings = effectiveSettings,
            statusMetrics = metrics,
            pendingToolPanelCount = if (pendingRequest != null) 1 else 0,
            environmentId = environmentId,
            environment = environment,
            coreSync = coreSync,
            providerSelectionRequired = pendingWorkspace != null,
            timelineCommandInProgress = timelineCommandInProgress,
            canStopParked = canStopParked,
            awaitingParentReply = awaitingParentReply,
        )
        val session = remember { AgentPageAskSession() }
        val autoFocus = coreReady && pendingRequest == null && session.allowComposerAutoFocus
        if (coreReady) SideEffect { session.allowComposerAutoFocus = false }
        renderer.Frame(inputs) { slots ->
            val editable = canEditHistory(coreSync, turnState, state.value)
            CompositionLocalProvider(LocalHistoryCwd provides settings.cwd.path) {
                slots.History(viewModel.history, editable)
            }
            if (pendingRequest != null) {
                CompositionLocalProvider(LocalAgentPageAskSession provides session) {
                    slots.UserInput(viewModel.requestUserInput, pendingRequest)
                }
            }
            if (pendingSteer.isNotEmpty()) slots.PendingSteer()
            AgentHistorySeparatorContent(duration.takeIf { coreReady }, !followsLatest, viewModel.history::requestScrollToLatest, renderer.separator)
            slots.Composer(viewModel.composer, newLineKey, autoFocus = autoFocus)
            renderer.status?.let { status ->
                renderAgentRuntimeStatus(
                    viewModel, turnState, idleControls, timelineCommandInProgress, effectiveSettings, metrics, status,
                    onBrowseWorkingDirectory, onOpenSettings,
                    environment = environment,
                    coreSync = coreSync,
                    canStopParked = canStopParked,
                    awaitingParentReply = inputs.awaitingParentReply,
                    activeCompactControls = activeCompactControls,
                )
            }
        }
    }
}

private class AgentPageOwnerKey(private val owner: AgentViewModel) {
    override fun equals(other: Any?): Boolean = other is AgentPageOwnerKey && other.owner === owner
    override fun hashCode(): Int = 0
}
