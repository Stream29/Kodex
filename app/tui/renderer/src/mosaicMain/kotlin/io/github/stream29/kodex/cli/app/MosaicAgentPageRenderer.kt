package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import com.jakewharton.mosaic.focus.FocusRequester
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.*
import com.jakewharton.mosaic.ui.unit.IntOffset
import io.github.stream29.kodex.app.agent.contract.*
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationState
import io.github.stream29.kodex.app.settings.contract.ExecutionUnavailableReason
import io.github.stream29.kodex.cli.agent.*
import io.github.stream29.kodex.cli.components.*
import io.github.stream29.kodex.cli.history.AgentHistoryView
import io.github.stream29.kodex.cli.history.AgentHistoryViewState
import io.github.stream29.kodex.cli.runtimeconfiguration.RuntimeConfigurationDropdowns
import io.github.stream29.kodex.cli.settings.NewLineKey

@Composable
public actual fun AgentRuntimeScreen(
    viewModel: AgentViewModel,
    columns: Int,
    rows: Int,
    newLineKey: NewLineKey,
    dropdowns: RuntimeConfigurationDropdowns,
    onOpenHistoryEntryContextMenu: (
        generation: Long, storageIndex: Int, item: HistoryItemViewModel,
        anchor: TuiPopupAnchor, clickPosition: IntOffset?,
    ) -> Unit,
    onBrowseWorkingDirectory: () -> Unit,
    onOpenSettings: () -> Unit,
    composerFocusRequester: FocusRequester?,
    historyViewState: AgentHistoryViewState,
) {
    val runtimeState = viewModel.runtimeConfiguration.state.collectAsState().value
    val executionUnavailable = viewModel.executionUnavailable.collectAsState().value
    AgentPageContent(
        viewModel, newLineKey,
        MosaicAgentPageRenderer(
            columns = columns,
            rows = rows,
            dropdowns = dropdowns,
            runtimeState = runtimeState,
            executionUnavailable = executionUnavailable,
            onOpenHistoryEntryContextMenu = onOpenHistoryEntryContextMenu,
            composerFocusRequester = composerFocusRequester,
            historyViewState = historyViewState,
        ),
        onBrowseWorkingDirectory = onBrowseWorkingDirectory,
        onOpenSettings = onOpenSettings,
    )
}

private class MosaicAgentPageRenderer(
    private val columns: Int,
    private val rows: Int,
    dropdowns: RuntimeConfigurationDropdowns,
    private val runtimeState: RuntimeConfigurationState,
    private val executionUnavailable: ExecutionUnavailableReason?,
    private val onOpenHistoryEntryContextMenu: (Long, Int, HistoryItemViewModel, TuiPopupAnchor, IntOffset?) -> Unit,
    private val composerFocusRequester: FocusRequester?,
    private val historyViewState: AgentHistoryViewState,
) : AgentPageRenderer {
    override val status = MosaicAgentStatusRenderer(
        columns = columns,
        dropdowns = dropdowns,
        executionUnavailable = executionUnavailable,
    )
    override val separator = MosaicHistorySeparatorRenderer(columns)

    @Composable
    override fun Frame(inputs: AgentPageMeasureInputs, content: @Composable (AgentPageRenderScope) -> Unit) {
        val layout = measureAgentPage(inputs, columns, rows, runtimeState, executionUnavailable)
        val slots = MosaicAgentPageScope(
            columns, layout, onOpenHistoryEntryContextMenu, composerFocusRequester, historyViewState,
            inputs.providerSelectionRequired,
        )
        val actionWidths = agentStatusActionWidths(inputs.turnState, inputs.idleControls)
        CompositionLocalProvider(LocalStatusMetricsActionWidths provides actionWidths) {
            Column(Modifier.width(columns).height(rows)) { content(slots) }
        }
    }
}

private class MosaicAgentPageScope(
    private val columns: Int,
    private val layout: AgentPageLayout,
    private val onOpenHistoryEntryContextMenu: (Long, Int, HistoryItemViewModel, TuiPopupAnchor, IntOffset?) -> Unit,
    private val composerFocusRequester: FocusRequester?,
    private val historyViewState: AgentHistoryViewState,
    private val providerSelectionRequired: Boolean,
) : AgentPageRenderScope {
    @Composable
    override fun History(viewModel: AgentHistoryViewModel, shellSessions: AgentShellSessionRegistry, canEdit: Boolean) {
        Box(Modifier.width(columns).height(layout.historyRows)) {
            AgentHistoryView(
                model = viewModel, shellSessions = shellSessions, viewState = historyViewState,
                onOpenEntryContextMenu = if (canEdit) onOpenHistoryEntryContextMenu else null,
            )
        }
    }

    @Composable
    override fun UserInput(viewModel: RequestUserInputViewModel, state: RequestUserInputState.Pending) {
        if (layout.toolRows > 0) RequestUserInputPanel(viewModel, state, columns, layout.toolRows)
    }

    @Composable
    override fun PendingSteer() {
        if (layout.steerLines.isEmpty()) return
        Column(Modifier.width(columns).height(layout.steerLines.size)) {
            layout.steerLines.forEachIndexed { index, line ->
                Text(line, textStyle = if (index == 0) TextStyle.Bold else TextStyle.Dim)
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
            EllipsizedText(io.github.stream29.kodex.app.session.contract.SelectProviderToSend)
        }
    }
}

internal data class AgentPageLayout(
    val historyRows: Int, val composerRows: Int, val toolRows: Int, val steerLines: List<String>,
)

internal fun measureAgentPage(
    inputs: AgentPageMeasureInputs,
    columns: Int,
    rows: Int,
    runtimeState: RuntimeConfigurationState? = null,
    executionUnavailable: ExecutionUnavailableReason? = null,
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
        executionUnavailable = executionUnavailable,
    )
    val flexibleRows =
        (rows - HistoryComposerSeparatorRows - statusBarRows - composerFailureRows - providerSelectionRows)
            .coerceAtLeast(0)
    val minimumComposerRows = minOf(1, flexibleRows)
    val toolRows = agentPendingToolRows(flexibleRows - minimumComposerRows, inputs.pendingToolPanelCount)
    val allToolRows = toolRows * inputs.pendingToolPanelCount
    val steerLines = pendingSteerPreviewLines(
        pending = inputs.pendingSteer, columns = columns,
        maximumRows = minOf((flexibleRows - minimumComposerRows - allToolRows).coerceAtLeast(0), PendingSteerMaximumRows),
    )
    val composerAndHistoryRows = (flexibleRows - allToolRows - steerLines.size).coerceAtLeast(0)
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
        toolRows = toolRows,
        steerLines = steerLines,
    )
}

internal fun agentPendingToolRows(availableRows: Int, panelCount: Int): Int {
    require(panelCount >= 0)
    return if (panelCount == 0) 0 else minOf(availableRows.coerceAtLeast(0) / panelCount, RequestUserInputMaximumRows)
}

private const val RequestUserInputMaximumRows: Int = 12
private const val PendingSteerMaximumRows: Int = 6
