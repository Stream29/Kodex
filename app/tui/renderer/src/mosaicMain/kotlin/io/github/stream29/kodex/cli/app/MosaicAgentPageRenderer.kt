package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.*
import com.jakewharton.mosaic.focus.FocusRequester
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.*
import com.jakewharton.mosaic.ui.unit.IntOffset
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.frontend.component.agent.contract.*
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.requestuserinput.viewmodel.contract.*
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationState
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuControl
import io.github.stream29.kodex.app.settings.contract.SessionSettingsDataState
import io.github.stream29.kodex.app.settings.contract.SessionSettingsViewModel
import io.github.stream29.kodex.app.settings.contract.hasConfigurableSettings
import io.github.stream29.kodex.app.tui.renderer.agent.*
import io.github.stream29.kodex.frontend.component.agent.view.agent.*
import io.github.stream29.kodex.frontend.component.composer.view.agent.*
import io.github.stream29.kodex.frontend.component.composer.viewmodel.agent.*
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.agent.*
import io.github.stream29.kodex.frontend.component.requestuserinput.viewmodel.agent.*
import io.github.stream29.kodex.app.tui.components.*
import io.github.stream29.kodex.app.tui.renderer.components.*
import io.github.stream29.kodex.frontend.component.widgets.components.*
import io.github.stream29.kodex.app.tui.renderer.history.AgentHistoryView
import io.github.stream29.kodex.app.tui.renderer.history.AgentHistoryViewState
import io.github.stream29.kodex.app.tui.renderer.runtimeconfiguration.RuntimeConfigurationDropdowns
import io.github.stream29.kodex.app.tui.renderer.sessionrename.SessionRenamePopup
import io.github.stream29.kodex.cli.sessionsettings.SessionSettingsChildren
import io.github.stream29.kodex.cli.sessionsettings.SessionSettingsContent
import io.github.stream29.kodex.cli.settings.MosaicSettingsRenderer
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.SettingsActionButton
import io.github.stream29.kodex.cli.settings.SettingsModalDialogFrame
import io.github.stream29.kodex.frontend.component.settings.view.sessionrename.SessionRenamePresentation

@Composable
public actual fun AgentRuntimeScreen(
    viewModel: AgentViewModel,
    awaitingParentReply: Boolean,
    columns: Int,
    rows: Int,
    newLineKey: NewLineKey,
    dropdowns: RuntimeConfigurationDropdowns,
    onOpenHistoryEntryContextMenu: (
        generation: Long, storageIndex: Long, item: HistoryItemViewModel,
        anchor: TuiPopupAnchor, clickPosition: IntOffset?,
    ) -> Unit,
    onBrowseWorkingDirectory: () -> Unit,
    sessionSettings: SessionSettingsViewModel,
    composerFocusRequester: FocusRequester?,
    historyViewState: AgentHistoryViewState,
) {
    val runtimeConfiguration = viewModel.runtimeConfiguration
    val runtimeControls = key(runtimeConfiguration) { runtimeConfiguration.controls.collectAsState().value }
    val sessionState = key(sessionSettings) { sessionSettings.state.collectAsState().value }
    val configurable = sessionState is SessionSettingsDataState.Available && sessionState.snapshot.hasConfigurableSettings()
    var showConfig by remember(sessionSettings, configurable) { mutableStateOf(false) }
    Box(Modifier.width(columns).height(rows)) {
        AgentPageContent(
            viewModel, newLineKey,
            MosaicAgentPageRenderer(
                agent = viewModel,
                columns = columns,
                rows = rows,
                dropdowns = dropdowns,
                sessionConfigEnabled = configurable,
                runtimeConfiguration = runtimeConfiguration,
                runtimeControls = runtimeControls,
                onOpenHistoryEntryContextMenu = onOpenHistoryEntryContextMenu,
                composerFocusRequester = composerFocusRequester,
                historyViewState = historyViewState,
            ),
            onBrowseWorkingDirectory = onBrowseWorkingDirectory,
            onOpenSettings = { showConfig = true },
            awaitingParentReply = awaitingParentReply,
        )
        if (showConfig && configurable) {
            SessionConfigDialog(sessionSettings, columns) { showConfig = false }
        }
    }
}

@Composable
private fun BoxScope.SessionConfigDialog(
    sessionSettings: SessionSettingsViewModel,
    columns: Int,
    onDismiss: () -> Unit,
) {
    val renderer = remember(sessionSettings) { MosaicSettingsRenderer() }
    SettingsModalDialogFrame(
        title = SessionConfigLabel,
        maximumWidth = columns.coerceIn(1, 72),
        onDismiss = onDismiss,
        footer = { TuiDialogActionRow { SettingsActionButton("Close", onClick = onDismiss) } },
    ) {
        SessionSettingsContent(sessionSettings, renderer)
    }
    SessionSettingsChildren(
        sessionSettings,
        rename = { handle, dismiss ->
            SessionRenamePopup(handle.viewModel, dismiss, dismiss, SessionRenamePresentation.Labeled)
        },
        directory = { _, _ -> },
    )
}

private class MosaicAgentPageRenderer(
    private val agent: AgentViewModel,
    private val columns: Int,
    private val rows: Int,
    dropdowns: RuntimeConfigurationDropdowns,
    sessionConfigEnabled: Boolean,
    private val runtimeConfiguration: RuntimeConfigurationViewModel,
    private val runtimeControls: List<RuntimeMenuControl>,
    private val onOpenHistoryEntryContextMenu: (Long, Long, HistoryItemViewModel, TuiPopupAnchor, IntOffset?) -> Unit,
    private val composerFocusRequester: FocusRequester?,
    private val historyViewState: AgentHistoryViewState,
) : AgentPageRenderer {
    override val status = MosaicAgentStatusRenderer(
        columns = columns,
        dropdowns = dropdowns,
        settingsLabel = SessionConfigLabel,
        settingsEnabled = sessionConfigEnabled,
        runtimeControlsOwner = runtimeConfiguration,
        runtimeControls = runtimeControls,
    )
    override val separator = MosaicHistorySeparatorRenderer(columns)

    @Composable
    override fun Frame(inputs: AgentPageMeasureInputs, content: @Composable (AgentPageRenderScope) -> Unit) {
        val layout = measureAgentPage(inputs, columns, rows, runtimeControls = runtimeControls)
        val requester = composerFocusRequester ?: remember { FocusRequester() }
        val hasInput by rememberUpdatedState(layout.composerInputRows > 0)
        var mountedAsk by remember { mutableStateOf<MosaicAskFocus?>(null) }
        var lastDepartedAsk by remember { mutableStateOf<MosaicAskFocus?>(null) }
        LaunchedEffect(mountedAsk) {
            if (mountedAsk != null) return@LaunchedEffect
            val departed = lastDepartedAsk ?: return@LaunchedEffect
            withFrameNanos { }
            if (mountedAsk == null && lastDepartedAsk === departed) {
                lastDepartedAsk = null
                val composer = agent.composer.state.value
                if (hasInput && agent.coreSync.value == AgentCoreSyncState.Ready &&
                    composer.lifecycle == ComposerLifecycle.Open && composer.submission !is ComposerSubmissionState.Submitting &&
                    departed.canReturn()
                ) {
                    requester.requestFocus()
                }
            }
        }
        val slots = MosaicAgentPageScope(
            columns, layout, inputs.pendingSteer,
            onOpenHistoryEntryContextMenu, requester, historyViewState,
            inputs.providerSelectionRequired,
            mount = { ask ->
                mountedAsk = ask
                lastDepartedAsk = null
            },
            unmount = { ask ->
                if (mountedAsk === ask) {
                    lastDepartedAsk = ask.takeIf { it.depart() }
                    mountedAsk = null
                }
            },
        )
        val followingWidths = statusMetricsFollowingWidths(
            columns, inputs.awaitingParentReply, inputs.turnState, inputs.idleControls, inputs.canStopParked,
        )
        CompositionLocalProvider(LocalStatusMetricsFollowingWidths provides followingWidths) {
            Column(Modifier.width(columns).height(rows)) { content(slots) }
        }
    }
}

internal class MosaicAskFocus(
    private val host: TuiPopupHostInteractionState?,
    private val live: () -> RequestUserInputState,
) {
    private val generation get() = host?.interactionGeneration ?: 0L
    private val uncovered get() = host == null || host.activeInteractiveOverlays == 0
    private var formHasFocus = false
    private var editableFocus = false
    private var frozen = false
    private var armedGeneration: Long? = null

    fun focusChanged(focused: Boolean) {
        formHasFocus = focused
        if ((live() as? RequestUserInputState.Pending)?.canEdit == true) editableFocus = focused && uncovered
    }

    fun update(editable: Boolean) {
        if (editable == !frozen) return
        if (editable) {
            armedGeneration = null
            editableFocus = formHasFocus && uncovered
        } else if (editableFocus && uncovered) armedGeneration = generation
        frozen = !editable
    }

    fun submit(click: () -> Unit) {
        if (!uncovered || (live() as? RequestUserInputState.Pending)?.canSubmit != true) return
        frozen = true
        armedGeneration = generation
        click()
        if ((live() as? RequestUserInputState.Pending)?.canEdit == true) update(true)
    }

    fun depart(): Boolean {
        if (!uncovered || live() !== RequestUserInputState.Idle) return false
        if (!frozen && editableFocus) armedGeneration = generation
        return armedGeneration != null
    }

    fun canReturn(): Boolean =
        uncovered && armedGeneration == generation && live() === RequestUserInputState.Idle
}

private class MosaicAgentPageScope(
    private val columns: Int,
    private val layout: AgentPageLayout,
    private val pendingSteer: List<AgentCommit.Steerable>,
    private val onOpenHistoryEntryContextMenu: (Long, Long, HistoryItemViewModel, TuiPopupAnchor, IntOffset?) -> Unit,
    private val composerFocusRequester: FocusRequester?,
    private val historyViewState: AgentHistoryViewState,
    private val providerSelectionRequired: Boolean,
    private val mount: (MosaicAskFocus) -> Unit,
    private val unmount: (MosaicAskFocus) -> Unit,
) : AgentPageRenderScope {
    @Composable
    override fun History(viewModel: AgentHistoryViewModel, canEdit: Boolean) {
        Box(Modifier.width(columns).height(layout.historyRows)) {
            AgentHistoryView(
                model = viewModel,
                viewState = historyViewState,
                columns = columns,
                rows = layout.historyRows,
                onOpenEntryContextMenu = if (canEdit) onOpenHistoryEntryContextMenu else null,
            )
        }
    }

    @Composable
    override fun UserInput(viewModel: RequestUserInputViewModel, state: RequestUserInputState.Pending) {
        if (layout.toolRows > 0) {
            val host = currentTuiPopupHostInteractionState()
            val ask = remember(viewModel, state.askId, state.expectedRevertClock, state.instanceId, host) {
                MosaicAskFocus(host) { viewModel.state.value }
            }
            DisposableEffect(ask) {
                mount(ask)
                onDispose { unmount(ask) }
            }
            SideEffect { ask.update(state.canEdit) }
            RequestUserInputPanel(viewModel, state, columns, layout.toolRows, ask)
        }
    }

    @Composable
    override fun PendingSteer() {
        if (layout.steerRows == 0) return
        val lines = remember(pendingSteer, layout.steerRows) {
            pendingSteerPreviewContent(pendingSteer, layout.steerRows)
        }
        Column(Modifier.width(columns).height(layout.steerRows)) {
            lines.forEachIndexed { index, line ->
                EllipsizedText(line, textStyle = if (index == 0) TextStyle.Bold else TextStyle.Dim)
            }
        }
    }

    @Composable
    override fun Composer(viewModel: ComposerViewModel, newLineKey: NewLineKey, autoFocus: Boolean) {
        ComposerView(
            viewModel, columns, layout.composerRows, newLineKey,
            autoFocus = autoFocus, focusRequester = composerFocusRequester,
        )
        if (providerSelectionRequired) {
            EllipsizedText(io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SelectProviderToSend)
        }
    }
}

internal data class AgentPageLayout(
    val historyRows: Int, val composerRows: Int, val toolRows: Int, val steerRows: Int,
    val composerInputRows: Int,
)

internal fun measureAgentPage(
    inputs: AgentPageMeasureInputs,
    columns: Int,
    rows: Int,
    runtimeState: RuntimeConfigurationState? = null,
    runtimeControls: List<RuntimeMenuControl>? = null,
): AgentPageLayout {
    val composerText = inputs.composer.text
    val fullComposerLayout = TextInputLayout.create(
        value = TextInputValue(text = composerText, cursorOffset = composerText.length),
        width = columns, firstLinePrefix = "> ", continuationLinePrefix = "  ", softWrap = true,
    )
    val composerFailureRows = if (composerStatusLine(inputs.composer) == null) 0 else 1
    val providerSelectionRows = if (inputs.providerSelectionRequired) 1 else 0
    val statusBarRows = agentRuntimeStatusBarRows(
        columns = columns,
        turnState = inputs.turnState,
        idleControls = inputs.idleControls,
        settings = inputs.settings,
        metrics = inputs.statusMetrics,
        environmentId = inputs.environmentId,
        environment = inputs.environment,
        coreSync = inputs.coreSync,
        runtimeState = runtimeState,
        runtimeControls = runtimeControls,
        canStopParked = inputs.canStopParked,
        awaitingParentReply = inputs.awaitingParentReply,
    )
    val flexibleRows =
        (rows - HistoryComposerSeparatorRows - statusBarRows - composerFailureRows - providerSelectionRows)
            .coerceAtLeast(0)
    val minimumComposerRows = minOf(1, flexibleRows)
    val toolRows = agentPendingToolRows(flexibleRows - minimumComposerRows, inputs.pendingToolPanelCount)
    val allToolRows = toolRows * inputs.pendingToolPanelCount
    val maximumSteerRows = minOf(
        (flexibleRows - minimumComposerRows - allToolRows).coerceAtLeast(0),
        PendingSteerMaximumRows,
    )
    val pendingSteerCount = inputs.pendingSteer.size
    val steerRows = if (pendingSteerCount == 0 || maximumSteerRows <= 0) {
        0
    } else {
        1 + minOf(pendingSteerCount, maximumSteerRows - 1)
    }
    val composerAndHistoryRows = (flexibleRows - allToolRows - steerRows).coerceAtLeast(0)
    val maximumComposerInputRows = if (composerAndHistoryRows > 1) {
        minOf(ActiveComposerMaximumRows, composerAndHistoryRows - 1)
    } else {
        ActiveComposerMaximumRows
    }
    val composerInputRows = if (composerAndHistoryRows == 0) 0 else boundedComposerRows(
        availableRows = composerAndHistoryRows,
        desiredRows = fullComposerLayout.rowCount,
        maximumRows = maximumComposerInputRows,
    )
    return AgentPageLayout(
        historyRows = (composerAndHistoryRows - composerInputRows).coerceAtLeast(0),
        composerRows = composerInputRows + composerFailureRows,
        composerInputRows = composerInputRows,
        toolRows = toolRows,
        steerRows = steerRows,
    )
}

internal fun agentPendingToolRows(availableRows: Int, panelCount: Int): Int {
    require(panelCount >= 0)
    return if (panelCount == 0) 0 else minOf(availableRows.coerceAtLeast(0) / panelCount, RequestUserInputMaximumRows)
}

private const val RequestUserInputMaximumRows: Int = 12
private const val PendingSteerMaximumRows: Int = 6
