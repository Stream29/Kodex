package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.*
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.app.agent.contract.*
import io.github.stream29.kodex.cli.history.LocalHistoryCwd
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.cli.agent.canEditHistory
import io.github.stream29.kodex.cli.settings.NewLineKey

public actual fun canEditHistory(
    coreSync: AgentCoreSyncState, runner: AgentRunnerSettings, state: AgentStateValue, running: Boolean,
): Boolean = coreSync == AgentCoreSyncState.Ready && runner !is AgentRunnerSettings.Acp && state.canEditHistory(running)

@Composable
public actual fun AgentPageContent(
    viewModel: AgentViewModel,
    newLineKey: NewLineKey,
    renderer: AgentPageRenderer,
    onBrowseWorkingDirectory: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    key(AgentPageOwnerKey(viewModel)) {
        val state = viewModel.state.collectAsState().value
        val coreSync = viewModel.coreSync.collectAsState().value
        val coreReady = coreSync == AgentCoreSyncState.Ready
        val running = viewModel.running.collectAsState().value
        val pendingSteer = viewModel.pendingSteer.collectAsState().value
        val pendingRequest = viewModel.requestUserInput.state.collectAsState().value as? RequestUserInputState.Pending
        val settings = viewModel.settings.collectAsState().value
        val pendingWorkspace = viewModel.pendingWorkspace.collectAsState().value
        val workspaceSnapshot = pendingWorkspace ?: viewModel.workspace.collectAsState().value
        val tokenCount = viewModel.tokenCount.collectAsState().value
        val llmRequestMeta = viewModel.llmRequestMeta.collectAsState().value
        val models = viewModel.models.collectAsState().value
        val latestResponseTpsSample = viewModel.latestResponseTpsSample.collectAsState().value
        val metrics = remember(tokenCount, llmRequestMeta, settings.runner, models, latestResponseTpsSample) {
            agentPageStatusMetrics(tokenCount, settings.runner, models, latestResponseTpsSample, llmRequestMeta)
        }
        val composer = viewModel.composer.state.collectAsState().value
        val duration = viewModel.history.activeTurnDuration.collectAsState().value
        val followsLatest = viewModel.history.followsLatest.collectAsState().value
        val rawEnvironmentId = viewModel.environmentId.collectAsState().value
        val environmentId = (workspaceSnapshot?.environmentId ?: rawEnvironmentId).trim()
        val effectiveSettings = if (workspaceSnapshot != null && workspaceSnapshot != settings.cwd) {
            settings.copy(cwd = workspaceSnapshot)
        } else {
            settings
        }
        val environment = viewModel.environment.collectAsState().value
        val inputs = AgentPageMeasureInputs(
            composer = composer,
            pendingSteer = pendingSteer,
            state = state,
            running = running,
            settings = effectiveSettings,
            statusMetrics = metrics,
            pendingToolPanelCount = if (coreReady && pendingRequest != null) 1 else 0,
            environmentId = environmentId,
            environment = environment,
            coreSync = coreSync,
            providerSelectionRequired = pendingWorkspace != null,
        )
        renderer.Frame(inputs) { slots ->
            val editable = canEditHistory(coreSync, settings.runner, state, running)
            CompositionLocalProvider(LocalHistoryCwd provides settings.cwd.path) {
                slots.History(viewModel.history, viewModel.shellSessions, editable)
            }
            if (coreReady) pendingRequest?.let { slots.UserInput(viewModel.requestUserInput, it) }
            if (pendingSteer.isNotEmpty()) slots.PendingSteer()
            AgentHistorySeparatorContent(duration.takeIf { coreReady }, !followsLatest, viewModel.history::requestScrollToLatest, renderer.separator)
            slots.Composer(viewModel.composer, newLineKey, autoFocus = !coreReady || pendingRequest == null)
            AgentRuntimeStatusContent(
                viewModel, state, running, effectiveSettings, metrics, renderer.status,
                onBrowseWorkingDirectory, onOpenSettings,
                environmentId = environmentId,
                environment = environment,
                coreSync = coreSync,
            )
        }
    }
}

private class AgentPageOwnerKey(private val owner: AgentViewModel) {
    override fun equals(other: Any?): Boolean = other is AgentPageOwnerKey && other.owner === owner
    override fun hashCode(): Int = 0
}
