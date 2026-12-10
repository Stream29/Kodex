@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import io.github.stream29.kodex.app.ui.compose.EditorPopup as Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogRow
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRunnerKind
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.app.ui.*
import io.github.stream29.kodex.cli.components.formatPopupTimestamp
import io.github.stream29.kodex.cli.sessioncatalog.SessionCatalogMenuOrigin
import kotlinx.datetime.TimeZone
import kotlin.math.roundToInt
import kotlin.time.Instant
import kotlin.time.Clock

@Composable
internal fun CatalogContextMenu(
    entry: SessionCatalogRow,
    origin: SessionCatalogMenuOrigin,
    restoration: RowMenuFocusRestoration,
    onDismiss: () -> Unit,
    onToggleArchived: () -> Unit,
    onDelete: (() -> Unit)?,
    onRename: (() -> Unit)? = null,
    mayRestore: () -> Boolean = { true },
) {
    val graphical = origin as ComposeCatalogOrigin
    val valid = graphical.isPlaced && graphical.item == entry
    restoration.Track(origin, graphical.fallback, mayRestore) { graphical.isPlaced && graphical.item == entry }
    LaunchedEffect(origin, valid) { if (!valid) onDismiss() }
    if (!valid) return
    val bounds = graphical.bounds ?: return
    key(origin) {
        var available by remember { mutableStateOf(true) }
        DisposableEffect(Unit) { onDispose { available = false } }
        fun run(command: () -> Unit) {
            if (!available || !graphical.isPlaced || graphical.item != entry) return
            available = false
            command()
        }
        CatalogMenuPopup(origin, bounds, graphical.point, onDismiss = { run(onDismiss) }) { first ->
            UiText(entry.title, UiTextRole.Title)
            UiText("Index: ${entry.displayId}", UiTextRole.Supporting)
            entry.acpRunnerLabel?.let { UiText("Runner: $it", UiTextRole.Supporting) }
            entry.environmentDisplayLabel?.let { UiText("Environment: $it", UiTextRole.Supporting) }
            val zone = TimeZone.currentSystemDefault()
            entry.createdAt?.let { UiText("Created at: ${formatPopupTimestamp(it, zone)}", UiTextRole.Supporting) }
            entry.updatedAt?.let { UiText("Updated at: ${formatPopupTimestamp(it, zone)}", UiTextRole.Supporting) }
            HorizontalDivider(Modifier.padding(vertical = 4.dp), color = MaterialTheme.colorScheme.outlineVariant)
            SessionMenuActions(entry.archived, first, onRename?.let { { run(it) } },
                { run(onToggleArchived) }, onDelete?.let { { run(it) } })
        }
    }
}

@Composable
internal fun SessionMenuActions(
    archived: Boolean,
    first: FocusRequester?,
    onRename: (() -> Unit)?,
    onToggleArchived: () -> Unit,
    onDelete: (() -> Unit)?,
) {
    if (onRename != null) SidebarMenuAction("Rename", onRename, first)
    SidebarMenuAction(if (archived) "Unarchive" else "Archive", onToggleArchived, first.takeIf { onRename == null })
    if (onDelete != null) {
        HorizontalDivider(Modifier.padding(vertical = 4.dp), color = MaterialTheme.colorScheme.outlineVariant)
        SidebarMenuAction("Delete", onDelete, destructive = true)
    }
}

@Composable
internal fun SidebarMenuAction(
    label: String, onClick: () -> Unit, focus: FocusRequester? = null, destructive: Boolean = false,
) {
    CompactTextButton(
        onClick, Modifier.fillMaxWidth().then(if (focus == null) Modifier else Modifier.focusRequester(focus)),
        colors = ButtonDefaults.textButtonColors(
            contentColor = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
        ),
    ) { Text(label, Modifier.weight(1f)) }
}

@Composable
internal fun CatalogMenuPopup(
    opening: Any,
    bounds: Rect,
    point: Offset?,
    onDismiss: () -> Unit,
    content: @Composable (FocusRequester) -> Unit,
) {
    val placement = remember(bounds, point) { CatalogMenuPosition(bounds, point) }
    val first = remember(opening) { FocusRequester() }
    Popup(
        popupPositionProvider = placement, onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true, dismissOnBackPress = false),
    ) {
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            shadowElevation = 6.dp,
        ) {
            Column(
                Modifier.width(IntrinsicSize.Max).widthIn(min = 180.dp, max = 480.dp)
                    .heightIn(max = 480.dp).verticalScroll(rememberScrollState()).padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) { content(first) }
        }
        NavigationBackHandler(rememberNavigationEventState(NavigationEventInfo.None), onBackCompleted = onDismiss)
    }
    LaunchedEffect(first) {
        repeat(3) {
            withFrameNanos { }
            if (try { first.requestFocus() } catch (_: IllegalStateException) { false }) return@LaunchedEffect
        }
    }
}

@Composable
internal fun CatalogRow(
    entry: SessionCatalogRow,
    fallback: FocusRequester,
    onOpen: () -> Unit,
    selected: Boolean,
    taskStatus: TaskSessionStatus?,
    onMenu: (SessionCatalogMenuOrigin) -> Unit,
) {
    val time = entry.visibleUpdatedAt?.let { sidebarRelativeTime(it, Clock.System.now()) }
    val awaitingEvent = taskStatus == TaskSessionStatus.AwaitingEvent
    val isAcp = entry.runnerKind == SessionRunnerKind.Acp
    SidebarMenuRow(
        title = entry.title, identity = entry.rootAgentId, item = entry, fallback = fallback, onOpen = onOpen,
        selected = selected, onMenu = onMenu,
        semantics = {
            testTag = "session-catalog-row-${entry.rootAgentId}"
            stateDescription = buildList {
                if (isAcp) add("ACP")
                if (entry.running) add("Running")
                if (entry.hasPendingAsk) add("Awaiting reply")
                if (awaitingEvent) add("Awaiting event")
                if (entry.offline) add("Offline")
                if (entry.archived) add("Archived")
                if (entry.hasSchedule) add("Scheduled")
            }.joinToString("; ")
        },
    ) {
        SidebarSessionTitle(entry.title, entry.running, time, isAcp = isAcp, selected = selected)
        SidebarSessionStatus(taskStatus == null && entry.hasPendingAsk, entry.archived, entry.hasSchedule,
            offline = taskStatus != null && entry.offline, awaitingEvent = awaitingEvent)
        if (taskStatus != null) TaskDirectoryContext(entry.cwd)
    }
}

@Composable
internal fun SidebarMenuRow(
    title: String,
    identity: Any,
    item: Any,
    fallback: FocusRequester,
    onOpen: () -> Unit,
    onMenu: (ComposeCatalogOrigin) -> Unit,
    selected: Boolean = false,
    semantics: SemanticsPropertyReceiver.() -> Unit = {},
    leading: @Composable () -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    val anchor = remember(identity, fallback) { CatalogRowAnchor(item, fallback) }
    SideEffect { anchor.item = item }
    val focus = remember(anchor) { FocusRequester() }
    var hovered by remember(anchor) { mutableStateOf(false) }
    var focused by remember(anchor) { mutableStateOf(false) }
    DisposableEffect(anchor) { onDispose { anchor.bounds = null } }
    fun focusRow(): Boolean =
        anchor.bounds?.let { it.width > 0 && it.height > 0 } == true &&
            try { focus.requestFocus() } catch (_: IllegalStateException) { false }
    fun showMenu(point: Offset? = null) {
        val bounds = anchor.bounds ?: return
        val relativePoint = point?.let { anchor.windowOrigin + it - bounds.topLeft }
        onMenu(ComposeCatalogOrigin(anchor, item, relativePoint))
    }
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth()
            .onGloballyPositioned {
                anchor.windowOrigin = it.localToWindow(Offset.Zero)
                anchor.bounds = it.boundsInWindow()
            }
            .onPointerEvent(PointerEventType.Enter) { hovered = true }
            .onPointerEvent(PointerEventType.Exit) { hovered = false }
            .onFocusChanged { focused = it.hasFocus }
            .onPointerEvent(PointerEventType.Press) {
                if (it.buttons.isSecondaryPressed) {
                    focusRow()
                    showMenu(it.changes.firstOrNull()?.position)
                }
            }
            .onPreviewKeyEvent {
                if (it.type == KeyEventType.KeyDown && (it.key == Key.Menu || it.key == Key.F10 && it.isShiftPressed)) {
                    showMenu(); true
                } else false
            }, verticalAlignment = Alignment.CenterVertically,
    ) {
        leading()
        CompactTextButton(
            onOpen,
            Modifier.weight(1f).focusRequester(focus).semantics {
                contentDescription = title
                this.selected = selected
                semantics()
            },
            colors = if (selected) ButtonDefaults.textButtonColors(
                    containerColor = colors.secondaryContainer, contentColor = colors.onSecondaryContainer,
            ) else ButtonDefaults.textButtonColors(contentColor = colors.onSurface),
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
        ) {
            Column(Modifier.fillMaxWidth(), content = content)
        }
        Box(Modifier.width(26.dp), contentAlignment = Alignment.Center) {
            val label = "Open menu for $title"
            if (hovered || focused) {
                ToolWindowIconButton(label, ToolWindowIcon.Options, { focusRow(); showMenu() }, size = 26.dp)
            } else {
                SemanticRowMenuAction(label) {
                    if (!focusRow()) false else { showMenu(); true }
                }
            }
        }
    }
}

@Composable
internal fun SidebarSessionTitle(
    title: String, running: Boolean, trailing: String?, isAcp: Boolean = false, selected: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (running) {
            RunningSpinner()
            Spacer(Modifier.width(4.dp))
        }
        Text(title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.labelLarge)
        if (isAcp) {
            Spacer(Modifier.width(4.dp))
            Surface(
                shape = RoundedCornerShape(4.dp),
                color = if (selected) colors.onSecondaryContainer else colors.secondaryContainer,
                contentColor = if (selected) colors.secondaryContainer else colors.onSecondaryContainer,
            ) {
                Text(
                    "ACP",
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                )
            }
        }
        if (trailing != null) Text(
            trailing, Modifier.padding(start = 6.dp), maxLines = 1,
            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
            color = colors.onSurfaceVariant,
        )
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun SidebarSessionStatus(
    awaitingReply: Boolean, archived: Boolean, scheduled: Boolean = false,
    offline: Boolean = false, awaitingEvent: Boolean = false,
    modifier: Modifier = Modifier, alignment: Alignment.Horizontal = Alignment.Start,
) {
    if (!awaitingReply && !archived && !scheduled && !offline && !awaitingEvent) return
    val colors = MaterialTheme.colorScheme
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp, alignment)) {
        val style = MaterialTheme.typography.bodySmall
        if (awaitingReply) Text("Awaiting reply", style = style, color = colors.primary)
        if (awaitingEvent) Text("Awaiting event", style = style, color = colors.primary)
        if (offline) Text("Offline", style = style, color = colors.error)
        if (archived) Text("Archived", style = style, color = colors.onSurfaceVariant)
        if (scheduled) Text("Scheduled", style = style, color = colors.onSurfaceVariant)
    }
}

internal class CatalogRowAnchor(item: Any, val fallback: FocusRequester) {
    var item by mutableStateOf(item)
    var bounds by mutableStateOf<Rect?>(null)
    var windowOrigin = Offset.Zero
}

internal class ComposeCatalogOrigin(
    private val anchor: CatalogRowAnchor,
    val item: Any,
    val point: Offset?,
) : SessionCatalogMenuOrigin {
    val fallback: FocusRequester get() = anchor.fallback
    val bounds: Rect? get() = anchor.bounds
    override val isPlaced: Boolean
        get() = anchor.item == item && bounds?.let { it.width > 0 && it.height > 0 } == true
}

internal fun sidebarRelativeTime(timestamp: Instant, now: Instant): String {
    val age = now - timestamp
    return when {
        age.inWholeMinutes < 1 -> "Now"
        age.inWholeHours < 1 -> "${age.inWholeMinutes}m"
        age.inWholeDays < 1 -> "${age.inWholeHours}h"
        age.inWholeDays < 365 -> "${age.inWholeDays}d"
        else -> "${age.inWholeDays / 365}y"
    }
}

private class CatalogMenuPosition(private val bounds: Rect, private val point: Offset?) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize,
    ): IntOffset {
        val x = (bounds.left + (point?.x ?: 0f)).roundToInt()
        val y = (if (point == null) bounds.bottom else bounds.top + point.y).roundToInt()
        val top = if (y + popupContentSize.height <= windowSize.height) y else bounds.top.roundToInt() - popupContentSize.height
        return IntOffset(
            x.coerceIn(0, (windowSize.width - popupContentSize.width).coerceAtLeast(0)),
            top.coerceIn(0, (windowSize.height - popupContentSize.height).coerceAtLeast(0)),
        )
    }
}
