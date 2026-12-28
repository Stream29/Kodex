package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.*
import com.jakewharton.mosaic.LocalTerminalState
import com.jakewharton.mosaic.focus.FocusRequester
import com.jakewharton.mosaic.focus.focusRequester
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
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuEntry
import io.github.stream29.kodex.app.runtimeconfiguration.singleLineMenuText
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.app.tui.renderer.runtimeconfiguration.RuntimeNodes
import io.github.stream29.kodex.app.tui.renderer.workingdirectory.WorkingDirectoryPopup
import io.github.stream29.kodex.app.workingdirectory.contract.WorkingDirectoryViewModel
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
    private val cascadeMenus = mutableStateMapOf<String, CascadeBinding>()
    private val workspaceMenus = mutableStateMapOf<String, WorkspaceMenuBinding>()
    override val fields = SettingsPageFields(
        preferences = preferences,
        providers = providers.renderer,
    )
    override val mcp: McpDialogRenderer = MosaicMcpDialogs(box)
    override val environments: EnvironmentDialogRenderer = MosaicEnvironmentDialogs(box)
    private val accessFields = MosaicSettingsRenderer()
    override val access: AccessSettingsRenderer = MosaicAccessSettingsRenderer(accessFields)

    private fun dismissCascades() {
        cascadeMenus.values.forEach { it.dropdown.dismiss() }
        workspaceMenus.values.forEach { it.dropdown.dismiss() }
    }

    @Composable
    override fun PreparePage(page: SettingsNavState) {
        LaunchedEffect(page) {
            preferences.dismissAll()
            providers.dismissAll()
            accessFields.dismissAll()
            dismissCascades()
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
    override fun IdentityHero(
        scope: SettingsScope, name: String, details: List<String>, badge: String, actions: @Composable () -> Unit,
    ) {
        preferences.SectionHeader(name, actions)
        UiText(badge, UiTextRole.Supporting)
        details.filter(String::isNotBlank).forEach { detail ->
            UiText(detail, UiTextRole.Supporting)
        }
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
    override fun SharedCascade(
        scope: SettingsScope,
        field: SharedPreferenceCascadeField,
        entries: List<RuntimeMenuEntry>,
        enabled: Boolean,
        onReset: () -> Unit,
    ) {
        val personal = scope == SettingsScope.User
        key(field.key) {
            val host = currentTuiPopupHostInteractionState()
            val openTracker = remember { CascadeOpenTracker() }
            val dropdown = rememberTuiDropdownState {
                openTracker.baseOverlays = host?.activeInteractiveOverlays ?: 0
                openTracker.restoreOnClose = true
            }
            val canOpen = enabled && entries.isNotEmpty()
            val projection = rememberUpdatedState(CascadeProjection(entries, enabled))
            val binding = remember(dropdown) { CascadeBinding(dropdown, projection) }
            val focusRequester = remember(dropdown) { FocusRequester() }
            DisposableEffect(field.key, binding) {
                cascadeMenus[field.key] = binding
                onDispose {
                    openTracker.restoreOnClose = false
                    dropdown.dismiss()
                    if (cascadeMenus[field.key] === binding) cascadeMenus.remove(field.key)
                }
            }
            LaunchedEffect(canOpen) {
                if (!canOpen) {
                    openTracker.restoreOnClose = false
                    dropdown.dismiss()
                }
            }
            LaunchedEffect(dropdown.expanded) {
                if (dropdown.expanded) {
                    openTracker.wasExpanded = true
                } else if (openTracker.wasExpanded) {
                    val shouldRestore = openTracker.restoreOnClose
                    openTracker.wasExpanded = false
                    openTracker.restoreOnClose = false
                    if (shouldRestore) {
                        withFrameNanos { }
                        if (
                            !dropdown.expanded &&
                            projection.value.enabled &&
                            projection.value.entries.isNotEmpty() &&
                            (host == null || host.activeInteractiveOverlays == openTracker.baseOverlays)
                        ) {
                            focusRequester.requestFocus()
                        }
                    }
                }
            }
            val colors = TuiTheme.colorScheme
            val supportingText = buildList {
                if (personal && field.isOverridden) add("User override")
                if (field.isLegacy) add("Legacy value")
                if (field.warning) add("Unavailable")
            }.joinToString(", ").ifEmpty { null }
            val triggerModifier = Modifier
                .focusRequester(focusRequester)
                .then(
                    if (field.warning) {
                        Modifier.background(if (canOpen) colors.error else colors.surfaceContainerHighest)
                    } else {
                        Modifier
                    },
                )
            val triggerColor = if (field.warning && canOpen) colors.onError else SettingsForeground
            SettingsItem(field.label, supportingText, enabled = enabled) {
                TuiDropdownTrigger(
                    dropdownState = dropdown,
                    label = field.triggerLabel.singleLineMenuText(),
                    modifier = triggerModifier,
                    color = triggerColor,
                    interactionStyle = TuiInteractionStyle.PreserveColors,
                    enabled = canOpen,
                )
            }
            if (personal && field.canReset) Action(
                "Reset ${field.label}", SettingsActionPresentation.Icon.Reset, UiActionRole.Normal, enabled,
            ) { onReset() }
        }
    }

    @Composable
    override fun SharedWorkspace(
        scope: SettingsScope,
        field: SharedPreferenceWorkspaceField,
        enabled: Boolean,
        canBrowse: Boolean,
        onSelectDefault: () -> Unit,
        onSelectUnset: () -> Unit,
        onBrowse: () -> Unit,
        onReset: () -> Unit,
    ) {
        val personal = scope == SettingsScope.User
        key(field.key) {
            val host = currentTuiPopupHostInteractionState()
            val openTracker = remember { CascadeOpenTracker() }
            val dropdown = rememberTuiDropdownState {
                openTracker.baseOverlays = host?.activeInteractiveOverlays ?: 0
                openTracker.restoreOnClose = true
            }
            val projection = rememberUpdatedState(
                WorkspaceMenuProjection(field, enabled, canBrowse, onSelectDefault, onSelectUnset, onBrowse),
            )
            val binding = remember(dropdown) { WorkspaceMenuBinding(dropdown, projection) }
            val focusRequester = remember(dropdown) { FocusRequester() }
            DisposableEffect(field.key, binding) {
                workspaceMenus[field.key] = binding
                onDispose {
                    openTracker.restoreOnClose = false
                    dropdown.dismiss()
                    if (workspaceMenus[field.key] === binding) workspaceMenus.remove(field.key)
                }
            }
            LaunchedEffect(enabled) {
                if (!enabled) {
                    openTracker.restoreOnClose = false
                    dropdown.dismiss()
                }
            }
            LaunchedEffect(dropdown.expanded) {
                if (dropdown.expanded) {
                    openTracker.wasExpanded = true
                } else if (openTracker.wasExpanded) {
                    val shouldRestore = openTracker.restoreOnClose
                    openTracker.wasExpanded = false
                    openTracker.restoreOnClose = false
                    if (shouldRestore) {
                        withFrameNanos { }
                        if (
                            !dropdown.expanded &&
                            projection.value.enabled &&
                            (host == null || host.activeInteractiveOverlays == openTracker.baseOverlays)
                        ) {
                            focusRequester.requestFocus()
                        }
                    }
                }
            }
            val colors = TuiTheme.colorScheme
            val supportingText = buildList {
                if (personal && field.isOverridden) add("User override")
                field.source?.let { source ->
                    add(if (field.isOverridden) "$source resource" else "Inherited from $source")
                }
                field.statusLabel?.let(::add)
            }.joinToString(", ").ifEmpty { null }
            val triggerModifier = Modifier
                .focusRequester(focusRequester)
                .then(
                    if (field.warning) {
                        Modifier.background(if (enabled) colors.error else colors.surfaceContainerHighest)
                    } else {
                        Modifier
                    },
                )
            val triggerColor = if (field.warning && enabled) colors.onError else SettingsForeground
            SettingsItem(field.label, supportingText, enabled = enabled) {
                TuiDropdownTrigger(
                    dropdownState = dropdown,
                    label = field.triggerLabel.singleLineMenuText(),
                    modifier = triggerModifier,
                    color = triggerColor,
                    interactionStyle = TuiInteractionStyle.PreserveColors,
                    enabled = enabled,
                )
            }
            if (personal && field.canReset) Action(
                "Reset ${field.label}", SettingsActionPresentation.Icon.Reset, UiActionRole.Normal, enabled,
            ) { onReset() }
        }
    }

    @Composable
    override fun DirectoryList(items: List<SharedDirectoryItem>, actions: @Composable (SharedDirectoryItem) -> Unit) {
        for (item in items) key(item.value) {
            val prefix = if (item.rejected) "Rejected: " else ""
            UiProse("$prefix${item.displayLabel}", if (item.unavailable) UiTextRole.Error else UiTextRole.Body)
            item.statusLabel?.let { status ->
                UiText(status, if (item.unavailable) UiTextRole.Error else UiTextRole.Supporting)
            }
            actions(item)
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
        if (group == SettingsFieldGroup.Preferences) {
            CascadeMenus()
            WorkspaceMenus()
        }
    }

    @Composable
    private fun BoxScope.WorkspaceMenus() {
        workspaceMenus.values.forEach { binding ->
            key(binding) {
                val projection by binding.projection
                if (!projection.enabled) {
                    LaunchedEffect(binding.dropdown, binding.dropdown.expanded) {
                        if (binding.dropdown.expanded) binding.dropdown.dismiss()
                    }
                } else {
                    val field = projection.field
                    TuiDropdownMenu(
                        dropdownState = binding.dropdown,
                        backgroundColor = PopupMenuBackground,
                    ) {
                        TuiPopupMenuItem(
                            key = "default",
                            selected = field.isDefaultSelected,
                            enabled = projection.enabled,
                            onClick = {
                                val latest = binding.projection.value
                                binding.dropdown.dismiss()
                                if (latest.enabled) latest.onSelectDefault()
                            },
                        ) { Text(field.defaultLabel.singleLineMenuText()) }
                        TuiPopupMenuItem(
                            key = "unset",
                            selected = field.isUnsetSelected,
                            enabled = projection.enabled,
                            onClick = {
                                val latest = binding.projection.value
                                binding.dropdown.dismiss()
                                if (latest.enabled) latest.onSelectUnset()
                            },
                        ) { Text("Unset") }
                        field.selectedWorkspaceLabel?.let { currentLabel ->
                            TuiPopupMenuItem(
                                key = "current",
                                selected = true,
                                enabled = false,
                                onClick = {},
                            ) { Text(currentLabel.singleLineMenuText()) }
                        }
                        TuiPopupMenuItem(
                            key = "choose",
                            selected = false,
                            enabled = projection.canBrowse,
                            onClick = {
                                val latest = binding.projection.value
                                binding.dropdown.dismiss()
                                if (latest.canBrowse) latest.onBrowse()
                            },
                        ) { Text("Choose workspace…") }
                    }
                }
            }
        }
    }

    @Composable
    private fun BoxScope.CascadeMenus() {
        cascadeMenus.values.forEach { binding ->
            key(binding) {
                val projection by binding.projection
                if (!projection.enabled || projection.entries.isEmpty()) {
                    LaunchedEffect(binding.dropdown, binding.dropdown.expanded) {
                        if (binding.dropdown.expanded) binding.dropdown.dismiss()
                    }
                } else {
                    val background = PopupMenuBackground
                    TuiDropdownMenu(
                        dropdownState = binding.dropdown,
                        backgroundColor = background,
                    ) {
                        RuntimeNodes(
                            entries = projection.entries,
                            background = background,
                            enabled = projection.enabled,
                        )
                    }
                }
            }
        }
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

    @Composable
    override fun DirectoryPicker(
        viewModel: WorkingDirectoryViewModel,
        onDismissRequest: () -> Unit,
        onSelected: () -> Unit,
    ) = with(box) {
        WorkingDirectoryPopup(viewModel, onDismissRequest, onSelected, baseOverlayCount = 1)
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

private class CascadeBinding(val dropdown: TuiDropdownState, val projection: State<CascadeProjection>)
private data class CascadeProjection(val entries: List<RuntimeMenuEntry>, val enabled: Boolean)
private class WorkspaceMenuBinding(val dropdown: TuiDropdownState, val projection: State<WorkspaceMenuProjection>)
private data class WorkspaceMenuProjection(
    val field: SharedPreferenceWorkspaceField,
    val enabled: Boolean,
    val canBrowse: Boolean,
    val onSelectDefault: () -> Unit,
    val onSelectUnset: () -> Unit,
    val onBrowse: () -> Unit,
)
private class CascadeOpenTracker {
    var wasExpanded: Boolean = false
    var restoreOnClose: Boolean = false
    var baseOverlays: Int = 0
}

private const val SettingsMaximumWidth: Int = 132
private const val SettingsNavigationWidth: Int = 19
private const val MinPinnedModalBodyRows: Int = 4
