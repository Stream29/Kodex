package io.github.stream29.kodex.cli.sessiontabbar

import io.github.stream29.kodex.app.ui.readSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.displayTitle
import androidx.compose.runtime.*
import com.jakewharton.mosaic.focus.focusCursor
import com.jakewharton.mosaic.focus.focusable
import com.jakewharton.mosaic.layout.background
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.onPlaced
import com.jakewharton.mosaic.layout.onPointerEvent
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.ui.Box
import com.jakewharton.mosaic.ui.Row
import com.jakewharton.mosaic.ui.Text
import com.jakewharton.mosaic.ui.unit.IntSize
import io.github.stream29.kodex.app.application.contract.ApplicationNavigationState
import io.github.stream29.kodex.app.application.contract.ApplicationViewModel
import io.github.stream29.kodex.app.sessiontabbar.contract.*
import io.github.stream29.kodex.cli.app.ApplicationTabBarProjection
import io.github.stream29.kodex.cli.app.ApplicationTabBarContent
import io.github.stream29.kodex.cli.app.ApplicationTabMenuTarget
import io.github.stream29.kodex.cli.components.*
import io.github.stream29.kodex.utils.terminaltext.terminalCellWidth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
public actual fun MosaicApplicationTabBar(
    viewModel: ApplicationViewModel,
    navigation: ApplicationNavigationState,
    tabs: ApplicationTabBarProjection,
    columns: Int,
    onOperationFailure: (Throwable) -> Unit,
    onOpenTabMenu: (ApplicationTabMenuTarget) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val report by rememberUpdatedState(onOperationFailure)
    val runningFrame = rememberRunningIndicatorFrame(tabs.state.tabs.any { readSummary(it.agentId)?.displayRunning == true })
    ApplicationTabBarContent(
        viewModel, navigation, tabs, rememberMosaicSessionTabBarRenderer(columns, runningFrame),
        onOperationFailure, onOpenTabMenu,
        leadingAction = {
            TuiButton("+", onClick = {
                scope.launch {
                    try { viewModel.openNewSession() }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Exception) { report(failure) }
                }
            })
        },
    )
}

internal data class SessionTabBounds(
    val start: Int,
    val endExclusive: Int,
)

@Composable
public actual fun rememberMosaicSessionTabBarRenderer(
    columns: Int, runningIndicatorFrame: State<String>,
): SessionTabBarRenderer = remember(columns, runningIndicatorFrame) { MosaicSessionTabBarRenderer(columns, runningIndicatorFrame) }

private class MosaicSessionTabBarRenderer(
    private val columns: Int, private val runningIndicatorFrame: State<String>,
) : SessionTabBarRenderer {
    @Composable
    override fun Frame(
        state: SessionTabBarState, leadingAction: (@Composable () -> Unit)?,
        tab: @Composable (SessionTabPresentation, Int) -> Unit,
    ) {
        val controlsColumns = if (leadingAction == null) 0 else LeadingActionColumns
        val minimumColumns = controlsColumns + 1
        val tabColumns = (columns - controlsColumns).coerceAtLeast(1)
        val scrollState = rememberScrollState()
        val controlsScrollState = rememberScrollState()
        val labels = state.tabs.map { terminalTabLabel(it, runningIndicatorFrame.value) }
        val selectedIndex = state.tabs.indexOfFirst { it.identity == state.selected }
        val selectedBounds = remember(labels, selectedIndex) { sessionTabBounds(labels, selectedIndex) }
        LaunchedEffect(selectedBounds, tabColumns, scrollState.maxValue, scrollState.viewportSize) {
            selectedBounds?.let { bounds ->
                if (scrollState.viewportSize > 0 && scrollState.maxValue != Int.MAX_VALUE) {
                    scrollState.ensureSessionTabRangeVisible(bounds)
                }
            }
        }
        // Tiny surfaces retain a tab viewport and page the outer row to reach its controls.
        Box(
            Modifier.width(columns.coerceAtLeast(1)).height(1).horizontalScroll(controlsScrollState)
                .focusCursor(0).focusable(enabled = columns < minimumColumns),
        ) {
            Row(
                Modifier.width(columns.coerceAtLeast(minimumColumns)).height(1).background(SessionTopBarBackground)
                    .scrollablePaging(scrollState, viewportSize = { scrollState.viewportSize }, orientation = ScrollOrientation.Horizontal),
            ) {
                if (leadingAction != null) {
                    leadingAction()
                    Text(" ")
                }
                Row(Modifier.width(tabColumns).horizontalScroll(scrollState)) {
                    state.tabs.forEachIndexed { index, presentation -> tab(presentation, index) }
                }
            }
        }
    }

    @Composable
    override fun Tab(
        tab: SessionTabPresentation, selected: Boolean, first: Boolean,
        onSelect: () -> Unit, onClose: () -> Unit, onMenu: (SessionTabMenuPlacement) -> Unit,
    ) {
        if (!first) Text(" ")
        val anchor = rememberTuiPopupAnchor()
        val closeAnchor = rememberTuiPopupAnchor()
        val interaction = remember { TabPointerInteraction() }
        Row(
            Modifier.background(SessionTopBarBackground)
                .onPlaced { interaction.size = it.size }
                .onPointerEvent { event ->
                    when {
                        event.type == MouseEvent.Type.Press && event.button == MouseEvent.Button.Middle -> {
                            interaction.middlePressed = true
                            true
                        }
                        event.type == MouseEvent.Type.Drag && interaction.middlePressed -> true
                        event.type == MouseEvent.Type.Release && interaction.middlePressed -> {
                            interaction.middlePressed = false
                            if (event.position.x in 0 until interaction.size.width &&
                                event.position.y in 0 until interaction.size.height
                            ) onClose()
                            true
                        }
                        else -> false
                    }
                },
        ) {
            TuiButton(
                label = terminalTabLabel(tab, runningIndicatorFrame.value),
                modifier = Modifier.tuiPopupAnchor(anchor),
                color = SessionForeground, selected = selected, onClick = onSelect,
                onSecondaryClick = { position -> onMenu(MosaicSessionTabMenuPlacement(anchor, position)) },
            )
            TuiButton(
                label = "×",
                modifier = Modifier.tuiPopupAnchor(closeAnchor),
                color = SessionForeground, selected = selected, onClick = onClose,
                onSecondaryClick = { position -> onMenu(MosaicSessionTabMenuPlacement(closeAnchor, position)) },
            )
        }
    }
}

private class TabPointerInteraction {
    var size = IntSize(0, 0)
    var middlePressed = false
}

@Composable
private fun terminalTabLabel(tab: SessionTabPresentation, frame: String): String {
    val summary = readSummary(tab.agentId)
    return runningIndicatorLabel(summary?.displayTitle() ?: "Agent #${tab.agentId}", summary?.displayRunning == true, frame)
        .ellipsizeToTerminalWidth(MaximumTabLabelColumns)
}

internal fun sessionTabBounds(labels: List<String>, index: Int): SessionTabBounds? {
    if (index !in labels.indices) return null
    var start = 0
    labels.take(index).forEach { label -> start += label.terminalCellWidth() + TabBracketsColumns + TabSpacingColumns }
    return SessionTabBounds(start, start + labels[index].terminalCellWidth() + TabBracketsColumns)
}

internal fun ScrollState.ensureSessionTabRangeVisible(bounds: SessionTabBounds) {
    val viewportEnd = value + viewportSize
    when {
        bounds.start < value -> scrollTo(bounds.start)
        bounds.endExclusive > viewportEnd -> scrollTo(bounds.endExclusive - viewportSize)
    }
}

private const val MaximumTabLabelColumns: Int = 20
private const val TabBracketsColumns: Int = 5 // Label brackets plus [×].
private const val TabSpacingColumns: Int = 1
private const val LeadingActionColumns: Int = 4

private val SessionForeground
    @Composable get() = TuiTheme.colorScheme.onSurface
private val SessionTopBarBackground
    @Composable get() = com.jakewharton.mosaic.ui.Color.Unspecified
