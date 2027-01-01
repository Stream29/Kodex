package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.frontend.component.widgets.ui.LocalAgentSummaryReader
import io.github.stream29.kodex.frontend.component.widgets.ui.formatCopiedIdToast
import io.github.stream29.kodex.frontend.component.widgets.ui.readSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.PendingReply
import io.github.stream29.kodex.app.sessioncatalog.contract.pendingReply
import io.github.stream29.kodex.app.sessioncatalog.contract.role
import io.github.stream29.kodex.app.tui.renderer.runtimeconfiguration.RuntimeConfigurationDropdowns
import io.github.stream29.kodex.app.tui.renderer.runtimeconfiguration.RuntimeConfigurationMenus
import io.github.stream29.kodex.app.tui.renderer.historyindex.HistoryIndexInteractionRequest
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexSide

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import io.github.stream29.kodex.frontend.component.history.view.LocalHistorySubagentNavigation
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.LocalHistoryIndexNavigation
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import com.jakewharton.mosaic.LocalTerminalState
import com.jakewharton.mosaic.animation.animateIntAsState
import com.jakewharton.mosaic.focus.FocusRequester
import com.jakewharton.mosaic.layout.KeyEvent
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.onPreviewKeyEvent
import com.jakewharton.mosaic.layout.onPreviewPointerEvent
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.Box
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Row
import com.jakewharton.mosaic.ui.Text
import io.github.stream29.kodex.frontend.component.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationTabSelection
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationPopupState
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.FrontendToast
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.FrontendToastSeverity
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SidebarSettingsViewModel
import io.github.stream29.kodex.app.session.contract.AgentTabRole
import io.github.stream29.kodex.app.tui.components.TuiPopupHost
import io.github.stream29.kodex.app.tui.components.TuiTheme
import io.github.stream29.kodex.app.tui.components.TuiButton
import io.github.stream29.kodex.app.tui.components.rememberScrollState
import io.github.stream29.kodex.app.tui.components.rememberTuiPopupAnchor
import io.github.stream29.kodex.app.tui.components.verticalScroll
import io.github.stream29.kodex.app.tui.components.wrapToTerminalWidth
import io.github.stream29.kodex.app.tui.components.tuiColorSchemeFor
import io.github.stream29.kodex.cli.schedules.rememberMosaicSchedulesSidebar
import io.github.stream29.kodex.frontend.component.sessioncatalog.view.sessioncatalog.SessionGroupsContent
import io.github.stream29.kodex.frontend.component.sessioncatalog.view.sessioncatalog.TasksCatalogContent
import io.github.stream29.kodex.app.tui.renderer.sessioncatalog.rememberMosaicSessionGroupsRenderer
import io.github.stream29.kodex.cli.sessiontabbar.MosaicApplicationTabBar
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.ToolWindowId
import io.github.stream29.kodex.cli.settings.ToolWindowSide
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

@Composable
internal fun PersistedStatus(detail: String, onRetry: (() -> Unit)?, columns: Int, rows: Int) {
    if (columns <= 0 || rows <= 0) return
    val lines = remember(detail, columns) { detail.wrapToTerminalWidth(columns) }
    Column(Modifier.width(columns).height(rows)) {
        if (onRetry != null) TuiButton("Retry", onClick = onRetry)
        val textRows = rows - if (onRetry != null) 1 else 0
        if (textRows > 0) {
            Column(Modifier.width(columns).height(textRows).verticalScroll(rememberScrollState())) {
                for (line in lines) Text(line)
            }
        }
    }
}

@Composable
public actual fun SessionTreeCliScreen(
    viewModel: ApplicationViewModel,
    newLineKey: StateFlow<NewLineKey>,
    sidebarSettings: SidebarSettingsViewModel,
    onOperationFailure: (Throwable) -> Unit,
    reservedRows: Int,
    toasts: List<FrontendToast>,
    dismissToast: (Long) -> Unit,
    openMcpUrl: suspend (String) -> Boolean,
): Unit = io.github.stream29.kodex.app.tui.renderer.ui.WithMosaicComponentRenderers {
    CompositionLocalProvider(LocalAgentSummaryReader provides rememberApplicationSummaries(viewModel)) {
    val terminal = LocalTerminalState.current
    val frame = collectApplicationFrame(viewModel)
    val navigation = frame.navigation
    val popup = frame.popup
    val rootActions = rememberApplicationRootActions(viewModel, onOperationFailure)
    val currentNewLineKey = key(frame.popup == ApplicationPopupState.Closed) { newLineKey.collectAsState().value }
    val sidebarConfiguration by sidebarSettings.state.collectAsState()
    val tabProjection = frame.tabs
    val copyText: (String) -> Unit = { text ->
        print(terminalClipboardControlSequence(text))
        viewModel.toastHost?.show(formatCopiedIdToast(text), FrontendToastSeverity.Info)
    }
    val tabStates = tabProjection.tabs
    val selectedAgent = frame.selectedAgent
    // Unsupported selections stay in settings but take up no space in the terminal.
    val activeLeft = supportedTuiWindow(ToolWindowSide.Left, sidebarConfiguration.activeLeft)
    val rightBody = sidebarConfiguration.activeRight.sharedSidebarTool
    val subagentsSelected = sidebarConfiguration.activeRight == ToolWindowId.Subagents
    val activeRight = if (subagentsSelected) ToolWindowId.Subagents else rightBody
    val overlays = rememberApplicationOverlays(selectedAgent, rightBody, popup)
    val historyRenderStates = rememberHistoryRenderStates(tabStates)
    TerminalTitleEffect(navigation.tabs)

    val columns = terminal.size.columns.coerceAtLeast(1)
    val rows = (terminal.size.rows - 1 - reservedRows.coerceAtLeast(0)).coerceAtLeast(1)
    LaunchedEffect(sidebarSettings, columns) { sidebarSettings.initializeViewport(columns) }
    val scope = rememberCoroutineScope()
    val leftResizeHandle = remember { SessionSidebarResizeHandle() }
    val rightResizeHandle = remember { SessionSidebarResizeHandle() }
    var leftSidebarResizing by remember { mutableStateOf(false) }
    var leftSidebarResizeColumns by remember { mutableStateOf<Int?>(null) }
    var rightSidebarResizing by remember { mutableStateOf(false) }
    var rightSidebarResizeColumns by remember { mutableStateOf<Int?>(null) }
    fun cancelSidebarResizes(): Boolean {
        val left = leftResizeHandle.cancel()
        val right = rightResizeHandle.cancel()
        return left || right
    }
    // The view model can publish a popup independently of this composition. Observe its lifetime
    // without waiting for layout, and also read the live value before handling captured input.
    LaunchedEffect(viewModel.popup) {
        viewModel.popup.collect { if (it != ApplicationPopupState.Closed) cancelSidebarResizes() }
    }
    val leftSidebarPreferredColumns =
        leftSidebarResizeColumns ?: sidebarConfiguration.leftWidth
    val rightSidebarPreferredColumns =
        rightSidebarResizeColumns ?: sidebarConfiguration.rightWidth
    val targetSidebarColumns = resolveSessionSidebarColumns(
        columns = columns,
        leftColumns = if (activeLeft != null) leftSidebarPreferredColumns else 0,
        rightColumns = if (activeRight != null) rightSidebarPreferredColumns else 0,
    )
    val animatedLeftSidebarColumns by animateIntAsState(
        targetValue = targetSidebarColumns.left,
        label = "left session sidebar width",
    )
    val animatedRightSidebarColumns by animateIntAsState(
        targetValue = targetSidebarColumns.right,
        label = "right session sidebar width",
    )
    val displayedSidebarColumns = resolveSessionSidebarColumns(
        columns = columns,
        leftColumns = if (activeLeft != null) leftSidebarResizeColumns ?: animatedLeftSidebarColumns else 0,
        rightColumns = if (activeRight != null) rightSidebarResizeColumns ?: animatedRightSidebarColumns else 0,
    )
    val leftSidebarColumns = displayedSidebarColumns.left
    val rightSidebarColumns = displayedSidebarColumns.right
    val rightSidebarContentColumns = (rightSidebarColumns - SessionSidebarSplitterColumns).coerceAtLeast(0)
    val contentColumns = displayedSidebarColumns.content
    val contentRows = (rows - ApplicationTopBarRows).coerceAtLeast(0)
    val leftPanelVisible = leftSidebarColumns > SessionSidebarSplitterColumns && contentRows > 0
    val rightPanelVisible = rightSidebarContentColumns > 0 && contentRows > 0
    val contextInspectionCanShowContent = contentRows > 1 && rightSidebarContentColumns > 0
    val currentSelectedAgent by rememberUpdatedState(selectedAgent)
    val currentApplicationPopup by rememberUpdatedState(popup)
    val composerFocusRequester = remember(selectedAgent) { FocusRequester() }
    val subagentsRailFocus = remember { FocusRequester() }
    val currentComposerFocusRequester by rememberUpdatedState(composerFocusRequester)
    fun dismissContextAxisHover() {
        val active = overlays.hover as? ApplicationOverlayHover.ContextAxis ?: return
        overlays.dismissHover(active)
    }
    val activeNewSession = if (navigation.selection == ApplicationTabSelection.NewSession) viewModel.newSession else null
    val runtimeConfiguration = selectedAgent?.runtimeConfiguration ?: activeNewSession?.runtimeConfiguration
    val runtimeDropdowns = RuntimeConfigurationDropdowns.remember(runtimeConfiguration) {
        cancelSidebarResizes()
        dismissContextAxisHover()
    }

    fun canResize(side: SessionSidebarSide, renderedWindow: ToolWindowId?): Boolean {
        val currentSettings = sidebarSettings.state.value
        val currentLeft = supportedTuiWindow(ToolWindowSide.Left, currentSettings.activeLeft)
        val currentRight = currentSettings.activeRight
        val selectedWindow = when (side) {
            SessionSidebarSide.Left -> currentLeft
            SessionSidebarSide.Right -> currentRight
        }
        if (renderedWindow == null || selectedWindow != renderedWindow) return false
        val liveColumns = resolveSessionSidebarColumns(
            columns = columns,
            leftColumns = if (currentLeft != null) leftSidebarResizeColumns ?: currentSettings.leftWidth else 0,
            rightColumns = if (currentRight == ToolWindowId.Subagents || currentRight.sharedSidebarTool != null) {
                rightSidebarResizeColumns ?: currentSettings.rightWidth
            } else 0,
        )
        val (width, opposite) = when (side) {
            SessionSidebarSide.Left -> liveColumns.left to liveColumns.right
            SessionSidebarSide.Right -> liveColumns.right to liveColumns.left
        }
        return width > SessionSidebarSplitterColumns && clampSessionSidebarResize(columns, opposite, width) != null &&
            viewModel.popup.value == ApplicationPopupState.Closed && overlays.menu == null &&
            !runtimeDropdowns.model.expanded
    }

    fun openMenu(menu: ApplicationOverlayMenu) {
        cancelSidebarResizes()
        overlays.openMenu(menu)
    }

    fun runWindowCommand(command: suspend () -> Unit) {
        scope.launch {
            try {
                command()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                onOperationFailure(failure)
            }
        }
    }

    fun collapseWindow(side: ToolWindowSide) {
        when (side) {
            ToolWindowSide.Left -> leftResizeHandle.cancel()
            ToolWindowSide.Right -> rightResizeHandle.cancel()
        }
        if (side == ToolWindowSide.Right) overlays.clearSide(SessionSidebarSide.Right)
        runWindowCommand {
            sidebarSettings.collapse(side)
            if (side == ToolWindowSide.Right && subagentsSelected) subagentsRailFocus.requestFocus()
        }
    }

    fun updateShellSessionRowHover(
        request: ShellSessionInteractionRequest,
        hovered: Boolean,
    ) {
        overlays.hoverChanged(
            ApplicationOverlayHover.Shell(request.side, mosaicShellHover(request), request), hovered,
        )
    }

    fun updateHistoryIndexRowHover(
        request: HistoryIndexInteractionRequest,
        hovered: Boolean,
    ) {
        val side = if (request.side == HistoryIndexSide.Left) SessionSidebarSide.Left else SessionSidebarSide.Right
        overlays.hoverChanged(ApplicationOverlayHover.Index(side, mosaicIndexHover(request), request), hovered)
    }

    LaunchedEffect(
        leftSidebarResizing,
        leftSidebarResizeColumns,
        sidebarConfiguration.leftWidth,
        leftPanelVisible,
        animatedLeftSidebarColumns,
        targetSidebarColumns.left,
    ) {
        if (!leftPanelVisible) {
            leftSidebarResizing = false
            leftSidebarResizeColumns = null
            return@LaunchedEffect
        }
        val resized = leftSidebarResizeColumns ?: return@LaunchedEffect
        if (!leftSidebarResizing && sidebarConfiguration.leftWidth == resized &&
            animatedLeftSidebarColumns == targetSidebarColumns.left
        ) {
            leftSidebarResizeColumns = null
        }
    }
    LaunchedEffect(
        rightSidebarResizing,
        rightSidebarResizeColumns,
        sidebarConfiguration.rightWidth,
        rightPanelVisible,
        animatedRightSidebarColumns,
        targetSidebarColumns.right,
    ) {
        if (!rightPanelVisible) {
            rightSidebarResizing = false
            rightSidebarResizeColumns = null
            return@LaunchedEffect
        }
        val resized = rightSidebarResizeColumns ?: return@LaunchedEffect
        if (!rightSidebarResizing && sidebarConfiguration.rightWidth == resized &&
            animatedRightSidebarColumns == targetSidebarColumns.right
        ) {
            rightSidebarResizeColumns = null
        }
    }

    val indexNavigation = rememberApplicationIndexNavigation(viewModel, frame, onOperationFailure)
    val historySubagentNavigation = rememberApplicationHistorySubagentNavigation(viewModel, frame, onOperationFailure)
    val pointerMotionCapability = rememberTuiPointerMotionCapability()
    val contextInspectionHostEnvironment = ContextInspectionHostEnvironment(
        canShowContent = contextInspectionCanShowContent,
        isOccluded = popup != ApplicationPopupState.Closed ||
            overlays.menu != null ||
            runtimeDropdowns.model.expanded,
        isWindowFocused = terminal.focused,
    )
    CompositionLocalProvider(
        LocalHistoryIndexNavigation provides indexNavigation,
        LocalHistorySubagentNavigation provides historySubagentNavigation,
        LocalTuiPointerMotionCapability provides pointerMotionCapability,
        LocalContextInspectionHostEnvironment provides contextInspectionHostEnvironment,
    ) {
    TuiTheme(colorScheme = tuiColorSchemeFor(terminal.theme)) {
        TuiPopupHost {
            val menuRenderer = remember(this) { MosaicApplicationMenuRenderer(this) }
            val contextAxisAnchor = rememberTuiPopupAnchor()
            val contextInspectionPanelRenderer = if (contextInspectionCanShowContent && rightBody == ToolWindowId.ContextInspection) {
                rememberMosaicContextInspectionRenderer(
                    columns = rightSidebarContentColumns,
                    rows = (contentRows - 1).coerceAtLeast(0),
                    side = SessionSidebarSide.Right,
                    pointerCapability = pointerMotionCapability,
                    axisAnchor = contextAxisAnchor,
                    popupBudgetColumns = contentColumns,
                    popupBudgetRows = contentRows,
                )
            } else null
            val contextInspectionOverlayRenderer = rememberMosaicContextInspectionOverlayRenderer(
                contentColumns = contentColumns,
                contentRows = contentRows,
                pointerCapability = pointerMotionCapability,
                fallbackAxisAnchor = contextAxisAnchor,
            )
            val groupsRenderer = if (leftPanelVisible &&
                (activeLeft == ToolWindowId.Sessions || activeLeft == ToolWindowId.Tasks)
            ) key(activeLeft) {
                rememberMosaicSessionGroupsRenderer(
                    columns = (leftSidebarColumns - SessionSidebarSplitterColumns).coerceAtLeast(0),
                    modifier = Modifier,
                    collapseOnEscape = true,
                    onOpenInteractiveOverlay = {
                        cancelSidebarResizes()
                        dismissContextAxisHover()
                    },
                )
            } else null
            val subagentsRenderer = if (rightPanelVisible && subagentsSelected) {
                rememberMosaicSubagentsRenderer(
                    columns = (rightSidebarColumns - SessionSidebarSplitterColumns).coerceAtLeast(0),
                    onOpenInteractiveOverlay = {
                        cancelSidebarResizes()
                        dismissContextAxisHover()
                    },
                )
            } else null
            val schedulesRenderer = if (leftPanelVisible && activeLeft == ToolWindowId.Schedules) {
                viewModel.schedulesCatalog?.let {
                    rememberMosaicSchedulesSidebar(
                        it,
                        environments = viewModel.sessionCatalog?.environments?.collectAsState()?.value.orEmpty(),
                        onCollapse = { collapseWindow(ToolWindowSide.Left) },
                        onFailure = onOperationFailure,
                        onCopyId = copyText,
                        onOpenInteractiveOverlay = {
                            cancelSidebarResizes()
                            dismissContextAxisHover()
                        },
                    )
                }
            } else null
            Column(
                modifier = Modifier
                    .width(columns)
                    .height(rows)
                    .onPreviewPointerEvent { event ->
                        pointerMotionCapability.recordPointerEvent(event.type, event.button)
                        false
                    }
                    .onPreviewKeyEvent { event ->
                        event == Escape && cancelSidebarResizes()
                    },
            ) {
                MosaicApplicationTabBar(
                    viewModel = viewModel,
                    navigation = navigation,
                    tabs = tabProjection,
                    columns = columns,
                    onOpenSettings = {
                        cancelSidebarResizes()
                        rootActions.openGlobalSettings()
                    },
                    onOperationFailure = onOperationFailure,
                    onOpenTabMenu = { openMenu(ApplicationOverlayMenu.Tab(it)) },
                )
                if (rows >= ApplicationTopBarRows) {
                    ToolWindowBar(terminal.size.columns, activeLeft, activeRight, onToggle = { id ->
                        when (id.side) {
                            ToolWindowSide.Left -> leftResizeHandle.cancel()
                            ToolWindowSide.Right -> rightResizeHandle.cancel()
                        }
                        if (id.side == ToolWindowSide.Right) overlays.clearSide(SessionSidebarSide.Right)
                        runWindowCommand {
                            sidebarSettings.toggle(id)
                            if (id == ToolWindowId.Subagents && subagentsSelected) subagentsRailFocus.requestFocus()
                        }
                    }, subagentsFocus = subagentsRailFocus)
                }
                Box(modifier = Modifier.width(columns).height(contentRows)) {
                    Row(modifier = Modifier.width(columns).height(contentRows)) {
                        if (leftSidebarColumns > 0) {
                            SessionSidebarFrame(
                                side = SessionSidebarSide.Left,
                                columns = leftSidebarColumns,
                                rows = contentRows,
                                modifier = Modifier,
                                resizeHandle = leftResizeHandle,
                                canResizeNow = { canResize(SessionSidebarSide.Left, activeLeft) },
                                onResizeCancel = {
                                    leftSidebarResizing = false
                                    leftSidebarResizeColumns = null
                                },
                                resizable = clampSessionSidebarResize(
                                    columns = columns,
                                    oppositeColumns = rightSidebarColumns,
                                    requestedColumns = leftSidebarColumns,
                                ) != null,
                                onResizeStart = { currentColumns ->
                                    rightResizeHandle.cancel()
                                    dismissContextAxisHover()
                                    val accepted = clampSessionSidebarResize(
                                        columns = columns,
                                        oppositeColumns = rightSidebarColumns,
                                        requestedColumns = currentColumns,
                                    )
                                    if (accepted != null) {
                                        leftSidebarResizeColumns = accepted
                                        leftSidebarResizing = true
                                    }
                                },
                                onResize = { requestedColumns ->
                                    if (leftSidebarResizing) {
                                        clampSessionSidebarResize(
                                            columns = columns,
                                            oppositeColumns = rightSidebarColumns,
                                            requestedColumns = requestedColumns,
                                        )?.let { accepted ->
                                            leftSidebarResizeColumns = accepted
                                        }
                                    }
                                },
                                onResizeEnd = { requestedColumns ->
                                    if (leftSidebarResizing) {
                                        val accepted = clampSessionSidebarResize(
                                            columns = columns,
                                            oppositeColumns = rightSidebarColumns,
                                            requestedColumns = requestedColumns,
                                        ) ?: leftSidebarResizeColumns
                                        leftSidebarResizing = false
                                        if (accepted != null) {
                                            leftSidebarResizeColumns = accepted
                                            if (accepted != sidebarConfiguration.leftWidth) {
                                                scope.launch {
                                                    try {
                                                        sidebarSettings.resizeLeft(accepted)
                                                    } catch (failure: CancellationException) {
                                                        throw failure
                                                    } catch (_: Throwable) {
                                                        if (leftSidebarResizeColumns == accepted) {
                                                            leftSidebarResizeColumns = null
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                },
                            ) { panelColumns ->
                                if (leftPanelVisible && activeLeft == ToolWindowId.Tasks) {
                                    val catalog = viewModel.tasksCatalog
                                    if (catalog == null || groupsRenderer == null) Text("Tasks unavailable", Modifier.width(panelColumns))
                                    else TasksCatalogContent(
                                        catalog, navigation.selectedTab?.let { readSummary(it.agentId)?.rootAgentId }, groupsRenderer,
                                        onFailure = onOperationFailure, onCopyId = copyText,
                                        onCollapse = { collapseWindow(ToolWindowSide.Left) },
                                    )
                                } else if (leftPanelVisible && activeLeft == ToolWindowId.Schedules) {
                                    if (schedulesRenderer == null) Text("Schedules unavailable", Modifier.width(panelColumns))
                                    else schedulesRenderer.Content(panelColumns)
                                } else if (leftPanelVisible && activeLeft == ToolWindowId.Sessions) {
                                    val catalog = viewModel.sessionCatalog
                                    if (catalog == null || groupsRenderer == null) Text("Sessions unavailable", Modifier.width(panelColumns))
                                    else {
                                        val focus = collectSessionGroupFocus(viewModel, frame)
                                        SessionGroupsContent(
                                            viewModel = catalog,
                                            focus = focus,
                                            renderer = groupsRenderer,
                                            onFailure = onOperationFailure,
                                            onCopyId = copyText,
                                            onCollapse = { collapseWindow(ToolWindowSide.Left) },
                                        )
                                    }
                                }
                            }
                        }
                        Box(modifier = Modifier.width(contentColumns).height(contentRows)) {
                            ApplicationPageContent(
                                viewModel, navigation, onOperationFailure,
                                newSession = { draft, submit ->
                                    MosaicNewSessionPage(
                                        viewModel = draft,
                                        columns = contentColumns,
                                        rows = contentRows,
                                        newLineKey = currentNewLineKey,
                                        dropdowns = runtimeDropdowns,
                                        onSubmit = submit,
                                        onBrowseWorkingDirectory = { rootActions.browseWorkingDirectory() },
                                        onOpenSettings = rootActions::openSharedSettings,
                                    )
                                },
                                agentTab = { selected ->
                                    ApplicationPersistedSurfaceContent(frame, agent = { agent ->
                                        val pageTarget = rememberAgentPageActionTarget(selected, agent)
                                        val summary = readSummary(selected.agentId)
                                        val hasParent = summary?.role is AgentTabRole.Subagent
                                        Column(Modifier.width(contentColumns).height(contentRows)) {
                                        if (hasParent && contentRows > 0) {
                                            AgentParentNavigation(viewModel, pageTarget, onOperationFailure) { label, onReturn ->
                                                TuiButton(label, onClick = onReturn)
                                            }
                                        }
                                        val editor = rememberSessionEditor(viewModel, pageTarget)
                                        if (editor != null) AgentRuntimeScreen(
                                            viewModel = agent,
                                            awaitingParentReply = summary?.pendingReply == PendingReply.Parent,
                                            historyViewState = historyRenderStateFor(historyRenderStates, agent.history),
                                            columns = contentColumns,
                                            rows = (contentRows - if (hasParent) 1 else 0).coerceAtLeast(0),
                                            newLineKey = currentNewLineKey,
                                            dropdowns = runtimeDropdowns,
                                            composerFocusRequester = composerFocusRequester,
                                            onOpenHistoryEntryContextMenu = { generation, storageIndex, item, anchor, position ->
                                                openMenu(ApplicationOverlayMenu.History(ApplicationHistoryMenuOpening(
                                                    tab = selected,
                                                    agent = agent,
                                                    generation = generation,
                                                    storageIndex = storageIndex,
                                                    item = item,
                                                    placement = MosaicHistoryMenuPlacement(anchor, position),
                                                )))
                                            },
                                            onBrowseWorkingDirectory = {
                                                if (agent.coreSync.value == AgentCoreSyncState.Ready) {
                                                    rootActions.browseAgentWorkingDirectory(pageTarget)
                                                }
                                            },
                                            sessionSettings = editor,
                                        )
                                        }
                                    }, status = { detail, onRetry ->
                                        PersistedStatus(detail, onRetry, contentColumns, contentRows)
                                    })
                                },
                            )
                        }
                        if (rightSidebarColumns > 0) {
                            SessionSidebar(
                                side = SessionSidebarSide.Right,
                                content = rightBody,
                                selectedAgent = selectedAgent,
                                columns = rightSidebarColumns,
                                rows = contentRows,
                                onHoverChanged = null,
                                resizeHandle = rightResizeHandle,
                                canResizeNow = { canResize(SessionSidebarSide.Right, activeRight) },
                                onResizeCancel = {
                                    rightSidebarResizing = false
                                    rightSidebarResizeColumns = null
                                },
                                onToggleExpanded = { collapseWindow(ToolWindowSide.Right) },
                                onShellSessionHoverChanged = ::updateShellSessionRowHover,
                                onOpenShellSessionOutput = { request ->
                                    val agent = currentSelectedAgent
                                    val opening = mosaicShellMenu(request)
                                    if (agent != null) {
                                        mosaicShellOutputPlacement(opening)?.let { placement ->
                                            cancelSidebarResizes()
                                            overlays.openDirectShellOutput(
                                                ApplicationOverlayMenu.Shell(SessionSidebarSide.Right, opening),
                                                agent,
                                                placement,
                                            )
                                        }
                                    }
                                },
                                onOpenShellSessionMenu = { request ->
                                    openMenu(ApplicationOverlayMenu.Shell(SessionSidebarSide.Right, mosaicShellMenu(request)))
                                },
                                onHistoryIndexHoverChanged = ::updateHistoryIndexRowHover,
                                onOpenHistoryIndexMenu = { request ->
                                    openMenu(ApplicationOverlayMenu.Index(SessionSidebarSide.Right, mosaicIndexMenu(request)))
                                },
                                bodyOverride = if (subagentsRenderer != null) { width, _ ->
                                    MosaicSubagentsSidebar(
                                        viewModel.subagentsSidebar, width, subagentsRenderer,
                                        { collapseWindow(ToolWindowSide.Right) }, onOperationFailure, copyText,
                                    )
                                } else null,
                                resizable = clampSessionSidebarResize(
                                    columns = columns,
                                    oppositeColumns = leftSidebarColumns,
                                    requestedColumns = rightSidebarColumns,
                                ) != null,
                                onResizeStart = { currentColumns ->
                                    leftResizeHandle.cancel()
                                    dismissContextAxisHover()
                                    val accepted = clampSessionSidebarResize(
                                        columns = columns,
                                        oppositeColumns = leftSidebarColumns,
                                        requestedColumns = currentColumns,
                                    )
                                    if (accepted != null) {
                                        rightSidebarResizeColumns = accepted
                                        rightSidebarResizing = true
                                    }
                                },
                                onResize = { requestedColumns ->
                                    if (rightSidebarResizing) {
                                        clampSessionSidebarResize(
                                            columns = columns,
                                            oppositeColumns = leftSidebarColumns,
                                            requestedColumns = requestedColumns,
                                        )?.let { accepted ->
                                            rightSidebarResizeColumns = accepted
                                        }
                                    }
                                },
                                onResizeEnd = { requestedColumns ->
                                    if (rightSidebarResizing) {
                                        val accepted = clampSessionSidebarResize(
                                            columns = columns,
                                            oppositeColumns = leftSidebarColumns,
                                            requestedColumns = requestedColumns,
                                        ) ?: rightSidebarResizeColumns
                                        rightSidebarResizing = false
                                        if (accepted != null) {
                                            rightSidebarResizeColumns = accepted
                                            if (accepted != sidebarConfiguration.rightWidth) {
                                                scope.launch {
                                                    try {
                                                        sidebarSettings.resizeRight(accepted)
                                                    } catch (failure: CancellationException) {
                                                        throw failure
                                                    } catch (_: Throwable) {
                                                        if (rightSidebarResizeColumns == accepted) {
                                                            rightSidebarResizeColumns = null
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                },
                                applicationFrame = frame,
                                contextInspectionRenderer = contextInspectionPanelRenderer,
                                overlays = overlays,
                            )
                        }
                    }
                }
            }

            ApplicationSidebarOverlaysContent(
                overlays, selectedAgent,
                rememberMosaicSidebarOverlayRenderer(contentColumns, contentRows),
                rememberMosaicIndexOverlayRenderer(contentColumns, contentRows),
                isSideVisible = { side -> side == SessionSidebarSide.Right && rightPanelVisible },
                onShellOutputFallback = {
                    val owner = currentSelectedAgent
                    scope.launch {
                        withFrameNanos { }
                        if (overlays.menu == null && currentApplicationPopup == ApplicationPopupState.Closed &&
                            currentSelectedAgent === owner
                        ) currentComposerFocusRequester.requestFocus()
                    }
                },
                application = viewModel,
                focusEditedComposer = { owner ->
                    if (currentSelectedAgent === owner) currentComposerFocusRequester.requestFocus()
                },
                onOperationFailure = onOperationFailure,
                contextInspectionRenderer = contextInspectionOverlayRenderer,
            )
            groupsRenderer?.Overlays()
            subagentsRenderer?.Overlays()
            schedulesRenderer?.Overlays()
            ApplicationMenusContent(
                viewModel = viewModel,
                navigation = navigation,
                selectedAgent = selectedAgent,
                overlays = overlays,
                renderer = menuRenderer,
                focusEditedComposer = { owner ->
                    if (currentSelectedAgent === owner) currentComposerFocusRequester.requestFocus()
                },
                onOperationFailure = onOperationFailure,
                onCopyText = copyText,
            )
            if (runtimeConfiguration != null) {
                RuntimeConfigurationMenus(
                    viewModel = runtimeConfiguration,
                    dropdowns = runtimeDropdowns,
                    onOperationFailure = onOperationFailure,
                    isCurrent = if (selectedAgent != null) {
                        {
                            val tab = navigation.selectedTab
                            tab != null && viewModel.navigation.value.selectedTab === tab && tab.agent.value === selectedAgent
                        }
                    } else {
                        {
                            viewModel.navigation.value.selection == ApplicationTabSelection.NewSession &&
                                viewModel.newSession === activeNewSession
                        }
                    },
                )
            }
            MosaicFrontendToasts(toasts, columns, rows, dismissToast)
            ApplicationPopupContent(
                viewModel, popup, rememberMosaicApplicationPopupRenderer(), onOperationFailure, openMcpUrl,
            )
        }
    }
    }
    }
}

private const val ApplicationTopBarRows: Int = 2
private val Escape = KeyEvent("Escape")
