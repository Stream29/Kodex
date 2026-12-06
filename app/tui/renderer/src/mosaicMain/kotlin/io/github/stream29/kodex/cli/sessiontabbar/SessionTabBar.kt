package io.github.stream29.kodex.cli.sessiontabbar

import androidx.compose.runtime.*
import com.jakewharton.mosaic.focus.focusCursor
import com.jakewharton.mosaic.focus.focusable
import com.jakewharton.mosaic.layout.background
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.Box
import com.jakewharton.mosaic.ui.Row
import com.jakewharton.mosaic.ui.Text
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.app.acp.AcpSessionTabViewModel
import io.github.stream29.kodex.cli.app.ApplicationAcpTabMenuTarget
import io.github.stream29.kodex.app.application.contract.ApplicationNavigationState
import io.github.stream29.kodex.app.application.contract.ApplicationTab
import io.github.stream29.kodex.app.application.contract.ApplicationTabSelection
import io.github.stream29.kodex.app.application.contract.ApplicationViewModel
import io.github.stream29.kodex.app.sessiontabbar.contract.*
import io.github.stream29.kodex.cli.acp.displayTitle
import io.github.stream29.kodex.cli.app.ApplicationTabBarProjection
import io.github.stream29.kodex.cli.app.ApplicationTabMenuTarget
import io.github.stream29.kodex.cli.components.*
import io.github.stream29.kodex.utils.terminaltext.terminalCellWidth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
public actual fun MosaicApplicationTabBar(
    viewModel: ApplicationViewModel,
    navigation: ApplicationNavigationState,
    builtIn: ApplicationTabBarProjection,
    columns: Int,
    onOperationFailure: (Throwable) -> Unit,
    onOpenTabMenu: (ApplicationTabMenuTarget) -> Unit,
    onOpenAcpTabMenu: (ApplicationAcpTabMenuTarget) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val report by rememberUpdatedState(onOperationFailure)
    val acpKeys = remember(viewModel) { AcpTabKeys() }
    acpKeys.retain(navigation.tabs.filterIsInstance<ApplicationTab.AcpSession>().map { it.tab })
    var builtInIndex = 0
    val presentations = navigation.tabs.map { tab ->
        when (tab) {
            is ApplicationTab.BuiltInAgent -> builtIn.state.tabs[builtInIndex++]
            is ApplicationTab.AcpSession -> key(acpKeys.identityFor(tab.tab)) {
                val session = tab.tab.state.collectAsState().value.session
                val title = session?.displayTitle() ?: "Session ${tab.tab.sessionId.value}"
                SessionTabPresentation(
                    acpKeys.identityFor(tab.tab), "ACP: $title", session?.state is AcpSessionStateValue.Running,
                )
            }
        }
    }
    val launcher = if (navigation.selection == ApplicationTabSelection.NewAcpSession) {
        SessionTabPresentation(SessionTabIdentity("new-acp"), "New ACP Session")
    } else null
    val selected = (navigation.selection as? ApplicationTabSelection.SelectedTab)?.index
        ?.let { presentations[it].identity } ?: launcher?.identity
    val targets by rememberUpdatedState(presentations.map { it.identity }.zip(navigation.tabs).toMap())
    val runningFrame = rememberRunningIndicatorFrame(presentations.any { it.running })
    SessionTabBarContent(
        SessionTabBarState(presentations + listOfNotNull(launcher), selected),
        object : SessionTabBarCallbacks {
            override fun select(identity: SessionTabIdentity) {
                val target = targets[identity] ?: return
                scope.launch {
                    try {
                        when (target) {
                            is ApplicationTab.BuiltInAgent -> viewModel.selectTab(target.tab)
                            is ApplicationTab.AcpSession -> viewModel.selectAcpTab(target.tab)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Throwable) {
                        report(failure)
                    }
                }
            }
        },
        rememberMosaicSessionTabBarRenderer(columns, runningFrame),
        onOpenTabMenu = { request ->
            when (val target = targets[request.identity]) {
                is ApplicationTab.BuiltInAgent ->
                    onOpenTabMenu(ApplicationTabMenuTarget(target.tab, request.label, request.placement))
                is ApplicationTab.AcpSession -> onOpenAcpTabMenu(ApplicationAcpTabMenuTarget(target.tab, request.label, request.placement))
                null -> Unit
            }
        },
    )
}

/** Never reuses a renderer identity for a new admission of the same persisted session. */
private class AcpTabKeys {
    private val keys = mutableListOf<Pair<AcpSessionTabViewModel, SessionTabIdentity>>()
    private var serial = 0

    fun retain(tabs: List<AcpSessionTabViewModel>) {
        keys.removeAll { (target, _) -> tabs.none { it === target } }
    }

    fun identityFor(tab: AcpSessionTabViewModel): SessionTabIdentity =
        keys.firstOrNull { it.first === tab }?.second
            ?: SessionTabIdentity("acp-${++serial}").also { keys += tab to it }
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
        state: SessionTabBarState, sessions: (@Composable () -> Unit)?,
        tab: @Composable (SessionTabPresentation, Int) -> Unit,
    ) {
        val controlsColumns = if (sessions == null) 0 else TabControlsColumns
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
                if (sessions != null) {
                    sessions()
                    Text(" ")
                }
                Row(Modifier.width(tabColumns).horizontalScroll(scrollState)) {
                    state.tabs.forEachIndexed { index, presentation -> tab(presentation, index) }
                }
            }
        }
    }

    @Composable
    override fun Sessions(onClick: () -> Unit) {
        TuiButton("Sessions", Modifier.background(SessionButtonBackground), color = SessionButtonForeground, onClick = onClick)
    }

    @Composable
    override fun Tab(
        tab: SessionTabPresentation, selected: Boolean, first: Boolean,
        onSelect: () -> Unit, onMenu: (SessionTabMenuPlacement) -> Unit,
    ) {
        if (!first) Text(" ")
        val anchor = rememberTuiPopupAnchor()
        TuiButton(
            label = terminalTabLabel(tab, runningIndicatorFrame.value),
            modifier = Modifier.background(SessionTopBarBackground).tuiPopupAnchor(anchor),
            color = SessionForeground, selected = selected, onClick = onSelect,
            onSecondaryClick = { position -> onMenu(MosaicSessionTabMenuPlacement(anchor, position)) },
        )
    }
}

private fun terminalTabLabel(tab: SessionTabPresentation, frame: String): String =
    runningIndicatorLabel(tab.label, tab.running, frame).ellipsizeToTerminalWidth(MaximumTabLabelColumns)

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
private const val TabBracketsColumns: Int = 2
private const val TabSpacingColumns: Int = 1
private const val TabControlsColumns: Int = 11

private val SessionForeground
    @Composable get() = TuiTheme.colorScheme.onSurface
private val SessionButtonForeground
    @Composable get() = TuiTheme.colorScheme.onPrimaryContainer
private val SessionTopBarBackground
    @Composable get() = com.jakewharton.mosaic.ui.Color.Unspecified
private val SessionButtonBackground
    @Composable get() = TuiTheme.colorScheme.primaryContainer
