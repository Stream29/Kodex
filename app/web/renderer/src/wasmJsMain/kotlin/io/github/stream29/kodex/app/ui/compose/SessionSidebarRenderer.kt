package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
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
import io.github.stream29.kodex.app.agent.contract.AgentShellSession
import io.github.stream29.kodex.app.agent.contract.HistoryIndexViewModel
import io.github.stream29.kodex.app.application.contract.TerminalOutputItem
import io.github.stream29.kodex.app.application.contract.TerminalOutputState
import io.github.stream29.kodex.app.ui.browser.browserMonospaceFontFamily
import io.github.stream29.kodex.app.ui.compose.EditorDropdownMenu as DropdownMenu
import io.github.stream29.kodex.cli.app.*
import io.github.stream29.kodex.cli.historyindex.*
import io.github.stream29.kodex.cli.settings.SidebarContent
import kotlinx.coroutines.flow.StateFlow

@Composable
internal fun rememberComposeSessionSidebarRenderer(
    onShellHoverChanged: (SidebarShellInteraction, Boolean) -> Unit = { _, _ -> },
    onOpenShellOutput: (SidebarShellMenuOpening) -> Unit = {},
    onOpenShellMenu: (SidebarShellMenuOpening) -> Unit = {},
    onIndexHoverChanged: (HistoryIndexInteraction, Boolean) -> Unit = { _, _ -> },
    onOpenIndexMenu: (HistoryIndexMenuOpening) -> Unit = {},
): SessionSidebarRenderer {
    val shellHover = rememberUpdatedState(onShellHoverChanged)
    val shellOutput = rememberUpdatedState(onOpenShellOutput)
    val shellMenu = rememberUpdatedState(onOpenShellMenu)
    val indexHover = rememberUpdatedState(onIndexHoverChanged)
    val indexMenu = rememberUpdatedState(onOpenIndexMenu)
    val scope = rememberCoroutineScope()
    return remember(scope) {
        ComposeSessionSidebarRenderer(shellHover, shellOutput, shellMenu, indexHover, indexMenu, RowMenuFocusRestoration(scope))
    }
}

internal fun captureComposeShellOutputPlacement(opening: SidebarShellMenuOpening): SidebarShellOutputPlacement? {
    val origin = opening.interaction as ComposeSidebarMenuPlacement
    val bounds = origin.bounds?.takeIf { origin.isPlaced } ?: return null
    return ComposeTerminalOutputPlacement(bounds, origin.point, origin.preferAfter, origin.fallback)
}

private class ComposeShellRowOrigin(
    side: SessionSidebarSide,
    override val session: AgentShellSession,
    fallback: FocusRequester?,
    private val hover: State<(SidebarShellInteraction, Boolean) -> Unit>,
    private val openOutput: State<(SidebarShellMenuOpening) -> Unit>,
    private val menu: State<(SidebarShellMenuOpening) -> Unit>,
) : ComposeSidebarRowOrigin(side == SessionSidebarSide.Left, fallback), SidebarShellRowInteraction {
    override fun emitHover(hovered: Boolean) { hover.value(this, hovered) }
    override fun emitOpenOutput() {
        val point = openingPoint
        openingPoint = null
        if (isPlaced && !session.completed.value) openOutput.value(SidebarShellMenuOpening(ComposeShellMenuOrigin(this, point)))
    }
    override fun emitMenu() {
        val point = openingPoint
        openingPoint = null
        if (isPlaced && !session.completed.value) menu.value(SidebarShellMenuOpening(ComposeShellMenuOrigin(this, point)))
    }
}

private class ComposeShellMenuOrigin(
    private val row: ComposeShellRowOrigin, override val point: Offset?,
) : SidebarShellInteraction, ComposeSidebarMenuPlacement {
    override val preferAfter: Boolean get() = row.preferAfter
    override val session: AgentShellSession get() = row.session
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
    private val restoration: RowMenuFocusRestoration,
) : SessionSidebarRenderer {
    override val canShowHover: Boolean get() = true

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

    @Composable override fun Header(side: SessionSidebarSide, content: SidebarContent, label: String, onToggleExpanded: () -> Unit) {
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

    @Composable override fun Shells(sessions: List<AgentShellSession>, content: (SidebarShellListScope) -> Unit) {
        if (sessions.isEmpty()) {
            Text("No running terminal sessions", Modifier.padding(8.dp), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else LazyColumn(Modifier.fillMaxSize()) { content(ComposeSidebarShellListScope(this)) }
    }

    @Composable override fun ShellStatus(message: String, failed: Boolean, onRetry: (() -> Unit)?) {
        Column(Modifier.fillMaxSize().padding(8.dp)) {
            if (onRetry != null) TextButton(onClick = onRetry) { Text("Retry") }
            SelectionContainer(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                Text(message, style = MaterialTheme.typography.bodySmall,
                    color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }

    @Composable override fun Index(viewModel: HistoryIndexViewModel, side: HistoryIndexSide) {
        HistoryIndexContent(viewModel, side, rememberComposeHistoryIndexRenderer(indexHover.value, indexMenu.value))
    }

    @Composable override fun rememberShellInteraction(side: SessionSidebarSide, session: AgentShellSession): SidebarShellRowInteraction {
        val fallback = LocalRowMenuFallback.current
        return remember(side, session, fallback) { ComposeShellRowOrigin(side, session, fallback, hover, openOutput, menu) }
    }

    @Composable override fun ShellRow(
        interaction: SidebarShellRowInteraction, title: String,
        onHoverChanged: (Boolean) -> Unit, onOpenOutput: () -> Unit, onOpenMenu: () -> Unit,
    ) {
        val origin = interaction as ComposeShellRowOrigin
        SidebarPopupRow(
            origin = origin,
            summary = title,
            rowDescription = "Shell session ${origin.session.sessionId}",
            rowStateDescription = "Running",
            menuActionDescription = "Open menu for shell session ${origin.session.sessionId}",
            onHoverChanged = onHoverChanged,
            onOpenMenu = onOpenMenu,
            onClick = onOpenOutput,
            onClickLabel = "View output",
        )
    }

    @Composable override fun ShellHover(
        interaction: SidebarShellInteraction, preview: SidebarShellPreview,
        output: StateFlow<TerminalOutputState>, onHoverChanged: (Boolean) -> Unit,
    ) {
        SidebarHoverPopup(interaction as ComposeShellRowOrigin, preview.title, onHoverChanged, singleLineTitle = true) {
            val state by output.collectAsState()
            val mono = browserMonospaceFontFamily()
            SelectionContainer(Modifier.width(440.dp).weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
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
            SelectionContainer(Modifier.weight(1f, fill = false)) {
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
        opening: SidebarShellMenuOpening, sessionId: Int, label: String, onDismiss: () -> Unit,
        onClose: () -> Unit, onViewOutput: (() -> Unit)?,
    ) {
        val origin = opening.interaction as ComposeSidebarMenuPlacement
        SidebarMenuPopup(
            opening = opening,
            origin = origin,
            restoration = restoration,
            isOriginValid = { origin.isPlaced && !opening.interaction.session.completed.value },
            dismissWhenUnplaced = true,
            actionLabel = if (onViewOutput != null) "View output" else label,
            actionColors = if (onViewOutput != null) ButtonDefaults.textButtonColors()
                else ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            onDismiss = onDismiss,
            onAction = onViewOutput ?: onClose,
            afterAction = if (onViewOutput == null) null else {
                {
                    CompactTextButton(
                        onClick = onClose,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    ) { Text(label, Modifier.weight(1f)) }
                }
            },
        ) {
            val intentName = opening.interaction.session.terminalIntentTitle().trim()
            val fallbackTitle = "Terminal #$sessionId"
            val menuTitle = if (intentName.isEmpty() || intentName == fallbackTitle) fallbackTitle else "$intentName (#$sessionId)"
            Text(
                menuTitle, Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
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
            origin.isPlaced && !origin.session.completed.value &&
                opening.agent.shellSessions.activeSessions.value[origin.session.sessionId] === origin.session
        }
        ComposeTerminalOutput(
            placement, origin.session.terminalIntentTitle(), origin.session.arguments.cmd, output,
            dismissLabel = if (opening.returnToMenu) "Back" else "Dismiss",
            onBack = onBack,
        )
    }
}

private class ComposeSidebarShellListScope(private val original: androidx.compose.foundation.lazy.LazyListScope) : SidebarShellListScope {
    override fun Rows(sessions: List<AgentShellSession>, content: @Composable (AgentShellSession) -> Unit) {
        original.items(sessions.size, { sessions[it].sessionId }) { content(sessions[it]) }
    }
}
