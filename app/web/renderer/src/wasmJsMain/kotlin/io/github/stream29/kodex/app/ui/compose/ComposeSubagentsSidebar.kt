package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.web.renderer.ui.success
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SubagentMainStatus
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SubagentRow
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SubagentsSidebarState
import io.github.stream29.kodex.frontend.component.widgets.ui.UiText
import io.github.stream29.kodex.frontend.component.widgets.ui.UiTextRole
import io.github.stream29.kodex.frontend.component.widgets.ui.readSummary
import io.github.stream29.kodex.cli.app.SubagentMenu
import io.github.stream29.kodex.cli.app.SubagentMenuTarget
import io.github.stream29.kodex.cli.app.SubagentSidebarAction
import io.github.stream29.kodex.cli.app.SubagentsSidebarRenderer

internal object ComposeSubagentsSidebar : SubagentsSidebarRenderer {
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
        val fallback = remember { FocusRequester() }
        val scope = rememberCoroutineScope()
        val restoration = remember(scope) { RowMenuFocusRestoration(scope) }
        var opening by remember { mutableStateOf<SubagentOpening?>(null) }
        Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainerLow)) {
            SidebarCatalogHeader(title, 0.dp) {
                SidebarFilterOptions(
                    "$title options", fallback, restoration,
                    filters = listOf(SidebarFilter(filterLabel, includeCompleted, onIncludeCompleted)),
                    activeIndicator = true,
                    onOpen = { opening = null },
                )
                if (onCollapse != null) {
                    ToolWindowIconButton("Collapse right sidebar", ToolWindowIcon.Collapse, onCollapse)
                }
            }
            val list = rememberLazyListState()
            val clock = rememberCatalogClock(list)
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(), state = list, contentPadding = PaddingValues(4.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (notice != null) item { CatalogListNotice(notice) }
                if (failure != null) item { CatalogListNotice(failure, failed = true) }
                if (retry != null) item { SidebarMenuAction(retry.label, retry.onClick) }
                items(rows, key = { it.agentId.toString() }) { row ->
                    val id = row.agentId
                    val name = with(row.title) { prefix + separator + protectedSuffix }
                    SidebarMenuRow(
                        title = name, identity = id, fallback = fallback,
                        onOpen = { if (opening == null) onOpen(id) },
                        onMenu = { origin ->
                            if (source != null && origin.isPlaced) {
                                opening = SubagentOpening(SubagentMenuTarget(source, id), origin)
                            }
                        },
                        semantics = {
                            stateDescription = listOfNotNull(
                                "#$id".takeIf { row.title.protectedSuffix.isEmpty() },
                                row.mainStatus?.name,
                                "Awaiting parent reply".takeIf { row.awaitingParentReply },
                                row.environmentIssue?.name,
                            ).joinToString("; ")
                        },
                        showHoverOptionsButton = false,
                    ) {
                        val time = if (row.visibleUpdatedAt == null) null else readSummary(id)?.let {
                            clock.sidebarRelativeTime(it, id.toString())
                        }
                        SubagentHeadline(row, time)
                        SubagentModifiers(row)
                    }
                }
                if (showMore != null) item { SidebarMenuAction(showMore.label, showMore.onClick) }
                if (showLess != null) item { SidebarMenuAction(showLess.label, showLess.onClick) }
            }
        }
        opening?.let { request ->
            key(request) {
                SubagentPopup(request, restoration, menu, { opening === request }) {
                    if (opening === request) opening = null
                }
            }
        }
    }
}

private class SubagentOpening(val target: SubagentMenuTarget, val origin: ComposeCatalogOrigin)

@Composable
private fun SubagentHeadline(row: SubagentRow, time: String?) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val title = row.title
    Layout(
        modifier = Modifier.fillMaxWidth(),
        content = {
            Text(title.prefix, style = type.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Box {
                if (title.protectedSuffix.isNotEmpty()) {
                    Text(title.protectedSuffix, style = type.labelLarge, color = colors.onSurfaceVariant)
                }
            }
            Box { row.mainStatus?.let { SubagentStatus(it) } }
            Box {
                if (time != null) Text(time, style = type.bodySmall, color = colors.onSurfaceVariant, maxLines = 1)
            }
        },
    ) { children, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val width = constraints.maxWidth
        val suffix = children[1].measure(loose)
        val status = children[2].measure(loose)
        val age = children[3].measure(loose)
        val gap = 6.dp.roundToPx()
        val separator = if (title.separator.isEmpty()) 0 else 4.dp.roundToPx()
        // Reserve the actual ID width before allocating any space to the elidable name.
        val minimumTitle = suffix.width + separator + if (title.prefix.isEmpty()) 0 else 80.dp.roundToPx()
        val statusSpace = if (status.width == 0) 0 else status.width + gap
        val wrap = status.width > 0 && width < minimumTitle + statusSpace
        val showAge = age.width > 0 && width >= maxOf(220.dp.roundToPx(), minimumTitle + statusSpace + gap + age.width)
        val ageSpace = if (showAge) age.width + gap else 0
        val titleWidth = if (wrap) width else width - statusSpace - ageSpace
        val prefix = children[0].measure(loose.copy(maxWidth = (titleWidth - suffix.width - separator).coerceAtLeast(0)))
        val firstHeight = maxOf(prefix.height, suffix.height, if (wrap) 0 else status.height, if (showAge) age.height else 0)
        layout(width, firstHeight + if (wrap) status.height else 0) {
            if (prefix.width > 0) prefix.placeRelative(0, (firstHeight - prefix.height) / 2)
            suffix.placeRelative(if (prefix.width == 0) 0 else prefix.width + separator, (firstHeight - suffix.height) / 2)
            if (wrap) status.placeRelative(0, firstHeight)
            else status.placeRelative(width - ageSpace - status.width, (firstHeight - status.height) / 2)
            if (showAge) age.placeRelative(width - age.width, (firstHeight - age.height) / 2)
        }
    }
}

@Composable
private fun SubagentStatus(status: SubagentMainStatus) {
    val colors = MaterialTheme.colorScheme
    val color = when (status) {
        SubagentMainStatus.Running -> colors.primary
        SubagentMainStatus.Success -> colors.success
        SubagentMainStatus.Failed -> colors.error
        SubagentMainStatus.Cancelled -> colors.outline
        SubagentMainStatus.Completed -> colors.onSurfaceVariant
    }
    CompositionLocalProvider(LocalContentColor provides color) {
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (status == SubagentMainStatus.Running) RunningSpinner()
            Text(status.name, style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun SubagentModifiers(row: SubagentRow) {
    if (!row.awaitingParentReply && row.environmentIssue == null && row.workspaceDifference == null) return
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val path = row.workspaceDifference?.text?.takeIf { maxWidth >= 176.dp }
        if (row.awaitingParentReply || row.environmentIssue != null || path != null) {
            SubagentLabels(row, path)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SubagentLabels(row: SubagentRow, path: String?) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        if (row.awaitingParentReply) {
            Text(
                "Awaiting parent reply", Modifier.background(colors.primaryContainer, CircleShape).padding(horizontal = 6.dp),
                color = colors.onPrimaryContainer, style = type.labelSmall,
            )
        }
        row.environmentIssue?.let { issue ->
            val warm = if (colors.surface.luminance() < 0.5f) Color(0xFFE0B782) else Color(0xFF8A602F)
            Text(issue.name, style = type.bodySmall, color = warm)
        }
        if (path != null) {
            Text(
                path, style = type.bodySmall, fontFamily = FontFamily.Monospace,
                color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun SubagentPopup(
    request: SubagentOpening,
    restoration: RowMenuFocusRestoration,
    menu: (SubagentMenuTarget) -> SubagentMenu?,
    isCurrent: () -> Boolean,
    dismiss: () -> Unit,
) {
    val origin = request.origin
    val resolve by rememberUpdatedState(menu)
    fun current() = if (origin.isPlaced) resolve(request.target) else null
    restoration.Track(request, origin.fallback, LocalSidebarFocusRestoreAllowed.current, origin.focus) {
        current() != null
    }
    val model = current()
    if (model == null) {
        LaunchedEffect(request) { dismiss() }
        return
    }
    var available by remember { mutableStateOf(true) }
    DisposableEffect(request) { onDispose { available = false } }
    fun invoke(select: (SubagentMenu) -> SubagentSidebarAction?) {
        if (!available || !isCurrent()) return
        val latest = current() ?: return dismiss()
        val action = select(latest) ?: return
        dismiss()
        action.onClick()
    }
    CatalogMenuPopup(
        request, checkNotNull(origin.bounds), origin.point, dismiss,
        listOfNotNull(model.copy?.label, model.resume?.label),
    ) { focus ->
        UiText(model.fullTitle, UiTextRole.Title)
        UiText(model.agentLabel, UiTextRole.Supporting)
        model.details.forEach { UiText(it, UiTextRole.Supporting) }
        HorizontalDivider(Modifier.padding(vertical = 4.dp))
        model.copy?.let { action ->
            SidebarMenuAction(action.label, { invoke { it.copy } }, focus(action.label))
        }
        if (model.row.hasCompletion) {
            val label = model.resume?.label ?: "Resume"
            SidebarMenuAction(label, { invoke { it.resume } }, focus(label), enabled = model.resume != null)
        }
    }
}
