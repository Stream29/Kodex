package io.github.stream29.kodex.app.ui.compose

import io.github.stream29.kodex.frontend.component.widgets.ui.LocalAgentSummaryReader
import io.github.stream29.kodex.frontend.component.widgets.ui.readSummary
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.WorkingDirectoryTarget
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import io.github.stream29.kodex.frontend.component.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.frontend.component.agent.contract.AgentLifecycleState
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.sessioncatalog.viewmodel.contract.*
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.session.contract.AgentTabRole
import io.github.stream29.kodex.frontend.component.session.contract.PersistedSessionLifecycleState
import io.github.stream29.kodex.app.sessioncatalog.contract.PendingReply
import io.github.stream29.kodex.app.sessioncatalog.contract.pendingReply
import io.github.stream29.kodex.app.sessioncatalog.contract.role
import io.github.stream29.kodex.cli.settings.SettingsSectionId
import io.github.stream29.kodex.cli.app.rememberSessionEditor
import io.github.stream29.kodex.app.web.renderer.ui.LocalBrowserFocusHost
import io.github.stream29.kodex.frontend.component.widgets.ui.UiEditorOverlay
import io.github.stream29.kodex.frontend.component.widgets.ui.UiEditorOverlayStratum
import io.github.stream29.kodex.frontend.component.widgets.ui.isUiEditorObscured
import io.github.stream29.kodex.frontend.component.widgets.ui.rememberUiEditorFocusHandle
import io.github.stream29.kodex.cli.app.*
import io.github.stream29.kodex.frontend.component.history.view.LocalHistorySubagentNavigation
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.LocalHistoryIndexNavigation
import io.github.stream29.kodex.frontend.component.sessioncatalog.view.sessioncatalog.SessionGroupsContent
import io.github.stream29.kodex.frontend.component.sessioncatalog.view.sessioncatalog.TasksCatalogContent
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.LocalBrowserSession
import io.github.stream29.kodex.cli.settings.LocalDocumentPreviewPreference
import io.github.stream29.kodex.frontend.component.widgets.ui.SettingsRenderer
import io.github.stream29.kodex.frontend.component.widgets.ui.UiChoiceOption
import io.github.stream29.kodex.cli.settings.BrowserSessionPresentation
import io.github.stream29.kodex.cli.settings.SettingsHostCapabilities
import io.github.stream29.kodex.cli.settings.SettingsNavState
import io.github.stream29.kodex.cli.settings.ToolWindowId
import io.github.stream29.kodex.cli.settings.ToolWindowSide
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.w3c.dom.HTMLElement
import org.w3c.dom.events.Event
import org.w3c.dom.events.KeyboardEvent
import androidx.compose.ui.unit.Density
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
    CompositionLocalProvider(
        LocalGraphicalHostCapabilities provides capabilities,
        LocalBrowserSession provides browserSession?.let { session ->
            val action = session.signOut
            val label = session.label?.takeIf { it.isNotBlank() }
            if (action == null && label == null) null else BrowserSessionPresentation(
                label = label,
                notice = if (action == null) "This session is managed by your host." else null,
                pending = action?.pending == true,
                canRequest = action != null && !action.pending && action.confirmationMessage == null,
                failure = action?.failure,
                request = action?.request,
            )
        },
        LocalAgentSummaryReader provides rememberApplicationSummaries(viewModel),
    ) {
        key(GraphicalRootOwnerKey(viewModel), GraphicalRootOwnerKey(sidebarSettings)) {
            GraphicalApplication(viewModel, newLineKey, sidebarSettings, onOperationFailure, openExternalUrl, browserSession)
        }
    }
}

internal fun Modifier.workspaceBackground(occluded: Boolean, focused: MutableState<Boolean>): Modifier =
    onFocusChanged { focused.value = it.hasFocus }
        .focusProperties { if (occluded) onEnter = { cancelFocusChange() } }
        .focusGroup()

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
    val currentNewLineKey = key(frame.popup == ApplicationPopupState.Closed) { newLineKey.collectAsState().value }
    val configuration = sidebarSettings.state.collectAsState().value
    val observedWidths = sidebarSettings.requestedWidths.collectAsState()
    val actions = rememberApplicationRootActions(viewModel, onOperationFailure)
    val files = viewModel.environmentFiles
    val preview = viewModel.environmentPreview
    val fileReader = viewModel.environmentFileReader
    val workspaceAvailable = files != null && preview != null
    val filesState = files?.state?.collectAsState()?.value
    val previewState = preview?.state?.collectAsState()?.value ?: EnvironmentPreviewState.Empty
    val previewBusy = previewState.isSavingOrReconciling()
    val previewActivation = preview?.activationRequests?.collectAsState()?.value
    val pendingPreviewReplacement = preview?.pendingReplacement?.collectAsState()?.value == true
    val previewFile = previewState as? EnvironmentPreviewState.File
    val htmlBundle = (previewFile?.htmlBundleState as? EnvironmentHtmlBundleState.Loaded)?.bundle
    val htmlPlacement = remember { EnvironmentHtmlPlacement() }
    val mermaidCache = rememberMermaidCache()
    val enlargedController = remember { EnlargedPreviewController() }
    DisposableEffect(enlargedController) {
        onDispose { enlargedController.dispose() }
    }
    val browserFocusHost = LocalBrowserFocusHost.current
    val environments = if (workspaceAvailable) viewModel.newSession.environments.collectAsState().value else emptyList()
    val referenceEnvironmentsHolder = remember { arrayOf<List<ReferenceEnvironment>>(emptyList()) }
    val projectedReferenceEnvironments = environments.mapNotNull { env ->
        if (env.status == EnvironmentStatus.Revoked) null
        else ReferenceEnvironment(env.environmentId.value, env.displayName, env.osPlatform)
    }
    val referenceEnvironments = if (referenceEnvironmentsHolder[0] == projectedReferenceEnvironments) {
        referenceEnvironmentsHolder[0]
    } else {
        projectedReferenceEnvironments.also { referenceEnvironmentsHolder[0] = it }
    }
    val previewEnvironment = environments.firstOrNull { it.environmentId.value == previewFile?.location?.environmentId }
    val previewTitle = when (previewState) {
        EnvironmentPreviewState.Empty -> "Preview"
        is EnvironmentPreviewState.Review -> "Review"
        is EnvironmentPreviewState.File -> {
            val load = previewState.loadState
            val posix = if (load is EnvironmentFileLoadState.Loaded) {
                isPosixCanonicalPath(load.payload.canonicalPath)
            } else when (previewEnvironment?.osPlatform) {
                OsPlatform.Linux, OsPlatform.Macos -> true
                OsPlatform.Windows, null -> false
            }
            environmentFileName(previewState.location.path, posix)
        }
    }
    val leftExpanded = configuration.activeLeft != null
    val rightTool = configuration.activeRight
    val rightBody = rightTool.sharedSidebarTool
    val rightExpanded = rightTool != null
    val overlays = rememberApplicationOverlays(frame.selectedAgent, rightBody, frame.popup)
    val applicationMenuRenderer = rememberComposeApplicationMenuRenderer()
    val historyStates = remember { mutableListOf<Pair<AgentHistoryViewModel, ComposeHistoryViewState>>() }
    retainApplicationHistoryWidgetStates(
        historyStates, frame.tabs.tabs.mapNotNull { it.agent?.history },
    )
    val composerFocus = key(GraphicalRootOwnerKey(frame.selectedAgent)) { rememberUiEditorFocusHandle() }
    val report by rememberUpdatedState(onOperationFailure)
    val scope = rememberCoroutineScope()
    val copyId = rememberBrowserIdCopy(viewModel.toastHost)
    val settingsFocus = remember { SettingsEntryFocus() }
    settingsFocus.RestoreOnClose(frame.popup)
    var rightMounted by remember { mutableStateOf(false) }
    var rightContextUncovered by remember { mutableStateOf(true) }
    var rightDrawerEditorObscured by remember { mutableStateOf(false) }
    var isWindowFocused by remember { mutableStateOf(queryBrowserWindowFocused()) }
    var latestContextHostEnv by remember {
        mutableStateOf(
            ContextInspectionHostEnvironment(
                canShowContent = false,
                isOccluded = false,
                isWindowFocused = isWindowFocused,
            ),
        )
    }
    DisposableEffect(Unit) {
        val refreshFocus: (Event) -> Unit = { event ->
            isWindowFocused = event.type != "blur" && event.type != "pagehide" && queryBrowserWindowFocused()
        }
        window.addEventListener("focus", refreshFocus)
        window.addEventListener("blur", refreshFocus)
        window.addEventListener("pageshow", refreshFocus)
        window.addEventListener("pagehide", refreshFocus)
        document.addEventListener("visibilitychange", refreshFocus)
        onDispose {
            window.removeEventListener("focus", refreshFocus)
            window.removeEventListener("blur", refreshFocus)
            window.removeEventListener("pageshow", refreshFocus)
            window.removeEventListener("pagehide", refreshFocus)
            document.removeEventListener("visibilitychange", refreshFocus)
        }
    }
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
    val rightSide = SessionSidebarSide.Right
    val currentAgent by rememberUpdatedState(frame.selectedAgent)
    val contextInspectionHost = rememberComposeContextInspectionHost()
    val contextInspectionPanelHost = rememberContextInspectionPanelHost()
    val contextInspectionRenderer = rememberComposeContextInspectionRenderer(contextInspectionHost)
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
        contextInspectionRenderer = contextInspectionRenderer,
    )

    val indexNavigation = rememberApplicationIndexNavigation(viewModel, frame, onOperationFailure)
    val historySubagentNavigation = rememberApplicationHistorySubagentNavigation(viewModel, frame, onOperationFailure)
    val overlayBack = remember { InSceneOverlayBack() }
    val touchContextMenu = remember { TouchContextMenuCoordinator() }
    val scene = LocalSceneFocusScope.current
    Surface(Modifier.fillMaxSize()) {
        CompositionLocalProvider(
            LocalMermaidCache provides mermaidCache,
            LocalSidebarFocusRestoreAllowed provides {
                overlays.menu == null && viewModel.popup.value == ApplicationPopupState.Closed &&
                    preview?.pendingReplacement?.value != true
            },
            LocalHistoryIndexNavigation provides indexNavigation,
            LocalHistorySubagentNavigation provides historySubagentNavigation,
            LocalSettingsEntryFocus provides settingsFocus,
            LocalTouchContextMenuCoordinator provides touchContextMenu,
            LocalContextInspectionPanelHost provides contextInspectionPanelHost,
        ) {
        Box(Modifier.fillMaxSize().touchContextMenuRoot(touchContextMenu)) {
            Column(
                Modifier.fillMaxSize().onKeyEvent(overlayBack::onKeyEvent),
            ) {
                WorkspaceTopBar(
                    onOpenSettings = { openSettings { viewModel.openSettings(SettingsNavState()) } },
                ) { tabMaximum ->
                    ApplicationTabBarContent(
                        viewModel, frame.navigation, frame.tabs, rememberComposeSessionTabBarRenderer(tabMaximum),
                        onOperationFailure, onOpenTabMenu = { overlays.openMenu(ApplicationOverlayMenu.Tab(it)) },
                        leadingAction = {
                            ToolWindowIconButton("New session", ToolWindowIcon.New, { command { viewModel.openNewSession() } })
                        },
                    )
                }
                BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().onGloballyPositioned {
                    htmlPlacement.environmentOrigin = it.positionInRoot()
                }) {
                    val viewportPixels = with(density) { maxWidth.toPx() }
                    val viewportColumns = (viewportPixels / columnPixels).toInt().coerceAtLeast(1)
                    LaunchedEffect(sidebarSettings, viewportColumns) { sidebarSettings.initializeViewport(viewportColumns) }
                    val viewportWidth = constraints.maxWidth
                    val spaceForTools = WorkspaceToolSpace(viewportWidth, density)
                    val dockSingle = spaceForTools.capacity >= 1
                    val dockBoth = spaceForTools.capacity >= 2
                    val railPixels = spaceForTools.railPixels
                    val panelSpace = spaceForTools.panelSpace
                    val dockBudget = spaceForTools.dockBudget
                    val splitterPixels = spaceForTools.splitterPixels
                    val hitPixels = with(density) { GraphicalSidebarHitWidth.roundToPx() }
                    val minimumSidebar = spaceForTools.minimumSidebar
                    val drawerMinimum = with(density) { MinimumGraphicalSidebarWidth.roundToPx() }
                    val canShowPanel = panelSpace >= drawerMinimum
                    var preferredNarrowSide by remember(dockBoth) { mutableStateOf<ToolWindowSide?>(null) }
                    var drawerHiddenAfterGoTo by remember(dockSingle, configuration.activeLeft, rightTool) {
                        mutableStateOf(false)
                    }
                    val showPreviewOnNarrowScreen by rememberUpdatedState<() -> Unit> {
                        if (!dockBoth) preferredNarrowSide = ToolWindowSide.Right
                    }
                    LaunchedEffect(preview, sidebarSettings) {
                        preview?.activationRequests?.collect { request ->
                            if (request != 0L) {
                                showPreviewOnNarrowScreen()
                                clearToolWindowOverlay(ToolWindowSide.Right)
                                try { sidebarSettings.select(ToolWindowId.Preview) }
                                catch (cancelled: CancellationException) { throw cancelled }
                                catch (failure: Throwable) { report(failure) }
                            }
                        }
                    }
                    val narrowSide = if (drawerHiddenAfterGoTo) null else when (preferredNarrowSide) {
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
                    val filesShown = leftShown && configuration.activeLeft == ToolWindowId.Files
                    if (filesShown && filesState?.location == null) {
                        val activeAgentWorkspace = frame.selectedAgent?.settings?.collectAsState()?.value?.cwd
                        LaunchedEffect(viewModel, frame.selectedAgent, activeAgentWorkspace) {
                            viewModel.initializeEnvironmentFiles()
                        }
                    }
                    val currentRightShown by rememberUpdatedState(rightShown)
                    val composeEnlargedSnapshot = EnlargedPreviewHostSnapshot(
                        popupClosed = frame.popup == ApplicationPopupState.Closed,
                        menuClosed = overlays.menu == null,
                        pendingPreviewReplacement = pendingPreviewReplacement,
                        sceneIsTop = scene?.isTop != false,
                        selectedTabOwner = frame.navigation.selectedTab?.let(::GraphicalRootOwnerKey),
                        previewVmOwner = preview?.let(::GraphicalRootOwnerKey),
                        activeRightTool = rightTool,
                        rightShown = rightShown,
                        previewFile = previewFile,
                        previewActivation = previewActivation,
                    )
                    val htmlPreviewShown = composeEnlargedSnapshot.htmlPreviewShown
                    val enlargedHtml = composeEnlargedSnapshot.enlargedHtml
                    fun liveEnlargedSnapshot(): EnlargedPreviewHostSnapshot = EnlargedPreviewHostSnapshot(
                        popupClosed = viewModel.popup.value == ApplicationPopupState.Closed,
                        menuClosed = overlays.menu == null,
                        pendingPreviewReplacement = preview?.pendingReplacement?.value == true,
                        sceneIsTop = scene?.isTop != false,
                        selectedTabOwner = viewModel.navigation.value.selectedTab?.let(::GraphicalRootOwnerKey),
                        previewVmOwner = preview?.let(::GraphicalRootOwnerKey),
                        activeRightTool = sidebarSettings.state.value.activeRight,
                        rightShown = currentRightShown && sidebarSettings.state.value.activeRight != null,
                        previewFile = preview?.state?.value as? EnvironmentPreviewState.File,
                        previewActivation = preview?.activationRequests?.value,
                    )
                    val activeEnlarged = enlargedController.activePreview(composeEnlargedSnapshot)
                    val hasEnlargedPreview = activeEnlarged != null
                    SideEffect {
                        enlargedController.reconcile(liveEnlargedSnapshot())
                    }
                    val workspaceFocused = remember { mutableStateOf(false) }
                    val pageFocused = remember { mutableStateOf(false) }
                    // The button is remounted at a different call site when the preview moves.
                    val previewFocusPending = remember(preview, previewFile?.location, htmlPreviewShown) {
                        mutableStateOf(false)
                    }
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
                    val overlaysUncovered = frame.popup == ApplicationPopupState.Closed && overlays.menu == null &&
                        !pendingPreviewReplacement
                    val resizeEnabled = overlaysUncovered && !hasEnlargedPreview && !isUiEditorObscured()
                    val leftPreview = remember(layout, resizeEnabled) { mutableStateOf<Int?>(null) }
                    val rightPreview = remember(layout, resizeEnabled) { mutableStateOf<Int?>(null) }
                    val leftPixels = leftPreview.value ?: layout.left
                    val rightPixels = rightPreview.value ?: layout.right
                    fun resizeAllowed(): Boolean {
                        val live = liveEnlargedSnapshot()
                        return !hasEnlargedPreview &&
                            enlargedController.activePreview(live) == null &&
                            live.popupClosed && live.menuClosed && !live.pendingPreviewReplacement &&
                            sidebarSettings.requestedWidths.value == requests &&
                            sidebarSettings.state.value.let {
                                it.activeLeft == configuration.activeLeft && it.activeRight == configuration.activeRight
                            }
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
                        if (canShowPanel && !shown && id == configured) {
                            drawerHiddenAfterGoTo = false
                            return
                        }
                        clearToolWindowOverlay(id.side)
                        command {
                            sidebarSettings.toggle(id)
                            if (id == ToolWindowId.Subagents && configured == id) focusRail(id.side, id)
                        }
                    }
                    fun collapsePanel(side: ToolWindowSide) {
                        if (!dockBoth) preferredNarrowSide = side
                        val active = if (side == ToolWindowSide.Left) configuration.activeLeft else configuration.activeRight
                        clearToolWindowOverlay(side)
                        command {
                            sidebarSettings.collapse(side)
                            val live = liveEnlargedSnapshot()
                            if (live.overlayInteractive && enlargedController.activePreview(live) == null) {
                                focusRail(side, active)
                            }
                        }
                    }
                    fun togglePreviewExpansion() {
                        val live = liveEnlargedSnapshot()
                        enlargedController.reconcile(live)
                        if (enlargedController.validMedia(live) != null) return
                        val model = preview ?: return
                        val current = model.state.value as? EnvironmentPreviewState.File ?: return
                        if (current.location != previewFile?.location || current.expandedInApp != enlargedHtml ||
                            current.documentMode != DocumentPreviewMode.Render || current.htmlBundleState !is EnvironmentHtmlBundleState.Loaded
                        ) return
                        model.toggleExpanded()
                        previewFocusPending.value = true
                    }
                    val modalCovered = scene?.isTop == false
                    val baseEditorObscured = isUiEditorObscured()
                    // When the right sidebar lives inside UiEditorOverlay(Drawer), Base-level
                    // isUiEditorObscured() sees the Drawer itself; only overlays above Drawer obscure it (#1).
                    val effectiveRightEditorObscured = if (drawerSide == ToolWindowSide.Right) {
                        rightDrawerEditorObscured
                    } else {
                        baseEditorObscured
                    }
                    val contextHoverObscured = !overlaysUncovered || hasEnlargedPreview || modalCovered ||
                        effectiveRightEditorObscured || rightPreview.value != null
                    val contextHoverAllowed = !contextHoverObscured && isWindowFocused
                    val contextHostEnvironment = ContextInspectionHostEnvironment(
                        canShowContent = rightShown && rightTool == ToolWindowId.ContextInspection,
                        isOccluded = contextHoverObscured,
                        isWindowFocused = isWindowFocused,
                    )
                    val contextUsageAgent = frame.selectedAgent.takeIf {
                        frame.selectedLifecycle == PersistedSessionLifecycleState.Open
                    }
                    SideEffect {
                        rightContextUncovered = contextHoverAllowed
                        latestContextHostEnv = contextHostEnvironment
                    }
                    LaunchedEffect(contextInspectionPanelHost, contextHostEnvironment.canShowContent) {
                        if (!contextHostEnvironment.canShowContent) {
                            contextInspectionPanelHost.close()
                        }
                    }
                    LaunchedEffect(contextHoverAllowed) {
                        if (!contextHoverAllowed && overlays.hover is ApplicationOverlayHover.ContextAxis) {
                            overlays.clearSide(SessionSidebarSide.Right)
                        }
                    }
                    fun openEnlargedMermaid(
                        origin: EnlargedPreviewOrigin,
                        source: String,
                        requester: FocusRequester,
                        expectedLoadState: EnvironmentFileLoadState? = null,
                    ) {
                        enlargedController.open(origin, liveEnlargedSnapshot(), expectedLoadState) {
                            EnlargedMermaid(source, requester, origin)
                        }
                    }
                    fun openEnlargedImage(
                        origin: EnlargedPreviewOrigin,
                        bitmap: ImageBitmap,
                        title: String,
                        imageActions: List<EnlargedImageAction>,
                        requester: FocusRequester,
                        expectedLoadState: EnvironmentFileLoadState? = null,
                    ) {
                        enlargedController.open(origin, liveEnlargedSnapshot(), expectedLoadState) {
                            runCatching { bitmap.requireDisplayable() }.getOrNull()?.let { valid ->
                                EnlargedImage(valid, title, imageActions, requester, origin)
                            }
                        }
                    }
                    fun closeViewer(viewer: EnlargedMedia, restoreFocus: Boolean): Boolean =
                        enlargedController.close(
                            expected = viewer,
                            snapshot = liveEnlargedSnapshot(),
                            restoreFocus = restoreFocus,
                            requireBrowserFocusHost = browserFocusHost != null,
                            captureFocusHost = { environmentFocusHost() },
                            captureSceneGeneration = { scene?.generation },
                        )
                    fun openFileFromImageViewer(
                        viewer: EnlargedImage,
                        location: EnvironmentFileLocation,
                        htmlBundleRoot: String?,
                    ) {
                        val model = preview ?: return
                        val live = liveEnlargedSnapshot()
                        if (!live.overlayInteractive || model.pendingReplacement.value || model.state.value.isSavingOrReconciling()) {
                            return
                        }
                        if (closeViewer(viewer, restoreFocus = false)) {
                            model.openFile(location, htmlBundleRoot)
                        }
                    }
                    LaunchedEffect(enlargedController.pendingRestore) {
                        val pending = enlargedController.pendingRestore ?: return@LaunchedEffect
                        withFrameNanos { }
                        val outcome = enlargedController.consumeRestorePlan(
                            request = pending,
                            snapshot = liveEnlargedSnapshot(),
                            currentSceneGeneration = scene?.generation,
                            sceneHasFocus = scene?.hasFocus == true,
                            currentFocusHost = { environmentFocusHost() },
                            browserHostAllowsRecovery = browserFocusHost?.allowsRecovery != false,
                        )
                        when (outcome) {
                            EnlargedPreviewRestoreOutcome.Skipped -> Unit
                            EnlargedPreviewRestoreOutcome.ExactTrigger -> {
                                val focused = try {
                                    pending.triggerFocus.requestFocus()
                                } catch (_: IllegalStateException) {
                                    false
                                }
                                if (!focused) {
                                    when (pending.origin) {
                                        is EnlargedPreviewOrigin.Preview -> focusRail(ToolWindowSide.Right, ToolWindowId.Preview)
                                        is EnlargedPreviewOrigin.Conversation ->
                                            if (!composerFocus.requestFocus()) focusRail(ToolWindowSide.Left)
                                    }
                                }
                            }
                            EnlargedPreviewRestoreOutcome.FallbackPreviewRail ->
                                focusRail(ToolWindowSide.Right, ToolWindowId.Preview)
                            EnlargedPreviewRestoreOutcome.FallbackConversation ->
                                if (!composerFocus.requestFocus()) focusRail(ToolWindowSide.Left)
                        }
                    }
                    val previewPanel: @Composable () -> Unit = {
                        if (preview != null) {
                            val capturedPreviewFile = previewFile
                            val capturedActivation = previewActivation
                            val previewMermaidEnlarge: ((String, FocusRequester) -> Unit)? =
                                if (capturedPreviewFile != null && capturedActivation != null) {
                                    val origin = EnlargedPreviewOrigin.Preview(
                                        vmOwner = GraphicalRootOwnerKey(preview),
                                        location = capturedPreviewFile.location,
                                        activation = capturedActivation,
                                        contentKind = PreviewMediaKind.MarkdownRender,
                                    )
                                    val expectedLoad = capturedPreviewFile.loadState
                                    { source, requester -> openEnlargedMermaid(origin, source, requester, expectedLoad) }
                                } else {
                                    null
                                }
                            val previewMarkdownImageEnlarge: ((ImageBitmap, String, List<EnlargedImageAction>, FocusRequester) -> Unit)? =
                                if (capturedPreviewFile != null && capturedActivation != null) {
                                    val origin = EnlargedPreviewOrigin.Preview(
                                        vmOwner = GraphicalRootOwnerKey(preview),
                                        location = capturedPreviewFile.location,
                                        activation = capturedActivation,
                                        contentKind = PreviewMediaKind.MarkdownRender,
                                    )
                                    val expectedLoad = capturedPreviewFile.loadState
                                    { bitmap, title, imageActions, requester ->
                                        openEnlargedImage(origin, bitmap, title, imageActions, requester, expectedLoad)
                                    }
                                } else {
                                    null
                                }
                            val previewDirectImageEnlarge: ((ImageBitmap, String, FocusRequester) -> Unit)? =
                                if (capturedPreviewFile != null && capturedActivation != null) {
                                    val origin = EnlargedPreviewOrigin.Preview(
                                        vmOwner = GraphicalRootOwnerKey(preview),
                                        location = capturedPreviewFile.location,
                                        activation = capturedActivation,
                                        contentKind = PreviewMediaKind.DirectImage,
                                    )
                                    val expectedLoad = capturedPreviewFile.loadState
                                    { bitmap, title, requester ->
                                        openEnlargedImage(origin, bitmap, title, emptyList(), requester, expectedLoad)
                                    }
                                } else {
                                    null
                                }
                            CompositionLocalProvider(
                                LocalEnlargeMermaid provides previewMermaidEnlarge,
                                LocalEnlargeImage provides previewMarkdownImageEnlarge,
                            ) {
                                EnvironmentPreviewPane(
                                    previewState, preview, fileReader, referenceEnvironments, htmlPlacement,
                                    previewEnvironment?.displayName, previewTitle,
                                    onCollapse = {
                                        if (enlargedHtml) togglePreviewExpansion()
                                        else collapsePanel(ToolWindowSide.Right)
                                    },
                                    onToggleExpanded = ::togglePreviewExpansion,
                                    focusExpansionButton = activeEnlarged !is EnlargedMedia && overlaysUncovered && !modalCovered &&
                                        (previewFocusPending.value || enlargedHtml && (workspaceFocused.value || scene?.hasFocus != true)),
                                    onExpansionButtonFocused = { previewFocusPending.value = false },
                                    onDocumentBack = overlayBack::activeAction,
                                    onEnlargeImageFile = previewDirectImageEnlarge,
                                )
                            }
                        } else {
                            EnvironmentPaneMessage("Preview unavailable.")
                        }
                    }
                    val leftPanel: @Composable (Modifier) -> Unit = { modifier ->
                        Box(modifier.semantics { contentDescription = "Left sidebar" }) {
                            if (configuration.activeLeft == ToolWindowId.Files) {
                                if (files != null && filesState != null && preview != null) {
                                    val filesEnvironment = filesState.location?.let { location ->
                                        environments.firstOrNull { it.environmentId.value == location.environmentId }
                                    }
                                    EnvironmentFilesPane(
                                        state = filesState,
                                        selectedFile = previewFile,
                                        environmentStatus = filesEnvironment?.status,
                                        onBrowse = { command { viewModel.openWorkingDirectory(WorkingDirectoryTarget.EnvironmentFiles) } },
                                        onCollapse = { collapsePanel(ToolWindowSide.Left) },
                                        onToggleDirectory = files::toggleDirectory,
                                        onRefreshDirectory = files::refreshDirectory,
                                        onOpenFile = { location, htmlBundleRoot -> preview.openFile(location, htmlBundleRoot) },
                                        controlInset = leftControlInset,
                                    )
                                } else {
                                    EnvironmentPaneMessage("Files unavailable.")
                                }
                                return@Box
                            }
                            if (configuration.activeLeft == ToolWindowId.Tasks) {
                                val catalog = viewModel.tasksCatalog
                                if (catalog != null) {
                                    TasksCatalogContent(
                                        catalog, frame.navigation.selectedTab?.let { readSummary(it.agentId)?.rootAgentId },
                                        onCopyId = copyId,
                                        onCollapse = { collapsePanel(ToolWindowSide.Left) },
                                        onFailure = onOperationFailure,
                                        renderer = rememberComposeSessionGroupsRenderer(leftControlInset),
                                    )
                                } else {
                                    Text("Tasks unavailable", Modifier.padding(8.dp), style = MaterialTheme.typography.bodySmall)
                                }
                                return@Box
                            }
                            if (configuration.activeLeft == ToolWindowId.Schedules) {
                                val catalog = viewModel.schedulesCatalog
                                if (catalog != null) {
                                    val environments = viewModel.sessionCatalog?.environments?.collectAsState()?.value.orEmpty()
                                    ComposeSchedulesCatalog(
                                        catalog, leftControlInset, onOperationFailure, frame.navigation.selectedTab?.let { readSummary(it.agentId)?.rootAgentId }, environments,
                                        onCopyId = copyId,
                                        onCollapse = { collapsePanel(ToolWindowSide.Left) },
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
                                    onCopyId = copyId,
                                    onCollapse = { collapsePanel(ToolWindowSide.Left) },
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
                            if (rightTool == ToolWindowId.Preview) {
                                if (!enlargedHtml) previewPanel()
                            } else if (rightTool == ToolWindowId.Subagents) {
                                val catalog = viewModel.subagentsSidebar
                                if (catalog != null) {
                                    SubagentsSidebarContent(
                                        catalog, ComposeSubagentsSidebar, onOperationFailure,
                                        onCopyId = copyId,
                                        onCollapse = onCollapse,
                                    )
                                } else {
                                    Column {
                                        SidebarCatalogHeader("Subagents", 0.dp) {
                                            ToolWindowIconButton("Collapse right sidebar", ToolWindowIcon.Collapse, onCollapse)
                                        }
                                        CatalogListNotice("Subagents are unavailable.")
                                    }
                                }
                            } else if (rightTool == ToolWindowId.SessionConfig) {
                                rightRenderer.Frame(
                                    rightSide,
                                    { rightRenderer.Header(rightSide, "Session Config", onCollapse) },
                                ) {
                                    val selectedBuiltIn = frame.navigation.selectedTab
                                    val selectedAgent = frame.selectedAgent
                                    when {
                                        selectedBuiltIn != null && selectedAgent != null -> {
                                            key(GraphicalRootOwnerKey(selectedBuiltIn), GraphicalRootOwnerKey(selectedAgent)) {
                                                val pageTarget = rememberAgentPageActionTarget(selectedBuiltIn, selectedAgent)
                                                val summary = readSummary(selectedBuiltIn.agentId)
                                                val editor = rememberSessionEditor(viewModel, pageTarget)
                                                if (editor != null) ComposeBuiltInSessionConfigBody(
                                                    agent = selectedAgent,
                                                    awaitingParentReply = summary?.pendingReply == PendingReply.Parent,
                                                    environments = viewModel.sessionCatalog?.environments,
                                                    onBrowseWorkingDirectory = {
                                                        if (selectedAgent.coreSync.value == AgentCoreSyncState.Ready) {
                                                            actions.browseAgentWorkingDirectory(pageTarget)
                                                        }
                                                    },
                                                    sessionSettings = editor,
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
                            } else {
                                SessionSidebarContent(
                                    frame = frame,
                                    side = rightSide,
                                    content = rightBody,
                                    renderer = rightRenderer,
                                    onToggleExpanded = onCollapse,
                                    contextInspectionRenderer = contextInspectionRenderer,
                                    overlays = overlays,
                                )
                            }
                        }
                    }
                    var focusedTool by remember { mutableStateOf<ToolWindowId?>(null) }
                    // Capture before the old buttons detach and publish their focus loss.
                    val restoreTool = remember(dockSingle) { focusedTool }
                    LaunchedEffect(dockSingle) {
                        val id = restoreTool ?: return@LaunchedEffect
                        val live = liveEnlargedSnapshot()
                        if (live.overlayInteractive && enlargedController.activePreview(live) == null &&
                            browserFocusHost?.allowsRecovery != false && scene?.hasFocus != true
                        ) focusRail(id.side, id)
                    }
                    fun toolFocusChanged(id: ToolWindowId, focused: Boolean) {
                        if (focused) focusedTool = id else if (focusedTool == id) focusedTool = null
                    }
                    val visibleLeft = configuration.activeLeft.takeIf { leftShown }
                    val visibleRight = configuration.activeRight.takeIf { rightShown }
                    CompositionLocalProvider(
                        LocalContextInspectionHostEnvironment provides contextHostEnvironment,
                        LocalContextInspectionUsageAgent provides contextUsageAgent,
                    ) {
                    Column(Modifier.fillMaxSize().workspaceBackground(hasEnlargedPreview, workspaceFocused)) {
                    if (!dockSingle) {
                        ComposeToolWindowRow(
                            visibleLeft ?: visibleRight, ::toggle, toolRailRequesters::get, ::toolFocusChanged,
                            leftRailFocus, rightRailFocus, workspaceAvailable,
                        )
                    }
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                    Row(Modifier.fillMaxSize()) {
                        if (dockSingle) ComposeToolWindowRail(
                            ToolWindowSide.Left, visibleLeft, ::toggle,
                            Modifier.focusRequester(leftRailFocus),
                            toolRailRequesters::get, ::toolFocusChanged, workspaceAvailable,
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
                            Box(Modifier.fillMaxSize().workspaceBackground(drawerSide != null, pageFocused)) {
                            ApplicationPageContent(
                                viewModel, frame.navigation, onOperationFailure,
                                newSession = { draft, submit ->
                                    ComposeNewSessionScreen(
                                        viewModel = draft,
                                        newLineKey = currentNewLineKey,
                                        onSubmit = submit,
                                        onBrowseWorkingDirectory = { actions.browseWorkingDirectory() },
                                        onOpenSettings = { openSettings { viewModel.openSettings(SettingsNavState(section = SettingsSectionId.SharedSettings)) } },
                                        onOperationFailure = onOperationFailure,
                                        isConfigurationCurrent = {
                                            viewModel.navigation.value.selection == ApplicationTabSelection.NewSession
                                        },
                                    )
                                },
                                agentTab = { selected ->
                                    ApplicationPersistedSurfaceContent(frame, agent = { agent ->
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
                                            agent = agent,
                                            sessionConfigExpanded = rightShown && rightTool == ToolWindowId.SessionConfig,
                                        )
                                        val pageTarget = rememberAgentPageActionTarget(selected, agent)
                                        Column(Modifier.fillMaxSize()) {
                                            AgentParentNavigation(viewModel, pageTarget, onOperationFailure) { label, onReturn ->
                                                CompactTextButton(onReturn, Modifier.padding(horizontal = 12.dp)) {
                                                    Text(label, maxLines = 1)
                                                }
                                            }
                                        val conversationOrigin = EnlargedPreviewOrigin.Conversation(GraphicalRootOwnerKey(selected))
                                        CompositionLocalProvider(
                                            LocalEnlargeMermaid provides { source, requester ->
                                                openEnlargedMermaid(conversationOrigin, source, requester)
                                            },
                                            LocalEnlargeImage provides { bitmap, title, imageActions, requester ->
                                                openEnlargedImage(conversationOrigin, bitmap, title, imageActions, requester)
                                            },
                                        ) {
                                            WithEnvironmentConversationPreview(
                                                viewModel, selected, agent, referenceEnvironments, previewBusy, previewActivation,
                                            ) {
                                                AgentPageContent(
                                                    agent, currentNewLineKey, renderer,
                                                    {
                                                        if (agent.coreSync.value == AgentCoreSyncState.Ready) {
                                                            actions.browseAgentWorkingDirectory(pageTarget)
                                                        }
                                                    },
                                                    { toggle(ToolWindowId.SessionConfig) },
                                                    awaitingParentReply = false,
                                                )
                                            }
                                        }
                                        }
                                    }, status = { detail, onRetry ->
                                        val lifecycle = frame.navigation.selectedTab?.lifecycle?.collectAsState()?.value
                                        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
                                            if (lifecycle is PersistedSessionLifecycleState.Failed) {
                                                KodexSelectionContainer { Text(detail, color = MaterialTheme.colorScheme.error) }
                                            } else {
                                                Text(detail)
                                            }
                                            if (onRetry != null) {
                                                CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides ButtonDefaults.MinHeight) {
                                                    val shape = ButtonDefaults.shape
                                                    Button(
                                                        onClick = onRetry, shape = shape,
                                                        modifier = Modifier.sceneFocusAnchor().kodexFocusRing(shape, tone = FocusRingTone.OnPrimary),
                                                    ) { Text("Retry") }
                                                }
                                            }
                                        }
                                    })
                                },
                            )
                            }
                            if (drawerSide != null) {
                                val isLeft = drawerSide == ToolWindowSide.Left
                                val maxDrawerWidth = with(density) { MaximumGraphicalDrawerWidth.roundToPx() }
                                val drawerWidth = (panelSpace * 0.8f)
                                    .coerceIn(drawerMinimum.toFloat(), minOf(panelSpace, maxDrawerWidth).toFloat())
                                UiEditorOverlay(UiEditorOverlayStratum.Drawer) {
                                    val drawerEditorObscured = isUiEditorObscured()
                                    val drawerContextObscured = !overlaysUncovered || hasEnlargedPreview || modalCovered ||
                                        drawerEditorObscured || rightPreview.value != null
                                    val drawerRightContextHostEnv = if (!isLeft) {
                                        ContextInspectionHostEnvironment(
                                            canShowContent = rightShown && rightTool == ToolWindowId.ContextInspection,
                                            isOccluded = drawerContextObscured,
                                            isWindowFocused = isWindowFocused,
                                        )
                                    } else {
                                        contextHostEnvironment
                                    }
                                    if (!isLeft) {
                                        SideEffect {
                                            rightDrawerEditorObscured = drawerEditorObscured
                                            rightContextUncovered = !drawerContextObscured && isWindowFocused
                                            latestContextHostEnv = drawerRightContextHostEnv
                                        }
                                        DisposableEffect(Unit) {
                                            onDispose { rightDrawerEditorObscured = false }
                                        }
                                    }
                                    val enabled = !drawerEditorObscured && !hasEnlargedPreview && overlaysUncovered && !modalCovered
                                    overlayBack.Handler(
                                        enabled = enabled,
                                        onClose = { collapsePanel(drawerSide) },
                                    )
                                    val active = if (isLeft) configuration.activeLeft else configuration.activeRight
                                    fun shouldTransfer(): Boolean {
                                        val live = liveEnlargedSnapshot()
                                        return enabled &&
                                            enlargedController.pendingRestore == null &&
                                            enlargedController.activePreview(live) == null &&
                                            live.overlayInteractive &&
                                            live.selectedTabOwner == frame.navigation.selectedTab?.let(::GraphicalRootOwnerKey) &&
                                            (pageFocused.value || scene?.hasFocus != true)
                                    }
                                    val transfer = shouldTransfer()
                                    LaunchedEffect(transfer, drawerSide, active) {
                                        if (transfer) {
                                            withFrameNanos { }
                                            if (shouldTransfer()) {
                                                focusRail(drawerSide, active)
                                            }
                                        }
                                    }
                                    Box(
                                        Modifier.matchParentSize().background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.25f))
                                            .pointerInput(drawerSide) { detectTapGestures { collapsePanel(drawerSide) } }
                                            .semantics {
                                                contentDescription = "Dismiss sidebar"
                                                onClick { collapsePanel(drawerSide); true }
                                            },
                                    )
                                    Surface(
                                        Modifier.align(if (isLeft) Alignment.CenterStart else Alignment.CenterEnd)
                                            .width(with(density) { drawerWidth.toDp() }).fillMaxHeight(),
                                        color = MaterialTheme.colorScheme.surfaceContainer,
                                    ) {
                                        val panel = if (isLeft) leftPanel else rightPanel
                                        if (!isLeft && rightTool == ToolWindowId.HistoryIndex) {
                                            val drawerTab = frame.navigation.selectedTab
                                            val drawerAgent = frame.selectedAgent
                                            val drawerContext = HistoryIndexDrawerContext(
                                                railFocus = toolRailRequesters.getValue(ToolWindowId.HistoryIndex),
                                                onGoToAccepted = { target, fromMenu ->
                                                    if (!drawerHiddenAfterGoTo &&
                                                        drawerSide == ToolWindowSide.Right &&
                                                        rightTool == ToolWindowId.HistoryIndex &&
                                                        sidebarSettings.state.value.activeRight == ToolWindowId.HistoryIndex &&
                                                        drawerTab != null &&
                                                        drawerAgent != null &&
                                                        viewModel.navigation.value.selectedTab === drawerTab &&
                                                        drawerTab.agent.value === drawerAgent &&
                                                        drawerAgent.historyIndex === target.viewModel
                                                    ) {
                                                        drawerHiddenAfterGoTo = true
                                                        clearToolWindowOverlay(ToolWindowSide.Right)
                                                        if (!fromMenu) {
                                                            val live = liveEnlargedSnapshot()
                                                            if (live.overlayInteractive && enlargedController.activePreview(live) == null) {
                                                                focusRail(ToolWindowSide.Right, ToolWindowId.HistoryIndex)
                                                            }
                                                        }
                                                    }
                                                },
                                            )
                                            CompositionLocalProvider(
                                                LocalHistoryIndexDrawerContext provides drawerContext,
                                                LocalContextInspectionHostEnvironment provides drawerRightContextHostEnv,
                                            ) {
                                                panel(Modifier.fillMaxSize())
                                            }
                                        } else if (!isLeft) {
                                            CompositionLocalProvider(
                                                LocalContextInspectionHostEnvironment provides drawerRightContextHostEnv,
                                            ) {
                                                panel(Modifier.fillMaxSize())
                                            }
                                        } else {
                                            panel(Modifier.fillMaxSize())
                                        }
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
                        if (dockSingle) ComposeToolWindowRail(
                            ToolWindowSide.Right, visibleRight, ::toggle,
                            Modifier.focusRequester(rightRailFocus),
                            toolRailRequesters::get, ::toolFocusChanged, workspaceAvailable,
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
                    }
                    if (activeEnlarged != null) {
                        UiEditorOverlay(UiEditorOverlayStratum.EnlargedPreview) {
                            val enabled = !isUiEditorObscured() && overlaysUncovered && !modalCovered
                            val close: () -> Unit = {
                                when (activeEnlarged) {
                                    EnlargedHtml -> togglePreviewExpansion()
                                    is EnlargedMedia -> closeViewer(activeEnlarged, restoreFocus = true)
                                }
                            }
                            overlayBack.Handler(
                                enabled = enabled,
                                onClose = close,
                            )
                            Surface(
                                // The non-clickable Material surface intercepts background hits.
                                Modifier.matchParentSize().zIndex(2f),
                                color = MaterialTheme.colorScheme.surfaceContainer,
                            ) {
                                when (activeEnlarged) {
                                    EnlargedHtml -> previewPanel()
                                    is EnlargedMermaid -> MermaidViewer(activeEnlarged, enabled, close) {
                                        val live = liveEnlargedSnapshot()
                                        live.overlayInteractive && enlargedController.validMedia(live) === activeEnlarged
                                    }
                                    is EnlargedImage -> ImageViewer(
                                        viewer = activeEnlarged,
                                        enabled = enabled,
                                        onClose = close,
                                        canOpenFile = preview != null &&
                                            !pendingPreviewReplacement &&
                                            !previewState.isSavingOrReconciling(),
                                        onOpenFile = { location, htmlBundleRoot ->
                                            openFileFromImageViewer(activeEnlarged, location, htmlBundleRoot)
                                        },
                                    )
                                }
                            }
                        }
                    }
                    if (htmlBundle != null) {
                        key(previewFile.location, previewFile.htmlBundleRoot) {
                            EnvironmentHtmlOverlay(
                                srcdoc = htmlBundle.srcdoc,
                                title = previewTitle,
                                placement = htmlPlacement,
                                visible = htmlPreviewShown && activeEnlarged !is EnlargedMedia && overlaysUncovered,
                            )
                        }
                    }
                    if (activeEnlarged is EnlargedMermaid) {
                        MermaidViewerFrame(activeEnlarged, htmlPlacement.environmentOrigin, overlaysUncovered && !modalCovered) {
                            closeViewer(activeEnlarged, restoreFocus = true)
                        }
                    }
                }
            }
            CompositionLocalProvider(LocalContextInspectionHostEnvironment provides latestContextHostEnv) {
                ApplicationSidebarOverlaysContent(
                    overlays, frame.selectedAgent, rightRenderer, rememberComposeHistoryIndexRenderer(),
                    isSideVisible = { side ->
                        side == rightSide && rightBody != null && rightMounted &&
                            (rightBody != ToolWindowId.ContextInspection || rightContextUncovered)
                    },
                    onShellOutputFallback = { focusRail(ToolWindowSide.Right) },
                    application = viewModel,
                    focusEditedComposer = { owner -> if (frame.selectedAgent === owner) composerFocus.requestFocus() },
                    onOperationFailure = onOperationFailure,
                    contextInspectionRenderer = contextInspectionRenderer,
                )
            }
            ApplicationMenusContent(
                viewModel, frame.navigation, frame.selectedAgent, overlays, applicationMenuRenderer,
                focusEditedComposer = { owner -> if (frame.selectedAgent === owner) composerFocus.requestFocus() },
                onOperationFailure = onOperationFailure,
                onCopyText = copyId,
            )
            val streamingMenu = overlays.menu as? ApplicationOverlayMenu.StreamingHistory
            if (streamingMenu != null) {
                val opening = streamingMenu.opening
                val widget = historyStates.firstOrNull { it.first === opening.agent.history }?.second
                val presentationFlow = opening.agent.history.presentation
                val (window, streaming) = if (presentationFlow != null) {
                    val currentFrame = presentationFlow.collectAsState().value
                    currentFrame.window to currentFrame.streaming
                } else {
                    opening.agent.history.historyItems.collectAsState().value to
                        opening.agent.history.streamingItem.collectAsState().value
                }
                val valid = opening.tab === frame.navigation.selectedTab && opening.agent === frame.selectedAgent &&
                    widget != null &&
                    widget.canToggleStreamingMarkdown(opening.agent.history, opening.generation, opening.item, window, streaming) &&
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
            val settingsOwner = when (val popup = frame.popup) {
                is ApplicationPopupState.Settings -> popup
                is ApplicationPopupState.Login -> popup.returnTo
                else -> null
            }
            val popupRenderer = key(settingsOwner) {
                val identity = settingsOwner?.viewModel?.identity?.collectAsState()?.value
                key(identity?.userId, identity?.tenantId, identity?.role) {
                    rememberComposeApplicationPopupRenderer(openExternalUrl)
                }
            }
            val documentPreference: (@Composable (SettingsRenderer) -> Unit)? = if (preview == null) null else {
                { fields ->
                    val mode by preview.defaultDocumentMode.collectAsState()
                    fields.Choice(
                        "document-preview", "Default document preview",
                        DocumentPreviewMode.entries.map { UiChoiceOption(it.name, it.name) }, mode.name,
                        { preview.setDefaultDocumentMode(DocumentPreviewMode.valueOf(it)) }, true, null,
                    )
                }
            }
            CompositionLocalProvider(LocalDocumentPreviewPreference provides documentPreference) {
                ApplicationPopupContent(viewModel, frame.popup, popupRenderer, onOperationFailure, openExternalUrl)
            }
            browserSession?.signOut?.let { signOut ->
                CompositionLocalProvider(LocalSettingsVisualScope provides true) {
                    BrowserSignOutConfirmation(signOut)
                }
                signOut.failure?.let { failure ->
                    LaunchedEffect(failure) { viewModel.toastHost?.show(failure, FrontendToastSeverity.Error) }
                }
            }
            if (pendingPreviewReplacement && browserSession?.signOut?.confirmationMessage == null) {
                val saveState = (preview.state.value as? EnvironmentPreviewState.File)?.editSession?.saveState
                val unknown = saveState is EnvironmentSaveState.OutcomeUnknown
                EnvironmentDraftConfirmation(
                    if (unknown) "Leave without checking?" else "Discard this draft?",
                    if (unknown) {
                        "The save may have finished or may finish later. Discarding closes the file and clears " +
                            "your draft and the details needed to check the save. It cannot cancel or undo the write."
                    } else {
                        "This removes your local draft. It does not undo disk writes."
                    },
                    confirmLabel = "Discard changes",
                    onKeepEditing = { preview.resolveReplacement(discard = false) },
                    onConfirm = { preview.resolveReplacement(discard = true) },
                )
            }
        }
        }
    }
}

/** Share the active Back action with the Canvas focus tree, including the rails and top bar. */
private class InSceneOverlayBack {
    private var close: (() -> Unit)? = null
    fun activeAction(): (() -> Unit)? = close

    @Composable
    fun Handler(enabled: Boolean, onClose: () -> Unit) {
        val latestClose by rememberUpdatedState(onClose)
        NavigationBackHandler(
            rememberNavigationEventState(NavigationEventInfo.None),
            isBackEnabled = enabled,
            onBackCompleted = { latestClose() },
        )
        DisposableEffect(enabled) {
            val registration: () -> Unit = { latestClose() }
            // Wasm's public KeyEvent omits repeat and IME flags. Suppress these before Canvas
            // dispatch so holding Escape after leaving a focused iframe cannot also pop a drawer.
            val filter: (Event) -> Unit = { event ->
                if (event is KeyboardEvent && event.key == "Escape" &&
                    (event.repeat || event.isComposing || event.keyCode == 229) && isEnvironmentCanvasKey(event)
                ) event.stopPropagation()
            }
            if (enabled) {
                close = registration
                window.addEventListener("keydown", filter, true)
            }
            onDispose {
                if (close === registration) close = null
                if (enabled) window.removeEventListener("keydown", filter, true)
            }
        }
    }

    fun onKeyEvent(event: KeyEvent): Boolean {
        val close = close ?: return false
        if (event.type != KeyEventType.KeyDown || event.key != Key.Escape) return false
        if (!event.isShiftPressed && !event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed) close()
        // The window's Back adapter no longer preserves modifiers.
        return true
    }
}

private class DockedLayoutHistory(var previous: DockedSidebarLayout? = null)

internal val ToolRailWidth = 40.dp
internal val ToolRowHeight = 44.dp

internal class WorkspaceToolSpace(width: Int, density: Density) {
    private val candidateRail = with(density) { ToolRailWidth.roundToPx() }
    private val body = with(density) { ceil(MinimumGraphicalBodyWidth.toPx()).toInt() }
    val splitterPixels = with(density) { GraphicalSidebarSplitterWidth.roundToPx() }
    val minimumSidebar = with(density) { ceil(MinimumGraphicalSidebarWidth.toPx()).toInt() }
    // Always qualify with both rails reserved, even when the actual layout removes them.
    val capacity = ((width - 2 * candidateRail - body) / (minimumSidebar + splitterPixels)).coerceIn(0, 2)
    val railPixels = if (capacity == 0) 0 else candidateRail
    val panelSpace = width - 2 * railPixels
    val dockBudget = panelSpace - body
}

private val GraphicalSidebarSplitterWidth = 8.dp
private val MinimumGraphicalBodyWidth = 320.dp
private val MinimumGraphicalSidebarWidth = 220.dp
private val MaximumGraphicalDrawerWidth = 320.dp
internal val LocalGraphicalHostCapabilities = staticCompositionLocalOf { SettingsHostCapabilities() }
