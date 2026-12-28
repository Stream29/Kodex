package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import io.github.stream29.kodex.frontend.component.settings.view.sessionrename.SessionRenameContent
import io.github.stream29.kodex.app.sessionrename.contract.SessionRenameViewModel
import io.github.stream29.kodex.app.web.renderer.ui.*
import io.github.stream29.kodex.app.workingdirectory.contract.WorkingDirectoryViewModel
import io.github.stream29.kodex.frontend.component.pathpicker.view.pathpicker.DirectoryPickerRenderer
import io.github.stream29.kodex.frontend.component.pathpicker.view.workingdirectory.WorkingDirectoryContent
import io.github.stream29.kodex.frontend.component.widgets.ui.*
import io.github.stream29.kodex.app.ui.compose.EditorDialog as ComposeDialog
import io.github.stream29.kodex.frontend.component.settings.view.sessionrename.SessionRenamePresentation
import io.github.stream29.kodex.cli.settings.*
import kotlinx.coroutines.launch

internal typealias ComposeSettingsModalHost =
    @Composable (
        title: String,
        onDismiss: () -> Unit,
        contentDescription: String,
        footer: (@Composable () -> Unit)?,
        content: @Composable () -> Unit,
    ) -> Unit

@Composable
internal fun rememberComposeSettingsRootRenderer(
    directory: DirectoryPickerRenderer,
): SettingsRootRenderer {
    val fields = SettingsPageFields(
        preferences = rememberComposeSettingsRenderer(),
        providers = rememberComposeSettingsRenderer(),
    )
    val access = rememberComposeAccessSettingsRenderer()
    return remember(fields, access, directory) {
        ComposeSettingsRoot(fields, access, directory)
    }
}

private class ComposeSettingsRoot(
    override val fields: SettingsPageFields,
    override val access: AccessSettingsRenderer,
    private val directory: DirectoryPickerRenderer,
) : SettingsRootRenderer {
    override val chrome: SettingsChrome = ComposeSettingsChrome
    private var openModals by mutableIntStateOf(0)
    private val routeScrolls = mutableMapOf<Pair<SettingsNavState, Any>, ScrollState>()
    private val navScroll = ScrollState(0)
    private var search by mutableStateOf("")
    private var searchCursor by mutableIntStateOf(0)
    private var showList by mutableStateOf<Boolean?>(null)

    private val modalHost: ComposeSettingsModalHost = { title, onDismiss, description, footer, content ->
        ComposeSettingsModalFrame(
            title = title,
            onDismiss = onDismiss,
            contentDescription = description,
            onModalCountDelta = { delta -> openModals += delta },
            footer = footer,
            content = content,
        )
    }

    override val mcp: McpDialogRenderer = createComposeMcpDialogRenderer(modalHost)
    override val environments: EnvironmentDialogRenderer = createComposeEnvironmentDialogRenderer(modalHost)

    @OptIn(ExperimentalComposeUiApi::class, ExperimentalMaterial3Api::class)
    @Composable
    override fun Frame(
        selectedPage: SettingsNavState, routeKey: Any, userLabel: String, tenantLabel: String, detailTitle: String?,
        navigation: List<SettingsNavigationEntry>,
        onSelect: (SettingsNavState) -> Unit, onDismiss: () -> Unit, onEscape: () -> Unit,
        banner: @Composable () -> Unit, content: @Composable () -> Unit,
    ) {
        val pageScroll = routeScrolls.getOrPut(selectedPage to routeKey) { ScrollState(0) }
        var pageHeight by remember(selectedPage, routeKey) { mutableIntStateOf(1) }
        var navHeight by remember { mutableIntStateOf(1) }
        val container = LocalWindowInfo.current.containerSize
        val sizeClass = with(LocalDensity.current) {
            classifySettingsWindow(container.width.toDp().value.toInt(), container.height.toDp().value.toInt())
        }
        val expanded = sizeClass == SettingsWindowSizeClass.Expanded
        val compact = sizeClass == SettingsWindowSizeClass.Compact
        val pagePadding = when (sizeClass) {
            SettingsWindowSizeClass.Expanded -> PaddingValues(32.dp, 24.dp, 32.dp, 36.dp)
            SettingsWindowSizeClass.Medium -> PaddingValues(24.dp, 20.dp, 24.dp, 32.dp)
            SettingsWindowSizeClass.Compact -> PaddingValues(16.dp, 8.dp, 16.dp, 32.dp)
        }
        val listOnly = compact && routeKey == Unit && (showList ?: (selectedPage == SettingsNavState()))
        if (showList != listOnly) SideEffect { showList = listOnly }
        val detailOnly = compact && !listOnly
        var navigationFocused by remember { mutableStateOf(false) }
        val back: () -> Unit = {
            when {
                detailOnly && routeKey == Unit -> showList = true
                listOnly -> onDismiss()
                else -> onEscape()
            }
        }
        val latestOnEscape by rememberUpdatedState(back)
        fun escapeKey(event: KeyEvent): Boolean {
            if (event.type != KeyEventType.KeyDown || event.isAltPressed || event.isCtrlPressed || event.isMetaPressed || event.isShiftPressed) return false
            if (event.key != Key.Escape) return false
            latestOnEscape()
            return true
        }
        fun pageKey(event: KeyEvent): Boolean {
            if (event.type != KeyEventType.KeyDown || event.isAltPressed || event.isCtrlPressed || event.isMetaPressed || event.isShiftPressed) return false
            val direction = when (event.key) {
                Key.PageUp -> -1
                Key.PageDown -> 1
                else -> return false
            }
            if (listOnly || (navigationFocused && !detailOnly && navScroll.maxValue > 0)) {
                if (navScroll.dispatchRawDelta((direction * navHeight).toFloat()) != 0f) return true
                if (listOnly) return false
            }
            return pageScroll.dispatchRawDelta((direction * pageHeight).toFloat()) != 0f
        }
        ComposeDialog(
            onDismissRequest = back,
            properties = DialogProperties(
                usePlatformDefaultWidth = false, usePlatformInsets = false,
                scrimColor = if (expanded) MaterialTheme.colorScheme.scrim.copy(alpha = 0.32f) else Color.Transparent,
            ),
            focusRestoreKey = Triple(selectedPage, routeKey, openModals to detailOnly),
        ) {
            val bounds = if (expanded) {
                Modifier.padding(24.dp).sizeIn(maxWidth = 1100.dp, maxHeight = 720.dp)
            } else Modifier
            Surface(
                bounds.fillMaxSize().semantics { paneTitle = "Settings" },
                shape = RoundedCornerShape(if (expanded) 28.dp else 0.dp),
                color = if (expanded) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.surface,
                shadowElevation = if (expanded) 6.dp else 0.dp,
            ) {
                Column(
                    Modifier.fillMaxSize().safeDrawingPadding()
                        .onPreviewKeyEvent { escapeKey(it) || (navigationFocused && pageKey(it)) }
                        .onKeyEvent(::pageKey),
                ) {
                    TopAppBar(
                        title = {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                                Text(
                                    if (detailOnly) detailTitle ?: selectedPage.section.settingsLabel() else "Settings",
                                    style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                                if (!compact) ScopeSelector(selectedPage, userLabel, tenantLabel, onSelect, Modifier.widthIn(max = 440.dp))
                            }
                        },
                        expandedHeight = 64.dp, windowInsets = WindowInsets(0),
                        colors = TopAppBarDefaults.topAppBarColors(
                            containerColor = if (listOnly) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.surfaceContainer,
                        ),
                        navigationIcon = {
                            if (compact) {
                                IconButton(onClick = back, modifier = Modifier.sceneFocusAnchor(fallback = true)) {
                                    if (detailOnly) Icon(SettingsIcons.ArrowBack, "Back")
                                    else Icon(ToolWindowIcon.Close.vector, "Dismiss settings")
                                }
                            }
                        },
                        actions = {
                            if (!compact) {
                                IconButton(onClick = onDismiss, modifier = Modifier.sceneFocusAnchor(fallback = true)) {
                                    Icon(ToolWindowIcon.Close.vector, "Dismiss settings")
                                }
                            }
                        },
                    )
                    if (listOnly) Box(Modifier.fillMaxWidth().heightIn(max = 144.dp)) { banner() }
                    Row(Modifier.fillMaxWidth().weight(1f)) {
                        if (!detailOnly) {
                            val navWidth = if (listOnly) Modifier.fillMaxWidth() else Modifier.width(if (expanded) 256.dp else 224.dp)
                            val navColor = if (listOnly) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.surfaceContainerLow
                            Column(
                                navWidth.fillMaxHeight().background(navColor)
                                    .onFocusChanged { navigationFocused = it.hasFocus }.focusGroup(),
                            ) {
                                if (listOnly) ScopeSelector(
                                    selectedPage, userLabel, tenantLabel, onSelect,
                                    Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp),
                                )
                                val open: (SettingsSectionId) -> Unit = { page ->
                                    if (page != selectedPage.section) onSelect(selectedPage.copy(section = page))
                                    showList = false
                                }
                                SettingsSearch(
                                    listOnly, search, searchCursor,
                                    onChange = { text, cursor -> search = text; searchCursor = cursor },
                                    onSubmit = { text -> navigation.singleOrNull { it.matches(text) }?.let { open(it.page) } },
                                )
                                Box(Modifier.weight(1f).fillMaxWidth().onSizeChanged { navHeight = it.height.coerceAtLeast(1) }) {
                                    Column(Modifier.fillMaxSize().verticalScroll(navScroll).padding(top = 4.dp, bottom = 16.dp)) {
                                        SettingsNavigation(selectedPage, navigation, listOnly, search, open)
                                    }
                                    SettingsVerticalScrollbar(navScroll, Modifier.matchParentSize())
                                }
                            }
                        }
                        if (!listOnly) {
                            key(selectedPage, routeKey) {
                                BoxWithConstraints(Modifier.weight(1f).fillMaxHeight().background(MaterialTheme.colorScheme.surface)) {
                                    val bannerLimit = maxHeight * 0.4f
                                    Column(Modifier.fillMaxSize()) {
                                        Box(Modifier.fillMaxWidth().heightIn(max = bannerLimit)) { banner() }
                                        Box(Modifier.weight(1f).fillMaxWidth()) {
                                            CompositionLocalProvider(
                                                LocalSettingsHeadingLevel provides SettingsHeadingLevel.PageTitle,
                                                LocalCompactSettings provides compact,
                                                LocalSettingsInModal provides false,
                                            ) {
                                                Box(
                                                    Modifier.fillMaxSize()
                                                        .semantics { contentDescription = "Settings content ${selectedPage.section.name}" }
                                                        .onSizeChanged { pageHeight = it.height.coerceAtLeast(1) }
                                                        .verticalScroll(pageScroll)
                                                        .padding(pagePadding),
                                                    contentAlignment = Alignment.TopCenter,
                                                ) {
                                                    Column(
                                                        Modifier.widthIn(max = 720.dp).fillMaxWidth(),
                                                        verticalArrangement = Arrangement.spacedBy(10.dp),
                                                    ) { content() }
                                                }
                                            }
                                            SettingsVerticalScrollbar(pageScroll, Modifier.matchParentSize())
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable override fun PreparePage(page: SettingsNavState) = Unit
    @Composable override fun Menus(group: SettingsFieldGroup) = Unit
    @Composable override fun FailureBanner(
        failure: io.github.stream29.kodex.app.settings.contract.SettingsOperationFailure,
        onDismiss: () -> Unit,
    ) {
        Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.Top) {
                Box(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(vertical = 4.dp)) {
                    UiProse(failure.displayText(), UiTextRole.Error)
                }
                UiAction("Dismiss", onClick = onDismiss)
            }
        }
    }

    @Composable
    override fun Modal(
        kind: SettingsModalFrame, title: String, onDismiss: () -> Unit, content: @Composable () -> Unit,
    ) {
        modalHost(title, onDismiss, "Settings modal content", null, content)
    }

    @Composable
    override fun Modal(
        kind: SettingsModalFrame,
        title: String,
        onDismiss: () -> Unit,
        footer: @Composable () -> Unit,
        content: @Composable () -> Unit,
    ) {
        modalHost(title, onDismiss, "Settings modal content", footer, content)
    }

    @Composable
    override fun DirectoryPicker(
        viewModel: WorkingDirectoryViewModel,
        onDismissRequest: () -> Unit,
        onSelected: () -> Unit,
    ) {
        DisposableEffect(Unit) {
            openModals += 1
            onDispose { openModals -= 1 }
        }
        WorkingDirectoryContent(viewModel, directory, onDismissRequest, onSelected)
    }
}

@Composable
private fun ScopeSelector(
    state: SettingsNavState, userLabel: String, tenantLabel: String, onSelect: (SettingsNavState) -> Unit, modifier: Modifier,
) {
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val showNames = maxWidth >= 336.dp
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().height(40.dp)) {
            SettingsScope.entries.forEachIndexed { index, scope ->
                val name = if (scope == SettingsScope.User) userLabel else tenantLabel
                SegmentedButton(
                    selected = state.scope == scope,
                    onClick = { onSelect(switchScope(state, scope)) },
                    shape = SegmentedButtonDefaults.itemShape(index, SettingsScope.entries.size),
                    label = {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(scope.name, maxLines = 1)
                            if (showNames) Text(
                                name, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodySmall,
                                color = LocalContentColor.current.copy(alpha = 0.8f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun SettingsSearch(
    compact: Boolean, search: String, cursor: Int, onChange: (String, Int) -> Unit, onSubmit: (String) -> Unit,
) {
    val focus = rememberUiEditorFocusHandle()
    var focused by remember { mutableStateOf(false) }
    var refocus by remember { mutableStateOf(false) }
    if (refocus && !isUiEditorObscured()) LaunchedEffect(focus) {
        refocus = false
        focus.requestFocus()
    }
    val colors = MaterialTheme.colorScheme
    val inset = if (compact) 16.dp else 12.dp
    val ring = if (focused && allowsFocusProjection()) Modifier.border(2.dp, colors.primary, CircleShape) else Modifier
    Row(
        Modifier.padding(start = inset, top = 12.dp, end = inset, bottom = if (compact) 12.dp else 8.dp)
            .fillMaxWidth().height(if (compact) 48.dp else 40.dp)
            .background(colors.surfaceContainerHigh, CircleShape).then(ring)
            .padding(start = inset, end = if (search.isEmpty()) inset else 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(SettingsIcons.Search, null, Modifier.size(24.dp), tint = colors.onSurfaceVariant)
        Box(Modifier.weight(1f).padding(start = 6.dp)) {
            WithUiEditorFocus(focus) {
                CompositionLocalProvider(
                    LocalBorderlessEditor provides true, LocalBrowserEditorSendHint provides false,
                    LocalEditorFocusChanged provides { focused = it },
                ) {
                    BrowserFormEditor(
                        text = search, cursorOffset = cursor, onChange = { text, offset -> onChange(text, offset); null },
                        onSubmit = { text, _ -> onSubmit(text) }, label = "",
                        accessibleLabel = "Search settings", placeholder = "Search settings",
                        enabled = true, readOnly = false, autoFocus = false, multiline = false, maximumLines = 1,
                        submitKey = SubmitKey.Enter, revision = null, isReadOnly = { false }, password = false,
                    )
                }
            }
        }
        if (search.isNotEmpty()) IconButton(
            onClick = { onChange("", 0); refocus = true }, modifier = Modifier.size(40.dp),
        ) { Icon(ToolWindowIcon.Close.vector, "Clear search") }
    }
}

@Composable
private fun SettingsNavigation(
    state: SettingsNavState, navigation: List<SettingsNavigationEntry>, compact: Boolean,
    search: String, onOpen: (SettingsSectionId) -> Unit,
) {
    val matches = navigation.filter { it.matches(search) }
    if (matches.isEmpty()) {
        Text("No matching settings in ${state.scope.name} scope.", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    matches.forEach { entry ->
        key(entry.page) {
            if (entry.page == SettingsSectionId.SharedSettings && search.isBlank()) {
                HorizontalDivider(Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            }
            val selected = entry.page == state.section
            val reveal = remember { BringIntoViewRequester() }
            val modifier = Modifier.fillMaxWidth().height(if (compact) 56.dp else 48.dp)
                .sceneFocusAnchor(enabled = selected).bringIntoViewRequester(reveal)
                .semantics { contentDescription = "Settings page ${entry.page.name}" }
            val icon: @Composable () -> Unit = { Icon(SettingsIcons.section(entry.page), null, Modifier.size(24.dp)) }
            if (compact) {
                ListItem(
                    headlineContent = { Text(entry.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    leadingContent = icon, modifier = modifier.clickable { onOpen(entry.page) },
                )
            } else {
                NavigationDrawerItem(
                    label = { Text(entry.label, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    selected = selected, onClick = { onOpen(entry.page) }, icon = icon,
                    modifier = modifier.padding(horizontal = 12.dp), shape = CircleShape,
                    colors = NavigationDrawerItemDefaults.colors(
                        selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                        unselectedContainerColor = Color.Transparent,
                    ),
                )
                LaunchedEffect(selected) { if (selected) reveal.bringIntoView() }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsResourceTabs(state: SettingsNavState, onSelect: (SettingsNavState) -> Unit) {
    PrimaryTabRow(selectedTabIndex = state.resourcesTab.ordinal, modifier = Modifier.height(48.dp)) {
        ResourcesTab.entries.forEach { tab ->
            Tab(
                selected = tab == state.resourcesTab, onClick = { onSelect(state.copy(resourcesTab = tab)) },
                modifier = Modifier.height(48.dp).semantics { contentDescription = tab.tabLabel },
            ) {
                Text(tab.tabLabel, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

private object SettingsIcons {
    private fun icon(name: String, path: String): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
            .addPath(PathParser().parsePathString(path).toNodes(), fill = SolidColor(Color.Black)).build()

    val ArrowBack = icon("ArrowBack", "M20 11H7.83l5.59-5.59L12 4l-8 8 8 8 1.41-1.41L7.83 13H20v-2z")
    val Search = icon("Search", "M15.5 14h-.79l-.28-.27A6.47 6.47 0 0 0 16 9.5a6.5 6.5 0 1 0-6.5 6.5c1.61 0 3.09-.59 4.23-1.57l.27.28v.79l5 4.99L20.49 19l-4.99-5zM9.5 14a4.5 4.5 0 1 1 0-9 4.5 4.5 0 0 1 0 9z")
    private val Person = icon("Person", "M12 12a4 4 0 1 0 0-8 4 4 0 0 0 0 8zm0 2c-2.67 0-8 1.34-8 4v2h16v-2c0-2.66-5.33-4-8-4z")
    private val Bell = icon("Notifications", "M12 22a2 2 0 0 0 2-2h-4a2 2 0 0 0 2 2zm6-6v-5c0-3.07-1.64-5.64-4.5-6.32V4a1.5 1.5 0 0 0-3 0v.68C7.63 5.36 6 7.92 6 11v5l-2 2v1h16v-1z")
    private val Group = icon("Group", "M16 11a3 3 0 1 0 0-6 3 3 0 0 0 0 6zm-8 0a3 3 0 1 0 0-6 3 3 0 0 0 0 6zm0 2c-2.33 0-7 1.17-7 3.5V19h14v-2.5c0-2.33-4.67-3.5-7-3.5zm8 0h-1c1.2.85 2 2 2 3.5V19h6v-2.5c0-2.33-4.67-3.5-7-3.5z")
    private val Cloud = icon("Cloud", "M19.35 10.04A7.49 7.49 0 0 0 12 4C9.11 4 6.6 5.64 5.35 8.04A5.99 5.99 0 0 0 0 14a6 6 0 0 0 6 6h13a5 5 0 0 0 .35-9.96zM19 18H6a4 4 0 1 1 0-8h.71C7.37 7.69 9.48 6 12 6a5.5 5.5 0 0 1 5.5 5.5v.5H19a3 3 0 1 1 0 6z")

    fun section(page: SettingsSectionId): ImageVector = when (page) {
        SettingsSectionId.Profile -> Person
        SettingsSectionId.Notifications -> Bell
        SettingsSectionId.Members -> Group
        SettingsSectionId.SharedSettings -> ToolWindowIcon.SessionConfig.vector
        SettingsSectionId.Resources -> Cloud
    }
}

@Composable
internal fun ComposeSettingsModalFrame(
    title: String,
    onDismiss: () -> Unit,
    contentDescription: String = "Settings modal content",
    onModalCountDelta: ((Int) -> Unit)? = null,
    footer: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val latestOnDismiss by rememberUpdatedState(onDismiss)
    DisposableEffect(Unit) {
        onModalCountDelta?.invoke(1)
        onDispose { onModalCountDelta?.invoke(-1) }
    }
    ComposeDialog(onDismissRequest = { latestOnDismiss() }) {
        val settings = LocalSettingsVisualScope.current
        Surface(
            modifier = Modifier.semantics { paneTitle = title },
            shape = RoundedCornerShape(if (settings) 28.dp else 8.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shadowElevation = if (settings) 6.dp else 0.dp,
            border = if (settings) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            val scroll = rememberScrollState()
            BoxWithConstraints(
                Modifier.widthIn(max = 760.dp).heightIn(max = 720.dp)
                    .onPreviewKeyEvent { event ->
                        if (event.type == KeyEventType.KeyDown &&
                            !event.isAltPressed && !event.isCtrlPressed && !event.isMetaPressed && !event.isShiftPressed &&
                            event.key == Key.Escape
                        ) {
                            latestOnDismiss()
                            true
                        } else {
                            false
                        }
                    },
            ) {
                val pinFooter = footer != null && maxHeight >= 220.dp
                Column(
                    Modifier.padding(start = 16.dp, top = 16.dp, end = 4.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        title,
                        modifier = Modifier.padding(end = 12.dp),
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Box(Modifier.weight(1f, fill = false)) {
                        CompositionLocalProvider(
                            LocalSettingsHeadingLevel provides SettingsHeadingLevel.SubsectionTitle,
                            LocalSettingsInModal provides true,
                        ) {
                            Column(
                                Modifier
                                    .semantics { this.contentDescription = contentDescription }
                                    .verticalScroll(scroll)
                                    .padding(end = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                content()
                                if (footer != null && !pinFooter) {
                                    HorizontalDivider(
                                        modifier = Modifier.padding(top = 4.dp),
                                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                                    )
                                    footer()
                                }
                            }
                        }
                        SettingsVerticalScrollbar(scroll, Modifier.matchParentSize())
                    }
                    if (footer != null && pinFooter) {
                        HorizontalDivider(
                            modifier = Modifier.padding(end = 12.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                        )
                        Box(Modifier.fillMaxWidth().padding(end = 12.dp)) {
                            CompositionLocalProvider(LocalSettingsInModal provides true) {
                                footer()
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun SettingsVerticalScrollbar(
    scrollState: ScrollState,
    modifier: Modifier = Modifier,
) {
    if (scrollState.maxValue <= 0) return
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var hovered by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf(false) }
    var trackHeightPx by remember { mutableFloatStateOf(0f) }
    Box(modifier) {
        Box(
            Modifier
                .align(Alignment.CenterEnd)
                .fillMaxHeight()
                .width(10.dp)
                .onSizeChanged { trackHeightPx = it.height.toFloat() }
                .pointerInput(scrollState) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            when (event.type) {
                                PointerEventType.Enter -> hovered = true
                                PointerEventType.Exit -> hovered = false
                            }
                        }
                    }
                }
                .pointerInput(scrollState) {
                    detectVerticalDragGestures(
                        onDragStart = { dragging = true },
                        onDragEnd = { dragging = false },
                        onDragCancel = { dragging = false },
                        onVerticalDrag = { change, dragAmount ->
                            change.consume()
                            val currentMax = scrollState.maxValue
                            val viewport = trackHeightPx
                            if (currentMax > 0 && viewport > 0f) {
                                val margin = 4.dp.toPx()
                                val usableHeight = (viewport - 2f * margin).coerceAtLeast(1f)
                                val thumbHeight = (usableHeight * (viewport / (viewport + currentMax)))
                                    .coerceIn(24.dp.toPx().coerceAtMost(usableHeight), usableHeight)
                                val travel = (usableHeight - thumbHeight).coerceAtLeast(1f)
                                scrollState.dispatchRawDelta((dragAmount / travel) * currentMax)
                            }
                        },
                    )
                }
                .pointerInput(scrollState) {
                    detectTapGestures { offset ->
                        val currentMax = scrollState.maxValue
                        val viewport = trackHeightPx
                        if (currentMax > 0 && viewport > 0f) {
                            val margin = 4.dp.toPx()
                            val usableHeight = (viewport - 2f * margin).coerceAtLeast(1f)
                            val fraction = ((offset.y - margin) / usableHeight).coerceIn(0f, 1f)
                            scope.launch { scrollState.scrollTo((fraction * currentMax).toInt()) }
                        }
                    }
                }
                .drawBehind {
                    val currentMax = scrollState.maxValue
                    if (currentMax <= 0 || size.height <= 0f) return@drawBehind
                    val margin = 4.dp.toPx()
                    val usableHeight = (size.height - 2f * margin).coerceAtLeast(1f)
                    val thumbHeight = (usableHeight * (size.height / (size.height + currentMax)))
                        .coerceIn(24.dp.toPx().coerceAtMost(usableHeight), usableHeight)
                    val travel = (usableHeight - thumbHeight).coerceAtLeast(0f)
                    val fraction = (scrollState.value.toFloat() / currentMax.toFloat()).coerceIn(0f, 1f)
                    val thumbTop = margin + travel * fraction
                    val thumbWidth = 4.dp.toPx()
                    val thumbLeft = (size.width - thumbWidth - 2.dp.toPx()).coerceAtLeast(0f)
                    val alpha = when {
                        dragging -> 0.72f
                        hovered -> 0.52f
                        else -> 0.34f
                    }
                    drawRoundRect(
                        color = colors.onSurfaceVariant.copy(alpha = alpha),
                        topLeft = Offset(thumbLeft, thumbTop),
                        size = Size(thumbWidth, thumbHeight),
                        cornerRadius = CornerRadius(thumbWidth / 2f, thumbWidth / 2f),
                    )
                },
        )
    }
}

@Composable
internal fun ComposeSessionRenamePopup(
    viewModel: SessionRenameViewModel,
    onDismiss: () -> Unit,
    onFailure: (Throwable) -> Unit = {},
) {
    SessionRenameContent(viewModel, onDismiss, SessionRenamePresentation.Labeled, onFailure, onDismissRequest = onDismiss, frame = { content ->
        ComposeDialog(onDismissRequest = onDismiss) {
            Surface(
                modifier = Modifier.semantics { paneTitle = "Rename session" },
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                val scroll = rememberScrollState()
                Box(Modifier.widthIn(max = 600.dp).heightIn(max = 640.dp)) {
                    CompositionLocalProvider(LocalSettingsInModal provides true) {
                        Column(
                            Modifier.semantics { contentDescription = "Rename dialog content" }
                                .verticalScroll(scroll)
                                .padding(16.dp),
                        ) { content() }
                    }
                    SettingsVerticalScrollbar(scroll, Modifier.matchParentSize())
                }
            }
        }
    })
}
