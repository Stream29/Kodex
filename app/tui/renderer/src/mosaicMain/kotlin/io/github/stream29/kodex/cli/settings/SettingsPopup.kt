package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.*
import com.jakewharton.mosaic.LocalTerminalState
import com.jakewharton.mosaic.layout.*
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.*
import com.jakewharton.mosaic.ui.unit.Constraints
import com.jakewharton.mosaic.ui.unit.constrainWidth
import io.github.stream29.kodex.app.environmentsettings.EnvironmentShellDraft
import io.github.stream29.kodex.app.environmentsettings.EnvironmentSettingsDialog
import io.github.stream29.kodex.app.hooksettings.HookEditorDraft
import io.github.stream29.kodex.app.hooksettings.HookSettingsDialog
import io.github.stream29.kodex.app.mcpsettings.McpEditorDraft
import io.github.stream29.kodex.app.mcpsettings.McpManualAuthorization
import io.github.stream29.kodex.app.mcpsettings.McpSettingsDialog
import io.github.stream29.kodex.app.sessionrename.contract.SessionRenameViewModel
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.frontend.component.widgets.ui.UiAction
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActions
import io.github.stream29.kodex.frontend.component.widgets.ui.UiProse
import io.github.stream29.kodex.frontend.component.widgets.ui.UiText
import io.github.stream29.kodex.frontend.component.widgets.ui.UiTextRole
import io.github.stream29.kodex.app.workingdirectory.contract.WorkingDirectoryViewModel
import io.github.stream29.kodex.cli.app.terminalClipboardControlSequence
import io.github.stream29.kodex.app.tui.components.*
import io.github.stream29.kodex.app.tui.renderer.components.*
import io.github.stream29.kodex.frontend.component.widgets.components.*
import io.github.stream29.kodex.cli.newsessiondefaults.DefaultsChoiceField
import io.github.stream29.kodex.app.tui.renderer.sessionrename.SessionRenamePopup
import io.github.stream29.kodex.frontend.component.settings.view.sessionrename.SessionRenamePresentation
import io.github.stream29.kodex.cli.sessionsettings.SessionChoiceField
import io.github.stream29.kodex.app.tui.renderer.workingdirectory.WorkingDirectoryPopup
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.rpc.models.NotificationHook
import io.github.stream29.kodex.rpc.models.NotificationHookType
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget

@Composable
internal fun BoxScope.SettingsPopup(
    viewModel: SettingsViewModel, onDismissRequest: () -> Unit, onOpenLogin: (OpenAiOAuthTarget) -> Unit,
) {
    val session = rememberChoiceDropdowns(SessionChoiceField.entries.map { it.name })
    val defaults = rememberChoiceDropdowns(DefaultsChoiceField.entries.map { it.name })
    val preferences = rememberChoiceDropdowns(listOf(PreferencesChoiceField.InputKeys.name))
    val title = rememberChoiceDropdowns(TitleChoiceField.entries.map { it.name })
    val providers = rememberChoiceDropdowns(ProvidersChoiceField.entries.map { it.name })
    val tokenRole = rememberTuiDropdownState()
    val renderer = remember(this, session, defaults, preferences, title, providers, tokenRole) {
        MosaicSettingsRoot(this, session, defaults, preferences, title, providers, tokenRole)
    }
    SettingsContent(viewModel, renderer, onDismissRequest, onOpenLogin)
}

internal class SettingsDropdownGroup(val dropdowns: List<TuiDropdownState>, val renderer: MosaicSettingsRenderer) {
    fun dismissAll() {
        dropdowns.forEach(TuiDropdownState::dismiss)
        renderer.dismissAll()
    }
}

@Composable
internal fun rememberChoiceDropdowns(keys: List<String>): SettingsDropdownGroup {
    val mapped = LinkedHashMap<String, TuiDropdownState>(keys.size)
    for (fieldKey in keys) {
        mapped[fieldKey] = key(fieldKey) { rememberTuiDropdownState() }
    }
    val dropdowns = mapped.values.toList()
    return remember(keys, dropdowns) {
        SettingsDropdownGroup(dropdowns, MosaicSettingsRenderer(mapped))
    }
}

@Composable
internal fun rememberTwoChoiceDropdowns(firstKey: String, secondKey: String): SettingsDropdownGroup =
    rememberChoiceDropdowns(listOf(firstKey, secondKey))

private class MosaicSettingsRoot(
    private val box: BoxScope,
    private val session: SettingsDropdownGroup,
    private val defaults: SettingsDropdownGroup,
    private val preferences: SettingsDropdownGroup,
    private val title: SettingsDropdownGroup,
    private val providers: SettingsDropdownGroup,
    private val tokenRole: TuiDropdownState,
) : SettingsRootRenderer {
    override val fields = SettingsPageFields(
        preferences = preferences.renderer,
        title = title.renderer,
        defaults = defaults.renderer,
        session = session.renderer,
        providers = providers.renderer,
    )
    override val hooks: HookDialogRenderer = MosaicHookDialogs(box)
    override val mcp: McpDialogRenderer = MosaicMcpDialogs(box)
    override val environments: EnvironmentDialogRenderer = MosaicEnvironmentDialogs(box)
    private val accessFields = MosaicSettingsRenderer(mapOf("DeviceTokenRole" to tokenRole))
    override val access: AccessSettingsRenderer = MosaicAccessSettingsRenderer(accessFields)
    override val frontendErrorHooksLabel: String = "TUI local errors"

    @Composable
    override fun PreparePage(page: SettingsPage) {
        LaunchedEffect(page) {
            session.dismissAll()
            defaults.dismissAll()
            preferences.dismissAll()
            title.dismissAll()
            providers.dismissAll()
            accessFields.dismissAll()
            tokenRole.dismiss()
        }
    }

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
    ) = with(box) {
        val terminalSize = LocalTerminalState.current.size
        val width = (terminalSize.columns - 4).coerceIn(1, SettingsMaximumWidth)
        val height = (terminalSize.rows - 4).coerceAtLeast(minOf(terminalSize.rows, 4)).coerceAtLeast(1)
        val routeScrolls = remember(selectedPage) { mutableMapOf<Any, ScrollState>() }
        val scroll = routeScrolls.getOrPut(routeKey) { ScrollState() }
        val navScroll = rememberScrollState()
        LaunchedEffect(selectedPage, routeKey) {
            if (routeKey == Unit) routeScrolls.keys.retainAll(setOf(Unit))
            providers.dismissAll()
        }
        val hasDivider = width >= 4
        val dividerWidth = if (hasDivider) 1 else 0
        val maxNavigationWidth = (width - dividerWidth - 1).coerceAtLeast(1)
        val navigationWidth = minOf(SettingsNavigationWidth, maxOf(8, width / 3)).coerceAtMost(maxNavigationWidth)
        val contentWidth = (width - navigationWidth - dividerWidth).coerceAtLeast(1)
        TuiDialog(
            onDismissRequest = onDismiss,
            onEscapeRequest = onEscape,
            modifier = Modifier.width(width).height(height).background(SettingsDialogBackground),
        ) {
            Column(Modifier.fillMaxWidth()) {
                SettingsHeaderBar("Settings", scroll)
                banner()
                Row(Modifier.fillMaxWidth().weight(1f)) {
                    Column(
                        Modifier
                            .width(navigationWidth)
                            .fillMaxHeight()
                            .background(SettingsNavigationBackground)
                            .verticalScroll(navScroll),
                    ) {
                        navigation.forEach { entry ->
                            SettingsNavigationButton(
                                entry.label, modifier = Modifier.fillMaxWidth(), selected = entry.page == selectedPage,
                                onClick = { onSelect(entry.page) },
                            )
                        }
                    }
                    if (hasDivider) {
                        val dividerColor = TuiTheme.colorScheme.outline
                        Spacer(
                            Modifier
                                .width(1)
                                .fillMaxHeight()
                                .background(SettingsDialogBackground)
                                .drawBehind {
                                    for (row in 0 until this.height) {
                                        drawText(row, 0, "│", foreground = dividerColor)
                                    }
                                },
                        )
                    }
                    key(selectedPage, routeKey) {
                        SettingsPageViewport(contentWidth, scroll) {
                            content()
                        }
                    }
                }
                TuiDialogActionRow(Modifier.fillMaxWidth().background(SettingsActionBackground)) {
                    SettingsActionButton("Close", onClick = onDismiss)
                }
            }
        }
    }

    @Composable
    override fun Menus(group: SettingsFieldGroup) = with(box) {
        val renderer = when (group) {
            SettingsFieldGroup.Preferences -> preferences.renderer
            SettingsFieldGroup.Title -> title.renderer
            SettingsFieldGroup.Defaults -> defaults.renderer
            SettingsFieldGroup.Session -> session.renderer
            SettingsFieldGroup.Providers -> providers.renderer
            SettingsFieldGroup.Access -> accessFields
        }
        with(renderer) { Menus() }
    }

    @Composable
    override fun FailureBanner(
        failure: io.github.stream29.kodex.app.settings.contract.SettingsOperationFailure,
        onDismiss: () -> Unit,
    ) { SettingsOperationFailureBanner(true, onDismiss, failure.displayText()) }

    @Composable
    override fun Modal(kind: SettingsModalFrame, title: String, onDismiss: () -> Unit, content: @Composable () -> Unit) = with(box) {
        SettingsModalDialogFrame(title, modalMaximumWidth(kind), onDismiss, footer = null, content = content)
    }

    @Composable
    override fun Modal(
        kind: SettingsModalFrame,
        title: String,
        onDismiss: () -> Unit,
        footer: @Composable () -> Unit,
        content: @Composable () -> Unit,
    ) = with(box) {
        SettingsModalDialogFrame(title, modalMaximumWidth(kind), onDismiss, footer = footer, content = content)
    }

    private fun modalMaximumWidth(kind: SettingsModalFrame): Int = when (kind) {
        SettingsModalFrame.ContextSource -> 96
        SettingsModalFrame.Providers -> 92
        SettingsModalFrame.UsageReset -> 84
        SettingsModalFrame.Access -> 92
    }

    @Composable
    override fun Rename(viewModel: SessionRenameViewModel, onDismiss: () -> Unit) = with(box) {
        SessionRenamePopup(viewModel, onDismiss, onDismiss, SessionRenamePresentation.Labeled, onFailure = {})
    }

    @Composable
    override fun Directory(viewModel: WorkingDirectoryViewModel, onDismiss: () -> Unit) = with(box) {
        WorkingDirectoryPopup(viewModel, onDismiss, {})
    }
}

internal class MosaicHookDialogs(private val box: BoxScope) : HookDialogRenderer {
    @Composable override fun Editor(
        editor: HookSettingsDialog.Editing, supportedTypes: Set<NotificationHookType>,
        environments: List<EnvironmentDescriptor>,
        onDraftChange: ((HookEditorDraft) -> HookEditorDraft) -> Unit, onDismiss: () -> Unit, onSave: () -> Unit,
    ) { with(box) { HookEditorDialog(editor, supportedTypes, environments, onDraftChange, onDismiss, onSave) } }
    @Composable override fun Details(
        hook: NotificationHook, environments: List<EnvironmentDescriptor>, operationError: String?,
        onDismiss: () -> Unit, onEdit: () -> Unit, onDelete: () -> Unit,
    ) {
        with(box) { HookDetailsDialog(hook, environments, onDismiss, onEdit, onDelete, operationError) }
    }
    @Composable override fun Deleting(
        hook: NotificationHook, error: String?, deleting: Boolean, onDismiss: () -> Unit, onConfirm: () -> Unit,
    ) {
        with(box) { HookDeleteConfirmationDialog(hook, onDismiss, onConfirm, error, deleting) }
    }
}

@Composable
internal fun BoxScope.HookEditorDialog(
    editor: HookSettingsDialog.Editing,
    supportedTypes: Set<NotificationHookType> = NotificationHookType.entries.toSet(),
    environments: List<EnvironmentDescriptor> = emptyList(),
    onDraftChange: ((HookEditorDraft) -> HookEditorDraft) -> Unit,
    onDismiss: () -> Unit,
    onSave: () -> Unit,
) {
    val targetEnvironmentDropdown = rememberTuiDropdownState()
    val renderer = remember(targetEnvironmentDropdown) {
        MosaicSettingsRenderer(mapOf("TargetEnvironment" to targetEnvironmentDropdown))
    }
    HookEditorContent(editor, renderer, supportedTypes, environments, onDraftChange, onDismiss, onSave) { title, dismiss, footer, content ->
        SettingsModalDialogFrame(title, 96, dismiss, footer = footer, content = content)
    }
    with(renderer) { Menus() }
}

@Composable
internal fun BoxScope.HookDetailsDialog(
    hook: NotificationHook,
    environments: List<EnvironmentDescriptor> = emptyList(),
    onDismiss: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    operationError: String? = null,
) {
    HookDetailsContent(hook, environments, operationError, onDismiss, onEdit, onDelete) { title, dismiss, content ->
        SettingsModalDialogFrame(title, 72, dismiss, footer = null, content = content)
    }
}

@Composable
internal fun BoxScope.HookDeleteConfirmationDialog(
    hook: NotificationHook, onDismiss: () -> Unit, onConfirm: () -> Unit, error: String? = null, deleting: Boolean = false,
) {
    HookDeleteContent(hook, error, deleting, onDismiss, onConfirm) { title, dismiss, content ->
        SettingsModalDialogFrame(title, 56, dismiss, footer = null, content = content)
    }
}

internal class MosaicEnvironmentDialogs(private val box: BoxScope) : EnvironmentDialogRenderer {
    @Composable override fun Editor(
        editor: EnvironmentSettingsDialog.Editing,
        onDisplayNameChange: (String) -> Unit,
        onDismiss: () -> Unit,
        onSave: () -> Unit,
    ) {
        with(box) {
            val renderer = remember { MosaicSettingsRenderer(emptyMap()) }
            EnvironmentEditorContent(editor, renderer, onDisplayNameChange, onDismiss, onSave) { title, dismiss, content ->
                SettingsModalDialogFrame(title, 64, dismiss, footer = null, content = content)
            }
        }
    }

    @Composable override fun Deleting(
        environment: EnvironmentDescriptor,
        deleting: Boolean,
        error: String?,
        onDismiss: () -> Unit,
        onConfirm: () -> Unit,
    ) {
        with(box) {
            EnvironmentDeleteContent(environment, deleting, error, onDismiss, onConfirm) { title, dismiss, content ->
                SettingsModalDialogFrame(title, 56, dismiss, footer = null, content = content)
            }
        }
    }

    @Composable override fun Connecting(
        connecting: EnvironmentSettingsDialog.Connecting,
        onDisplayNameChange: (String) -> Unit,
        onForegroundChange: (Boolean) -> Unit,
        onDismiss: () -> Unit,
        onGenerate: () -> Unit,
    ) {
        with(box) {
            val renderer = remember { MosaicSettingsRenderer(emptyMap()) }
            EnvironmentConnectContent(
                connecting = connecting,
                renderer = renderer,
                copyableText = { value, copyLabel -> MosaicCopyableText(renderer, value, copyLabel) },
                onDisplayNameChange = onDisplayNameChange,
                onForegroundChange = onForegroundChange,
                onDismiss = onDismiss,
                onGenerate = onGenerate,
            ) { title, dismiss, content ->
                SettingsModalDialogFrame(title, 72, dismiss, footer = null, content = content)
            }
        }
    }

    @Composable override fun ShellEditor(
        editor: EnvironmentSettingsDialog.EditingShell,
        onDraftChange: ((EnvironmentShellDraft) -> EnvironmentShellDraft) -> Unit,
        onDismiss: () -> Unit,
        onSave: () -> Unit,
    ) {
        with(box) {
            val renderer = rememberChoiceDropdowns(listOf(EnvironmentShellBaseField)).renderer
            EnvironmentShellEditorContent(editor, renderer, onDraftChange, onDismiss, onSave) { title, dismiss, footer, content ->
                SettingsModalDialogFrame(title, 80, dismiss, footer = footer, content = content)
            }
            with(renderer) { Menus() }
        }
    }

    @Composable override fun DeletingShell(
        deleting: EnvironmentSettingsDialog.DeletingShell,
        onDismiss: () -> Unit,
        onConfirm: () -> Unit,
    ) {
        with(box) {
            EnvironmentShellDeleteContent(deleting, onDismiss, onConfirm) { title, dismiss, content ->
                SettingsModalDialogFrame(title, 60, dismiss, footer = null, content = content)
            }
        }
    }
}

internal class MosaicMcpDialogs(private val box: BoxScope) : McpDialogRenderer {
    @Composable override fun Editor(
        editor: McpSettingsDialog.Editing, environments: List<EnvironmentDescriptor>,
        onDraftChange: ((McpEditorDraft) -> McpEditorDraft) -> Unit,
        onDismiss: () -> Unit, onSave: () -> Unit,
    ) { with(box) { McpServerEditorDialog(editor, environments, onDraftChange, onDismiss, onSave) } }

    @Composable override fun Deleting(
        server: McpServerSettingsState, error: String?, deleting: Boolean, onDismiss: () -> Unit, onConfirm: () -> Unit,
    ) {
        with(box) { McpDeleteConfirmationDialog(server, onDismiss, onConfirm, error, deleting) }
    }

    @Composable override fun ManualAuthorization(
        authorization: McpManualAuthorization,
        showCancel: Boolean,
    ) {
        authorization.launchDiagnostic?.let { diagnostic ->
            UiProse("Could not confirm opening the browser: $diagnostic", UiTextRole.Error)
        }
        UiText("Open this address in your browser:", UiTextRole.Supporting)
        UiProse(authorization.url, UiTextRole.Supporting)
        UiActions {
            UiAction("Copy", onClick = {
                if (authorization.isActive()) print(terminalClipboardControlSequence(authorization.url))
            })
            if (showCancel) {
                UiAction("Cancel login", onClick = authorization.cancel)
            }
        }
    }

    @Composable override fun CopyAction(label: String, value: String) {
        UiAction(label, onClick = { print(terminalClipboardControlSequence(value)) })
    }
}

@Composable
internal fun BoxScope.McpServerEditorDialog(
    editor: McpSettingsDialog.Editing, environments: List<EnvironmentDescriptor>,
    onDraftChange: ((McpEditorDraft) -> McpEditorDraft) -> Unit,
    onDismiss: () -> Unit, onSave: () -> Unit,
) {
    val renderer = rememberTwoChoiceDropdowns(McpChoiceField.Transport.name, McpChoiceField.TargetEnvironment.name).renderer
    McpEditorContent(editor, renderer, environments, onDraftChange, onDismiss, onSave) { title, dismiss, footer, content ->
        SettingsModalDialogFrame(title, 84, dismiss, footer = footer, content = content)
    }
    with(renderer) { Menus() }
}

@Composable
internal fun BoxScope.McpDeleteConfirmationDialog(
    server: McpServerSettingsState, onDismiss: () -> Unit, onConfirm: () -> Unit, error: String? = null, deleting: Boolean = false,
) {
    McpDeleteContent(server, error, deleting, onDismiss, onConfirm) { title, dismiss, content ->
        SettingsModalDialogFrame(title, 56, dismiss, footer = null, content = content)
    }
}

@Composable
internal fun BoxScope.SettingsModalDialogFrame(
    title: String,
    maximumWidth: Int,
    onDismiss: () -> Unit,
    footer: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val size = LocalTerminalState.current.size
    val width = (size.columns - 4).coerceIn(1, maximumWidth)
    val dialogMaxHeight = (size.rows - 4).coerceAtLeast(minOf(size.rows, 4)).coerceAtLeast(2)
    val scroll = rememberScrollState()
    var measuredHeaderHeight by remember(title, width) { mutableIntStateOf(1) }
    var measuredFooterHeight by remember(footer != null, width) { mutableIntStateOf(if (footer != null) 1 else 0) }
    val remainingBodyHeight = dialogMaxHeight - measuredHeaderHeight - (if (footer != null) measuredFooterHeight else 0)
    // Dynamic degradation based on actual measured header, wrapped footer, and remaining body height;
    // never compresses the dialog body to 0 rows.
    val pinChrome = if (footer != null) {
        remainingBodyHeight >= MinPinnedModalBodyRows
    } else {
        (dialogMaxHeight - measuredHeaderHeight) >= 2
    }
    val showScrollbar = scroll.maxValue > 0 && width >= 4
    val bodyWidth = if (showScrollbar) width - 1 else width
    val movableBody = remember {
        movableContentOf { block: @Composable () -> Unit -> block() }
    }
    val movableFooter = remember {
        movableContentOf { block: @Composable () -> Unit -> block() }
    }
    TuiDialog(onDismissRequest = onDismiss, modifier = Modifier.width(width).background(SettingsDialogBackground)) {
        if (pinChrome) {
            Layout(
                content = {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .onPlaced { coords ->
                                val h = coords.size.height
                                if (h > 0 && measuredHeaderHeight != h) measuredHeaderHeight = h
                            },
                    ) {
                        SettingsHeaderBar(title, scroll)
                    }
                    Row(Modifier.fillMaxWidth()) {
                        Column(
                            Modifier
                                .width(bodyWidth)
                                .verticalScroll(scroll),
                        ) {
                            movableBody(content)
                        }
                        if (showScrollbar) {
                            TuiVerticalScrollIndicator(
                                scrollState = scroll,
                                background = SettingsDialogBackground,
                                modifier = Modifier.width(1).height(scroll.viewportSize.coerceAtLeast(1)),
                            )
                        }
                    }
                    if (footer != null) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .background(SettingsActionBackground)
                                .onPlaced { coords ->
                                    val h = coords.size.height
                                    if (h > 0 && measuredFooterHeight != h) measuredFooterHeight = h
                                },
                        ) {
                            movableFooter(footer)
                        }
                    }
                },
                modifier = Modifier.width(width).clipToBounds().background(SettingsDialogBackground),
                debugInfo = { "SettingsModalDialogFrame" },
            ) { measurables, constraints ->
                val w = constraints.constrainWidth(width)
                val chromeConstraints = Constraints(
                    minWidth = w,
                    maxWidth = w,
                    minHeight = 0,
                    maxHeight = Constraints.Infinity,
                )
                val headerPlaceable = measurables[0].measure(chromeConstraints)
                val footerPlaceable = if (measurables.size > 2) measurables[2].measure(chromeConstraints) else null
                val actualHeaderH = headerPlaceable.height
                val actualFooterH = footerPlaceable?.height ?: 0
                val availableBodyH = (dialogMaxHeight - actualHeaderH - actualFooterH).coerceAtLeast(1)
                val bodyPlaceable = measurables[1].measure(
                    Constraints(minWidth = w, maxWidth = w, minHeight = 0, maxHeight = availableBodyH),
                )
                val totalH = (actualHeaderH + bodyPlaceable.height + actualFooterH).coerceAtMost(dialogMaxHeight)
                layout(w, totalH) {
                    headerPlaceable.place(0, 0)
                    bodyPlaceable.place(0, actualHeaderH)
                    footerPlaceable?.place(0, (totalH - actualFooterH).coerceAtLeast(actualHeaderH))
                }
            }
        } else {
            Row(Modifier.width(width).background(SettingsDialogBackground)) {
                Column(
                    Modifier
                        .width(bodyWidth)
                        .heightIn(max = dialogMaxHeight)
                        .verticalScroll(scroll),
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .onPlaced { coords ->
                                val h = coords.size.height
                                if (h > 0 && measuredHeaderHeight != h) measuredHeaderHeight = h
                            },
                    ) {
                        SettingsHeaderBar(title, scroll)
                    }
                    movableBody(content)
                    if (footer != null) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .background(SettingsActionBackground)
                                .onPlaced { coords ->
                                    val h = coords.size.height
                                    if (h > 0 && measuredFooterHeight != h) measuredFooterHeight = h
                                },
                        ) {
                            movableFooter(footer)
                        }
                    }
                }
                if (showScrollbar) {
                    TuiVerticalScrollIndicator(
                        scrollState = scroll,
                        background = SettingsDialogBackground,
                        modifier = Modifier.width(1).height(scroll.viewportSize.coerceAtLeast(1)),
                    )
                }
            }
        }
    }
}

@Composable
internal fun SettingsHeaderBar(title: String, scrollState: ScrollState) {
    val indicator = scrollPositionIndicator(scrollState)
    Row(Modifier.fillMaxWidth().background(SettingsHeaderBackground)) {
        EllipsizedText(
            value = title,
            modifier = Modifier.weight(1f),
            color = SettingsForeground,
            textStyle = TuiTheme.typography.headline,
        )
        if (indicator != null) {
            Text(
                value = " $indicator",
                color = SettingsSupportingForeground,
                textStyle = TuiTheme.typography.supporting,
            )
        }
    }
}

@Composable
internal fun TuiVerticalScrollIndicator(
    scrollState: ScrollState,
    background: Color,
    modifier: Modifier,
) {
    val trackColor = TuiTheme.colorScheme.outline
    val thumbColor = TuiTheme.colorScheme.primary
    Spacer(
        modifier.background(background).drawBehind {
            val max = scrollState.maxValue
            if (height <= 0 || max <= 0) return@drawBehind
            val total = (height + max).coerceAtLeast(1)
            val thumbHeight = ((height * height) / total).coerceIn(1, height)
            val travel = (height - thumbHeight).coerceAtLeast(0)
            val thumbStart = if (travel == 0) 0 else ((scrollState.value.toLong() * travel) / max).toInt().coerceIn(0, travel)
            val thumbEnd = (thumbStart + thumbHeight).coerceAtMost(height)
            for (row in 0 until height) {
                if (row in thumbStart until thumbEnd) {
                    drawText(row, 0, "┃", foreground = thumbColor)
                } else {
                    drawText(row, 0, "│", foreground = trackColor, textStyle = TextStyle.Dim)
                }
            }
        },
    )
}

private fun scrollPositionIndicator(scrollState: ScrollState): String? {
    val max = scrollState.maxValue
    if (max <= 0) return null
    val percent = ((scrollState.value.toLong() * 100L) / max).toInt().coerceIn(0, 100)
    val arrows = when {
        scrollState.value <= 0 -> "↓"
        scrollState.value >= max -> "↑"
        else -> "↑↓"
    }
    return "$arrows $percent%"
}

@Composable
internal fun SettingsOperationFailureBanner(
    failed: Boolean,
    onDismiss: () -> Unit,
    diagnostic: String = SettingsOperationFailureMessage,
) {
    if (!failed) return
    Column(Modifier.fillMaxWidth().background(SettingsActionBackground)) {
        Text(diagnostic, color = SettingsErrorForeground)
        SettingsActionButton("Dismiss", onClick = onDismiss)
    }
}

@Composable
internal fun SettingsPageViewport(width: Int, scrollState: ScrollState, content: @Composable () -> Unit) {
    val showScrollbar = scrollState.maxValue > 0 && width >= 4
    val bodyWidth = if (showScrollbar) width - 1 else width
    Row(Modifier.width(width).fillMaxHeight().background(SettingsHomeBackground)) {
        Column(
            Modifier.width(bodyWidth).fillMaxHeight().background(SettingsHomeBackground).verticalScroll(scrollState),
        ) { content() }
        if (showScrollbar) {
            TuiVerticalScrollIndicator(
                scrollState = scrollState,
                background = SettingsHomeBackground,
                modifier = Modifier.width(1).fillMaxHeight(),
            )
        }
    }
}

private const val SettingsMaximumWidth: Int = 132
private const val SettingsNavigationWidth: Int = 19
private const val MinPinnedModalBodyRows: Int = 4
