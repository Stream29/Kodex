package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import io.github.stream29.kodex.app.agent.contract.AgentWorkspaceSyncState
import io.github.stream29.kodex.app.application.contract.*
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.history.contract.HistoryStreamingItem
import io.github.stream29.kodex.app.settings.contract.SettingsPage
import io.github.stream29.kodex.app.ui.UiEditorOverlay
import io.github.stream29.kodex.app.ui.rememberUiEditorFocusHandle
import io.github.stream29.kodex.cli.app.*
import io.github.stream29.kodex.cli.historyindex.LocalHistoryIndexNavigation
import io.github.stream29.kodex.cli.sessioncatalog.SessionGroupsContent
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.SettingsHostCapabilities
import io.github.stream29.kodex.cli.settings.SidebarContent
import io.github.stream29.kodex.cli.settings.ToolWindowId
import io.github.stream29.kodex.cli.settings.ToolWindowSide
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.io.files.Path
import kotlin.math.ceil

@Composable
public actual fun ComposeApplicationScreen(
    viewModel: ApplicationViewModel,
    newLineKey: StateFlow<NewLineKey>,
    sidebarSettings: SidebarSettingsViewModel,
    onOperationFailure: (Throwable) -> Unit,
    openExternalUrl: suspend (String) -> Boolean,
    capabilities: SettingsHostCapabilities,
    browserSession: BrowserSessionDisplay?,
) {
    CompositionLocalProvider(LocalGraphicalHostCapabilities provides capabilities) {
        key(GraphicalRootOwnerKey(viewModel), GraphicalRootOwnerKey(sidebarSettings)) {
            GraphicalApplication(viewModel, newLineKey, sidebarSettings, onOperationFailure, openExternalUrl, browserSession)
        }
    }
}

@Composable
private fun GraphicalApplication(
    viewModel: ApplicationViewModel,
    newLineKey: StateFlow<NewLineKey>,
    sidebarSettings: SidebarSettingsViewModel,
    onOperationFailure: (Throwable) -> Unit,
    openExternalUrl: suspend (String) -> Boolean,
    browserSession: BrowserSessionDisplay?,
) {
    val frame = collectApplicationFrame(viewModel)
    val currentNewLineKey = newLineKey.collectAsState().value
    val configuration = sidebarSettings.state.collectAsState().value
    val observedWidths = sidebarSettings.requestedWidths.collectAsState()
    val actions = rememberApplicationRootActions(viewModel, onOperationFailure)
    val leftExpanded = configuration.activeLeft != null
    val rightTool = configuration.activeRight
    val rightContent = when (rightTool) {
        ToolWindowId.HistoryIndex -> SidebarContent.HistoryIndex
        ToolWindowId.TerminalSessions -> SidebarContent.TerminalSessions
        else -> SidebarContent.None
    }
    val rightExpanded = rightTool != null
    val overlays = rememberApplicationOverlays(frame.selectedAgent, SidebarContent.None, rightContent, frame.popup)
    val applicationMenuRenderer = rememberComposeApplicationMenuRenderer()
    val historyStates = remember { mutableListOf<Pair<AgentHistoryViewModel, ComposeHistoryViewState>>() }
    retainApplicationHistoryWidgetStates(
        historyStates, frame.tabs.tabs.mapNotNull { it.agent?.history },
    )
    val composerFocus = key(GraphicalRootOwnerKey(frame.selectedAgent)) { rememberUiEditorFocusHandle() }
    val report by rememberUpdatedState(onOperationFailure)
    val scope = rememberCoroutineScope()
    val settingsFocus = remember { SettingsEntryFocus() }
    settingsFocus.RestoreOnClose(frame.popup)
    var rightMounted by remember { mutableStateOf(false) }
    val leftRailFocus = remember { FocusRequester() }
    val rightRailFocus = remember { FocusRequester() }
    val toolRailRequesters = remember { ToolWindowId.entries.associateWith { FocusRequester() } }
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val measuredColumn = measurer.measure(AnnotatedString("0"), style = MaterialTheme.typography.bodyMedium)
    val columnPixels = (measuredColumn.getLineRight(0) - measuredColumn.getLineLeft(0)).coerceAtLeast(1f)

    fun command(block: suspend () -> Unit) {
        scope.launch {
            try { block() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Throwable) { report(failure) }
        }
    }
    fun openSettings(
        afterOpen: suspend (ApplicationPopupState.Settings) -> Unit = {},
        open: suspend () -> ApplicationPopupState.Settings?,
    ) {
        val entry = settingsFocus.invokingEntry
        command {
            val popup = open() ?: return@command
            settingsFocus.opened(popup, entry)
            afterOpen(popup)
        }
    }
    fun focusRail(side: ToolWindowSide, target: ToolWindowId? = null) {
        try {
            val requester = target?.let(toolRailRequesters::get)
                ?: if (side == ToolWindowSide.Left) leftRailFocus else rightRailFocus
            requester.requestFocus()
        } catch (_: IllegalStateException) { }
    }
    fun clearToolWindowOverlay(side: ToolWindowSide) {
        if (side == ToolWindowSide.Right) overlays.clearSide(SessionSidebarSide.Right)
    }
    fun collapse(side: ToolWindowSide) {
        val active = if (side == ToolWindowSide.Left) sidebarSettings.state.value.activeLeft else sidebarSettings.state.value.activeRight
        clearToolWindowOverlay(side)
        command {
            sidebarSettings.collapse(side)
            focusRail(side, active)
        }
    }
    val rightSide = SessionSidebarSide.Right
    val currentAgent by rememberUpdatedState(frame.selectedAgent)
    val rightRenderer = rememberComposeSessionSidebarRenderer(
        onShellHoverChanged = { origin, entered -> overlays.hoverChanged(ApplicationOverlayHover.Shell(rightSide, origin), entered) },
        onOpenShellOutput = { opening ->
            val agent = currentAgent
            if (agent != null) captureComposeShellOutputPlacement(opening)?.let { placement ->
                overlays.openDirectShellOutput(ApplicationOverlayMenu.Shell(rightSide, opening), agent, placement)
            }
        },
        onOpenShellMenu = { overlays.openMenu(ApplicationOverlayMenu.Shell(rightSide, it)) },
        onIndexHoverChanged = { origin, entered -> overlays.hoverChanged(ApplicationOverlayHover.Index(rightSide, origin), entered) },
        onOpenIndexMenu = { overlays.openMenu(ApplicationOverlayMenu.Index(rightSide, it)) },
    )

    val popupForFocus = rememberUpdatedState(frame.popup)
    val indexNavigation = rememberApplicationIndexNavigation(viewModel, frame, onOperationFailure)
    Surface(Modifier.fillMaxSize()) {
        CompositionLocalProvider(
            LocalSidebarFocusRestoreAllowed provides {
                overlays.menu == null && popupForFocus.value == ApplicationPopupState.Closed
            },
            LocalHistoryIndexNavigation provides indexNavigation,
            LocalSettingsEntryFocus provides settingsFocus,
        ) {
        Box(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize()) {
                ComposeApplicationTabBar(
                    viewModel, frame.tabs,
                    command = { command(it) },
                    onOpenTabMenu = { overlays.openMenu(ApplicationOverlayMenu.Tab(it)) },
                    onOpenSettings = { openSettings { viewModel.openSettingsPopup(null, SettingsPage.General) } },
                )
                BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                    val railWidth = minOf(40.dp, maxWidth / 4f)
                    val viewportPixels = with(density) { maxWidth.toPx() }
                    val viewportColumns = (viewportPixels / columnPixels).toInt().coerceAtLeast(1)
                    LaunchedEffect(sidebarSettings, viewportColumns) { sidebarSettings.initializeViewport(viewportColumns) }
                    val viewportWidth = with(density) { maxWidth.roundToPx() }
                    val railPixels = with(density) { railWidth.roundToPx() }
                    val panelSpace = viewportWidth - 2 * railPixels
                    val dockBudget = panelSpace - with(density) { ceil(MinimumGraphicalBodyWidth.toPx()).toInt() }
                    val splitterPixels = with(density) { GraphicalSidebarSplitterWidth.roundToPx() }
                    val hitPixels = with(density) { GraphicalSidebarHitWidth.roundToPx() }
                    val minimumSidebar = with(density) { ceil(MinimumGraphicalSidebarWidth.toPx()).toInt() }
                    val drawerMinimum = with(density) { MinimumGraphicalSidebarWidth.roundToPx() }
                    val dockBoth = dockBudget >= 2 * (minimumSidebar + splitterPixels)
                    val dockSingle = dockBudget >= minimumSidebar + splitterPixels
                    val canShowPanel = panelSpace >= drawerMinimum
                    var preferredNarrowSide by remember(dockBoth) { mutableStateOf<ToolWindowSide?>(null) }
                    val narrowSide = when (preferredNarrowSide) {
                        ToolWindowSide.Left -> ToolWindowSide.Left.takeIf { leftExpanded }
                        ToolWindowSide.Right -> ToolWindowSide.Right.takeIf { rightExpanded }
                        null -> when {
                            leftExpanded -> ToolWindowSide.Left
                            rightExpanded -> ToolWindowSide.Right
                            else -> null
                        }
                    }
                    val leftShown = canShowPanel && leftExpanded && (dockBoth || narrowSide == ToolWindowSide.Left)
                    val rightShown = canShowPanel && rightExpanded && (dockBoth || narrowSide == ToolWindowSide.Right)
                    val drawerSide = narrowSide.takeIf { canShowPanel && !dockSingle }
                    val leftDocked = leftShown && drawerSide == null
                    val rightDocked = rightShown && drawerSide == null
                    // Left edge controls are only 4 dp inside the panel. The right pane's
                    // controls and row labels already have clearance on their splitter side.
                    val hitOverhangLeft = hitPixels / 2 - splitterPixels / 2
                    val leftControlInset = with(density) {
                        if (leftDocked) (hitOverhangLeft - 4.dp.roundToPx()).coerceAtLeast(0).toDp() else 0.dp
                    }
                    val space = DockedSidebarSpace(dockBudget, splitterPixels, minimumSidebar, columnPixels, leftDocked, rightDocked)
                    val layoutHistory = remember { DockedLayoutHistory() }
                    // Observe the flow, but read its current value if a synchronous commit just
                    // cleared a preview and the collector hasn't caught up yet.
                    val observed = observedWidths.value
                    val requests = sidebarSettings.requestedWidths.value.let { if (it == observed) observed else it }
                    val layout = allocateDockedSidebars(space, requests, layoutHistory.previous)
                    SideEffect { layoutHistory.previous = layout }
                    val resizeEnabled = frame.popup == ApplicationPopupState.Closed && overlays.menu == null
                    val leftPreview = remember(layout, resizeEnabled) { mutableStateOf<Int?>(null) }
                    val rightPreview = remember(layout, resizeEnabled) { mutableStateOf<Int?>(null) }
                    val leftPixels = leftPreview.value ?: layout.left
                    val rightPixels = rightPreview.value ?: layout.right
                    fun resizeAllowed(): Boolean =
                        viewModel.popup.value == ApplicationPopupState.Closed && overlays.menu == null &&
                            sidebarSettings.requestedWidths.value == requests &&
                            sidebarSettings.state.value.let {
                                it.activeLeft == configuration.activeLeft && it.activeRight == configuration.activeRight
                            }
                    fun commitWidth(side: ToolWindowSide, pixels: Int) {
                        try { sidebarSettings.resizeRequestedWidth(side, pixels.toDouble() / columnPixels) }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (failure: Throwable) { report(failure) }
                    }

                    fun toggle(id: ToolWindowId) {
                        val configured = if (id.side == ToolWindowSide.Left) configuration.activeLeft else configuration.activeRight
                        val shown = if (id.side == ToolWindowSide.Left) leftShown else rightShown
                        if (!dockBoth) {
                            preferredNarrowSide = id.side
                            if (id.side == ToolWindowSide.Left && !shown) clearToolWindowOverlay(ToolWindowSide.Right)
                        }
                        // Selecting the suppressed side reveals it without changing either saved selection.
                        if (canShowPanel && !shown && id == configured) return
                        clearToolWindowOverlay(id.side)
                        command {
                            sidebarSettings.toggle(id)
                            if (id == ToolWindowId.Subagents && configured == id) focusRail(id.side, id)
                        }
                    }
                    fun collapsePanel(side: ToolWindowSide) {
                        if (!dockBoth) preferredNarrowSide = side
                        collapse(side)
                    }
                    val leftPanel: @Composable (Modifier) -> Unit = { modifier ->
                        Box(modifier.semantics { contentDescription = "Left sidebar" }) {
                            if (configuration.activeLeft == ToolWindowId.Tasks) {
                                val catalog = viewModel.tasksCatalog
                                if (catalog != null) {
                                    ComposeTasksCatalog(catalog, frame.navigation.selectedRootAgentId,
                                        leftControlInset, onOperationFailure)
                                } else {
                                    Text("Tasks unavailable", Modifier.padding(8.dp), style = MaterialTheme.typography.bodySmall)
                                }
                                return@Box
                            }
                            if (configuration.activeLeft == ToolWindowId.Schedules) {
                                val catalog = viewModel.schedulesCatalog
                                if (catalog != null) {
                                    val environments = viewModel.sessionCatalog?.environments?.collectAsState()?.value.orEmpty()
                                    val labels = remember(environments) {
                                        environments.associate { it.environmentId.value to it.displayName }
                                    }
                                    ComposeSchedulesCatalog(
                                        catalog, leftControlInset, onOperationFailure, frame.navigation.selectedRootAgentId, labels,
                                    )
                                } else {
                                    Text("Schedules unavailable", Modifier.padding(8.dp), style = MaterialTheme.typography.bodySmall)
                                }
                                return@Box
                            }
                            val catalog = viewModel.sessionCatalog
                            if (catalog != null) {
                                val focus = collectSessionGroupFocus(viewModel, frame)
                                SessionGroupsContent(
                                    catalog, focus, rememberComposeSessionGroupsRenderer(leftControlInset),
                                    onFailure = onOperationFailure,
                                )
                            } else {
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = 4.dp).padding(end = leftControlInset),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text("Sessions unavailable", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                    val rightPanel: @Composable (Modifier) -> Unit = { modifier ->
                        DisposableEffect(Unit) { rightMounted = true; onDispose { rightMounted = false } }
                        Box(modifier.semantics { contentDescription = "Right sidebar" }) {
                            val onCollapse = { collapsePanel(ToolWindowSide.Right) }
                            if (rightTool == ToolWindowId.Subagents) {
                                rightRenderer.Frame(rightSide, {
                                    rightRenderer.Header(rightSide, rightContent, "Subagents", onCollapse)
                                }) {
                                    SubagentsSidebarRenderer(viewModel.subagentsSidebar, onOperationFailure, onCollapse)
                                }
                            } else if (rightTool == ToolWindowId.SessionConfig) {
                                rightRenderer.Frame(
                                    rightSide,
                                    { rightRenderer.Header(rightSide, SidebarContent.None, "Session Config", onCollapse) },
                                ) {
                                    val selectedBuiltIn = frame.navigation.selectedTab
                                    val selectedAgent = frame.selectedAgent
                                    when {
                                        selectedBuiltIn != null && selectedAgent != null -> {
                                            key(GraphicalRootOwnerKey(selectedBuiltIn), GraphicalRootOwnerKey(selectedAgent)) {
                                                val pageTarget = rememberAgentPageActionTarget(selectedBuiltIn, selectedAgent)
                                                val retryWorkspaceSync = remember(GraphicalRootOwnerKey(selectedAgent)) {
                                                    { selectedAgent.retryWorkspaceSync() }
                                                }
                                                ComposeBuiltInSessionConfigBody(
                                                    agent = selectedAgent,
                                                    onBrowseWorkingDirectory = {
                                                        if (selectedAgent.workspaceSyncState.value is AgentWorkspaceSyncState.Synced) {
                                                            actions.browseAgentWorkingDirectory(pageTarget)
                                                        }
                                                    },
                                                    onOpenSettings = {
                                                        openSettings { viewModel.openAgentSettingsPopup(pageTarget) }
                                                    },
                                                    onRetryWorkspaceSync = retryWorkspaceSync,
                                                    onOperationFailure = onOperationFailure,
                                                    isCurrent = {
                                                        viewModel.navigation.value.selectedTab === selectedBuiltIn &&
                                                            pageTarget.isCurrent()
                                                    },
                                                )
                                            }
                                        }
                                        else -> {
                                            ComposeSessionConfigPlaceholder(
                                                isNewSession = frame.navigation.selection == ApplicationTabSelection.NewSession,
                                            )
                                        }
                                    }
                                }
                            } else if (frame.selectedAgent == null) {
                                val label = if (rightContent == SidebarContent.HistoryIndex) "History Index" else "Terminal sessions"
                                rightRenderer.Frame(rightSide, { rightRenderer.Header(rightSide, rightContent, label, onCollapse) }) {
                                    Text(
                                        "Select a session to use this tool window.", Modifier.padding(12.dp),
                                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            } else {
                                SessionSidebarContent(rightSide, rightContent, frame.selectedAgent, rightRenderer, onCollapse)
                            }
                        }
                    }
                    Row(Modifier.fillMaxSize().onKeyEvent { event ->
                        if (drawerSide != null && frame.popup == ApplicationPopupState.Closed && overlays.menu == null &&
                            event.type == KeyEventType.KeyDown && event.key == Key.Escape
                        ) {
                            collapsePanel(drawerSide)
                            true
                        } else false
                    }) {
                        ComposeToolWindowRail(
                            ToolWindowSide.Left, configuration.activeLeft.takeIf { leftShown || !canShowPanel }, ::toggle,
                            Modifier.width(railWidth).focusRequester(leftRailFocus),
                            itemFocusRequester = toolRailRequesters::get,
                        )
                        if (leftDocked) {
                            leftPanel(Modifier.width(with(density) { leftPixels.toDp() }).fillMaxHeight())
                            Box(
                                Modifier.width(GraphicalSidebarSplitterWidth).fillMaxHeight()
                                    .background(MaterialTheme.colorScheme.surfaceContainerLow),
                            ) {
                                Box(
                                    Modifier.align(Alignment.CenterEnd).width(1.dp).fillMaxHeight()
                                        .background(MaterialTheme.colorScheme.outlineVariant),
                                )
                            }
                        }
                        Box(Modifier.weight(1f).fillMaxHeight().semantics { contentDescription = "Session surface" }) {
                            ApplicationPageContent(
                                viewModel, frame.navigation, onOperationFailure,
                                newSession = { draft, submit ->
                                    ComposeNewSessionScreen(
                                        viewModel = draft,
                                        newLineKey = currentNewLineKey,
                                        onSubmit = submit,
                                        onBrowseWorkingDirectory = { actions.browseWorkingDirectory(draft) },
                                        onOpenSettings = { openSettings { viewModel.openSettingsPopup(null, SettingsPage.NewSession) } },
                                        onOperationFailure = onOperationFailure,
                                        isConfigurationCurrent = {
                                            viewModel.navigation.value.selection == ApplicationTabSelection.NewSession
                                        },
                                    )
                                },
                                agentTab = { selected ->
                                    val selectedTitle = selected.name.collectAsState().value
                                    ApplicationPersistedSurfaceContent(frame, agent = { agent ->
                                        val workspaceSyncState = agent.workspaceSyncState.collectAsState().value
                                        val acpConfigOptions = agent.acpConfigOptions.collectAsState().value
                                        val executionUnavailable = agent.executionUnavailable.collectAsState().value
                                        val runtimeConfiguration = agent.runtimeConfiguration.state.collectAsState().value
                                        val retryWorkspaceSync = remember(GraphicalRootOwnerKey(agent)) {
                                            { agent.retryWorkspaceSync() }
                                        }
                                        val cancelAgent = remember(GraphicalRootOwnerKey(agent)) {
                                            { agent.cancel() }
                                        }
                                        val retained = applicationHistoryWidgetStateFor(historyStates, agent.history, ::ComposeHistoryViewState)
                                        val renderer = rememberComposeAgentPageRenderer(
                                            retained, composerFocus = composerFocus,
                                            onOpenHistoryContextMenu = { generation, index, item, placement ->
                                                val display = if (retained.canToggleStoredMarkdown(agent.history, generation, index, item)) {
                                                    ApplicationHistoryDisplayOption(
                                                        if (retained.markdownModes.storedIsRaw(generation, index)) "Show rendered" else "Show raw",
                                                    ) {
                                                        val current = overlays.menu as? ApplicationOverlayMenu.History
                                                        val opening = current?.opening
                                                        if (current != null && opening != null && opening.tab === selected && opening.agent === agent &&
                                                            opening.generation == generation && opening.storageIndex == index &&
                                                            opening.item === item && opening.placement === placement &&
                                                            viewModel.navigation.value.selectedTab === selected &&
                                                            selected.agent.value === agent &&
                                                            applicationMenuRenderer.isHistoryPlaced(placement) &&
                                                            retained.canToggleStoredMarkdown(agent.history, generation, index, item) &&
                                                            overlays.dismissMenu(current)
                                                        ) retained.markdownModes.toggleStored(generation, index)
                                                    }
                                                } else null
                                                overlays.openMenu(ApplicationOverlayMenu.History(ApplicationHistoryMenuOpening(
                                                    selected, agent, generation, index, item, placement, display,
                                                )))
                                            },
                                            onOpenStreamingHistoryContextMenu = { generation, item, placement ->
                                                if (retained.canToggleStreamingMarkdown(agent.history, generation, item)) {
                                                    overlays.openMenu(ApplicationOverlayMenu.StreamingHistory(
                                                        ApplicationStreamingHistoryMenuOpening(selected, agent, generation, item, placement),
                                                    ))
                                                }
                                            },
                                            workspaceSyncState = workspaceSyncState,
                                            onRetryWorkspaceSync = retryWorkspaceSync,
                                            sessionTitle = selectedTitle,
                                            onCancel = cancelAgent,
                                            acpConfigOptions = acpConfigOptions,
                                            executionUnavailable = executionUnavailable,
                                            runtimeConfiguration = runtimeConfiguration,
                                        )
                                        val pageTarget = rememberAgentPageActionTarget(selected, agent)
                                        AgentPageContent(
                                            agent, currentNewLineKey, renderer,
                                            {
                                                if (agent.workspaceSyncState.value is AgentWorkspaceSyncState.Synced) {
                                                    actions.browseAgentWorkingDirectory(pageTarget)
                                                }
                                            },
                                            { openSettings { viewModel.openAgentSettingsPopup(pageTarget) } },
                                        )
                                    }, status = { Text(it, Modifier.padding(16.dp)) })
                                },
                            )
                            if (drawerSide != null) {
                                val isLeft = drawerSide == ToolWindowSide.Left
                                val columns = if (isLeft) configuration.leftWidth else configuration.rightWidth
                                val maxDrawerWidth = with(density) { MaximumGraphicalDrawerWidth.roundToPx() }
                                val drawerWidth = (columns * columnPixels)
                                    .coerceIn(drawerMinimum.toFloat(), minOf(panelSpace, maxDrawerWidth).toFloat())
                                UiEditorOverlay {
                                    Box(
                                        Modifier.matchParentSize().background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.25f))
                                            .clickable(onClickLabel = "Dismiss sidebar") { collapsePanel(drawerSide) }
                                            .semantics { contentDescription = "Dismiss sidebar" },
                                    )
                                    Surface(
                                        Modifier.align(if (isLeft) Alignment.CenterStart else Alignment.CenterEnd)
                                            .width(with(density) { drawerWidth.toDp() }).fillMaxHeight(),
                                        color = MaterialTheme.colorScheme.surfaceContainer,
                                    ) {
                                        val panel = if (isLeft) leftPanel else rightPanel
                                        panel(Modifier.fillMaxSize())
                                    }
                                }
                            }
                        }
                        if (rightDocked) {
                            Box(
                                Modifier.width(GraphicalSidebarSplitterWidth).fillMaxHeight()
                                    .background(MaterialTheme.colorScheme.surfaceContainerLow),
                            ) {
                                Box(
                                    Modifier.align(Alignment.CenterStart).width(1.dp).fillMaxHeight()
                                        .background(MaterialTheme.colorScheme.outlineVariant),
                                )
                            }
                            rightPanel(Modifier.width(with(density) { rightPixels.toDp() }).fillMaxHeight())
                        }
                        ComposeToolWindowRail(
                            ToolWindowSide.Right, configuration.activeRight.takeIf { rightShown || !canShowPanel }, ::toggle,
                            Modifier.width(railWidth).focusRequester(rightRailFocus),
                            itemFocusRequester = toolRailRequesters::get,
                        )
                    }
                    // Only these two strips are in front of the Row. They don't participate in
                    // its measurement, and popups remain in their existing layers above it.
                    @Composable
                    fun Splitter(side: ToolWindowSide, gutterStart: Int, width: Int, preview: MutableState<Int?>) {
                        GraphicalSidebarSplitter(
                            side, width, minimumSidebar, layout.maximum(side), columnPixels, preview, resizeEnabled,
                            ::resizeAllowed, { commitWidth(side, it) },
                            Modifier.zIndex(1f).offset {
                                IntOffset(gutterStart - hitOverhangLeft, 0)
                            },
                        )
                    }
                    if (leftDocked) Splitter(ToolWindowSide.Left, railPixels + leftPixels, leftPixels, leftPreview)
                    if (rightDocked) Splitter(
                        ToolWindowSide.Right, viewportWidth - railPixels - rightPixels - splitterPixels, rightPixels, rightPreview,
                    )
                }
            }
            ApplicationSidebarOverlaysContent(
                overlays, frame.selectedAgent, rightRenderer, rememberComposeHistoryIndexRenderer(),
                isSideVisible = { side -> side == rightSide && rightContent != SidebarContent.None && rightMounted },
                onShellOutputFallback = { focusRail(ToolWindowSide.Right) },
                application = viewModel,
                focusEditedComposer = { owner -> if (frame.selectedAgent === owner) composerFocus.requestFocus() },
                onOperationFailure = onOperationFailure,
            )
            ApplicationMenusContent(
                viewModel, frame.navigation, frame.selectedAgent,
                (overlays.menu as? ApplicationOverlayMenu.Tab)?.opening,
                (overlays.menu as? ApplicationOverlayMenu.History)?.opening,
                applicationMenuRenderer,
                admitTab = { expected ->
                    val current = overlays.menu as? ApplicationOverlayMenu.Tab
                    if (current?.opening === expected) overlays.dismissMenu(current) else false
                },
                admitHistory = { expected ->
                    val current = overlays.menu as? ApplicationOverlayMenu.History
                    if (current?.opening === expected) overlays.dismissMenu(current) else false
                },
                focusEditedComposer = { owner -> if (frame.selectedAgent === owner) composerFocus.requestFocus() },
                onOperationFailure = onOperationFailure,
            )
            val streamingMenu = overlays.menu as? ApplicationOverlayMenu.StreamingHistory
            if (streamingMenu != null) {
                val opening = streamingMenu.opening
                val widget = historyStates.firstOrNull { it.first === opening.agent.history }?.second
                val presentation = opening.agent.history.presentation?.collectAsState()?.value
                val window = presentation?.window ?: opening.agent.history.historyItems.collectAsState().value
                val streaming = presentation?.streaming ?: opening.agent.history.streamingItem.collectAsState().value
                val valid = opening.tab === frame.navigation.selectedTab && opening.agent === frame.selectedAgent &&
                    window.generation == opening.generation && streaming is HistoryStreamingItem.Output &&
                    streaming.sameStreamAs(opening.item) && widget != null &&
                    widget.canToggleStreamingMarkdown(opening.agent.history, opening.generation, opening.item) &&
                    applicationMenuRenderer.isHistoryPlaced(opening.placement)
                LaunchedEffect(streamingMenu, valid) { if (!valid) overlays.dismissMenu(streamingMenu) }
                if (valid) {
                    val streamId = opening.item.streamIdentity()
                    val raw = widget.markdownModes.streamIsRaw(opening.generation, streamId)
                    applicationMenuRenderer.History(
                        opening.placement,
                        listOf(ApplicationMenuEntry.Action("history-display-mode", if (raw) "Show rendered" else "Show raw") {
                            if (overlays.menu === streamingMenu &&
                                viewModel.navigation.value.selectedTab === opening.tab &&
                                opening.tab.agent.value === opening.agent &&
                                applicationMenuRenderer.isHistoryPlaced(opening.placement) &&
                                widget.canToggleStreamingMarkdown(opening.agent.history, opening.generation, opening.item) &&
                                overlays.dismissMenu(streamingMenu)
                            ) widget.markdownModes.toggleStream(opening.generation, streamId)
                        }),
                    ) { overlays.dismissMenu(streamingMenu) }
                }
            }
            ApplicationPopupContent(
                viewModel, frame.popup, rememberComposeApplicationPopupRenderer(browserSession, openExternalUrl),
                onOperationFailure, openExternalUrl,
            )
        }
        }
    }
}

private class DockedLayoutHistory(var previous: DockedSidebarLayout? = null)
private class GraphicalRootOwnerKey(private val owner: Any?) {
    override fun equals(other: Any?): Boolean = other is GraphicalRootOwnerKey && other.owner === owner
    override fun hashCode(): Int = 0
}

private val GraphicalSidebarSplitterWidth = 8.dp
private val MinimumGraphicalBodyWidth = 320.dp
private val MinimumGraphicalSidebarWidth = 220.dp
private val MaximumGraphicalDrawerWidth = 320.dp
internal val LocalGraphicalHostCapabilities = staticCompositionLocalOf { SettingsHostCapabilities() }
