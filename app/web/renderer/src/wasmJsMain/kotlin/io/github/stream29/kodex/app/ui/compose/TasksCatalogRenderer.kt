package io.github.stream29.kodex.app.ui.compose

import io.github.stream29.kodex.app.ui.LocalAgentSummaryReader
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskEnvironmentKey
import io.github.stream29.kodex.app.sessioncatalog.contract.TasksCatalogViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.displayTitle
import io.github.stream29.kodex.app.ui.BrowserDensity
import io.github.stream29.kodex.app.ui.LocalBrowserDensity
import io.github.stream29.kodex.cli.sessioncatalog.SessionGroupRow
import io.github.stream29.kodex.cli.sessioncatalog.TasksCatalogContent
import io.github.stream29.kodex.env.protocol.EnvironmentStatus

@Composable
internal fun ComposeTasksCatalog(
    viewModel: TasksCatalogViewModel, selected: AgentId?, endInset: Dp,
    onCopyId: ((AgentId) -> Unit)? = null,
    onCollapse: (() -> Unit)? = null,
    onFailure: (Throwable) -> Unit,
) {
    TasksCatalogContent(viewModel, selected, rememberComposeSessionGroupsRenderer(endInset),
        onFailure, onCopyId, onCollapse)
}

@Composable
internal fun TaskGroupHeading(title: String, count: Int = 0, endControlInset: Dp = 0.dp) {
    val density = LocalBrowserDensity.current
    val topPadding = if (density == BrowserDensity.Desktop) 4.dp else 8.dp
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth()
            .observeCompactRowBounds("task-heading:$title")
            .padding(start = 8.dp, top = topPadding, bottom = 2.dp, end = 8.dp + endControlInset),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            title,
            Modifier.weight(1f).semantics { heading() },
            color = colors.onSurfaceVariant,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (count > 0) {
            Spacer(Modifier.width(6.dp))
            Box(
                Modifier.clip(RoundedCornerShape(999.dp))
                    .background(colors.surfaceContainerHigh)
                    .padding(horizontal = 6.dp, vertical = 1.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    count.toString(),
                    color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
internal fun TaskEnvironmentHeaderRow(
    header: SessionGroupRow.TaskEnvironmentHeader,
    onToggleTaskEnvironment: (TaskEnvironmentKey) -> Unit,
    endControlInset: Dp,
) {
    val reader = LocalAgentSummaryReader.current
    val running = !header.expanded && header.memberIds.any { reader.readSummary(it)?.running == true }
    val error = !header.expanded && header.memberIds.any { reader.readSummary(it)?.hasError == true }
    val density = LocalBrowserDensity.current
    val colors = MaterialTheme.colorScheme
    val isWarningStatus = header.environmentStatus == EnvironmentStatus.Offline ||
        header.environmentStatus == EnvironmentStatus.Revoked
    val statusSuffix = when (header.environmentStatus) {
        EnvironmentStatus.Offline -> "(offline)"
        EnvironmentStatus.Revoked -> "(revoked)"
        EnvironmentStatus.Online, null -> null
    }
    Row(
        Modifier.fillMaxWidth()
            .observeCompactRowBounds("taskEnv:${header.status.name}:${header.environmentId}")
            .padding(top = 1.dp, end = endControlInset),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CompactTextButton(
            { onToggleTaskEnvironment(header.key) },
            Modifier.fillMaxWidth().semantics {
                testTag = "task-env-header-${header.status.name}"
                contentDescription = "${header.title} (${header.status.displayTitle})"
                stateDescription = buildList {
                    add(if (header.expanded) "Expanded" else "Collapsed")
                    if (running) add("Running")
                    if (error) add("Error")
                    when (header.environmentStatus) {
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
            EnvironmentStatusDot(environmentStatusDotColor(header.environmentStatus, colors))
            Spacer(Modifier.width(6.dp))
            Text(
                header.title,
                Modifier.weight(1f),
                color = if (isWarningStatus) colors.error else colors.onSurface,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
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
            if (!header.expanded && running) {
                Spacer(Modifier.width(4.dp))
                RunningSpinner()
            }
            if (!header.expanded && error) {
                Spacer(Modifier.width(4.dp))
                Text(
                    "Error",
                    color = colors.error,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                )
            }
            Spacer(Modifier.width(6.dp))
            Text(
                header.taskCount.toString(),
                color = colors.outline,
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                maxLines = 1,
            )
        }
    }
}

@Composable
internal fun TaskDirectoryContext(cwd: String?) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        FolderVectorIcon(colors.onSurfaceVariant)
        Text(
            sidebarDirectoryName(cwd),
            Modifier.weight(1f, fill = false),
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

internal fun sidebarDirectoryName(cwd: String?): String {
    val path = cwd?.takeUnless(String::isBlank) ?: return "No directory"
    val trimmed = path.trimEnd('/', '\\')
    if (trimmed.isEmpty() || (trimmed.length == 2 && trimmed.endsWith(':') && trimmed != path)) return path
    return trimmed.substringAfterLast('/').substringAfterLast('\\')
}
