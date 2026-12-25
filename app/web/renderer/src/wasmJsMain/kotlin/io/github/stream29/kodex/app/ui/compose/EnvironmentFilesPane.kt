package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.sessioncatalog.viewmodel.contract.*
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.rpc.models.EnvironmentEntry
import io.github.stream29.kodex.rpc.models.EnvironmentEntryKind

@Composable
internal fun EnvironmentFilesPane(
    state: EnvironmentFilesState,
    selectedFile: EnvironmentPreviewState.File?,
    environmentStatus: EnvironmentStatus?,
    onBrowse: () -> Unit,
    onCollapse: () -> Unit,
    onToggleDirectory: (String) -> Unit,
    onRefreshDirectory: (String) -> Unit,
    onOpenFile: (EnvironmentFileLocation, String?) -> Unit,
    controlInset: Dp,
) {
    val location = state.location
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainer)) {
        Row(
            Modifier.fillMaxWidth().padding(start = 10.dp, end = 4.dp + controlInset).heightIn(min = 38.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Files", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            if (location != null) {
                ToolWindowIconButton("Refresh files", ToolWindowIcon.Refresh, { onRefreshDirectory(location.rootDirectory) })
            }
            ToolWindowIconButton("Collapse left sidebar", ToolWindowIcon.Collapse, onCollapse)
        }
        HorizontalDivider()
        Box(Modifier.fillMaxWidth().padding(start = 6.dp, end = 6.dp + controlInset, top = 4.dp, bottom = 4.dp)) {
            if (location == null) {
                rememberComposeAgentStatusRenderer().Directory("Select directory", onBrowse)
            } else {
                rememberComposeAgentStatusRenderer().Workspace(
                    location.environmentName?.takeIf(String::isNotBlank) ?: "Unknown device",
                    location.rootDirectory,
                    environmentStatus,
                    enabled = true,
                    onBrowse = onBrowse,
                )
            }
        }
        if (location == null) {
            EnvironmentPaneMessage("Choose a device and directory to browse.")
        } else {
            val previewRoot = (state.directories[location.rootDirectory] as? EnvironmentDirectoryState.Loaded)
                ?.page?.directory ?: location.rootDirectory
            key(location.environmentId, location.rootDirectory) {
                val rows = remember(state.expanded, state.directories) { state.visibleRows(location.rootDirectory) }
                LazyColumn(
                    Modifier.fillMaxWidth().weight(1f).padding(end = controlInset),
                    contentPadding = PaddingValues(start = 5.dp, end = 5.dp, bottom = 8.dp),
                ) {
                    items(rows, key = EnvironmentTreeRow::key) { row ->
                        when (row) {
                            is EnvironmentTreeRow.Notice -> EnvironmentPaneMessage(
                                row.text, Modifier.padding(start = environmentIndent(row.depth)),
                                onRetry = row.retryPath?.let { path -> { onRefreshDirectory(path) } },
                                error = row.retryPath != null,
                            )
                            is EnvironmentTreeRow.Entry -> {
                                val entry = row.entry
                                val selected = selectedFile?.matchesAddress(location.environmentId, entry.path) == true
                                val directory = entry.kind == EnvironmentEntryKind.Directory
                                EnvironmentEntryRow(row, selected, entry.path in state.expanded) {
                                    if (directory) onToggleDirectory(entry.path)
                                    else onOpenFile(EnvironmentFileLocation(location.environmentId, entry.path), previewRoot)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private data class Position(val parent: Position?, val path: String)

private sealed interface EnvironmentTreeRow {
    val key: Any
    data class Entry(val entry: EnvironmentEntry, val depth: Int, override val key: Position) : EnvironmentTreeRow
    data class Notice(
        val owner: Position, val depth: Int, val text: String, val retryPath: String? = null,
        val kind: String,
    ) : EnvironmentTreeRow {
        override val key = owner to kind
    }
}

private fun EnvironmentFilesState.visibleRows(root: String): List<EnvironmentTreeRow> = buildList {
    val ancestors = mutableSetOf<String>()
    fun appendDirectory(owner: Position, depth: Int) {
        when (val directory = directories[owner.path]) {
            null, EnvironmentDirectoryState.Loading ->
                add(EnvironmentTreeRow.Notice(owner, depth, "Loading directory…", kind = "loading"))
            is EnvironmentDirectoryState.Failed ->
                add(EnvironmentTreeRow.Notice(owner, depth, directory.message, owner.path, "failed"))
            is EnvironmentDirectoryState.Loaded -> {
                val page = directory.page
                if (!ancestors.add(page.directory)) {
                    add(EnvironmentTreeRow.Notice(owner, depth, "Directory already shown above", kind = "cycle"))
                    return
                }
                try {
                    if (page.entries.isEmpty() && !page.truncated) {
                        add(EnvironmentTreeRow.Notice(owner, depth, "Empty directory", kind = "empty"))
                    }
                    for (entry in page.entries) {
                        val position = Position(owner, entry.path)
                        add(EnvironmentTreeRow.Entry(entry, depth, position))
                        if (entry.kind == EnvironmentEntryKind.Directory && entry.path in expanded) {
                            appendDirectory(position, depth + 1)
                        }
                    }
                    if (page.truncated) {
                        val summary = "Showing ${page.entries.size} of ${page.totalCount} entries"
                        add(EnvironmentTreeRow.Notice(owner, depth, summary, kind = "truncated"))
                    }
                } finally {
                    ancestors.remove(page.directory)
                }
            }
        }
    }
    appendDirectory(Position(null, root), 0)
}

private fun environmentIndent(depth: Int): Dp = 12.dp * depth.coerceAtMost(8)

@Composable
private fun EnvironmentEntryRow(row: EnvironmentTreeRow.Entry, isSelected: Boolean, expanded: Boolean, onClick: () -> Unit) {
    val entry = row.entry
    val directory = entry.kind == EnvironmentEntryKind.Directory
    val enabled = entry.readable && entry.kind != EnvironmentEntryKind.Other
    val colors = MaterialTheme.colorScheme
    val foreground = when {
        !enabled -> colors.onSurfaceVariant.copy(alpha = 0.7f)
        isSelected -> colors.onSecondaryContainer
        else -> colors.onSurface
    }
    val shape = RoundedCornerShape(5.dp)
    val status = buildList {
        if (directory && enabled) add(if (expanded) "Expanded" else "Collapsed")
        if (entry.isSymlink) add("Symbolic link")
        if (!entry.readable) add("Not readable")
        else if (!enabled) add("Unsupported file type")
    }.joinToString(", ")
    Row(
        Modifier.fillMaxWidth().clip(shape)
            .background(if (isSelected) colors.secondaryContainer else colors.surfaceContainer)
            .kodexFocusRing(shape, enabled)
            .semantics {
                if (!directory) selected = isSelected
                if (status.isNotEmpty()) stateDescription = status
            }
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .heightIn(min = 28.dp).padding(start = environmentIndent(row.depth) + 2.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(16.dp), contentAlignment = Alignment.Center) {
            if (directory) Icon(
                (if (expanded) ToolWindowIcon.ChevronDown else ToolWindowIcon.ChevronRight).vector,
                contentDescription = null, modifier = Modifier.size(14.dp), tint = foreground,
            )
        }
        Icon(
            (if (directory) ToolWindowIcon.Folder else ToolWindowIcon.File).vector,
            contentDescription = null, modifier = Modifier.size(15.dp), tint = foreground,
        )
        Spacer(Modifier.width(5.dp))
        Text(entry.name, Modifier.weight(1f), color = foreground, style = MaterialTheme.typography.bodySmall,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        entry.sizeBytes?.takeUnless { directory }?.let {
            Text(environmentSize(it), Modifier.padding(start = 6.dp), color = colors.onSurfaceVariant,
                style = MaterialTheme.typography.labelSmall, maxLines = 1)
        }
    }
}

@Composable
internal fun EnvironmentPaneMessage(
    message: String,
    modifier: Modifier = Modifier,
    onRetry: (() -> Unit)? = null,
    error: Boolean = false,
) {
    Column(modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp)) {
        Text(
            message, style = MaterialTheme.typography.bodySmall,
            color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (onRetry != null) CompactTextButton(onRetry) { Text("Retry") }
    }
}

internal fun environmentSize(bytes: Long): String = when {
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> "${bytes / 1024L} KiB"
    bytes < 1024L * 1024L * 1024L -> "${bytes / (1024L * 1024L)} MiB"
    else -> "${bytes / (1024L * 1024L * 1024L)} GiB"
}
