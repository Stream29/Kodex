package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuEntry
import io.github.stream29.kodex.app.settings.contract.SharedDirectoryItem
import io.github.stream29.kodex.app.settings.contract.SharedPreferenceCascadeField
import io.github.stream29.kodex.app.settings.contract.SharedPreferenceField
import io.github.stream29.kodex.app.settings.contract.SharedPreferenceWorkspaceField
import io.github.stream29.kodex.app.ui.browser.browserMonospaceFontFamily
import io.github.stream29.kodex.app.web.renderer.ui.BrowserUiSplitActions
import io.github.stream29.kodex.app.web.renderer.ui.LocalSettingsInModal
import io.github.stream29.kodex.cli.settings.*
import io.github.stream29.kodex.frontend.component.widgets.ui.*
import kotlinx.coroutines.launch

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
    override fun IdentityHero(
        scope: SettingsScope, name: String, details: List<String>, badge: String, actions: @Composable () -> Unit,
    ) {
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
                details.filter(String::isNotBlank).forEach { detail ->
                    KodexSelectionContainer {
                        Text(detail, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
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

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    override fun SharedCascade(
        scope: SettingsScope,
        field: SharedPreferenceCascadeField,
        entries: List<RuntimeMenuEntry>,
        enabled: Boolean,
        onReset: () -> Unit,
    ) {
        val personal = scope == SettingsScope.User
        val colors = MaterialTheme.colorScheme
        val settings = LocalSettingsVisualScope.current
        var expanded by remember { mutableStateOf(false) }
        val owner = remember(scope, field) { Any() }
        val triggerFocus = remember { FocusRequester() }
        val coroutineScope = rememberCoroutineScope()
        val canOpen = enabled && entries.isNotEmpty()
        val available by rememberUpdatedState(canOpen)
        LaunchedEffect(canOpen) { if (!canOpen) expanded = false }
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
                    field.source?.let { source ->
                        UiText(if (field.isOverridden) "$source resource" else "Inherited from $source", UiTextRole.Supporting)
                    }
                }
                val inModal = LocalSettingsInModal.current
                val containerColor = when {
                    field.warning -> colors.errorContainer.copy(alpha = 0.45f)
                    settings -> Color.Transparent
                    inModal -> colors.surfaceContainerLow
                    else -> colors.surfaceContainer
                }
                val borderColor = when {
                    field.warning -> colors.error.copy(alpha = if (canOpen) 0.7f else 0.35f)
                    settings -> if (canOpen) colors.outline else colors.onSurface.copy(alpha = 0.12f)
                    inModal -> colors.outline.copy(alpha = if (enabled) 0.7f else 0.35f)
                    else -> colors.outlineVariant.copy(alpha = if (enabled) 0.85f else 0.45f)
                }
                val anchor = if (settings) Modifier.fillMaxWidth().height(44.dp) else Modifier.fillMaxWidth()
                Box(Modifier.width(width)) {
                    CompactTextButton(
                        onClick = { expanded = true },
                        enabled = canOpen,
                        shape = RoundedCornerShape(if (settings) 4.dp else 8.dp),
                        border = BorderStroke(1.dp, borderColor),
                        colors = ButtonDefaults.textButtonColors(
                            containerColor = containerColor,
                            contentColor = when {
                                field.warning -> colors.onErrorContainer
                                !field.isOverridden -> colors.onSurfaceVariant
                                else -> colors.onSurface
                            },
                            disabledContainerColor = if (field.warning) {
                                colors.errorContainer.copy(alpha = 0.45f)
                            } else {
                                containerColor.copy(alpha = 0.6f)
                            },
                            disabledContentColor = if (field.warning) colors.onErrorContainer else colors.onSurfaceVariant,
                        ),
                        contentPadding = if (settings) PaddingValues(start = 12.dp, end = 8.dp)
                        else PaddingValues(start = 12.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                        modifier = anchor.focusRequester(triggerFocus).semantics {
                            contentDescription = "${field.label}: ${field.triggerLabel}"
                            if (settings) stateDescription = if (expanded) "Expanded" else "Collapsed"
                        },
                    ) {
                        Text(
                            field.triggerLabel,
                            Modifier.weight(1f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Spacer(Modifier.width(6.dp))
                        if (settings) ExposedDropdownMenuDefaults.TrailingIcon(expanded) else Icon(
                            ToolWindowIcon.ChevronDown.vector,
                            null,
                            Modifier.size(16.dp),
                            tint = if (field.warning) colors.onErrorContainer else colors.onSurfaceVariant,
                        )
                    }
                    RuntimeCascadeMenu(
                        owner = owner,
                        field = field.label,
                        roots = entries,
                        enabled = enabled,
                        expanded = expanded,
                        onDismiss = { expanded = false },
                        restoreTriggerFocus = {
                            coroutineScope.launch {
                                // Let the underlying DOM editor finish its ordinary overlay restoration
                                // before taking focus for the menu's explicit keyboard return target.
                                withFrameNanos { }
                                withFrameNanos { }
                                if (available && !expanded) {
                                    try { triggerFocus.requestFocus() } catch (_: IllegalStateException) { }
                                }
                            }
                        },
                    )
                }
                if (reset) Action("Reset ${field.label}", SettingsActionPresentation.Icon.Reset, UiActionRole.Normal, enabled, onReset)
                else if (slot > 0.dp) Spacer(Modifier.width(slot))
            }
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    override fun SharedWorkspace(
        scope: SettingsScope,
        field: SharedPreferenceWorkspaceField,
        enabled: Boolean,
        canBrowse: Boolean,
        onSelectDefault: () -> Unit,
        onSelectUnset: () -> Unit,
        onBrowse: () -> Unit,
        onReset: () -> Unit,
    ) {
        val personal = scope == SettingsScope.User
        val colors = MaterialTheme.colorScheme
        val settings = LocalSettingsVisualScope.current
        var expanded by remember { mutableStateOf(false) }
        var mounted by remember { mutableStateOf(true) }
        val currentEnabled by rememberUpdatedState(enabled)
        val currentCanBrowse by rememberUpdatedState(canBrowse)
        val currentSelectDefault by rememberUpdatedState(onSelectDefault)
        val currentSelectUnset by rememberUpdatedState(onSelectUnset)
        val currentBrowse by rememberUpdatedState(onBrowse)
        DisposableEffect(Unit) { onDispose { mounted = false } }
        LaunchedEffect(enabled) { if (!enabled) expanded = false }
        val stripe = if (personal && field.isOverridden) Modifier.drawBehind {
            drawRect(colors.primary, size = Size(3.dp.toPx(), size.height))
        } else Modifier
        val supportingParts = buildList {
            field.source?.let { source ->
                add(if (field.isOverridden) "$source resource" else "Inherited from $source")
            }
            field.statusLabel?.let(::add)
        }
        BoxWithConstraints(Modifier.fillMaxWidth().then(stripe).padding(start = if (personal) 12.dp else 0.dp)) {
            val stacked = LocalCompactSettings.current || maxWidth < 480.dp
            val reset = personal && field.canReset
            val slot = if (personal && (!stacked || reset)) 36.dp else 0.dp
            val width = if (stacked) (maxWidth - slot).coerceAtLeast(1.dp) else 264.dp
            FlowRow(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                Column(if (stacked) Modifier.fillMaxWidth() else Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(field.label, style = MaterialTheme.typography.bodyLarge)
                    if (supportingParts.isNotEmpty()) {
                        UiText(
                            supportingParts.joinToString(" · "),
                            if (field.warning) UiTextRole.Error else UiTextRole.Supporting,
                        )
                    }
                }
                val inModal = LocalSettingsInModal.current
                val containerColor = when {
                    field.warning -> colors.errorContainer.copy(alpha = 0.45f)
                    settings -> Color.Transparent
                    inModal -> colors.surfaceContainerLow
                    else -> colors.surfaceContainer
                }
                val borderColor = when {
                    field.warning -> colors.error.copy(alpha = if (enabled) 0.7f else 0.35f)
                    settings -> if (enabled) colors.outline else colors.onSurface.copy(alpha = 0.12f)
                    inModal -> colors.outline.copy(alpha = if (enabled) 0.7f else 0.35f)
                    else -> colors.outlineVariant.copy(alpha = if (enabled) 0.85f else 0.45f)
                }
                val anchor = if (settings) Modifier.fillMaxWidth().height(44.dp) else Modifier.fillMaxWidth()
                Box(Modifier.width(width)) {
                    CompactTextButton(
                        onClick = { expanded = true },
                        enabled = enabled,
                        shape = RoundedCornerShape(if (settings) 4.dp else 8.dp),
                        border = BorderStroke(1.dp, borderColor),
                        colors = ButtonDefaults.textButtonColors(
                            containerColor = containerColor,
                            contentColor = when {
                                field.warning -> colors.onErrorContainer
                                !field.isOverridden -> colors.onSurfaceVariant
                                else -> colors.onSurface
                            },
                            disabledContainerColor = if (field.warning) {
                                colors.errorContainer.copy(alpha = 0.45f)
                            } else {
                                containerColor.copy(alpha = 0.6f)
                            },
                            disabledContentColor = if (field.warning) colors.onErrorContainer else colors.onSurfaceVariant,
                        ),
                        contentPadding = if (settings) PaddingValues(start = 12.dp, end = 8.dp)
                        else PaddingValues(start = 12.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                        modifier = anchor.semantics {
                            contentDescription = "${field.label}: ${field.triggerLabel}"
                            if (settings) stateDescription = if (expanded) "Expanded" else "Collapsed"
                        },
                    ) {
                        Text(
                            field.triggerLabel,
                            Modifier.weight(1f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Spacer(Modifier.width(6.dp))
                        if (settings) ExposedDropdownMenuDefaults.TrailingIcon(expanded) else Icon(
                            ToolWindowIcon.ChevronDown.vector,
                            null,
                            Modifier.size(16.dp),
                            tint = if (field.warning) colors.onErrorContainer else colors.onSurfaceVariant,
                        )
                    }
                    EditorDropdownMenu(
                        expanded = expanded,
                        onDismissRequest = { expanded = false },
                        modifier = Modifier.width(width),
                    ) {
                        CompactChoiceMenuItem(
                            label = field.defaultLabel,
                            selected = field.isDefaultSelected,
                            autoFocus = field.isDefaultSelected,
                            enabled = enabled && expanded,
                            onClick = {
                                if (mounted && expanded && currentEnabled) {
                                    expanded = false
                                    currentSelectDefault()
                                }
                            },
                            modifier = Modifier.semantics { contentDescription = "${field.label}: ${field.defaultLabel}" },
                        )
                        CompactChoiceMenuItem(
                            label = "Unset",
                            selected = field.isUnsetSelected,
                            autoFocus = field.isUnsetSelected,
                            enabled = enabled && expanded,
                            onClick = {
                                if (mounted && expanded && currentEnabled) {
                                    expanded = false
                                    currentSelectUnset()
                                }
                            },
                            modifier = Modifier.semantics { contentDescription = "${field.label}: Unset" },
                        )
                        field.selectedWorkspaceLabel?.let { currentLabel ->
                            CompactChoiceMenuItem(
                                label = currentLabel,
                                selected = true,
                                autoFocus = false,
                                enabled = false,
                                onClick = {},
                                modifier = Modifier.semantics { contentDescription = "${field.label}: $currentLabel" },
                            )
                        }
                        CompactChoiceMenuItem(
                            label = "Choose workspace…",
                            selected = false,
                            autoFocus = !field.isDefaultSelected && !field.isUnsetSelected && canBrowse,
                            enabled = canBrowse && expanded,
                            onClick = {
                                if (mounted && expanded && currentCanBrowse) {
                                    expanded = false
                                    currentBrowse()
                                }
                            },
                            modifier = Modifier.semantics { contentDescription = "${field.label}: Choose workspace" },
                        )
                    }
                }
                if (reset) Action("Reset ${field.label}", SettingsActionPresentation.Icon.Reset, UiActionRole.Normal, enabled, onReset)
                else if (slot > 0.dp) Spacer(Modifier.width(slot))
            }
        }
    }

    @Composable
    override fun DirectoryList(items: List<SharedDirectoryItem>, actions: @Composable (SharedDirectoryItem) -> Unit) {
        if (items.isEmpty()) return
        val colors = MaterialTheme.colorScheme
        Column(Modifier.fillMaxWidth().background(colors.surfaceContainerLow, RoundedCornerShape(12.dp))) {
            for (item in items) key(item.value) {
                Row(
                    Modifier.fillMaxWidth().padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        ToolWindowIcon.Folder.vector,
                        null,
                        Modifier.size(20.dp),
                        tint = if (item.unavailable) colors.error else colors.onSurfaceVariant,
                    )
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        KodexSelectionContainer {
                            Text(
                                item.displayLabel,
                                fontFamily = browserMonospaceFontFamily(),
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (item.unavailable) colors.error else LocalContentColor.current,
                                textDecoration = if (item.rejected) TextDecoration.LineThrough else null,
                            )
                        }
                        item.statusLabel?.let { status ->
                            UiText(status, if (item.unavailable) UiTextRole.Error else UiTextRole.Supporting)
                        }
                    }
                    actions(item)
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
