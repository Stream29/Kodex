package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupKey
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskEnvironmentKey
import io.github.stream29.kodex.app.sessioncatalog.contract.canStartSessionIn
import io.github.stream29.kodex.app.ui.LocalBrowserDensity
import io.github.stream29.kodex.cli.sessioncatalog.SessionCatalogMenuOrigin
import io.github.stream29.kodex.cli.sessioncatalog.SessionGroupRow
import io.github.stream29.kodex.cli.sessioncatalog.SessionGroupsRenderer
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import kotlinx.coroutines.delay

internal val SidebarLevel2Indent: Dp = 10.dp
internal val SidebarLevel3Indent: Dp = 22.dp
internal val SidebarLevel4Indent: Dp = 54.dp

internal fun Modifier.sidebarTreeGuides(depth: Int, color: Color): Modifier = drawBehind {
    val stroke = 1.dp.toPx()
    for (level in 1..depth) {
        val x = when (level) { 1 -> 6.dp; 2 -> 16.dp; else -> 34.dp }.toPx()
        drawLine(color.copy(alpha = if (level == 1) 0.30f else 0.22f),
            Offset(x, 0f), Offset(x, size.height), strokeWidth = stroke)
    }
}

@Composable
internal fun rememberComposeSessionGroupsRenderer(
    endControlInset: Dp = 0.dp,
    runningRootAgentIds: Set<AgentId> = emptySet(),
): SessionGroupsRenderer {
    val scope = rememberCoroutineScope()
    val inset = rememberUpdatedState(endControlInset)
    val runningRoots = rememberUpdatedState(runningRootAgentIds)
    return remember(scope) { ComposeSessionGroupsRenderer(RowMenuFocusRestoration(scope), inset, runningRoots) }
}

private class ComposeSessionGroupsRenderer(
    private val restoration: RowMenuFocusRestoration,
    private val endControlInset: State<Dp>,
    private val runningRoots: State<Set<AgentId>>,
) : SessionGroupsRenderer {
    private val groupHover = mutableStateOf<Any?>(null)

    @Composable
    override fun Panel(
        rows: List<SessionGroupRow>,
        title: String,
        showArchived: Boolean,
        showArchivedLabel: String,
        showScheduled: Boolean,
        onShowArchived: (Boolean) -> Unit,
        onShowScheduled: ((Boolean) -> Unit)?,
        onNewSession: (() -> Unit)?,
        onToggleGroup: (SessionGroupKey) -> Unit,
        onNewInGroup: (SessionGroupKey) -> Unit,
        onLimit: (SessionGroupRow.Limit) -> Unit,
        onOpen: (SessionGroupRow.Entry) -> Unit,
        onContextMenu: (SessionGroupRow.Entry, SessionCatalogMenuOrigin) -> Unit,
        onToggleEnvironment: (String) -> Unit,
        onNewInEnvironment: (String) -> Unit,
        onToggleTaskEnvironment: (TaskEnvironmentKey) -> Unit,
        onIdleLimit: (SessionGroupRow.IdleLimit) -> Unit,
        onRetry: () -> Unit,
        onCollapse: (() -> Unit)?,
    ) {
        val fallback = remember { FocusRequester() }
        val colors = MaterialTheme.colorScheme
        Column(Modifier.fillMaxSize().background(colors.surfaceContainerLow)) {
            SidebarCatalogHeader(title, endControlInset.value) {
                if (onNewSession != null) {
                    ToolWindowIconButton("New session", ToolWindowIcon.New, onNewSession, Modifier.focusRequester(fallback))
                }
                SidebarFilterOptions(
                    "$title options", if (onNewSession == null) fallback else remember { FocusRequester() },
                    restoration, onOpen = { groupHover.value = null },
                    filters = buildList {
                        add(SidebarFilter(showArchivedLabel, showArchived, onShowArchived))
                        onShowScheduled?.let { add(SidebarFilter("Show scheduled", showScheduled, it)) }
                    },
                )
                if (onCollapse != null) {
                    ToolWindowIconButton(
                        "Collapse ${if (title == "Subagents") "right" else "left"} sidebar",
                        ToolWindowIcon.Collapse, onCollapse,
                    )
                }
            }
            val density = LocalBrowserDensity.current
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(density.itemSpacing),
            ) {
                items(rows, key = { it.lazyKey() }, contentType = { it::class }) { row ->
                    when (row) {
                        SessionGroupRow.Loading -> CatalogListNotice(if (title == "Tasks") "Loading tasks…" else "Loading sessions…")
                        SessionGroupRow.Empty -> CatalogListNotice(if (title == "Tasks") "No tasks" else "No persisted sessions")
                        is SessionGroupRow.Notice -> CatalogListNotice(row.message)
                        is SessionGroupRow.Failed -> CatalogListNotice(row.message, failed = true)
                        SessionGroupRow.Retry -> CompactTextButton(onRetry, Modifier.padding(start = 8.dp)) { Text("Retry") }
                        is SessionGroupRow.TaskHeader -> TaskGroupHeading(row.title, row.count, endControlInset.value)
                        is SessionGroupRow.EnvironmentHeader -> SessionEnvironmentHeader(
                            row, onToggleEnvironment, onNewInEnvironment, endControlInset.value,
                        )
                        is SessionGroupRow.TaskEnvironmentHeader -> TaskEnvironmentHeaderRow(
                            row, onToggleTaskEnvironment, endControlInset.value,
                        )
                        is SessionGroupRow.LoadingEntries -> Box(
                            Modifier.fillMaxWidth()
                                .sidebarTreeGuides(depth = 2, color = colors.outline)
                                .padding(start = SidebarLevel3Indent),
                        ) {
                            CatalogListNotice("Loading sessions…")
                        }
                        is SessionGroupRow.Header -> SessionGroupHeader(
                            row, groupHover, onToggleGroup, onNewInGroup, endControlInset.value,
                        )
                        is SessionGroupRow.Entry -> Box(
                            Modifier.fillMaxWidth()
                                .observeCompactRowBounds(row.lazyKey())
                                .then(
                                    if (row.taskStatus == null) {
                                        Modifier.sidebarTreeGuides(depth = 2, color = colors.outline)
                                            .padding(start = SidebarLevel3Indent)
                                    } else {
                                        Modifier.sidebarTreeGuides(depth = 1, color = colors.outline)
                                            .padding(start = SidebarLevel2Indent)
                                    },
                                )
                                .padding(end = endControlInset.value),
                        ) {
                            CatalogRow(row.entry, fallback, { onOpen(row) }, row.selected, row.taskStatus) {
                                groupHover.value = null
                                onContextMenu(row, it)
                            }
                        }
                        is SessionGroupRow.Limit -> Box(
                            Modifier.fillMaxWidth()
                                .sidebarTreeGuides(depth = 2, color = colors.outline)
                                .padding(start = SidebarLevel3Indent, end = endControlInset.value),
                        ) {
                            CatalogLimitButton(row.hiddenCount) { onLimit(row) }
                        }
                        is SessionGroupRow.IdleLimit -> Box(
                            Modifier.fillMaxWidth().padding(start = SidebarLevel2Indent, end = endControlInset.value),
                        ) {
                            CatalogLimitButton(row.hiddenCount) { onIdleLimit(row) }
                        }
                    }
                }
            }
        }
    }

    @Composable
    override fun ContextMenu(
        row: SessionGroupRow.Entry,
        origin: SessionCatalogMenuOrigin,
        onDismiss: () -> Unit,
        onRename: (() -> Unit)?,
        onDelete: (() -> Unit)?,
        deleteEnabled: Boolean,
        onCopyId: ((AgentId) -> Unit)?,
        copyIdLabel: String,
        onSetArchived: ((AgentId, Boolean) -> Unit)?,
        onResume: ((AgentId) -> Unit)?,
    ) = CatalogContextMenu(
        row, origin, restoration, onDismiss, onRename, onDelete, deleteEnabled && row.entry.rootAgentId !in runningRoots.value,
        onCopyId, copyIdLabel, onSetArchived, onResume,
    )

}

@Composable
internal fun CatalogListNotice(text: String, failed: Boolean = false) {
    Text(
        text, Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
    )
}

@Composable
private fun CatalogLimitButton(hiddenCount: Int?, onClick: () -> Unit) {
    CompactTextButton(onClick, Modifier.fillMaxWidth()) {
        Text(hiddenCount?.let { "Show more ($it)" } ?: "Show less", Modifier.weight(1f))
    }
}

@Composable
private fun SessionEnvironmentHeader(
    header: SessionGroupRow.EnvironmentHeader,
    onToggleEnvironment: (String) -> Unit,
    onNewInEnvironment: (String) -> Unit,
    endControlInset: Dp,
) {
    val density = LocalBrowserDensity.current
    val colors = MaterialTheme.colorScheme
    val isWarningStatus = header.status == EnvironmentStatus.Offline || header.status == EnvironmentStatus.Revoked
    val statusSuffix = when (header.status) {
        EnvironmentStatus.Offline -> "(offline)"
        EnvironmentStatus.Revoked -> "(revoked)"
        EnvironmentStatus.Online, null -> null
    }
    Row(
        Modifier.fillMaxWidth()
            .observeCompactRowBounds("env:${header.environmentId}")
            .padding(top = 2.dp, end = endControlInset)
            .clip(RoundedCornerShape(8.dp))
            .background(colors.onSurface.copy(alpha = 0.03f)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CompactTextButton(
            { onToggleEnvironment(header.environmentId) },
            Modifier.weight(1f).semantics {
                contentDescription = header.title
                heading()
                stateDescription = buildList {
                    add(if (header.expanded) "Expanded" else "Collapsed")
                    if (header.hasRunning) add("Running")
                    if (header.hasError) add("Error")
                    when (header.status) {
                        EnvironmentStatus.Offline -> add("Offline")
                        EnvironmentStatus.Revoked -> add("Revoked")
                        else -> Unit
                    }
                }.joinToString("; ")
            },
            colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurface),
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = density.verticalPadding),
        ) {
            Icon(
                (if (header.expanded) ToolWindowIcon.ChevronDown else ToolWindowIcon.ChevronRight).vector,
                contentDescription = null,
                tint = colors.onSurfaceVariant,
            )
            Spacer(Modifier.width(4.dp))
            // Fill the remaining width so the button cannot center short titles and shift the leading icons.
            Text(
                header.title,
                Modifier.weight(1f),
                color = if (isWarningStatus) colors.error else colors.onSurface,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (statusSuffix != null) {
                Spacer(Modifier.width(4.dp))
                Text(
                    statusSuffix,
                    color = colors.error,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                )
            }
            if (!header.expanded) {
                if (header.hasRunning) {
                    Spacer(Modifier.width(4.dp))
                    RunningSpinner()
                }
                if (header.hasError) {
                    Spacer(Modifier.width(4.dp))
                    Text(
                        "Error",
                        color = colors.error,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                    )
                }
                Spacer(Modifier.width(4.dp))
                Text(
                    header.directoryCount.toString(),
                    color = colors.outline,
                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    maxLines = 1,
                )
            }
        }
        if (header.environmentId.isNotBlank()) {
            CatalogNewSessionButton(
                "New session in ${header.title}",
                header.environmentId,
                header.status,
                { onNewInEnvironment(header.environmentId) },
            )
        }
    }
}

@Composable
@OptIn(ExperimentalComposeUiApi::class)
private fun SessionGroupHeader(
    header: SessionGroupRow.Header,
    groupHover: MutableState<Any?>,
    onToggleGroup: (SessionGroupKey) -> Unit,
    onNewInGroup: (SessionGroupKey) -> Unit,
    endControlInset: Dp,
) {
    val colors = MaterialTheme.colorScheme
    val headerCwd = header.cwd
    val fullPath = headerCwd ?: header.title
    val resolvedStatus = header.environmentStatus
    val subtitleText = header.subtitle?.takeIf(String::isNotBlank)
    val hoverOwner = remember { Any() }
    var rowBounds by remember { mutableStateOf<Rect?>(null) }
    fun clearHover() {
        if (groupHover.value === hoverOwner) groupHover.value = null
    }
    DisposableEffect(hoverOwner) {
        onDispose {
            clearHover()
            rowBounds = null
        }
    }
    val bounds = rowBounds?.takeIf { it.width > 0 && it.height > 0 }
    val hovered = groupHover.value === hoverOwner && bounds != null
    var showPath by remember(hovered, fullPath) { mutableStateOf(false) }
    LaunchedEffect(hovered, fullPath) {
        if (hovered) {
            delay(350)
            showPath = true
        }
    }
    val density = LocalBrowserDensity.current
    Row(
        Modifier.fillMaxWidth()
            .observeCompactRowBounds(header.lazyKey())
            .sidebarTreeGuides(depth = 1, color = colors.outline)
            .onGloballyPositioned { rowBounds = it.boundsInWindow() }
            // Keep the full row as the popup's anchor; indent level-2 directory and move controls away from the splitter.
            .padding(start = SidebarLevel2Indent, end = endControlInset),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.weight(1f)
                .onPointerEvent(PointerEventType.Enter) { groupHover.value = hoverOwner }
                .onPointerEvent(PointerEventType.Exit) { clearHover() },
        ) {
            CompactTextButton(
                { onToggleGroup(header.key) },
                Modifier.fillMaxWidth().semantics {
                    contentDescription = fullPath
                    heading()
                    stateDescription = buildList {
                        add(if (header.expanded) "Expanded" else "Collapsed")
                        if (header.hasRunning) add("Running")
                        if (header.hasError) add("Error")
                        when (resolvedStatus) {
                            EnvironmentStatus.Offline -> add("Offline")
                            EnvironmentStatus.Revoked -> add("Revoked")
                            else -> Unit
                        }
                    }.joinToString("; ")
                },
                colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurface),
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = density.verticalPadding),
            ) {
                Icon(
                    (if (header.expanded) ToolWindowIcon.ChevronDown else ToolWindowIcon.ChevronRight).vector,
                    contentDescription = null,
                    tint = colors.onSurfaceVariant,
                )
                if (!header.expanded && header.hasRunning) {
                    RunningSpinner()
                    Spacer(Modifier.width(4.dp))
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        header.title, Modifier.fillMaxWidth(), style = MaterialTheme.typography.labelLarge,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    subtitleText?.let { subtitle ->
                        Text(
                            subtitle,
                            Modifier.fillMaxWidth(),
                            color = colors.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (!header.expanded && header.hasError) {
                    Spacer(Modifier.width(4.dp))
                    Text(
                        "Error",
                        color = colors.error,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                    )
                }
            }
        }
        CatalogNewSessionButton(
            "New session in $fullPath", header.environmentId, header.environmentStatus, { onNewInGroup(header.key) },
        )
    }
    if (showPath && bounds != null) SessionGroupPathPopup(fullPath, bounds)
}

@Composable
private fun CatalogNewSessionButton(
    label: String,
    environmentId: String,
    status: EnvironmentStatus?,
    onClick: () -> Unit,
) {
    val size = LocalBrowserDensity.current.minHeight
    if (canStartSessionIn(environmentId, status)) {
        ToolWindowIconButton(label, ToolWindowIcon.New, onClick, size = size)
    } else {
        Box(
            Modifier.size(size).semantics {
                role = Role.Button
                contentDescription = "$label (environment ${status?.name?.lowercase() ?: "unavailable"})"
                disabled()
            },
            contentAlignment = Alignment.Center,
        ) {
            Icon(ToolWindowIcon.New.vector, null, tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f))
        }
    }
}

@Composable
private fun SessionGroupPathPopup(path: String, bounds: Rect) {
    val density = LocalDensity.current
    val gap = with(density) { 4.dp.roundToPx() }
    val placement = remember(bounds, gap) { RowEdgePopupPosition(bounds, preferAfter = true, gap = gap) }
    val windowWidth = LocalWindowInfo.current.containerSize.width
    if (windowWidth <= 0) return
    val available = placement.maximumWidth(windowWidth)
    if (available == 0) return
    val maxWidth = with(density) { available.toDp() }.coerceAtMost(480.dp)
    Popup(popupPositionProvider = placement, properties = PopupProperties(focusable = false)) {
        Surface(
            modifier = Modifier.widthIn(max = maxWidth),
            shape = RoundedCornerShape(6.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            shadowElevation = 4.dp,
        ) {
            Text(path, Modifier.padding(horizontal = 8.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
internal fun SidebarCatalogHeader(title: String, endInset: Dp, controls: @Composable RowScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 2.dp).padding(end = endInset),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            title, Modifier.weight(1f).padding(start = 4.dp).semantics { heading() },
            color = colors.onSurface, style = MaterialTheme.typography.titleSmall,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        controls()
    }
    HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.65f))
}

internal class SidebarFilter(val label: String, val checked: Boolean, val setChecked: (Boolean) -> Unit)

@Composable
internal fun SidebarFilterOptions(
    description: String,
    fallback: FocusRequester,
    restoration: RowMenuFocusRestoration,
    filters: List<SidebarFilter>,
    onOpen: () -> Unit = {},
) {
    if (filters.isEmpty()) return
    var bounds by remember { mutableStateOf<Rect?>(null) }
    var opening by remember { mutableStateOf<Any?>(null) }
    DisposableEffect(Unit) {
        onDispose {
            bounds = null
            opening = null
        }
    }
    ToolWindowIconButton(
        description, ToolWindowIcon.Options,
        onClick = {
            onOpen()
            try { fallback.requestFocus() } catch (_: IllegalStateException) { }
            opening = Any()
        },
        modifier = Modifier.focusRequester(fallback).onGloballyPositioned { bounds = it.boundsInWindow() },
    )
    opening?.let { request ->
        fun isPlaced() = bounds?.let { it.width > 0 && it.height > 0 } == true
        fun dismiss() { if (opening === request) opening = null }
        val placed = isPlaced()
        restoration.Track(request, null, LocalSidebarFocusRestoreAllowed.current, rowFocus = fallback, isValid = ::isPlaced)
        LaunchedEffect(request, placed) { if (!placed) dismiss() }
        if (placed) {
            CatalogMenuPopup(request, checkNotNull(bounds), point = null, onDismiss = ::dismiss,
                enabledKeys = filters.map { it.label }) { focus ->
                filters.forEach { filter ->
                    CompactTextButton(
                        onClick = {
                            if (opening === request && isPlaced()) {
                                dismiss()
                                filter.setChecked(!filter.checked)
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                            .then(focus(filter.label))
                            .semantics {
                                role = Role.Checkbox
                                toggleableState = if (filter.checked) ToggleableState.On else ToggleableState.Off
                            },
                    ) {
                        Text(filter.label, Modifier.weight(1f))
                        if (filter.checked) Icon(ToolWindowIcon.Check.vector, contentDescription = null)
                    }
                }
            }
        }
    }
}

private fun SessionGroupRow.lazyKey(): String {
    fun groupKey(key: SessionGroupKey) =
        "${key.environmentId.length}:${key.environmentId}:${if (key.cwd == null) "unset" else "path:${key.cwd}"}"
    return when (this) {
        SessionGroupRow.Loading -> "loading"
        SessionGroupRow.Empty -> "empty"
        is SessionGroupRow.Notice -> "notice"
        is SessionGroupRow.Failed -> "failed"
        SessionGroupRow.Retry -> "retry"
        is SessionGroupRow.EnvironmentHeader -> "env:$environmentId"
        is SessionGroupRow.TaskEnvironmentHeader -> "taskEnv:${status.name}:${environmentId.length}:$environmentId"
        is SessionGroupRow.Header -> "header:${groupKey(key)}"
        is SessionGroupRow.LoadingEntries -> "loadingEntries:${groupKey(key)}"
        is SessionGroupRow.Limit -> "limit:${groupKey(key)}:${hiddenCount != null}"
        is SessionGroupRow.IdleLimit -> "idleLimit:${hiddenCount != null}"
        is SessionGroupRow.Entry -> "entry:${entry.rootAgentId}"
        is SessionGroupRow.TaskHeader -> "task:${status.name}"
    }
}
