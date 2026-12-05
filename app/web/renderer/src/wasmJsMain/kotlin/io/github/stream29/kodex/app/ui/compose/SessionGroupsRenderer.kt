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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupProperties
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupKey
import io.github.stream29.kodex.app.sessiondelete.contract.SessionDeleteViewModel
import io.github.stream29.kodex.cli.sessioncatalog.SessionCatalogMenuOrigin
import io.github.stream29.kodex.cli.sessioncatalog.SessionGroupRow
import io.github.stream29.kodex.cli.sessioncatalog.SessionGroupsRenderer
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import kotlinx.coroutines.delay

@Composable
internal fun rememberComposeSessionGroupsRenderer(endControlInset: Dp = 0.dp): SessionGroupsRenderer {
    val scope = rememberCoroutineScope()
    val inset = rememberUpdatedState(endControlInset)
    return remember(scope) { ComposeSessionGroupsRenderer(RowMenuFocusRestoration(scope), inset) }
}

private class ComposeSessionGroupsRenderer(
    private val restoration: RowMenuFocusRestoration,
    private val endControlInset: State<Dp>,
) : SessionGroupsRenderer {
    private val groupHover = mutableStateOf<Any?>(null)

    @Composable
    override fun Panel(
        rows: List<SessionGroupRow>,
        showArchivedDirectories: Boolean,
        onToggleArchivedDirectories: () -> Unit,
        onNewSession: () -> Unit,
        onToggleGroup: (SessionGroupKey) -> Unit,
        onNewInGroup: (SessionGroupKey) -> Unit,
        onToggleArchived: (SessionGroupKey) -> Unit,
        onToggleLimit: (SessionGroupKey) -> Unit,
        onOpen: (SessionGroupRow.Entry) -> Unit,
        onContextMenu: (SessionGroupRow.Entry, SessionCatalogMenuOrigin) -> Unit,
    ) {
        val fallback = remember { FocusRequester() }
        val colors = MaterialTheme.colorScheme
        Column(Modifier.fillMaxSize().background(colors.surfaceContainerLow)) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 4.dp).padding(end = endControlInset.value),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Sessions", Modifier.weight(1f).padding(start = 4.dp).semantics { heading() },
                    color = colors.onSurface, style = MaterialTheme.typography.titleSmall,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                ToolWindowIconButton("New session", ToolWindowIcon.New, onNewSession, Modifier.focusRequester(fallback))
                SessionArchiveOptions(
                    "Sessions options", "Show archived directories", showArchivedDirectories,
                    fallback, restoration, onOpen = { groupHover.value = null }, onToggle = onToggleArchivedDirectories,
                )
            }
            HorizontalDivider(color = colors.outlineVariant)
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                items(rows, key = { it.lazyKey() }, contentType = { it::class }) { row ->
                    when (row) {
                        SessionGroupRow.Loading -> CatalogListNotice("Loading sessions…")
                        SessionGroupRow.Empty -> CatalogListNotice("No persisted sessions")
                        SessionGroupRow.OnlyArchived -> CatalogListNotice("No unarchived sessions")
                        is SessionGroupRow.LoadingEntries -> Box(Modifier.padding(start = 16.dp)) {
                            CatalogListNotice("Loading sessions…")
                        }
                        is SessionGroupRow.Header -> SessionGroupHeader(
                            row, fallback, restoration, groupHover, onToggleGroup, onNewInGroup, onToggleArchived, endControlInset.value,
                        )
                        is SessionGroupRow.Entry -> Box(Modifier.fillMaxWidth().padding(start = 16.dp, end = endControlInset.value)) {
                            CatalogRow(row.entry, fallback, { onOpen(row) }, selected = row.selected) {
                                groupHover.value = null
                                onContextMenu(row, it)
                            }
                        }
                        is SessionGroupRow.Limit -> CompactTextButton(
                            { onToggleLimit(row.key) }, Modifier.fillMaxWidth().padding(start = 16.dp, end = endControlInset.value),
                        ) {
                            Text(row.hiddenCount?.let { "Show more ($it)" } ?: "Show less", Modifier.weight(1f))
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
        onRename: () -> Unit,
        onToggleArchived: () -> Unit,
        onDelete: () -> Unit,
    ) = CatalogContextMenu(
        row.entry, origin, restoration, onDismiss, onToggleArchived, onDelete,
        onRename = onRename, mayRestore = LocalSidebarFocusRestoreAllowed.current,
    )

    @Composable
    override fun Delete(viewModel: SessionDeleteViewModel, onDismiss: () -> Unit) = CatalogDelete(viewModel, onDismiss)
}

@Composable
private fun CatalogListNotice(text: String) {
    Text(
        text, Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
    )
}

@Composable
@OptIn(ExperimentalComposeUiApi::class)
private fun SessionGroupHeader(
    header: SessionGroupRow.Header,
    fallback: FocusRequester,
    restoration: RowMenuFocusRestoration,
    groupHover: MutableState<Any?>,
    onToggleGroup: (SessionGroupKey) -> Unit,
    onNewInGroup: (SessionGroupKey) -> Unit,
    onToggleArchived: (SessionGroupKey) -> Unit,
    endControlInset: Dp,
) {
    val colors = MaterialTheme.colorScheme
    val headerCwd = header.cwd
    val envTag = header.environmentLabel?.takeIf(String::isNotBlank) ?: header.environmentId.takeIf(String::isNotBlank)
    val baseTarget = headerCwd ?: header.title
    val fullPath = if (envTag != null) {
        "$baseTarget ($envTag)"
    } else {
        baseTarget
    }
    val resolvedStatus = header.environmentStatus
    val isWarningStatus = resolvedStatus == EnvironmentStatus.Offline || resolvedStatus == EnvironmentStatus.Revoked
    val subtitleText = header.subtitle ?: envTag?.let {
        when (resolvedStatus) {
            EnvironmentStatus.Offline -> "$envTag (offline)"
            EnvironmentStatus.Revoked -> "$envTag (revoked)"
            else -> envTag
        }
    }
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
    Row(
        Modifier.fillMaxWidth().onGloballyPositioned { rowBounds = it.boundsInWindow() }
            // Keep the full row as the popup's anchor; only move the controls away from the splitter.
            .padding(end = endControlInset),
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
                        when (resolvedStatus) {
                            EnvironmentStatus.Offline -> add("Offline")
                            EnvironmentStatus.Revoked -> add("Revoked")
                            else -> Unit
                        }
                    }.joinToString("; ")
                },
                colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurface),
            ) {
                Icon(
                    (if (header.expanded) ToolWindowIcon.ChevronDown else ToolWindowIcon.ChevronRight).vector,
                    contentDescription = null,
                    tint = colors.onSurfaceVariant,
                )
                if (header.hasRunning) {
                    RunningSpinner()
                    Spacer(Modifier.width(4.dp))
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        header.title, Modifier.fillMaxWidth(), style = MaterialTheme.typography.labelLarge,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    subtitleText?.let { subtitle ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (resolvedStatus != null) {
                                EnvironmentStatusDot(
                                    environmentStatusDotColor(resolvedStatus, colors),
                                    Modifier.padding(top = 1.dp),
                                )
                            }
                            Text(
                                subtitle,
                                Modifier.weight(1f),
                                color = if (isWarningStatus) colors.error else colors.onSurfaceVariant,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
        ToolWindowIconButton("New session in $fullPath", ToolWindowIcon.New, { onNewInGroup(header.key) })
        if (header.canToggleArchived) {
            SessionArchiveOptions(
                "Options for $fullPath", "Show archived", header.showArchived, fallback, restoration,
                onOpen = { groupHover.value = null },
            ) {
                onToggleArchived(header.key)
            }
        }
    }
    if (showPath && bounds != null) SessionGroupPathPopup(fullPath, bounds)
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
    EditorPopup(popupPositionProvider = placement, properties = PopupProperties(focusable = false)) {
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
private fun SessionArchiveOptions(
    description: String,
    label: String,
    checked: Boolean,
    fallback: FocusRequester,
    restoration: RowMenuFocusRestoration,
    onOpen: () -> Unit,
    onToggle: () -> Unit,
) {
    val optionsFocus = remember { FocusRequester() }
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
            try { optionsFocus.requestFocus() } catch (_: IllegalStateException) { }
            opening = Any()
        },
        modifier = Modifier.focusRequester(optionsFocus).onGloballyPositioned { bounds = it.boundsInWindow() },
    )
    opening?.let { request ->
        fun isPlaced() = bounds?.let { it.width > 0 && it.height > 0 } == true
        fun dismiss() { if (opening === request) opening = null }
        val placed = isPlaced()
        restoration.Track(request, fallback, LocalSidebarFocusRestoreAllowed.current, ::isPlaced)
        LaunchedEffect(request, placed) { if (!placed) dismiss() }
        if (placed) {
            CatalogMenuPopup(request, checkNotNull(bounds), point = null, onDismiss = ::dismiss) { first ->
                CompactTextButton(
                    onClick = {
                        if (opening === request && isPlaced()) {
                            dismiss()
                            onToggle()
                        }
                    },
                    modifier = Modifier.fillMaxWidth().focusRequester(first).semantics {
                        role = Role.Checkbox
                        toggleableState = if (checked) ToggleableState.On else ToggleableState.Off
                    },
                ) {
                    Text(label, Modifier.weight(1f))
                    if (checked) Icon(ToolWindowIcon.Check.vector, contentDescription = null)
                }
            }
        }
    }
}

private fun SessionGroupRow.lazyKey(): String {
    fun groupKey(key: SessionGroupKey) = "${key.environmentId}:${if (key.cwd == null) "unset" else "path:${key.cwd}"}"
    return when (this) {
        SessionGroupRow.Loading -> "loading"
        SessionGroupRow.Empty -> "empty"
        SessionGroupRow.OnlyArchived -> "onlyArchived"
        is SessionGroupRow.Header -> "header:${groupKey(key)}"
        is SessionGroupRow.LoadingEntries -> "loadingEntries:${groupKey(key)}"
        is SessionGroupRow.Limit -> "limit:${groupKey(key)}"
        is SessionGroupRow.Entry -> "entry:${entry.rootAgentId}:${groupKey(key)}"
    }
}
