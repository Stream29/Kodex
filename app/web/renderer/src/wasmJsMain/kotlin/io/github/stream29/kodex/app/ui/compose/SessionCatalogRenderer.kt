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
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.layout.LayoutCoordinates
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
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import io.github.stream29.kodex.app.sessioncatalog.contract.*
import io.github.stream29.kodex.app.ui.readSummary
import io.github.stream29.kodex.cli.sessioncatalog.CatalogPresentation
import io.github.stream29.kodex.app.ui.*
import io.github.stream29.kodex.cli.components.formatPopupTimestamp
import io.github.stream29.kodex.cli.sessioncatalog.SessionCatalogMenuOrigin
import io.github.stream29.kodex.cli.sessioncatalog.SessionGroupRow
import io.github.stream29.kodex.cli.sessioncatalog.sessionCatalogMenuActions
import io.github.stream29.kodex.cli.sessioncatalog.sessionCatalogMenuInformationLines
import kotlinx.datetime.TimeZone
import kotlin.math.roundToInt
import kotlin.time.Instant
import kotlin.time.Clock

@Composable
internal fun CatalogContextMenu(
    row: SessionGroupRow.Entry,
    origin: SessionCatalogMenuOrigin,
    restoration: RowMenuFocusRestoration,
    onDismiss: () -> Unit,
    onRename: (() -> Unit)?,
    onDelete: (() -> Unit)?,
    deleteEnabled: Boolean,
    onCopyId: ((AgentId) -> Unit)?,
    copyIdLabel: String,
    onSetArchived: ((AgentId, Boolean) -> Unit)?,
    onResume: ((AgentId) -> Unit)? = null,
) {
    val entry = CatalogPresentation(row, readSummary(row.agentId) ?: return)
    val graphical = origin as ComposeCatalogOrigin
    fun isCurrent() = graphical.isPlaced && graphical.identity == entry.agentId
    val valid = isCurrent()
    restoration.Track(origin, graphical.fallback, LocalSidebarFocusRestoreAllowed.current,
        rowFocus = graphical.focus, isValid = ::isCurrent)
    LaunchedEffect(origin, valid) { if (!valid) onDismiss() }
    if (!valid) return
    val bounds = graphical.bounds ?: return
    key(origin) {
        var available by remember { mutableStateOf(true) }
        DisposableEffect(Unit) { onDispose { available = false } }
        fun run(command: () -> Unit) {
            if (!available || !isCurrent()) return
            available = false
            command()
        }
        val actions = sessionCatalogMenuActions(
            row = entry,
            onRename = onRename,
            onDelete = onDelete,
            deleteEnabled = deleteEnabled,
            onCopyId = onCopyId,
            copyIdLabel = copyIdLabel,
            onResume = onResume,
            onSetArchived = onSetArchived,
        )
        CatalogMenuPopup(origin, bounds, graphical.point, onDismiss = { run(onDismiss) },
            enabledKeys = actions.filter { it.enabled }.map { it.label }) { focus ->
            val zone = TimeZone.currentSystemDefault()
            val lines = sessionCatalogMenuInformationLines(
                row = entry,
                createdAt = entry.summary.createdAt?.value?.let { formatPopupTimestamp(it, zone) },
                updatedAt = entry.summary.updatedAt?.value?.let { formatPopupTimestamp(it, zone) },
            )
            lines.forEachIndexed { index, line ->
                UiText(line, if (index == 0) UiTextRole.Title else UiTextRole.Supporting)
            }
            HorizontalDivider(Modifier.padding(vertical = 4.dp), color = MaterialTheme.colorScheme.outlineVariant)
            actions.forEach { action ->
                key(action.label) {
                    SidebarMenuAction(action.label, { if (action.enabled) run(action.invoke) },
                        focus(action.label), action.destructive, action.enabled)
                }
            }
        }
    }
}

@Composable
internal fun SidebarMenuAction(
    label: String, onClick: () -> Unit, modifier: Modifier = Modifier,
    destructive: Boolean = false, enabled: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    CompactTextButton(
        onClick, Modifier.fillMaxWidth().then(modifier), enabled = enabled,
        colors = ButtonDefaults.textButtonColors(
            contentColor = if (destructive) colors.error else colors.onSurface,
            disabledContentColor = (if (destructive) colors.error else colors.onSurface).copy(alpha = 0.38f),
        ),
    ) { Text(label, Modifier.weight(1f)) }
}

@Composable
internal fun CatalogMenuPopup(
    opening: Any,
    bounds: Rect,
    point: Offset?,
    onDismiss: () -> Unit,
    enabledKeys: List<String>,
    placement: PopupPositionProvider? = null,
    content: @Composable ((String) -> Modifier) -> Unit,
) {
    val requesters = remember(opening) { mutableMapOf<String, FocusRequester>() }
    requesters.keys.retainAll(enabledKeys.toSet())
    enabledKeys.forEach { requesters.getOrPut(it) { FocusRequester() } }
    var focusedKey by remember(opening) { mutableStateOf<String?>(null) }
    fun focusIndex(index: Int): Boolean {
        val target = enabledKeys.getOrNull(index) ?: return false
        val focused = requesters[target]?.requestMenuFocus() == true
        if (focused) focusedKey = target
        return focused
    }
    Popup(
        popupPositionProvider = placement ?: remember(bounds, point) { CatalogMenuPosition(bounds, point) }, onDismissRequest = onDismiss,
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
                    .heightIn(max = 480.dp).verticalScroll(rememberScrollState()).padding(10.dp)
                    .onPreviewKeyEvent {
                        if (it.type != KeyEventType.KeyDown || enabledKeys.isEmpty()) return@onPreviewKeyEvent false
                        val size = enabledKeys.size
                        val current = enabledKeys.indexOf(focusedKey)
                        val index = when (it.key) {
                            Key.DirectionDown -> (current + 1) % size
                            Key.DirectionUp -> if (current < 0) size - 1 else (current + size - 1) % size
                            Key.Tab -> if (!it.isShiftPressed) (current + 1) % size
                                else if (current < 0) size - 1 else (current + size - 1) % size
                            Key.MoveHome -> 0
                            Key.MoveEnd -> size - 1
                            else -> return@onPreviewKeyEvent false
                        }
                        focusIndex(index)
                        true
                    },
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                content { key ->
                    requesters[key]?.let { requester ->
                        Modifier.focusRequester(requester).onFocusChanged { if (it.isFocused) focusedKey = key }
                    } ?: Modifier
                }
                if (enabledKeys.isEmpty()) {
                    CompactTextButton(onDismiss, rememberInitialFocusModifier(true, true).sceneFocusAnchor()) {
                        Text("Close")
                    }
                }
            }
        }
        NavigationBackHandler(rememberNavigationEventState(NavigationEventInfo.None), onBackCompleted = onDismiss)
    }
    LaunchedEffect(opening, enabledKeys) {
        if (enabledKeys.isEmpty()) {
            focusedKey = null
            return@LaunchedEffect
        }
        if (focusedKey in enabledKeys) return@LaunchedEffect
        repeat(3) {
            withFrameNanos { }
            if (focusIndex(0)) return@LaunchedEffect
        }
    }
}

internal fun FocusRequester.requestMenuFocus(): Boolean =
    try { requestFocus() } catch (_: IllegalStateException) { false }

@Composable
internal fun CatalogRow(
    row: SessionGroupRow.Entry,
    fallback: FocusRequester,
    onOpen: () -> Unit,
    onMenu: (SessionCatalogMenuOrigin) -> Unit,
) {
    val summary = readSummary(row.agentId) ?: return
    val entry = CatalogPresentation(row, summary)
    val time = summary.visibleUpdatedAt()?.let { sidebarRelativeTime(it, Clock.System.now()) }
    SidebarMenuRow(
        title = entry.title, identity = entry.agentId, fallback = fallback, onOpen = onOpen,
        selected = row.selected, onMenu = onMenu,
        semantics = {
            testTag = "session-catalog-row-${entry.agentId}"
            stateDescription = buildList {
                if (summary.running == true) add("Running")
                if (summary.hasPendingAsk == true) add("Awaiting reply")
                if (summary.awaitingEvent == true) add("Awaiting event")
                if (summary.hasError == true) add("Error")
                if (entry.offline) add("Offline")
                entry.completionLabel?.let(::add)
                if (summary.archived) add("Archived")
                if (summary.hasSchedule) add("Scheduled")
            }.joinToString("; ")
        },
    ) {
        SidebarSessionTitle(entry.title, summary.running == true, time)
        SidebarCompletionLabel(entry.completionLabel, entry.completion)
        SidebarSessionStatus(
            awaitingReply = summary.hasPendingAsk == true,
            archived = summary.archived,
            scheduled = summary.hasSchedule,
            error = summary.hasError == true,
            offline = row.taskStatus != null && entry.offline,
            awaitingEvent = summary.awaitingEvent == true,
        )
        if (row.taskStatus != null) TaskDirectoryContext(summary.cwd?.value?.path ?: row.cwd)
    }
}

@Composable
internal fun SidebarMenuRow(
    title: String,
    identity: Any,
    fallback: FocusRequester,
    onOpen: () -> Unit,
    onMenu: (ComposeCatalogOrigin) -> Unit,
    selected: Boolean = false,
    semantics: SemanticsPropertyReceiver.() -> Unit = {},
    leading: @Composable () -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    val focus = remember(identity, fallback) { FocusRequester() }
    val anchor = remember(identity, fallback) { CatalogRowAnchor(identity, fallback, focus) }
    var hovered by remember(anchor) { mutableStateOf(false) }
    var focused by remember(anchor) { mutableStateOf(false) }
    DisposableEffect(anchor) {
        onDispose {
            anchor.coordinates = null
            anchor.bounds = null
        }
    }
    fun focusRow(): Boolean {
        anchor.refreshPlacement()
        return anchor.bounds?.let { it.width > 0 && it.height > 0 } == true &&
            focus.requestMenuFocus()
    }
    fun showMenu(point: Offset? = null) {
        anchor.refreshPlacement()
        val bounds = anchor.bounds ?: return
        val relativePoint = point?.let { anchor.windowOrigin + it - bounds.topLeft }
        onMenu(ComposeCatalogOrigin(anchor, relativePoint))
    }
    val density = LocalBrowserDensity.current
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth()
            .onGloballyPositioned {
                anchor.coordinates = it
                anchor.windowOrigin = it.localToWindow(Offset.Zero)
                anchor.bounds = it.boundsInWindow()
            }
            .onPointerEvent(PointerEventType.Enter) { hovered = true }
            .onPointerEvent(PointerEventType.Exit) { hovered = false }
            .onFocusChanged { focused = it.hasFocus }
            .onPointerEvent(PointerEventType.Press) {
                if (it.buttons.isSecondaryPressed) {
                    focusRow()
                    it.changes.forEach { change -> change.consume() }
                    showMenu(it.changes.firstOrNull()?.position)
                }
            }
            .onTouchLongPress(anchor) { point ->
                focusRow()
                showMenu(point)
            }
            .onPreviewKeyEvent {
                if (it.type == KeyEventType.KeyDown && (it.key == Key.Menu || it.key == Key.F10 && it.isShiftPressed)) {
                    focusRow()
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
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = density.verticalPadding),
        ) {
            Column(Modifier.fillMaxWidth(), content = content)
        }
        val label = "Open menu for $title"
        if (hovered || focused) {
            ToolWindowIconButton(label, ToolWindowIcon.Options, { focusRow(); showMenu() }, size = density.minHeight)
        } else {
            SemanticRowMenuAction(label) {
                if (!focusRow()) false else { showMenu(); true }
            }
        }
    }
}

@Composable
internal fun SidebarCompletionLabel(label: String?, completion: AgentStateValue.Completed?) {
    if (label != null) {
        val colors = MaterialTheme.colorScheme
        Text(label, color = if (completion is AgentStateValue.Completed.Failure) colors.error else colors.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun SidebarSessionTitle(
    title: String, running: Boolean, trailing: String?,
) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (running) {
            RunningSpinner()
            Spacer(Modifier.width(4.dp))
        }
        Text(title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.labelLarge)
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
    error: Boolean = false,
    offline: Boolean = false, awaitingEvent: Boolean = false,
    modifier: Modifier = Modifier, alignment: Alignment.Horizontal = Alignment.Start,
) {
    if (!awaitingReply && !archived && !scheduled && !error && !offline && !awaitingEvent) return
    val colors = MaterialTheme.colorScheme
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp, alignment)) {
        val style = MaterialTheme.typography.bodySmall
        if (awaitingReply) Text("Awaiting reply", style = style, color = colors.primary)
        if (awaitingEvent) Text("Awaiting event", style = style, color = colors.primary)
        if (error) Text("Error", style = style, color = colors.error)
        if (offline) Text("Offline", style = style, color = colors.error)
        if (archived) Text("Archived", style = style, color = colors.onSurfaceVariant)
        if (scheduled) Text("Scheduled", style = style, color = colors.onSurfaceVariant)
    }
}

internal class CatalogRowAnchor(val identity: Any, val fallback: FocusRequester, val focus: FocusRequester) {
    var bounds by mutableStateOf<Rect?>(null)
    var windowOrigin = Offset.Zero
    internal var coordinates: LayoutCoordinates? = null

    internal fun refreshPlacement() {
        val coords = coordinates?.takeIf { it.isAttached } ?: return
        windowOrigin = coords.localToWindow(Offset.Zero)
        bounds = coords.boundsInWindow()
    }
}

internal class ComposeCatalogOrigin(
    private val anchor: CatalogRowAnchor,
    val point: Offset?,
) : SessionCatalogMenuOrigin {
    val identity: Any get() = anchor.identity
    val fallback: FocusRequester get() = anchor.fallback
    val focus: FocusRequester get() = anchor.focus
    val bounds: Rect? get() = anchor.bounds
    override val isPlaced: Boolean
        get() = bounds?.let { it.width > 0 && it.height > 0 } == true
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

internal class CatalogMenuPosition(private val bounds: Rect, private val point: Offset?) : PopupPositionProvider {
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
