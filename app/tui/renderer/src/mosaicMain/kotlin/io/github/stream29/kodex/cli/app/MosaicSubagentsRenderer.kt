package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.*
import com.jakewharton.mosaic.layout.background
import com.jakewharton.mosaic.layout.fillMaxSize
import com.jakewharton.mosaic.layout.fillMaxWidth
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.BoxScope
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Row
import com.jakewharton.mosaic.ui.Text
import com.jakewharton.mosaic.ui.unit.IntOffset
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SubagentMainStatus
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SubagentRow
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SubagentTitle
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SubagentsSidebarState
import io.github.stream29.kodex.app.tui.components.*
import io.github.stream29.kodex.app.tui.renderer.components.*
import io.github.stream29.kodex.frontend.component.widgets.components.*
import io.github.stream29.kodex.frontend.component.sessioncatalog.view.sessioncatalog.CatalogAge
import io.github.stream29.kodex.app.tui.renderer.sessioncatalog.HostOverlaySlot
import io.github.stream29.kodex.frontend.component.sessioncatalog.view.sessioncatalog.catalogAge
import io.github.stream29.kodex.app.tui.renderer.sessioncatalog.visiblePathText
import io.github.stream29.kodex.utils.terminaltext.terminalCellWidth
import kotlinx.coroutines.delay
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

@Composable
public actual fun BoxScope.rememberMosaicSubagentsRenderer(
    columns: Int,
    onOpenInteractiveOverlay: () -> Unit,
): MosaicSubagentsRenderer {
    val width = rememberUpdatedState(columns)
    val open = rememberUpdatedState(onOpenInteractiveOverlay)
    return remember(this) { MosaicSubagentsRendererImpl(this, width, open) }
}

private class Opening(
    val anchor: TuiPopupAnchor,
    val target: SubagentMenuTarget? = null,
    val position: IntOffset? = null,
)

private class MosaicSubagentsRendererImpl(
    private val host: BoxScope,
    private val columns: State<Int>,
    private val openOverlay: State<() -> Unit>,
) : MosaicSubagentsRenderer {
    private val overlay = HostOverlaySlot()

    @Composable
    override fun Overlays() = overlay.Render()

    @Composable
    override fun Sidebar(
        title: String,
        filterLabel: String,
        includeCompleted: Boolean,
        onIncludeCompleted: (Boolean) -> Unit,
        onCollapse: (() -> Unit)?,
        notice: String?,
        failure: String?,
        retry: SubagentSidebarAction?,
        source: SubagentsSidebarState.Ready?,
        rows: List<SubagentRow>,
        onOpen: (AgentId) -> Unit,
        menu: (SubagentMenuTarget) -> SubagentMenu?,
        showMore: SubagentSidebarAction?,
        showLess: SubagentSidebarAction?,
    ) {
        val width = columns.value
        if (width <= 0) return
        val list = rememberLazyListState()
        val visible by remember(list) {
            derivedStateOf(structuralEqualityPolicy<Set<Any>>()) {
                list.layoutInfo.visibleItemsInfo.mapTo(mutableSetOf()) { it.key }
            }
        }
        val frame = rememberRunningIndicatorFrame(rows.any {
            it.mainStatus == SubagentMainStatus.Running && it.agentId in visible
        })
        var opening by remember { mutableStateOf<Opening?>(null) }
        fun show(request: Opening) {
            if (opening != null || !request.anchor.isPlaced) return
            openOverlay.value()
            opening = request
        }
        val colors = TuiTheme.colorScheme
        Column(Modifier.fillMaxSize().background(colors.surfaceContainer)) {
            Row(Modifier.fillMaxWidth().height(1).background(colors.surfaceContainerHigh)) {
                EllipsizedText(title, Modifier.weight(1f), color = colors.onSurface, textStyle = TuiTheme.typography.headline)
                val reserved = if (onCollapse == null) 0 else buttonWidth("—")
                val options = if (includeCompleted && width >= reserved + buttonWidth("…•")) "…•" else "…"
                if (width >= reserved + buttonWidth(options)) {
                    val anchor = rememberTuiPopupAnchor()
                    TuiButton(
                        label = options, modifier = Modifier.tuiPopupAnchor(anchor),
                        color = if (includeCompleted) colors.primary else colors.onSurface,
                        onClick = { show(Opening(anchor)) },
                    )
                }
                if (onCollapse != null) {
                    if (width >= reserved) TuiButton(label = "—", onClick = onCollapse)
                    else TuiPressable(onClick = onCollapse) { focused, hovered, pressed ->
                        Text("—", textStyle = tuiInteractionTextStyle(focused = focused, hovered = hovered, pressed = pressed))
                    }
                }
            }
            LazyColumn(modifier = Modifier.fillMaxWidth().weight(1f), state = list) {
                if (notice != null) item(key = "notice") { Text(notice.wrapToTerminalWidth(width).joinToString("\n")) }
                if (failure != null) item(key = "failure") {
                    Text(failure.terminalDiagnosticText().wrapToTerminalWidth(width).joinToString("\n"), color = colors.error)
                }
                if (retry != null) item(key = "retry") { SidebarAction(retry, width) }
                items(rows, key = { it.agentId }) { row ->
                    val anchor = rememberTuiPopupAnchor()
                    TuiPressable(
                        modifier = Modifier.fillMaxWidth().tuiPopupAnchor(anchor),
                        onClick = { if (opening == null) onOpen(row.agentId) },
                        onSecondaryClick = { position ->
                            if (source != null && row.agentId in visible) {
                                show(Opening(anchor, SubagentMenuTarget(source, row.agentId), position))
                            }
                        },
                    ) { focused, hovered, pressed ->
                        SubagentLines(row, width, frame, row.agentId in visible, focused, hovered, pressed)
                    }
                }
                if (showMore != null) item(key = "more") { SidebarAction(showMore, width) }
                if (showLess != null) item(key = "less") { SidebarAction(showLess, width) }
            }
        }
        val resolve by rememberUpdatedState(menu)
        overlay.Publish {
            val request = opening ?: return@Publish
            val target = request.target
            fun dismiss(): Boolean {
                if (opening !== request) return false
                opening = null
                return true
            }
            fun placed() = request.anchor.isPlaced && (target == null || target.agentId in visible)
            val current = target?.let(resolve)
            if (!placed() || (target != null && current == null)) {
                LaunchedEffect(request) { dismiss() }
            } else key(request) {
                if (target == null) {
                    host.TuiPopupMenu(
                        expanded = true, anchor = request.anchor, onDismissRequest = { dismiss() },
                        backgroundColor = colors.surfaceContainer,
                    ) {
                        TuiPopupMenuItem(key = "completed", dismissOnClick = false, onClick = {
                            if (placed() && dismiss()) onIncludeCompleted(!includeCompleted)
                        }) { Text((if (includeCompleted) "[x] " else "[ ] ") + filterLabel) }
                    }
                } else if (current != null) {
                    host.TuiContextMenu(
                        expanded = true, anchor = request.anchor, clickPosition = request.position,
                        onDismissRequest = { dismiss() }, backgroundColor = colors.surfaceContainer,
                    ) {
                        TuiPopupMenuItem(key = "details", enabled = false, onClick = {}) {
                            Column {
                                Text(current.fullTitle.visiblePathText())
                                Text(current.agentLabel)
                                current.details.forEach { Text(it.visiblePathText()) }
                            }
                        }
                        current.copy?.let { copy ->
                            TuiPopupMenuItem(key = "copy", dismissOnClick = false, onClick = {
                                if (placed() && dismiss()) resolve(target)?.copy?.onClick?.invoke()
                            }) { Text(copy.label) }
                        }
                        if (current.row.hasCompletion) {
                            TuiPopupMenuItem(key = "resume", enabled = current.resume != null, dismissOnClick = false, onClick = {
                                if (placed() && dismiss()) resolve(target)?.resume?.onClick?.invoke()
                            }) { Text(current.resume?.label ?: "Resume") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SidebarAction(action: SubagentSidebarAction, width: Int) {
    TuiPressable(modifier = Modifier.fillMaxWidth(), onClick = action.onClick) { focused, hovered, pressed ->
        Text(action.label.wrapToTerminalWidth(width).joinToString("\n"),
            textStyle = tuiInteractionTextStyle(focused = focused, hovered = hovered, pressed = pressed))
    }
}

private fun SubagentTitle.fit(width: Int): String {
    val suffixWidth = protectedSuffix.terminalCellWidth()
    if (suffixWidth >= width) return protectedSuffix.wrapToTerminalWidth(width).joinToString("\n")
    val gap = separator.visiblePathText()
    val name = prefix.visiblePathText().ellipsizeToTerminalWidth((width - suffixWidth - gap.terminalCellWidth()).coerceAtLeast(0))
    return if (name.isEmpty()) protectedSuffix else name + gap + protectedSuffix
}

@Composable
private fun SubagentLines(
    row: SubagentRow,
    width: Int,
    frame: State<String>,
    visible: Boolean,
    focused: Boolean,
    hovered: Boolean,
    pressed: Boolean,
) {
    val colors = TuiTheme.colorScheme
    val style = tuiInteractionTextStyle(focused = focused, hovered = hovered, pressed = pressed)
    val title = remember(row.title, width) { row.title.fit(width) }
    val status = when (row.mainStatus) {
        SubagentMainStatus.Running -> "${frame.value} Running"
        else -> row.mainStatus?.name
    }
    val statusColor = when (row.mainStatus) {
        SubagentMainStatus.Running -> colors.primary
        SubagentMainStatus.Success -> colors.success
        SubagentMainStatus.Failed -> colors.error
        else -> colors.onSurfaceVariant
    }
    Column(Modifier.fillMaxWidth()) {
        if (status != null && '\n' !in title && title.terminalCellWidth() + 1 + status.terminalCellWidth() <= width) {
            Row(Modifier.fillMaxWidth()) {
                Text(title, modifier = Modifier.weight(1f), color = colors.onSurface, textStyle = style)
                Text(status, color = statusColor, textStyle = style)
            }
        } else {
            Text(title, color = colors.onSurface, textStyle = style)
            if (status != null) Text(status.wrapToTerminalWidth(width).joinToString("\n"), color = statusColor, textStyle = style)
        }
        if (row.awaitingParentReply) {
            Text("Awaiting parent reply".wrapToTerminalWidth(width).joinToString("\n"), color = colors.primary, textStyle = style)
        }
        row.environmentIssue?.let {
            Text(it.name.wrapToTerminalWidth(width).joinToString("\n"), color = colors.onSurfaceVariant, textStyle = style)
        }
        val path = row.workspaceDifference?.text?.visiblePathText().orEmpty()
        val budget = width - if (path.isEmpty()) 0 else path.terminalCellWidth() + 1
        val age = if (budget >= 3) row.visibleUpdatedAt?.let { relativeAge(it, visible) } else null
        val metadata = when {
            age != null && age.terminalCellWidth() <= budget -> listOf(path, age).filter { it.isNotEmpty() }.joinToString(" ")
            width >= 4 -> path.ellipsizeToTerminalWidth(width)
            else -> ""
        }
        if (metadata.isNotEmpty()) Text(metadata, color = colors.onSurfaceVariant, textStyle = style)
    }
}

@Composable
private fun relativeAge(timestamp: Instant, visible: Boolean): String {
    var now by remember(timestamp, visible) { mutableStateOf(Clock.System.now()) }
    val (label, next) = when (val age = catalogAge(timestamp, now)) {
        CatalogAge.Now -> "now" to 1.minutes
        is CatalogAge.Minutes -> "${age.count}m ago" to (age.count + 1).minutes
        is CatalogAge.Hours -> "${age.count}h ago" to (age.count + 1).hours
        is CatalogAge.Days -> "${age.count}d ago" to (age.count + 1).days
    }
    if (visible) LaunchedEffect(timestamp, now) {
        val remaining = (timestamp + next) - Clock.System.now()
        delay(remaining.coerceAtMost(1.minutes).inWholeMilliseconds.coerceAtLeast(0) + 1)
        now = Clock.System.now()
    }
    return label
}
