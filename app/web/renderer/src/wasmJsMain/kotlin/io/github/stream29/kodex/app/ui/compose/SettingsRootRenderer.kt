package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import io.github.stream29.kodex.frontend.component.settings.view.sessionrename.SessionRenameContent
import io.github.stream29.kodex.app.sessionrename.contract.SessionRenameViewModel
import io.github.stream29.kodex.app.settings.contract.SettingsPage
import io.github.stream29.kodex.app.web.renderer.ui.*
import io.github.stream29.kodex.frontend.component.widgets.ui.*
import io.github.stream29.kodex.app.ui.compose.EditorDialog as ComposeDialog
import io.github.stream29.kodex.app.workingdirectory.contract.WorkingDirectoryViewModel
import io.github.stream29.kodex.frontend.component.pathpicker.view.pathpicker.DirectoryPickerRenderer
import io.github.stream29.kodex.frontend.component.settings.view.sessionrename.SessionRenamePresentation
import io.github.stream29.kodex.cli.settings.*
import io.github.stream29.kodex.frontend.component.pathpicker.view.workingdirectory.WorkingDirectoryContent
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
    browserSession: BrowserSessionDisplay? = null,
): SettingsRootRenderer {
    val fields = SettingsPageFields(
        preferences = rememberComposeSettingsRenderer(),
        title = rememberComposeSettingsRenderer(),
        defaults = rememberComposeSettingsRenderer(),
        session = rememberComposeSettingsRenderer(),
        providers = rememberComposeSettingsRenderer(),
    )
    val directory = rememberComposeDirectoryPickerRenderer()
    val access = rememberComposeAccessSettingsRenderer()
    val session = rememberUpdatedState(browserSession)
    return remember(fields, directory, access, session) {
        ComposeSettingsRoot(fields, directory, access, session)
    }
}

private class ComposeSettingsRoot(
    override val fields: SettingsPageFields,
    private val directory: DirectoryPickerRenderer,
    override val access: AccessSettingsRenderer,
    private val browserSession: State<BrowserSessionDisplay?>,
) : SettingsRootRenderer {
    override val frontendErrorHooksLabel: String = "Frontend errors"
    private var openModals by mutableIntStateOf(0)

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

    override val hooks: HookDialogRenderer = createComposeHookDialogRenderer(modalHost)
    override val mcp: McpDialogRenderer = createComposeMcpDialogRenderer(modalHost)
    override val environments: EnvironmentDialogRenderer = createComposeEnvironmentDialogRenderer(modalHost)

    @Composable
    override fun Frame(
        selectedPage: SettingsPage, navigation: List<SettingsNavigationEntry>,
        onSelect: (SettingsPage) -> Unit, onDismiss: () -> Unit,
        banner: @Composable () -> Unit, content: @Composable () -> Unit,
    ) {
        Frame(
            selectedPage = selectedPage,
            routeKey = Unit,
            navigation = navigation,
            onSelect = onSelect,
            onDismiss = onDismiss,
            onEscape = onDismiss,
            banner = banner,
            content = content,
        )
    }

    @Composable
    override fun Frame(
        selectedPage: SettingsPage, routeKey: Any, navigation: List<SettingsNavigationEntry>,
        onSelect: (SettingsPage) -> Unit, onDismiss: () -> Unit, onEscape: () -> Unit,
        banner: @Composable () -> Unit, content: @Composable () -> Unit,
    ) {
        val routeScrolls = remember(selectedPage) { mutableMapOf<Any, ScrollState>() }
        val pageScroll = routeScrolls.getOrPut(routeKey) { ScrollState(0) }
        val navScroll = rememberScrollState()
        LaunchedEffect(selectedPage, routeKey) {
            if (routeKey == Unit) routeScrolls.keys.retainAll(setOf(Unit))
        }
        var pageHeight by remember(selectedPage, routeKey) { mutableIntStateOf(1) }
        var navHeight by remember { mutableIntStateOf(1) }
        var wideLayout by remember { mutableStateOf(false) }
        var navigationFocused by remember { mutableStateOf(false) }
        val latestOnEscape by rememberUpdatedState(onEscape)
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
            if (navigationFocused && wideLayout && navScroll.maxValue > 0) {
                if (navScroll.dispatchRawDelta((direction * navHeight).toFloat()) != 0f) return true
            }
            return pageScroll.dispatchRawDelta((direction * pageHeight).toFloat()) != 0f
        }
        ComposeDialog(
            onDismissRequest = onEscape,
            properties = DialogProperties(usePlatformDefaultWidth = false),
            focusRestoreKey = Triple(selectedPage, routeKey, openModals),
        ) {
            Surface(
                Modifier.padding(12.dp).widthIn(max = 1040.dp).fillMaxWidth()
                    .heightIn(max = 780.dp).fillMaxHeight().semantics { paneTitle = "Settings" },
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                shadowElevation = 6.dp,
            ) {
                Column(
                    Modifier.fillMaxSize()
                        .onPreviewKeyEvent { escapeKey(it) || (navigationFocused && pageKey(it)) }
                        .onKeyEvent(::pageKey),
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Settings", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        ToolWindowIconButton(
                            "Dismiss settings", ToolWindowIcon.Close, onDismiss,
                            Modifier.sceneFocusAnchor(fallback = true),
                        )
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
                        // A short viewport also needs horizontal tabs to avoid vertical navigation shifts.
                        val wide = maxWidth >= 720.dp && maxHeight >= 360.dp
                        SideEffect { wideLayout = wide }
                        @Composable fun Navigation() {
                            navigation.forEach { entry ->
                                key(entry.page) {
                                    val reveal = remember { BringIntoViewRequester() }
                                    val isSelected = entry.page == selectedPage
                                    val modifier = (if (wide) Modifier.fillMaxWidth() else Modifier)
                                        .sceneFocusAnchor(enabled = isSelected)
                                        .bringIntoViewRequester(reveal).semantics {
                                            contentDescription = "Settings page ${entry.page.name}"
                                            role = Role.Tab
                                            selected = isSelected
                                        }
                                    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 36.dp) {
                                        val (focus, border) = kodexFocusBorder()
                                        TextButton(
                                            onClick = { onSelect(entry.page) },
                                            modifier = modifier.then(focus).defaultMinSize(minWidth = 1.dp, minHeight = 36.dp),
                                            shape = RoundedCornerShape(6.dp),
                                            border = border,
                                            colors = ButtonDefaults.textButtonColors(
                                                containerColor = if (isSelected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
                                                contentColor = if (isSelected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                            ),
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                        ) {
                                            Text(
                                                entry.label,
                                                if (wide) Modifier.weight(1f) else Modifier,
                                                style = MaterialTheme.typography.labelLarge,
                                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                            )
                                        }
                                    }
                                    LaunchedEffect(isSelected) { if (isSelected) reveal.bringIntoView() }
                                }
                            }
                        }
                        @Composable fun Page(modifier: Modifier) {
                            key(selectedPage, routeKey) {
                                BoxWithConstraints(modifier.fillMaxWidth()) {
                                    val bannerLimit = maxHeight * 0.4f
                                    Column(Modifier.fillMaxSize()) {
                                        Box(Modifier.fillMaxWidth().heightIn(max = bannerLimit)) { banner() }
                                        Box(Modifier.weight(1f).fillMaxWidth()) {
                                            CompositionLocalProvider(
                                                LocalSettingsHeadingLevel provides SettingsHeadingLevel.PageTitle,
                                                LocalSettingsInModal provides false,
                                            ) {
                                                Column(
                                                    Modifier.fillMaxSize()
                                                        .semantics { contentDescription = "Settings content ${selectedPage.name}" }
                                                        .onSizeChanged { pageHeight = it.height.coerceAtLeast(1) }
                                                        .verticalScroll(pageScroll)
                                                        .padding(horizontal = 16.dp, vertical = 12.dp),
                                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                                ) {
                                                    if (selectedPage == SettingsPage.Access) {
                                                        browserSession.value?.let { BrowserSessionSection(it) }
                                                    }
                                                    content()
                                                }
                                            }
                                            SettingsVerticalScrollbar(pageScroll, Modifier.matchParentSize())
                                        }
                                    }
                                }
                            }
                        }
                        if (selectedPage == SettingsPage.Access) {
                            val signOut = browserSession.value?.signOut
                            val confirmation = signOut?.confirmationMessage
                            if (signOut != null && confirmation != null) {
                                val dismiss = signOut.dismissConfirmation ?: {}
                                Modal(SettingsModalFrame.Access, "Sign out with unsent drafts?", dismiss) {
                                    UiText(confirmation)
                                    UiActions {
                                        UiAction("Cancel", onClick = dismiss, enabled = !signOut.pending, autoFocus = true)
                                        UiAction(
                                            label = if (signOut.pending) "Signing out…" else "Sign out",
                                            onClick = { signOut.confirm?.invoke() },
                                            enabled = !signOut.pending && signOut.confirm != null,
                                            role = UiActionRole.Destructive,
                                        )
                                    }
                                }
                            }
                        }
                        if (wide) {
                            Row(Modifier.fillMaxSize()) {
                                Box(Modifier.width(192.dp).fillMaxHeight()) {
                                    Column(
                                        Modifier.fillMaxSize()
                                            .onSizeChanged { navHeight = it.height.coerceAtLeast(1) }
                                            .verticalScroll(navScroll)
                                            .padding(8.dp)
                                            .onFocusChanged { navigationFocused = it.hasFocus }
                                            .focusGroup(),
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) { Navigation() }
                                    SettingsVerticalScrollbar(navScroll, Modifier.matchParentSize())
                                }
                                VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                Page(Modifier.weight(1f).fillMaxHeight())
                            }
                        } else {
                            Column(Modifier.fillMaxSize()) {
                                Row(
                                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 4.dp)
                                        .onFocusChanged { navigationFocused = it.hasFocus }.focusGroup(),
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                ) { Navigation() }
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                Page(Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable override fun PreparePage(page: SettingsPage) = Unit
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
    override fun Rename(viewModel: SessionRenameViewModel, onDismiss: () -> Unit) =
        ComposeSessionRenamePopup(viewModel, onDismiss)

    @Composable
    override fun Directory(viewModel: WorkingDirectoryViewModel, onDismiss: () -> Unit) {
        WorkingDirectoryContent(viewModel, directory, onDismiss, onSelected = {})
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
        Surface(
            modifier = Modifier.semantics { paneTitle = title },
            shape = RoundedCornerShape(8.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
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
private fun BrowserSessionSection(session: BrowserSessionDisplay) {
    val label = session.label?.takeIf { it.isNotBlank() }
    val action = session.signOut
    if (label == null && action == null) return
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            if (action == null) "Host session" else "Browser session",
            style = MaterialTheme.typography.titleMedium,
            color = colors.onSurface,
        )
        if (label != null) UiText(label, UiTextRole.Supporting)
        if (action != null) {
            action.failure?.let { UiText(it, UiTextRole.Error) }
            UiActions {
                UiAction(
                    label = if (action.pending) "Signing out…" else "Sign out",
                    onClick = action.request,
                    enabled = !action.pending,
                )
            }
        }
        HorizontalDivider(
            modifier = Modifier.padding(top = 6.dp),
            color = colors.outlineVariant.copy(alpha = 0.5f),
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
