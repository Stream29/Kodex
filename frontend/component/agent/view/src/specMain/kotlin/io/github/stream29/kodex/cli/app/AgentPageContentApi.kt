package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.frontend.component.agent.contract.*
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.requestuserinput.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.agent.view.agent.AgentIdleControl
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.rpc.models.AgentStateValue

/** History editing uses the same sync, runtime, and parked-await checks for every runner. */
public expect fun canEditHistory(
    coreSync: AgentCoreSyncState, turnState: TurnState, state: AgentStateValue,
): Boolean

/** Frozen inputs for this frame's measurement, not a retained execution or editable state owner. */
public data class AgentPageMeasureInputs(
    public val composer: ComposerState,
    public val pendingSteer: List<AgentCommit.Steerable>,
    public val settings: KodexAgentSettings,
    public val statusMetrics: AgentStatusMetrics?,
    public val turnState: TurnState = TurnState.NotActive,
    public val idleControls: List<AgentIdleControl> = emptyList(),
    /** Number of pending panels mounted by this shared frame, used only for height allocation. */
    public val pendingToolPanelCount: Int = 0,
    public val environmentId: String = "",
    public val environment: EnvironmentDescriptor? = null,
    public val coreSync: AgentCoreSyncState = AgentCoreSyncState.Ready,
    public val providerSelectionRequired: Boolean = false,
    public val timelineCommandInProgress: Boolean = false,
    public val canStopParked: Boolean = false,
    /** Read-only status text; does not allocate a user input panel. */
    public val awaitingParentReply: Boolean = false,
) {
    init {
        require(pendingToolPanelCount >= 0)
    }
}

/** Slots keep geometry, focus and native widget handles below the shared page composition. */
public interface AgentPageRenderScope {
    @Composable public fun History(
        viewModel: AgentHistoryViewModel, canEdit: Boolean,
    )
    @Composable public fun UserInput(viewModel: RequestUserInputViewModel, state: RequestUserInputState.Pending)
    @Composable public fun PendingSteer()
    /** [autoFocus] controls initial focus only; the editor remains available during a question. */
    @Composable public fun Composer(viewModel: ComposerViewModel, newLineKey: NewLineKey, autoFocus: Boolean)
}

public interface AgentPageRenderer {
    public val status: AgentStatusRenderer? get() = null
    public val separator: AgentHistorySeparatorRenderer
    /** Mounts the ordered content once; only unavailable geometry may omit a child slot. */
    @Composable public fun Frame(inputs: AgentPageMeasureInputs, content: @Composable (AgentPageRenderScope) -> Unit)
}

/**
 * Borrows the exact Agent and stable children. Shared observations, ask-user branch,
 * and control wiring never resolve a replacement active tab.
 * Unmounting closes no child and does not cancel accepted owner work.
 */
@Composable
public expect fun AgentPageContent(
    viewModel: AgentViewModel,
    newLineKey: NewLineKey,
    renderer: AgentPageRenderer,
    onBrowseWorkingDirectory: () -> Unit,
    onOpenSettings: () -> Unit,
    awaitingParentReply: Boolean,
): Unit
