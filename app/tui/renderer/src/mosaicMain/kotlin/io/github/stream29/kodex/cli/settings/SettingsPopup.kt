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
import io.github.stream29.kodex.app.mcpsettings.McpEditorDraft
import io.github.stream29.kodex.app.mcpsettings.McpManualAuthorization
import io.github.stream29.kodex.app.mcpsettings.McpSettingsDialog
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.frontend.component.widgets.ui.UiAction
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActionRole
import io.github.stream29.kodex.frontend.component.widgets.ui.UiChoiceOption
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActions
import io.github.stream29.kodex.frontend.component.widgets.ui.UiProse
import io.github.stream29.kodex.frontend.component.widgets.ui.UiText
import io.github.stream29.kodex.frontend.component.widgets.ui.UiTextInput
import io.github.stream29.kodex.frontend.component.widgets.ui.UiTextRole
import io.github.stream29.kodex.cli.app.terminalClipboardControlSequence
import io.github.stream29.kodex.app.tui.components.*
import io.github.stream29.kodex.app.tui.renderer.components.*
import io.github.stream29.kodex.frontend.component.widgets.components.*
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor

@Composable
internal fun BoxScope.SettingsPopup(
    viewModel: SettingsViewModel, onDismissRequest: () -> Unit, onOpenLogin: (GlobalSettingsEffect.OpenLogin) -> Unit,
) {
    val providers = rememberChoiceDropdowns(ProvidersChoiceField.entries.map { it.name })
    val renderer = remember(this, providers) { MosaicSettingsRoot(this, providers) }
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
    private val providers: SettingsDropdownGroup,
) : SettingsRootRenderer, SettingsChrome {
    override val chrome: SettingsChrome get() = this
    private val preferences = MosaicSettingsRenderer()
    override val fields = SettingsPageFields(
        preferences = preferences,
        providers = providers.renderer,
    )
    override val mcp: McpDialogRenderer = MosaicMcpDialogs(box)
    override val environments: EnvironmentDialogRenderer = MosaicEnvironmentDialogs(box)
    private val accessFields = MosaicSettingsRenderer()
    override val access: AccessSettingsRenderer = MosaicAccessSettingsRenderer(accessFields)

    @Composable
    override fun PreparePage(page: SettingsNavState) {
        LaunchedEffect(page) {
            preferences.dismissAll()
            providers.dismissAll()
            accessFields.dismissAll()
        }
    }

    @Composable
    override fun Frame(
        selectedPage: SettingsNavState, routeKey: Any, userLabel: String, tenantLabel: String, detailTitle: String?,
        navigation: List<SettingsNavigationEntry>,
        onSelect: (SettingsNavState) -> Unit, onDismiss: () -> Unit, onEscape: () -> Unit,
        banner: @Composable () -> Unit, content: @Composable () -> Unit,
    ) = with(box) {
        val terminalSize = LocalTerminalState.current.size
        val width = (terminalSize.columns - 4).coerceIn(1, SettingsMaximumWidth)
        val height = (terminalSize.rows - 4).coerceAtLeast(minOf(terminalSize.rows, 4)).coerceAtLeast(1)
        val routeScrolls = remember(selectedPage) { mutableMapOf<Any, ScrollState>() }
        val scroll = routeScrolls.getOrPut(routeKey) { ScrollState() }
        val navScroll = rememberScrollState()
        var search by remember { mutableStateOf("") }
        val matches = navigation.filter { it.matches(search) }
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
                Row(Modifier.fillMaxWidth().background(SettingsHeaderBackground)) {
                    if (width >= 28) Box(Modifier.weight(1f)) { SettingsHeaderBar("Settings", scroll) }
                    SettingsScope.entries.forEach { scope ->
                        SettingsNavigationButton(
                            scope.name, selected = selectedPage.scope == scope,
                            modifier = if (width >= 28) Modifier.width(scope.name.length + 2) else Modifier.weight(1f),
                            onClick = { onSelect(switchScope(selectedPage, scope)) },
                        )
                    }
                }
                banner()
                Row(Modifier.fillMaxWidth().weight(1f)) {
                    Column(
                        Modifier
                            .width(navigationWidth)
                            .fillMaxHeight()
                            .background(SettingsNavigationBackground)
                            .verticalScroll(navScroll),
                    ) {
                        UiTextInput(
                            text = search, onChange = { search = it }, label = "Search settings",
                            onSubmit = { matches.singleOrNull()?.let { onSelect(selectedPage.copy(section = it.page)) } },
                        )
                        if (search.isNotEmpty()) SettingsActionButton("Clear", onClick = { search = "" })
                        if (matches.isEmpty()) UiText("No matches", UiTextRole.Supporting)
                        matches.forEach { entry ->
                            key(entry.page) {
                                SettingsNavigationButton(
                                    entry.label, modifier = Modifier.fillMaxWidth(), selected = entry.page == selectedPage.section,
                                    onClick = { onSelect(selectedPage.copy(section = entry.page)) },
                                )
                            }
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
    override fun ResourceTabs(state: SettingsNavState, onSelect: (SettingsNavState) -> Unit) {
        TuiDialogActionRow(Modifier.fillMaxWidth().background(SettingsNavigationBackground)) {
            ResourcesTab.entries.forEach { tab ->
                SettingsNavigationButton(
                    tab.tabLabel, selected = state.resourcesTab == tab, modifier = Modifier.width(tab.tabLabel.length + 2),
                    onClick = { onSelect(state.copy(resourcesTab = tab)) },
                )
            }
        }
    }

    @Composable
    override fun PageHeader(title: String, back: (@Composable () -> Unit)?, actions: (@Composable () -> Unit)?) {
        back?.invoke()
        preferences.SectionHeader(title) { actions?.invoke() }
    }

    @Composable
    override fun IdentityHero(scope: SettingsScope, name: String, id: String, badge: String, actions: @Composable () -> Unit) {
        preferences.SectionHeader(name, actions)
        UiText(badge, UiTextRole.Supporting)
        access.CopyableText(id, "Copy ${scope.name.lowercase()} ID")
    }

    @Composable
    override fun InfoStrip(message: String, locked: Boolean, actions: (@Composable () -> Unit)?) {
        UiProse(if (locked) "Read-only: $message" else message, UiTextRole.Supporting)
        actions?.invoke()
    }

    @Composable
    override fun SharedChoice(scope: SettingsScope, field: SharedPreferenceField, enabled: Boolean, onSelect: (String) -> Unit) {
        val personal = scope == SettingsScope.User
        preferences.Choice(
            field.key, field.label, field.options.map { UiChoiceOption(it.key, it.displayLabel, it.enabled) },
            field.selectedKey, onSelect, enabled, if (personal && field.isOverridden) "User override" else null,
        )
        if (personal && field.canReset) Action(
            "Reset ${field.label}", SettingsActionPresentation.Icon.Reset, UiActionRole.Normal, enabled,
        ) { onSelect("default") }
    }

    @Composable
    override fun DirectoryList(paths: List<String>, rejected: List<String>, actions: @Composable (String) -> Unit) {
        for (path in paths) key(path) {
            UiProse(if (path in rejected) "Rejected: $path" else path)
            actions(path)
        }
    }

    @Composable
    override fun Action(label: String, presentation: SettingsActionPresentation, role: UiActionRole, enabled: Boolean, onClick: () -> Unit) {
        val text = when (presentation) {
            SettingsActionPresentation.Standard -> label
            SettingsActionPresentation.Outlined -> "[$label]"
            SettingsActionPresentation.Icon.Reset -> "Reset"
            SettingsActionPresentation.Icon.Remove -> "Remove"
        }
        preferences.Action(text, onClick, enabled, false, role)
    }

    @Composable
    override fun Menus(group: SettingsFieldGroup) = with(box) {
        val renderer = when (group) {
            SettingsFieldGroup.Preferences -> preferences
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
        SettingsModalFrame.Providers -> 92
        SettingsModalFrame.UsageReset -> 84
        SettingsModalFrame.Access -> 92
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
        isReadOnly: () -> Boolean,
        onDraftChange: ((McpEditorDraft) -> McpEditorDraft) -> Unit,
        onDismiss: () -> Unit, onSave: () -> Unit,
    ) { with(box) { McpServerEditorDialog(editor, environments, isReadOnly, onDraftChange, onDismiss, onSave) } }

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
    isReadOnly: () -> Boolean,
    onDraftChange: ((McpEditorDraft) -> McpEditorDraft) -> Unit,
    onDismiss: () -> Unit, onSave: () -> Unit,
) {
    val renderer = rememberTwoChoiceDropdowns(McpChoiceField.Transport.name, McpChoiceField.TargetEnvironment.name).renderer
    McpEditorContent(editor, renderer, environments, isReadOnly, onDraftChange, onDismiss, onSave) { title, dismiss, footer, content ->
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
