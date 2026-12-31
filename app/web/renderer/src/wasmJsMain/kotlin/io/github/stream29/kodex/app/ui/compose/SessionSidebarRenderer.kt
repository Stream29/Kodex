package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.frontend.component.agent.contract.AgentTerminal
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.HistoryIndexViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.TerminalOutputItem
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.TerminalOutputState
import io.github.stream29.kodex.app.ui.browser.browserMonospaceFontFamily
import io.github.stream29.kodex.app.ui.compose.EditorDropdownMenu as DropdownMenu
import io.github.stream29.kodex.cli.app.*
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.*
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

@Composable
internal fun rememberComposeSessionSidebarRenderer(
    onShellHoverChanged: (SidebarShellInteraction, Boolean) -> Unit = { _, _ -> },
    onOpenShellOutput: (SidebarShellMenuOpening) -> Unit = {},
    onOpenShellMenu: (SidebarShellMenuOpening) -> Unit = {},
    onIndexHoverChanged: (HistoryIndexInteraction, Boolean) -> Unit = { _, _ -> },
    onOpenIndexMenu: (HistoryIndexMenuOpening) -> Unit = {},
    contextInspectionRenderer: ContextInspectionRenderer? = null,
): SessionSidebarRenderer {
    val shellHover = rememberUpdatedState(onShellHoverChanged)
    val shellOutput = rememberUpdatedState(onOpenShellOutput)
    val shellMenu = rememberUpdatedState(onOpenShellMenu)
    val indexHover = rememberUpdatedState(onIndexHoverChanged)
    val indexMenu = rememberUpdatedState(onOpenIndexMenu)
    val contextInspection = rememberUpdatedState(contextInspectionRenderer)
    val scope = rememberCoroutineScope()
    return remember(scope) {
        ComposeSessionSidebarRenderer(
            shellHover, shellOutput, shellMenu, indexHover, indexMenu, contextInspection, RowMenuFocusRestoration(scope),
        )
    }
}

internal fun captureComposeShellOutputPlacement(opening: SidebarShellMenuOpening): SidebarShellOutputPlacement? {
    val origin = opening.interaction as ComposeSidebarMenuPlacement
    val bounds = origin.bounds?.takeIf { origin.isPlaced } ?: return null
    return ComposeTerminalOutputPlacement(bounds, origin.point, origin.preferAfter, origin.fallback)
}

private class ComposeShellRowOrigin(
    side: SessionSidebarSide,
    override val session: AgentTerminal,
    fallback: FocusRequester?,
    private val hover: State<(SidebarShellInteraction, Boolean) -> Unit>,
    private val openOutput: State<(SidebarShellMenuOpening) -> Unit>,
    private val menu: State<(SidebarShellMenuOpening) -> Unit>,
) : ComposeSidebarRowOrigin(side == SessionSidebarSide.Left, fallback), SidebarShellRowInteraction {
    override fun emitHover(hovered: Boolean) { hover.value(this, hovered) }
    override fun emitOpenOutput() {
        val point = openingPoint
        openingPoint = null
        if (isPlaced) openOutput.value(SidebarShellMenuOpening(ComposeShellMenuOrigin(this, point)))
    }
    override fun emitMenu() {
        val point = openingPoint
        openingPoint = null
        if (isPlaced) menu.value(SidebarShellMenuOpening(ComposeShellMenuOrigin(this, point)))
    }
}

private class ComposeShellMenuOrigin(
    private val row: ComposeShellRowOrigin, override val point: Offset?,
) : SidebarShellInteraction, ComposeSidebarMenuPlacement {
    override val preferAfter: Boolean get() = row.preferAfter
    override val session: AgentTerminal get() = row.session
    override val bounds: Rect? get() = row.bounds
    override val isPlaced: Boolean get() = row.isPlaced
    override val fallback: FocusRequester? get() = row.fallback
}

private class ComposeSessionSidebarRenderer(
    private val hover: State<(SidebarShellInteraction, Boolean) -> Unit>,
    private val openOutput: State<(SidebarShellMenuOpening) -> Unit>,
    private val menu: State<(SidebarShellMenuOpening) -> Unit>,
    private val indexHover: State<(HistoryIndexInteraction, Boolean) -> Unit>,
    private val indexMenu: State<(HistoryIndexMenuOpening) -> Unit>,
    private val contextInspection: State<ContextInspectionRenderer?>,
    private val restoration: RowMenuFocusRestoration,
) : SessionSidebarRenderer {
    override val canShowHover: Boolean get() = true
    override val contextInspectionRenderer: ContextInspectionRenderer?
        get() = contextInspection.value

    @Composable override fun Frame(side: SessionSidebarSide, header: @Composable () -> Unit, body: @Composable () -> Unit) {
        val fallback = remember(side) { FocusRequester() }
        CompositionLocalProvider(LocalRowMenuFallback provides fallback) {
            Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Column(Modifier.fillMaxSize()) {
                    header()
                    Box(Modifier.weight(1f).fillMaxWidth()) { body() }
                }
            }
        }
    }

    @Composable override fun Header(side: SessionSidebarSide, label: String, onToggleExpanded: () -> Unit) {
        val fallback = LocalRowMenuFallback.current
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                label, Modifier.weight(1f).padding(start = 4.dp), style = MaterialTheme.typography.titleSmall,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            ToolWindowIconButton(
                "Collapse ${side.name.lowercase()} sidebar", ToolWindowIcon.Collapse, onToggleExpanded,
                modifier = if (fallback == null) Modifier else Modifier.focusRequester(fallback),
            )
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }

    @Composable override fun NoAgent() {
        Text(
            "Select a session to use this tool window.", Modifier.padding(12.dp),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    @Composable override fun Shells(entries: List<SidebarTerminalEntry>, row: @Composable (SidebarTerminalEntry.Row) -> Unit) {
        LazyColumn(Modifier.fillMaxSize()) {
            items(entries.size, key = { entries[it].key }) { index ->
                when (val entry = entries[index]) {
                    is SidebarTerminalEntry.Section -> Text(
                        entry.title, Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    is SidebarTerminalEntry.Row -> row(entry)
                }
            }
        }
    }

    @Composable override fun ShellStatus(message: String, failed: Boolean, onRetry: (() -> Unit)?) {
        Column(Modifier.fillMaxSize().padding(8.dp)) {
            if (onRetry != null) {
                val (focus, border) = kodexFocusBorder()
                TextButton(onClick = onRetry, modifier = focus, border = border) { Text("Retry") }
            }
            KodexSelectionContainer(Modifier.weight(1f)) {
                Text(message, Modifier.verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodySmall,
                    color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }

    @Composable override fun Index(viewModel: HistoryIndexViewModel, side: HistoryIndexSide) {
        HistoryIndexContent(viewModel, side, rememberComposeHistoryIndexRenderer(indexHover.value, indexMenu.value))
    }

    @Composable override fun rememberShellInteraction(side: SessionSidebarSide, session: AgentTerminal): SidebarShellRowInteraction {
        val fallback = LocalRowMenuFallback.current
        return remember(side, session.id, fallback) { ComposeShellRowOrigin(side, session, fallback, hover, openOutput, menu) }
    }

    @Composable override fun ShellRow(
        interaction: SidebarShellRowInteraction, preview: SidebarTerminalPreview,
        onHoverChanged: (Boolean) -> Unit, onOpenOutput: () -> Unit, onOpenMenu: () -> Unit,
    ) {
        val origin = interaction as ComposeShellRowOrigin
        SidebarPopupRow(
            origin = origin,
            summary = preview.title,
            rowDescription = "Script run: ${preview.id.value}, Environment: ${preview.environmentName}",
            rowStateDescription = preview.lifecycle.sidebarStatusLabel(),
            menuActionDescription = "Open menu for script run ${preview.id.value}",
            onHoverChanged = onHoverChanged,
            onOpenMenu = onOpenMenu,
            onClick = onOpenOutput,
            onClickLabel = "View output",
            subdued = preview.lifecycle != TerminalLifecycle.Running,
            detail = "${preview.environmentName} (${preview.id.value})",
            badge = preview.lifecycle.takeUnless { it == TerminalLifecycle.Running }?.sidebarStatusLabel(),
        )
    }

    @Composable override fun ShellHover(
        interaction: SidebarShellInteraction, preview: SidebarTerminalPreview,
        output: StateFlow<TerminalOutputState>, onHoverChanged: (Boolean) -> Unit,
    ) {
        SidebarHoverPopup(interaction as ComposeShellRowOrigin, preview.title, onHoverChanged, singleLineTitle = true) {
            val state by output.collectAsState()
            val mono = browserMonospaceFontFamily()
            KodexSelectionContainer(Modifier.width(440.dp).weight(1f, fill = false)) {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    preview.metadataLines.forEach { line ->
                        Text(line, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(preview.command, style = MaterialTheme.typography.bodySmall, fontFamily = mono)
                }
            }
            val status = terminalOutputStatus(state.phase, state.items.isNotEmpty())
            if (status.isNotEmpty()) Text(status, style = MaterialTheme.typography.labelMedium)
            ComposeTerminalReadDiagnostic(state)
            val list = rememberLazyListState()
            var follows by remember { mutableStateOf(true) }
            val gestures = remember(list) {
                object : NestedScrollConnection {
                    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                        if (source == NestedScrollSource.UserInput) {
                            // In a reversed list, positive consumed Y moves away from the latest line.
                            if (consumed.y > 0f) follows = false
                            else if (!list.canScrollBackward) follows = true
                        }
                        return Offset.Zero
                    }
                }
            }
            LaunchedEffect(state.items.lastOrNull()?.id, follows) {
                if (follows && state.items.isNotEmpty()) list.requestScrollToItem(0)
            }
            // Allocate the viewport even before the first line so live output does not move the popup.
            KodexSelectionContainer(Modifier.weight(1f, fill = false)) {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().height(112.dp).nestedScroll(gestures),
                    state = list,
                    reverseLayout = true,
                ) {
                    items(state.items.size, key = { state.items[state.items.lastIndex - it].id }) { index ->
                        val item = state.items[state.items.lastIndex - index]
                        ComposeTerminalOutputRow(item, mono)
                    }
                }
            }
        }
    }

    @Composable override fun ShellMenu(
        opening: SidebarShellMenuOpening, preview: SidebarTerminalPreview, onDismiss: () -> Unit,
        onKill: (() -> Unit)?, onViewOutput: (() -> Unit)?,
    ) {
        val origin = opening.interaction as ComposeSidebarMenuPlacement
        val scope = rememberCoroutineScope()
        var copied by remember(opening, preview.exitedEventId) { mutableStateOf<Boolean?>(null) }
        var copyJob by remember(opening, preview.exitedEventId) { mutableStateOf<Job?>(null) }
        val copyExitedEvent: () -> Unit = {
            copyJob?.cancel()
            // Preserve browser user activation for navigator.clipboard.writeText.
            copyJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                copied = copyBrowserText(preview.exitedEventId)
                if (copied == true) {
                    delay(2_000)
                    copied = null
                }
            }
        }
        val primaryLabel: String
        val primaryColors: ButtonColors
        val primaryAction: () -> Unit
        val primaryIsCopy: Boolean
        when {
            onViewOutput != null -> {
                primaryLabel = "View output"
                primaryColors = ButtonDefaults.textButtonColors()
                primaryAction = onViewOutput
                primaryIsCopy = false
            }
            onKill != null -> {
                primaryLabel = "Kill script run"
                primaryColors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                primaryAction = onKill
                primaryIsCopy = false
            }
            else -> {
                primaryLabel = "Copy exit event ID"
                primaryColors = ButtonDefaults.textButtonColors()
                primaryAction = copyExitedEvent
                primaryIsCopy = true
            }
        }
        SidebarMenuPopup(
            opening = opening,
            origin = origin,
            restoration = restoration,
            isOriginValid = { origin.isPlaced },
            dismissWhenUnplaced = true,
            actionLabel = primaryLabel,
            actionColors = primaryColors,
            onDismiss = onDismiss,
            onAction = primaryAction,
            afterAction = {
                if (!primaryIsCopy) {
                    CompactTextButton(
                        onClick = copyExitedEvent,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Copy exit event ID", Modifier.weight(1f)) }
                }
                when (copied) {
                    true -> Text(
                        "Copied.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    false -> Text(
                        "Clipboard unavailable. Select and copy the address above.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    null -> Unit
                }
                if (onViewOutput != null && onKill != null) {
                    CompactTextButton(
                        onClick = onKill,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    ) { Text("Kill script run", Modifier.weight(1f)) }
                }
            },
        ) {
            KodexSelectionContainer {
                Column {
                    Text(preview.title, style = MaterialTheme.typography.titleSmall)
                    preview.metadataLines.forEach { line ->
                        Text(line, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(preview.command, style = MaterialTheme.typography.bodySmall, fontFamily = browserMonospaceFontFamily())
                }
            }
        }
    }

    override fun captureShellOutputPlacement(opening: SidebarShellMenuOpening): SidebarShellOutputPlacement? =
        captureComposeShellOutputPlacement(opening)

    @Composable override fun ShellOutput(
        opening: ApplicationOverlayMenu.ShellOutput, output: StateFlow<TerminalOutputState>, onBack: () -> Unit,
    ) {
        val placement = opening.placement as ComposeTerminalOutputPlacement
        val origin = opening.original.opening.interaction
        val mayRestore = LocalSidebarFocusRestoreAllowed.current
        restoration.Track(opening, placement.fallback, mayRestore) {
            origin.isPlaced && origin.session.id in opening.agent.terminals.terminals.value
        }
        ComposeTerminalOutput(
            placement, origin.session.terminalIntentTitle(), origin.session.command, output,
            dismissLabel = if (opening.returnToMenu) "Back" else "Dismiss",
            onBack = onBack,
        )
    }
}
