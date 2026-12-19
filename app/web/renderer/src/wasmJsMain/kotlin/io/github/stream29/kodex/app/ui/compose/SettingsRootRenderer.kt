package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import io.github.stream29.kodex.app.ui.compose.EditorDialog as ComposeDialog
import io.github.stream29.kodex.app.sessionrename.SessionRenameContent
import io.github.stream29.kodex.app.sessionrename.contract.SessionRenameViewModel
import io.github.stream29.kodex.app.settings.contract.SettingsPage
import io.github.stream29.kodex.app.ui.*
import io.github.stream29.kodex.app.ui.browser.browserMiSansLicenseUrl
import io.github.stream29.kodex.app.workingdirectory.contract.WorkingDirectoryViewModel
import io.github.stream29.kodex.cli.pathpicker.DirectoryPickerRenderer
import io.github.stream29.kodex.cli.sessionrename.SessionRenamePresentation
import io.github.stream29.kodex.cli.settings.*
import io.github.stream29.kodex.cli.workingdirectory.WorkingDirectoryContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

@Composable
internal fun rememberComposeSettingsRootRenderer(
    browserSession: BrowserSessionDisplay? = null,
    onFailure: (Throwable) -> Unit = { throw it },
    openLicenseUrl: suspend (String) -> Boolean = ::openBrowserExternalUrl,
): SettingsRootRenderer {
    val fields = SettingsPageFields(
        preferences = rememberComposeSettingsRenderer(),
        title = rememberComposeSettingsRenderer(),
        defaults = rememberComposeSettingsRenderer(),
        session = rememberComposeSettingsRenderer(),
        providers = rememberComposeSettingsRenderer(),
    )
    val hooks = rememberComposeHookDialogRenderer()
    val mcp = rememberComposeMcpDialogRenderer()
    val environments = rememberComposeEnvironmentDialogRenderer()
    val directory = rememberComposeDirectoryPickerRenderer()
    val access = rememberComposeAccessSettingsRenderer()
    val session = rememberUpdatedState(browserSession)
    val failure = rememberUpdatedState(onFailure)
    val openLicense = rememberUpdatedState(openLicenseUrl)
    return remember(fields, hooks, mcp, environments, directory, access, session) {
        ComposeSettingsRoot(fields, hooks, mcp, environments, directory, access, session, failure, openLicense)
    }
}

private class ComposeSettingsRoot(
    override val fields: SettingsPageFields,
    override val hooks: HookDialogRenderer,
    override val mcp: McpDialogRenderer,
    override val environments: EnvironmentDialogRenderer,
    private val directory: DirectoryPickerRenderer,
    override val access: AccessSettingsRenderer,
    private val browserSession: State<BrowserSessionDisplay?>,
    private val reportFailure: State<(Throwable) -> Unit>,
    private val openLicenseUrl: State<suspend (String) -> Boolean>,
) : SettingsRootRenderer {
    override val frontendErrorHooksLabel: String = "Frontend errors"
    private var openModals by mutableIntStateOf(0)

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
        LaunchedEffect(selectedPage, routeKey) {
            if (routeKey == Unit) routeScrolls.keys.retainAll(setOf(Unit))
        }
        var pageHeight by remember(selectedPage, routeKey) { mutableIntStateOf(1) }
        var navigationFocused by remember { mutableStateOf(false) }
        val scope = rememberCoroutineScope()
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
            return pageScroll.dispatchRawDelta((direction * pageHeight).toFloat()) != 0f
        }
        ComposeDialog(
            onDismissRequest = onEscape,
            properties = DialogProperties(usePlatformDefaultWidth = false),
            focusRestoreKey = routeKey to openModals,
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
                                        Column(
                                            Modifier.weight(1f).fillMaxWidth()
                                                .semantics { contentDescription = "Settings content ${selectedPage.name}" }
                                                .onSizeChanged { pageHeight = it.height.coerceAtLeast(1) }
                                                .verticalScroll(pageScroll).padding(12.dp),
                                            verticalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            if (selectedPage == SettingsPage.Access) {
                                                browserSession.value?.let { BrowserSessionSection(it) }
                                            }
                                            content()
                                        }
                                    }
                                }
                            }
                        }
                        if (wide) {
                            Row(Modifier.fillMaxSize()) {
                                Column(
                                    Modifier.width(192.dp).fillMaxHeight().verticalScroll(rememberScrollState()).padding(8.dp)
                                        .onFocusChanged { navigationFocused = it.hasFocus }.focusGroup(),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) { Navigation() }
                                VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                Page(Modifier.weight(1f).fillMaxHeight())
                            }
                        } else {
                            Column(Modifier.fillMaxSize()) {
                                Row(
                                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp)
                                        .onFocusChanged { navigationFocused = it.hasFocus }.focusGroup(),
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                ) { Navigation() }
                                Page(Modifier.weight(1f))
                            }
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    SettingsFontAttributionFooter(
                        onOpenLicense = { url ->
                            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                try {
                                    openLicenseUrl.value(url)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (failure: Throwable) {
                                    reportFailure.value(failure)
                                }
                            }
                        },
                    )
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
        val latestOnDismiss by rememberUpdatedState(onDismiss)
        DisposableEffect(Unit) {
            openModals++
            onDispose { openModals-- }
        }
        ComposeDialog(onDismissRequest = onDismiss) {
            Surface(
                modifier = Modifier.semantics { paneTitle = title },
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Column(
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
                        }
                        .semantics { contentDescription = "Settings modal content" }.verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    UiText(title, UiTextRole.Title)
                    content()
                }
            }
        }
    }

    @Composable
    override fun Rename(viewModel: SessionRenameViewModel, onDismiss: () -> Unit) =
        ComposeSessionRenamePopup(viewModel, onDismiss, onFailure = { reportFailure.value(it) })

    @Composable
    override fun Directory(viewModel: WorkingDirectoryViewModel, onDismiss: () -> Unit) {
        WorkingDirectoryContent(viewModel, directory, onDismiss, onSelected = {})
    }
}

@Composable
private fun SettingsFontAttributionFooter(
    onOpenLicense: (String) -> Unit,
) {
    val licenseUrl = remember { browserMiSansLicenseUrl() }
    val density = LocalBrowserDensity.current
    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            "本软件使用小米 MiSans 字体",
            modifier = Modifier.align(Alignment.CenterVertically),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides density.minHeight) {
            val (focus, border) = kodexFocusBorder()
            TextButton(
                onClick = { onOpenLicense(licenseUrl) },
                modifier = Modifier.align(Alignment.CenterVertically).then(focus)
                    .defaultMinSize(minWidth = 1.dp, minHeight = density.minHeight),
                shape = RoundedCornerShape(4.dp),
                border = border,
                colors = ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.primary,
                ),
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = density.verticalPadding),
            ) {
                Text(
                    "MiSans 字体知识产权许可协议",
                    style = MaterialTheme.typography.bodySmall.copy(textDecoration = TextDecoration.Underline),
                )
            }
        }
    }
}

@Composable
private fun BrowserSessionSection(session: BrowserSessionDisplay) {
    val label = session.label?.takeIf { it.isNotBlank() }
    val action = session.signOut
    if (label == null && action == null) return
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            UiText(if (action == null) "Host session" else "Browser session", UiTextRole.Title)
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
        }
    }
}

@Composable
internal fun ComposeSessionRenamePopup(
    viewModel: SessionRenameViewModel,
    onDismiss: () -> Unit,
    onFailure: (Throwable) -> Unit = { throw it },
) {
    SessionRenameContent(viewModel, onDismiss, SessionRenamePresentation.Labeled, onFailure, onDismissRequest = onDismiss, frame = { content ->
        ComposeDialog(onDismissRequest = onDismiss) {
            Surface(
                modifier = Modifier.semantics { paneTitle = "Rename session" },
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Column(
                    Modifier.widthIn(max = 600.dp).heightIn(max = 640.dp)
                        .semantics { contentDescription = "Rename dialog content" }.verticalScroll(rememberScrollState()).padding(16.dp),
                ) { content() }
            }
        }
    })
}
