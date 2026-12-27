package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.app.settings.contract.SharedPreferenceField
import io.github.stream29.kodex.app.ui.browser.browserMonospaceFontFamily
import io.github.stream29.kodex.app.web.renderer.ui.BrowserUiSplitActions
import io.github.stream29.kodex.cli.settings.*
import io.github.stream29.kodex.frontend.component.widgets.ui.*

internal val LocalCompactSettings = staticCompositionLocalOf { false }

internal object ComposeSettingsChrome : SettingsChrome {
    @Composable
    override fun PageHeader(title: String, back: (@Composable () -> Unit)?, actions: (@Composable () -> Unit)?) {
        if (LocalCompactSettings.current) {
            if (actions != null) UiActions { actions() }
            return
        }
        back?.invoke()
        BrowserUiSplitActions(
            leading = { Text(title, style = MaterialTheme.typography.headlineSmall) },
            trailing = { actions?.invoke() },
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }

    @Composable
    override fun ResourceTabs(state: SettingsNavState, onSelect: (SettingsNavState) -> Unit) = SettingsResourceTabs(state, onSelect)

    @Composable
    override fun IdentityHero(scope: SettingsScope, name: String, id: String, badge: String, actions: @Composable () -> Unit) {
        val colors = MaterialTheme.colorScheme
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Surface(
                Modifier.size(52.dp), color = colors.primaryContainer,
                shape = if (scope == SettingsScope.User) CircleShape else RoundedCornerShape(12.dp),
            ) {
                Box(contentAlignment = Alignment.Center) { Text(name.take(1).uppercase(), style = MaterialTheme.typography.titleLarge) }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                BrowserUiSplitActions(leading = { Text(name, style = MaterialTheme.typography.titleLarge) }, trailing = actions)
                Surface(shape = RoundedCornerShape(6.dp), color = colors.secondaryContainer) {
                    Text(badge, Modifier.padding(horizontal = 8.dp, vertical = 2.dp), style = MaterialTheme.typography.labelMedium)
                }
                key(id) {
                    var copied by remember { mutableStateOf<Boolean?>(null) }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                        KodexSelectionContainer { Text(id, fontFamily = browserMonospaceFontFamily(), style = MaterialTheme.typography.bodySmall) }
                        UiAction("Copy ${scope.name.lowercase()} ID", { copyWebClipboard(id, { copied = it }) { false } })
                        copied?.let { UiText(if (it) "Copied." else "Clipboard unavailable.", UiTextRole.Supporting) }
                    }
                }
            }
        }
    }

    private val lock = ImageVector.Builder("Lock", 24.dp, 24.dp, 24f, 24f).addPath(
        PathParser().parsePathString("M5 9H7V7a5 5 0 0 1 10 0v2h2v13H5zM9 9h6V7a3 3 0 0 0-6 0zM11 14v4h2v-4z").toNodes(),
        fill = SolidColor(Color.Black),
    ).build()

    @Composable
    override fun InfoStrip(message: String, locked: Boolean, actions: (@Composable () -> Unit)?) {
        val colors = MaterialTheme.colorScheme
        Row(
            Modifier.fillMaxWidth().background(colors.secondaryContainer, RoundedCornerShape(12.dp)).padding(12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (locked) Icon(lock, "Read-only", Modifier.size(20.dp), tint = colors.onSecondaryContainer)
            Text(message, Modifier.weight(1f), color = colors.onSecondaryContainer, style = MaterialTheme.typography.bodyMedium)
            actions?.invoke()
        }
    }

    @Composable
    override fun SharedChoice(scope: SettingsScope, field: SharedPreferenceField, enabled: Boolean, onSelect: (String) -> Unit) {
        val personal = scope == SettingsScope.User
        val colors = MaterialTheme.colorScheme
        val options = remember(field.options) { field.options.map { UiChoiceOption(it.key, it.displayLabel, it.enabled) } }
        val stripe = if (personal && field.isOverridden) Modifier.drawBehind {
            drawRect(colors.primary, size = Size(3.dp.toPx(), size.height))
        } else Modifier
        BoxWithConstraints(Modifier.fillMaxWidth().then(stripe).padding(start = if (personal) 12.dp else 0.dp)) {
            val stacked = LocalCompactSettings.current || maxWidth < 480.dp
            val reset = personal && field.canReset
            val slot = if (personal && (!stacked || reset)) 36.dp else 0.dp
            val width = if (stacked) (maxWidth - slot).coerceAtLeast(1.dp) else 264.dp
            FlowRow(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                Column(if (stacked) Modifier.fillMaxWidth() else Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(field.label, style = MaterialTheme.typography.bodyLarge)
                    field.options.firstOrNull { it.key == field.selectedKey }?.source?.let { source ->
                        UiText(if (field.isOverridden) "$source resource" else "Inherited from $source", UiTextRole.Supporting)
                    }
                }
                SettingsChoiceButton(field.label, options, field.selectedKey, onSelect, enabled, width)
                if (reset) Action("Reset ${field.label}", SettingsActionPresentation.Icon.Reset, UiActionRole.Normal, enabled) {
                    onSelect("default")
                } else if (slot > 0.dp) Spacer(Modifier.width(slot))
            }
        }
    }

    @Composable
    override fun DirectoryList(paths: List<String>, rejected: List<String>, actions: @Composable (String) -> Unit) {
        if (paths.isEmpty()) return
        val colors = MaterialTheme.colorScheme
        val excluded = remember(rejected) { rejected.toSet() }
        Column(Modifier.fillMaxWidth().background(colors.surfaceContainerLow, RoundedCornerShape(12.dp))) {
            for (path in paths) key(path) {
                Row(Modifier.fillMaxWidth().padding(10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(ToolWindowIcon.Folder.vector, null, Modifier.size(20.dp), tint = colors.onSurfaceVariant)
                    Box(Modifier.weight(1f)) {
                        KodexSelectionContainer {
                            Text(path, fontFamily = browserMonospaceFontFamily(), style = MaterialTheme.typography.bodyMedium,
                                textDecoration = if (path in excluded) TextDecoration.LineThrough else null)
                        }
                    }
                    actions(path)
                }
            }
        }
    }

    @Composable
    override fun Action(label: String, presentation: SettingsActionPresentation, role: UiActionRole, enabled: Boolean, onClick: () -> Unit) {
        when (presentation) {
            SettingsActionPresentation.Standard -> UiAction(label, onClick, enabled, role = role)
            SettingsActionPresentation.Outlined -> {
                val (focus, border) = kodexFocusBorder(enabled, idleBorder = ButtonDefaults.outlinedButtonBorder(enabled))
                OutlinedButton(onClick, focus.height(40.dp), enabled = enabled, shape = CircleShape, border = border) { Text(label) }
            }
            is SettingsActionPresentation.Icon -> {
                val icon = if (presentation == SettingsActionPresentation.Icon.Reset) ToolWindowIcon.Refresh else ToolWindowIcon.Close
                IconButton(onClick, Modifier.size(36.dp).kodexFocusRing(CircleShape, enabled), enabled = enabled) {
                    Icon(icon.vector, label, Modifier.size(18.dp), tint = if (enabled && role == UiActionRole.Destructive) {
                        MaterialTheme.colorScheme.error
                    } else LocalContentColor.current)
                }
            }
        }
    }
}
