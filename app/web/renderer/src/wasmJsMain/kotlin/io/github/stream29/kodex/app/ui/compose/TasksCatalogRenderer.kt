package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRef
import io.github.stream29.kodex.app.sessioncatalog.contract.TasksCatalogViewModel
import io.github.stream29.kodex.cli.sessioncatalog.TasksCatalogContent

@Composable
internal fun ComposeTasksCatalog(
    viewModel: TasksCatalogViewModel, selected: SessionRef?, endInset: Dp, onFailure: (Throwable) -> Unit,
) {
    TasksCatalogContent(viewModel, selected, rememberComposeSessionGroupsRenderer(endInset), onFailure)
}

@Composable
internal fun TaskGroupHeading(title: String) {
    Text(
        title, Modifier.padding(start = 6.dp, top = 8.dp, bottom = 2.dp).semantics { heading() },
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold,
    )
}

@Composable
internal fun TaskDirectoryContext(cwd: String?, environment: String) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodySmall
    Row(
        Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        FolderVectorIcon(colors.onSurfaceVariant)
        Text(sidebarDirectoryName(cwd), Modifier.weight(1f, fill = false), style = style,
            color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (environment.isNotBlank()) Text(
            environment, Modifier.weight(1f, fill = false), style = style, color = colors.outline,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

internal fun sidebarDirectoryName(cwd: String?): String {
    val path = cwd?.takeUnless(String::isBlank) ?: return "No directory"
    val trimmed = path.trimEnd('/', '\\')
    if (trimmed.isEmpty() || (trimmed.length == 2 && trimmed.endsWith(':') && trimmed != path)) return path
    return trimmed.substringAfterLast('/').substringAfterLast('\\')
}
