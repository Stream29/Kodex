package io.github.stream29.kodex.app.ui.compose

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
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskEnvironmentKey
import io.github.stream29.kodex.app.sessioncatalog.contract.displayTitle
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.UnknownEnvironmentLabel
import io.github.stream29.kodex.env.protocol.formatEnvironmentDirectory
import io.github.stream29.kodex.frontend.component.sessioncatalog.view.sessioncatalog.FoldedEnvironmentHints
import io.github.stream29.kodex.frontend.component.sessioncatalog.view.sessioncatalog.SessionGroupRow
import io.github.stream29.kodex.frontend.component.sessioncatalog.view.sessioncatalog.catalogWarningLabel
import io.github.stream29.kodex.frontend.component.sessioncatalog.view.sessioncatalog.foldedHints

@Composable
internal fun TaskGroupHeading(title: String, count: Int = 0, endControlInset: Dp = 0.dp) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(start = 8.dp, top = 8.dp, bottom = 2.dp, end = 8.dp + endControlInset),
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
internal fun CatalogEnvironmentHeaderRow(
    title: String,
    environmentStatus: EnvironmentStatus?,
    expanded: Boolean,
    hints: FoldedEnvironmentHints,
    count: Int,
    onToggle: () -> Unit,
    endControlInset: Dp = 0.dp,
    semantics: SemanticsPropertyReceiver.() -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    val warningLabel = environmentStatus.catalogWarningLabel
    Row(
        Modifier.fillMaxWidth().padding(top = 1.dp, end = endControlInset),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CompactTextButton(
            onToggle,
            Modifier.fillMaxWidth().semantics {
                semantics()
                stateDescription = buildList {
                    add(if (expanded) "Expanded" else "Collapsed")
                    if (hints.running) add("Running")
                    if (hints.error) add("Error")
                    warningLabel?.let { add(it) }
                }.joinToString("; ")
            },
            colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurface),
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 3.dp),
        ) {
            Icon(
                (if (expanded) ToolWindowIcon.ChevronDown else ToolWindowIcon.ChevronRight).vector,
                contentDescription = null,
                tint = colors.onSurfaceVariant,
            )
            Spacer(Modifier.width(4.dp))
            EnvironmentStatusDot(environmentStatusDotColor(environmentStatus, colors))
            Spacer(Modifier.width(6.dp))
            Text(
                title,
                Modifier.weight(1f),
                color = if (warningLabel != null) colors.error else colors.onSurface,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (warningLabel != null) {
                Spacer(Modifier.width(4.dp))
                Text(
                    "(${warningLabel.lowercase()})",
                    color = colors.error,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                )
            }
            if (hints.running) {
                Spacer(Modifier.width(4.dp))
                RunningSpinner()
            }
            if (hints.error) {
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
                count.toString(),
                color = colors.onSurfaceVariant,
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                maxLines = 1,
            )
        }
    }
}

@Composable
internal fun TaskEnvironmentHeaderRow(
    header: SessionGroupRow.TaskEnvironmentHeader,
    onToggleTaskEnvironment: (TaskEnvironmentKey) -> Unit,
    endControlInset: Dp,
) {
    CatalogEnvironmentHeaderRow(
        title = header.title,
        environmentStatus = header.environmentStatus,
        expanded = header.expanded,
        hints = foldedHints(header.expanded, header.memberIds.asSequence()),
        count = header.taskCount,
        onToggle = { onToggleTaskEnvironment(header.key) },
        endControlInset = endControlInset,
        semantics = {
            testTag = "task-env-header-${header.status.name}"
            contentDescription = "${header.title} (${header.status.displayTitle})"
        },
    )
}

@Composable
internal fun TaskDirectoryContext(cwd: String?, environmentName: String? = null) {
    val colors = MaterialTheme.colorScheme
    val shortName = sidebarDirectoryName(cwd)
    val label = if (cwd.isNullOrBlank() || environmentName == null) {
        shortName
    } else {
        formatEnvironmentDirectory(environmentName.takeIf(String::isNotBlank) ?: UnknownEnvironmentLabel, shortName)
    }
    Row(
        Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        FolderVectorIcon(colors.onSurfaceVariant)
        Text(
            label,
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
