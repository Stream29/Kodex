package io.github.stream29.kodex.cli.sessiontabbar

import io.github.stream29.kodex.frontend.component.widgets.ui.readSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.displayTitleOrFallback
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
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationNavigationState
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationViewModel
import io.github.stream29.kodex.app.sessiontabbar.contract.*
import io.github.stream29.kodex.app.settings.contract.SettingsIdentity
import io.github.stream29.kodex.cli.app.ApplicationTabBarProjection
import io.github.stream29.kodex.cli.app.ApplicationTabBarContent
import io.github.stream29.kodex.cli.app.ApplicationTabMenuTarget
import io.github.stream29.kodex.app.tui.components.*
import io.github.stream29.kodex.app.tui.renderer.components.*
import io.github.stream29.kodex.frontend.component.widgets.components.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
public actual fun MosaicApplicationTabBar(
    viewModel: ApplicationViewModel,
    navigation: ApplicationNavigationState,
    tabs: ApplicationTabBarProjection,
    columns: Int,
    identity: SettingsIdentity,
    accountMenu: TuiDropdownState,
    onOperationFailure: (Throwable) -> Unit,
    onOpenTabMenu: (ApplicationTabMenuTarget) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val report by rememberUpdatedState(onOperationFailure)
    val runningFrame = rememberRunningIndicatorFrame(tabs.state.tabs.any { readSummary(it.agentId)?.displayRunning == true })
    ApplicationTabBarContent(
        viewModel, navigation, tabs, remember(columns, runningFrame, identity, accountMenu) {
            val accountColumns = minOf(columns - LeadingActionColumns - 1, maxOf(20, columns / 2))
            val account = AccountTrigger(accountMenu, identity.accountLabel(accountColumns))
            MosaicSessionTabBarRenderer(columns, runningFrame, measurementFrame = null, account = account)
        },
        onOperationFailure, onOpenTabMenu,
        leadingAction = {
            TuiButton("+", selected = tabs.state.selected == null, onClick = {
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

private class AccountTrigger(val menu: TuiDropdownState, val label: String) {
    val columns = buttonWidth(dropdownTriggerLabel(label))
}

@Composable
public actual fun rememberMosaicSessionTabBarRenderer(
    columns: Int, runningIndicatorFrame: State<String>,
): SessionTabBarRenderer = remember(columns, runningIndicatorFrame) { MosaicSessionTabBarRenderer(columns, runningIndicatorFrame) }

/**
 * @property measurementFrame Read only for running tabs. Null selects the first of the equal-width
 * built-in frames for measurement; it does not indicate a missing summary or unknown running state.
 */
private class MosaicSessionTabBarRenderer(
    private val columns: Int, private val runningIndicatorFrame: State<String>,
    private val measurementFrame: State<String>? = runningIndicatorFrame,
    private val account: AccountTrigger? = null,
) : SessionTabBarRenderer {
    @Composable
    override fun Frame(
        state: SessionTabBarState, leadingAction: (@Composable () -> Unit)?,
        tab: @Composable (SessionTabPresentation, Int) -> Unit,
    ) {
        val controlsColumns = (if (leadingAction == null) 0 else LeadingActionColumns) + (account?.columns ?: 0)
        val minimumColumns = controlsColumns + 1
        val tabColumns = (columns - controlsColumns).coerceAtLeast(1)
        val scrollState = rememberScrollState()
        val controlsScrollState = rememberScrollState()
        val labels = state.tabs.map { terminalTabLabel(it, measurementFrame) }
        val selectedIndex = state.selectedIndex ?: -1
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
                if (account != null) TuiDropdownTrigger(account.menu, account.label)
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
                label = terminalTabLabel(tab, runningIndicatorFrame),
                modifier = Modifier.tuiPopupAnchor(anchor),
                color = SessionForeground, selected = selected, onClick = onSelect,
                onSecondaryClick = { position -> onMenu(MosaicSessionTabMenuPlacement(anchor, position)) },
            )
            TuiButton(
                label = CloseLabel,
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

/**
 * @param frame Read only while the tab is running. Null uses the first built-in frame for equal-width
 * measurement only, not to signal a missing summary or unknown running state.
 */
@Composable
private fun terminalTabLabel(tab: SessionTabPresentation, frame: State<String>?): String {
    val summary = readSummary(tab.agentId)
    val running = summary?.displayRunning == true
    val indicator = if (running && frame != null) frame.value else RunningIndicatorFrames.first()
    return runningIndicatorLabel(summary.displayTitleOrFallback(tab.agentId), running, indicator)
        .ellipsizeToTerminalWidth(MaximumTabLabelColumns)
}

internal fun sessionTabBounds(labels: List<String>, index: Int): SessionTabBounds? {
    if (index !in labels.indices) return null
    var start = 0
    labels.take(index).forEach { label ->
        start += buttonWidth(label) + CloseButtonWidth + TabSpacingColumns
    }
    return SessionTabBounds(start, start + buttonWidth(labels[index]) + CloseButtonWidth)
}

internal fun ScrollState.ensureSessionTabRangeVisible(bounds: SessionTabBounds) {
    val viewport = viewportSize
    val current = value
    val start = bounds.start
    val endExclusive = bounds.endExclusive
    val titleEnd = endExclusive - CloseButtonWidth
    val targetEnd = if (endExclusive - start <= viewport) endExclusive else titleEnd
    val endAlignedOffset = targetEnd - viewport
    scrollTo(current.coerceIn(minOf(start, endAlignedOffset), maxOf(start, endAlignedOffset)))
}

private const val MaximumTabLabelColumns: Int = 20
private const val CloseLabel: String = "×"
private val CloseButtonWidth: Int = buttonWidth(CloseLabel)
private const val TabSpacingColumns: Int = 1
private const val LeadingActionColumns: Int = 4

private val SessionForeground
    @Composable get() = TuiTheme.colorScheme.onSurface
private val SessionTopBarBackground
    @Composable get() = com.jakewharton.mosaic.ui.Color.Unspecified
