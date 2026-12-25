package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import io.github.stream29.kodex.app.ui.compose.EditorDropdownMenu as DropdownMenu
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.app.web.renderer.ui.LocalInlineUiActions
import io.github.stream29.kodex.app.web.renderer.ui.LocalSettingsHeadingLevel
import io.github.stream29.kodex.app.web.renderer.ui.LocalSettingsInModal
import io.github.stream29.kodex.app.web.renderer.ui.SettingsHeadingLevel
import io.github.stream29.kodex.frontend.component.widgets.ui.UiAction
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActionRole
import io.github.stream29.kodex.frontend.component.widgets.ui.UiBadgeTone
import io.github.stream29.kodex.frontend.component.widgets.ui.UiChoiceOption
import io.github.stream29.kodex.frontend.component.widgets.ui.UiText
import io.github.stream29.kodex.frontend.component.widgets.ui.UiTextRole
import io.github.stream29.kodex.frontend.component.widgets.ui.UiTextInput
import io.github.stream29.kodex.cli.settings.PasswordSettingsRenderer

@Composable
internal fun rememberComposeSettingsRenderer(): PasswordSettingsRenderer = remember { ComposeSettingsRenderer() }

private class ComposeSettingsRenderer : PasswordSettingsRenderer {
    override fun choiceTriggerText(label: String): String = label.lineSequence().take(2).joinToString("\n")

    @Composable
    override fun Section(title: String, content: @Composable () -> Unit) {
        val colors = MaterialTheme.colorScheme
        val isSubsection = LocalSettingsHeadingLevel.current == SettingsHeadingLevel.SubsectionTitle
        Column(
            Modifier.fillMaxWidth().padding(bottom = if (isSubsection) 4.dp else 6.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                title,
                style = if (isSubsection) {
                    MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold)
                } else {
                    MaterialTheme.typography.titleMedium
                },
                color = if (isSubsection) colors.onSurfaceVariant else colors.primary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            CompositionLocalProvider(LocalSettingsHeadingLevel provides SettingsHeadingLevel.SubsectionTitle) {
                content()
            }
            if (!isSubsection) {
                HorizontalDivider(
                    modifier = Modifier.padding(top = 6.dp),
                    color = colors.outlineVariant.copy(alpha = 0.5f),
                )
            }
        }
    }

    @Composable
    override fun SectionHeader(title: String, actions: @Composable () -> Unit) {
        val colors = MaterialTheme.colorScheme
        val isSubsection = LocalSettingsHeadingLevel.current == SettingsHeadingLevel.SubsectionTitle
        Row(
            Modifier.fillMaxWidth().padding(top = if (isSubsection) 6.dp else 0.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                title,
                modifier = Modifier.weight(1f),
                style = if (isSubsection) {
                    MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold)
                } else {
                    MaterialTheme.typography.titleMedium
                },
                color = if (isSubsection) colors.onSurfaceVariant else colors.primary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                actions()
            }
        }
    }

    @Composable
    override fun Entry(label: String, enabled: Boolean, onClick: () -> Unit) {
        CompactTextButton(onClick = onClick, modifier = Modifier.fillMaxWidth(), enabled = enabled) {
            Text(label, Modifier.weight(1f))
        }
    }

    @Composable
    override fun Entry(
        label: String,
        supportingText: String?,
        trailingText: String?,
        enabled: Boolean,
        onClick: () -> Unit,
    ) {
        Entry(
            label = label,
            supportingText = supportingText,
            trailingText = trailingText,
            enabled = enabled,
            autoFocus = false,
            onClick = onClick,
        )
    }

    @Composable
    override fun Entry(
        label: String,
        supportingText: String?,
        trailingText: String?,
        enabled: Boolean,
        autoFocus: Boolean,
        onClick: () -> Unit,
    ) {
        Entry(
            label = label,
            supportingText = supportingText,
            trailingText = trailingText,
            trailingTone = UiBadgeTone.Neutral,
            enabled = enabled,
            autoFocus = autoFocus,
            trailingActions = null,
            onClick = onClick,
        )
    }

    @Composable
    override fun Entry(
        label: String,
        supportingText: String?,
        trailingText: String?,
        trailingTone: UiBadgeTone,
        enabled: Boolean,
        autoFocus: Boolean,
        trailingActions: (@Composable () -> Unit)?,
        onClick: () -> Unit,
    ) {
        val admitted by rememberUpdatedState(enabled)
        val invoke by rememberUpdatedState(onClick)
        val focusModifier = rememberInitialFocusModifier(autoFocus, enabled)
        val colors = MaterialTheme.colorScheme
        val containerColor = if (LocalSettingsInModal.current) {
            colors.surfaceContainerLow
        } else {
            colors.surfaceContainer
        }
        val (badgeContainer, badgeContent, dotColor) = when (trailingTone) {
            UiBadgeTone.Neutral -> Triple(colors.surfaceContainerHigh, colors.onSurfaceVariant, null)
            UiBadgeTone.Positive -> Triple(colors.primaryContainer.copy(alpha = 0.65f), colors.onPrimaryContainer, colors.primary)
            UiBadgeTone.Warning -> Triple(colors.tertiaryContainer.copy(alpha = 0.8f), colors.onTertiaryContainer, colors.tertiary)
            UiBadgeTone.Error -> Triple(colors.errorContainer.copy(alpha = 0.8f), colors.onErrorContainer, colors.error)
        }
        @Composable
        fun PrimaryContent(modifier: Modifier = Modifier) {
            Column(
                modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (dotColor != null) {
                        Box(
                            Modifier
                                .size(7.dp)
                                .background(dotColor, CircleShape),
                        )
                    }
                    Text(
                        label,
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.titleSmall,
                        color = if (enabled) colors.onSurface else colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    trailingText?.let { status ->
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = badgeContainer,
                        ) {
                            Text(
                                status,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                style = MaterialTheme.typography.labelMedium,
                                color = badgeContent,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                supportingText?.let { description ->
                    Text(
                        description,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        if (trailingActions == null) {
            val (focus, border) = kodexFocusBorder(
                enabled, idleBorder = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.6f)),
            )
            Surface(
                onClick = { if (admitted) invoke() },
                modifier = focusModifier.then(focus).fillMaxWidth().semantics { role = Role.Button },
                enabled = enabled,
                shape = RoundedCornerShape(6.dp),
                color = containerColor,
                border = border,
            ) {
                PrimaryContent()
            }
        } else {
            val rowShape = RoundedCornerShape(6.dp)
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = rowShape,
                color = containerColor,
                border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.6f)),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        focusModifier
                            .weight(1f)
                            .clip(rowShape)
                            .kodexFocusRing(rowShape, enabled)
                            .clickable(enabled = enabled, role = Role.Button) { if (admitted) invoke() },
                    ) {
                        PrimaryContent()
                    }
                    Row(
                        Modifier.padding(end = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CompositionLocalProvider(LocalInlineUiActions provides true) {
                            trailingActions()
                        }
                    }
                }
            }
        }
    }

    @Composable
    override fun Item(label: String, supportingText: String?, enabled: Boolean, content: @Composable () -> Unit) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val availableWidth = maxWidth
                if (availableWidth < 480.dp) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(label, style = MaterialTheme.typography.bodyMedium,
                            color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            CompositionLocalProvider(LocalInlineUiActions provides true) {
                                content()
                            }
                        }
                    }
                } else {
                    Row(
                        Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                            color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        FlowRow(
                            Modifier.widthIn(max = availableWidth * 0.6f),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            CompositionLocalProvider(LocalInlineUiActions provides true) {
                                content()
                            }
                        }
                    }
                }
            }
            supportingText?.let { UiText(it, UiTextRole.Supporting) }
        }
    }

    @Composable
    override fun Action(
        label: String, onClick: () -> Unit, enabled: Boolean, autoFocus: Boolean, role: UiActionRole,
    ) {
        UiAction(label, onClick, enabled, autoFocus, role)
    }

    @Composable
    override fun ActionMenu(
        menuKey: String,
        label: String,
        options: List<UiChoiceOption>,
        onSelect: (String) -> Unit,
        enabled: Boolean,
        role: UiActionRole,
    ) {
        key(menuKey) {
            var expanded by remember { mutableStateOf(false) }
            var mounted by remember { mutableStateOf(true) }
            val currentOptions by rememberUpdatedState(options)
            val currentEnabled by rememberUpdatedState(enabled)
            val currentSelect by rememberUpdatedState(onSelect)
            DisposableEffect(Unit) { onDispose { mounted = false } }
            val hasSelectable = options.any { it.enabled }
            LaunchedEffect(enabled, hasSelectable) { if (!enabled || !hasSelectable) expanded = false }
            val colors = MaterialTheme.colorScheme
            val containerColor = when (role) {
                UiActionRole.Primary -> colors.primary
                UiActionRole.Secondary -> colors.secondaryContainer
                UiActionRole.Destructive -> Color.Transparent
                UiActionRole.Normal -> Color.Transparent
            }
            val contentColor = when (role) {
                UiActionRole.Primary -> colors.onPrimary
                UiActionRole.Secondary -> colors.onSecondaryContainer
                UiActionRole.Destructive -> colors.error
                UiActionRole.Normal -> colors.primary
            }
            Box {
                CompactTextButton(
                    onClick = { expanded = true },
                    enabled = enabled && hasSelectable,
                    shape = RoundedCornerShape(6.dp),
                    colors = ButtonDefaults.textButtonColors(
                        containerColor = containerColor,
                        contentColor = contentColor,
                        disabledContainerColor = containerColor.copy(alpha = 0.5f),
                        disabledContentColor = colors.onSurfaceVariant,
                    ),
                    contentPadding = PaddingValues(start = 12.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                    modifier = Modifier.semantics { contentDescription = label },
                ) {
                    Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge)
                    Spacer(Modifier.width(4.dp))
                    Icon(
                        ToolWindowIcon.ChevronDown.vector,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                }
                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    val firstFocusable = options.firstOrNull { it.enabled }
                    options.forEach { option ->
                        key(option.key) {
                            CompactChoiceMenuItem(
                                label = option.label,
                                selected = false,
                                autoFocus = option.key == firstFocusable?.key,
                                enabled = enabled && expanded && option.enabled,
                                onClick = {
                                    if (mounted && expanded && currentEnabled &&
                                        currentOptions.any { it.key == option.key && it.enabled }) {
                                        expanded = false
                                        currentSelect(option.key)
                                    }
                                },
                                modifier = Modifier.semantics {
                                    contentDescription = "$label: ${option.label}"
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    @Composable
    override fun StagingBanner(
        message: String,
        actions: @Composable () -> Unit,
    ) {
        val colors = MaterialTheme.colorScheme
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(8.dp),
            color = colors.primaryContainer.copy(alpha = 0.26f),
            border = BorderStroke(1.dp, colors.primary.copy(alpha = 0.42f)),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    message,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurface,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CompositionLocalProvider(LocalInlineUiActions provides true) {
                        actions()
                    }
                }
            }
        }
    }

    @Composable
    override fun Toggle(label: String, checked: Boolean, onChange: (Boolean) -> Unit, enabled: Boolean, supportingText: String?) {
        val admitted by rememberUpdatedState(enabled)
        val invoke by rememberUpdatedState(onChange)
        val hasSupporting = !supportingText.isNullOrBlank()
        Row(
            Modifier.fillMaxWidth().heightIn(min = 32.dp)
                .kodexFocusRing(MaterialTheme.shapes.extraSmall, enabled)
                .toggleable(
                    value = checked,
                    enabled = enabled,
                    role = Role.Checkbox,
                    onValueChange = { if (admitted) invoke(it) },
                )
                .padding(vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = if (hasSupporting) Alignment.Top else Alignment.CenterVertically,
        ) {
            Box(Modifier.heightIn(min = 24.dp), contentAlignment = Alignment.Center) {
                CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 24.dp) {
                    Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
                }
            }
            Column(
                Modifier.weight(1f).padding(top = if (hasSupporting) 2.dp else 0.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    label,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!supportingText.isNullOrBlank()) {
                    Text(
                        supportingText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }

    @Composable
    override fun InlineToggle(
        label: String, contentDescription: String, checked: Boolean, onChange: (Boolean) -> Unit, enabled: Boolean,
    ) {
        val admitted by rememberUpdatedState(enabled)
        val invoke by rememberUpdatedState(onChange)
        Row(
            Modifier.heightIn(min = 32.dp)
                .kodexFocusRing(MaterialTheme.shapes.extraSmall, enabled)
                .toggleable(checked, enabled = enabled, role = Role.Checkbox, onValueChange = { if (admitted) invoke(it) })
                .semantics { this.contentDescription = contentDescription },
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 32.dp) {
                Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
            }
            Text(
                label, style = MaterialTheme.typography.bodyMedium,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    @Composable
    override fun TextField(
        token: Any,
        label: String,
        value: String,
        autoFocus: Boolean,
        onChange: (String) -> Unit,
    ) {
        TextField(token, label, value, autoFocus, enabled = true, onSubmit = {}, onChange = onChange)
    }

    @Composable
    override fun TextField(
        token: Any,
        label: String,
        value: String,
        autoFocus: Boolean,
        enabled: Boolean,
        onSubmit: () -> Unit,
        onChange: (String) -> Unit,
    ) {
        key(token) {
            UiTextInput(
                text = value,
                onChange = onChange,
                label = label,
                enabled = enabled,
                autoFocus = autoFocus,
                onSubmit = onSubmit,
            )
        }
    }

    @Composable
    override fun PasswordField(token: Any, label: String, value: String, onChange: (String) -> Unit) {
        PasswordField(token, label, value, autoFocus = false, onChange = onChange)
    }

    @Composable
    override fun PasswordField(token: Any, label: String, value: String, autoFocus: Boolean, onChange: (String) -> Unit) {
        key(token, label) { BrowserPasswordField(label, value, autoFocus = autoFocus, readOnly = false, onChange = onChange) }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    override fun Choice(
        fieldKey: String,
        label: String,
        options: List<UiChoiceOption>,
        selectedKey: String,
        onSelect: (String) -> Unit,
        enabled: Boolean,
        supportingText: String?,
    ) {
        key(fieldKey) {
            var expanded by remember { mutableStateOf(false) }
            var mounted by remember { mutableStateOf(true) }
            val currentOptions by rememberUpdatedState(options)
            val currentEnabled by rememberUpdatedState(enabled)
            val currentSelect by rememberUpdatedState(onSelect)
            DisposableEffect(Unit) { onDispose { mounted = false } }
            val selected = options.firstOrNull { it.key == selectedKey }?.label ?: selectedKey
            LaunchedEffect(enabled, options.isEmpty()) { if (!enabled || options.isEmpty()) expanded = false }
            Item(label, supportingText, enabled) {
                val menu: @Composable ColumnScope.() -> Unit = {
                    val firstFocusable = options.firstOrNull { it.enabled && it.key == selectedKey }
                        ?: options.firstOrNull { it.enabled }
                    options.forEach { option ->
                        key(option.key) {
                            CompactChoiceMenuItem(
                                label = option.label,
                                selected = option.key == selectedKey,
                                autoFocus = option.key == firstFocusable?.key,
                                enabled = enabled && expanded && option.enabled,
                                onClick = {
                                    if (mounted && expanded && currentEnabled &&
                                        currentOptions.any { it.key == option.key && it.enabled }) {
                                        expanded = false
                                        currentSelect(option.key)
                                    }
                                },
                                modifier = Modifier.semantics { contentDescription = "$label: ${option.label}" },
                            )
                        }
                    }
                }
                if (fieldKey.startsWith("shared:")) {
                    val canOpen = enabled && options.isNotEmpty()
                    ExposedDropdownMenuBox(
                        expanded = expanded,
                        onExpandedChange = { expanded = canOpen && it },
                        modifier = Modifier.width(264.dp),
                    ) {
                        OutlinedTextField(
                            value = selected, onValueChange = {}, readOnly = true, enabled = canOpen,
                            singleLine = true, shape = RoundedCornerShape(4.dp),
                            modifier = Modifier.fillMaxWidth()
                                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable, enabled = canOpen)
                                .semantics { contentDescription = "$label: $selected" },
                            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
                        )
                        DropdownMenu(
                            expanded = expanded, onDismissRequest = { expanded = false },
                            modifier = Modifier.exposedDropdownSize(), content = menu,
                        )
                    }
                    return@Item
                }
                Box {
                    val colors = MaterialTheme.colorScheme
                    val inModal = LocalSettingsInModal.current
                    val containerColor = if (inModal) colors.surfaceContainerLow else colors.surfaceContainer
                    val borderColor = if (inModal) {
                        colors.outline.copy(alpha = if (enabled) 0.7f else 0.35f)
                    } else {
                        colors.outlineVariant.copy(alpha = if (enabled) 0.85f else 0.45f)
                    }
                    CompactTextButton(
                        onClick = { expanded = true }, enabled = enabled && options.isNotEmpty(),
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(1.dp, borderColor),
                        colors = ButtonDefaults.textButtonColors(
                            containerColor = containerColor,
                            contentColor = colors.onSurface,
                            disabledContainerColor = containerColor.copy(alpha = 0.6f),
                            disabledContentColor = colors.onSurfaceVariant,
                        ),
                        contentPadding = PaddingValues(start = 12.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                        modifier = Modifier.semantics { contentDescription = "$label: $selected" },
                    ) {
                        Text(selected, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                        Spacer(Modifier.width(6.dp))
                        Icon(
                            ToolWindowIcon.ChevronDown.vector,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = colors.onSurfaceVariant,
                        )
                    }
                    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }, content = menu)
                }
            }
        }
    }
}
