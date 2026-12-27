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
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.app.web.renderer.ui.BrowserUiSplitActions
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
        val settings = LocalSettingsVisualScope.current
        val isSubsection = LocalSettingsHeadingLevel.current == SettingsHeadingLevel.SubsectionTitle
        Column(
            Modifier.fillMaxWidth().padding(bottom = if (settings) 8.dp else if (isSubsection) 4.dp else 6.dp),
            verticalArrangement = Arrangement.spacedBy(if (settings) 12.dp else 8.dp),
        ) {
            Text(
                title,
                style = if (isSubsection) {
                    MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold)
                } else {
                    MaterialTheme.typography.titleMedium
                },
                color = if (isSubsection && !settings) colors.onSurfaceVariant else colors.primary,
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
        val settings = LocalSettingsVisualScope.current
        val header = Modifier.fillMaxWidth().padding(top = if (isSubsection) 6.dp else 0.dp)
        val heading: @Composable (Modifier) -> Unit = { modifier ->
            Text(
                title,
                modifier = modifier,
                style = if (isSubsection) {
                    MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold)
                } else {
                    MaterialTheme.typography.titleMedium
                },
                color = if (isSubsection && !settings) colors.onSurfaceVariant else colors.primary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (settings) {
            Box(header) { BrowserUiSplitActions(leading = { heading(Modifier) }, trailing = actions) }
            return
        }
        Row(
            header,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            heading(Modifier.weight(1f))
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
        if (LocalSettingsVisualScope.current) {
            Entry(label, null, null, enabled, onClick)
            return
        }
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
        val settings = LocalSettingsVisualScope.current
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
        val supporting: (@Composable () -> Unit)? = if (supportingText == null) null else {
            {
                Text(
                    supportingText, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        @Composable
        fun PrimaryContent() {
            Column(
                if (settings) Modifier else Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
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
                if (!settings) supporting?.invoke()
            }
        }
        if (settings) {
            @Composable
            fun ResourceRow(modifier: Modifier) {
                ListItem(
                    headlineContent = { PrimaryContent() }, supportingContent = supporting,
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = modifier.then(focusModifier)
                        .kodexFocusRing(MaterialTheme.shapes.extraSmall, enabled)
                        .clickable(enabled = enabled, role = Role.Button) { if (admitted) invoke() },
                )
            }
            if (trailingActions == null) {
                ResourceRow(Modifier.fillMaxWidth())
            } else {
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val stacked = maxWidth < 520.dp
                    FlowRow(
                        Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        ResourceRow(if (stacked) Modifier.fillMaxWidth() else Modifier.weight(1f))
                        CompositionLocalProvider(LocalInlineUiActions provides true) { trailingActions() }
                    }
                }
            }
            return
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
        val settings = LocalSettingsVisualScope.current
        val labelStyle = if (settings) MaterialTheme.typography.bodyLarge else MaterialTheme.typography.bodyMedium
        Column(Modifier.fillMaxWidth().padding(vertical = if (settings) 6.dp else 0.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val availableWidth = maxWidth
                if (availableWidth < 480.dp) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(label, style = labelStyle,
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
                            label, modifier = Modifier.weight(1f), style = labelStyle,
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
            val settings = LocalSettingsVisualScope.current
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
                    shape = if (settings) CircleShape else RoundedCornerShape(6.dp),
                    border = if (settings && role == UiActionRole.Destructive) {
                        BorderStroke(1.dp, colors.error.copy(alpha = if (enabled && hasSelectable) 1f else 0.38f))
                    } else null,
                    focusTone = when {
                        settings && role == UiActionRole.Primary -> FocusRingTone.OnPrimary
                        settings && role == UiActionRole.Destructive -> FocusRingTone.Error
                        else -> FocusRingTone.Primary
                    },
                    colors = ButtonDefaults.textButtonColors(
                        containerColor = containerColor,
                        contentColor = contentColor,
                        disabledContainerColor = containerColor.copy(alpha = 0.5f),
                        disabledContentColor = colors.onSurfaceVariant,
                    ),
                    contentPadding = PaddingValues(start = 12.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                    modifier = (if (settings) Modifier.height(40.dp) else Modifier).semantics { contentDescription = label },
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
        if (LocalSettingsVisualScope.current) {
            SettingsSwitch(label, null, checked, onChange, enabled, supportingText)
            return
        }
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
        if (LocalSettingsVisualScope.current) {
            SettingsSwitch(label, contentDescription, checked, onChange, enabled, null)
            return
        }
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
    private fun SettingsSwitch(
        label: String, description: String?, checked: Boolean, onChange: (Boolean) -> Unit, enabled: Boolean,
        supportingText: String?,
    ) {
        val admitted by rememberUpdatedState(enabled)
        val invoke by rememberUpdatedState(onChange)
        val inline = description != null
        Row(
            (if (description != null) Modifier.semantics { contentDescription = description } else Modifier.fillMaxWidth())
                .heightIn(min = if (inline) 48.dp else 56.dp)
                .kodexFocusRing(MaterialTheme.shapes.extraSmall, enabled)
                .toggleable(checked, enabled = enabled, role = Role.Switch) { if (admitted) invoke(it) },
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f, fill = !inline)) {
                Text(
                    label, style = if (inline) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge,
                    color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!supportingText.isNullOrBlank()) UiText(supportingText, UiTextRole.Supporting)
            }
            Switch(
                checked = checked, onCheckedChange = null, enabled = enabled,
                thumbContent = if (!checked) null else {
                    { Icon(ToolWindowIcon.Check.vector, null, Modifier.size(16.dp)) }
                },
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
    override fun PasswordField(
        token: Any, label: String, value: String, autoFocus: Boolean,
        readOnly: Boolean, isReadOnly: () -> Boolean, onChange: (String) -> Unit,
    ) {
        key(token, label) { BrowserPasswordField(label, value, autoFocus, readOnly, isReadOnly, onChange) }
    }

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
            Item(label, supportingText, enabled) {
                SettingsChoiceButton(label, options, selectedKey, onSelect, enabled, null)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsChoiceButton(
    label: String, options: List<UiChoiceOption>, selectedKey: String, onSelect: (String) -> Unit,
    enabled: Boolean, sharedWidth: Dp?,
) {
    var expanded by remember { mutableStateOf(false) }
    var mounted by remember { mutableStateOf(true) }
    val currentOptions by rememberUpdatedState(options)
    val currentEnabled by rememberUpdatedState(enabled)
    val currentSelect by rememberUpdatedState(onSelect)
    DisposableEffect(Unit) { onDispose { mounted = false } }
    val selected = options.firstOrNull { it.key == selectedKey }?.label ?: selectedKey
    val canOpen = enabled && options.isNotEmpty()
    LaunchedEffect(canOpen) { if (!canOpen) expanded = false }
    val settings = LocalSettingsVisualScope.current
    val width = if (sharedWidth != null) Modifier.width(sharedWidth) else Modifier
    Box {
        val colors = MaterialTheme.colorScheme
        val inModal = LocalSettingsInModal.current
        val containerColor = when {
            settings -> Color.Transparent
            inModal -> colors.surfaceContainerLow
            else -> colors.surfaceContainer
        }
        val borderColor = when {
            settings -> if (canOpen) colors.outline else colors.onSurface.copy(alpha = 0.12f)
            inModal -> colors.outline.copy(alpha = if (enabled) 0.7f else 0.35f)
            else -> colors.outlineVariant.copy(alpha = if (enabled) 0.85f else 0.45f)
        }
        val anchor = if (settings) width.height(44.dp) else Modifier
        CompactTextButton(
            onClick = { expanded = true }, enabled = canOpen,
            shape = RoundedCornerShape(if (settings) 4.dp else 8.dp),
            border = BorderStroke(1.dp, borderColor),
            colors = ButtonDefaults.textButtonColors(
                containerColor = containerColor,
                contentColor = if (sharedWidth != null && selectedKey == "default") colors.onSurfaceVariant else colors.onSurface,
                disabledContainerColor = containerColor.copy(alpha = 0.6f),
                disabledContentColor = colors.onSurfaceVariant,
            ),
            contentPadding = if (settings) PaddingValues(start = 12.dp, end = 8.dp)
                else PaddingValues(start = 12.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
            modifier = anchor.semantics {
                contentDescription = "$label: $selected"
                if (settings) stateDescription = if (expanded) "Expanded" else "Collapsed"
            },
        ) {
            Text(
                selected, if (settings) Modifier.weight(1f, fill = sharedWidth != null) else Modifier,
                maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium,
            )
            Spacer(Modifier.width(6.dp))
            if (settings) ExposedDropdownMenuDefaults.TrailingIcon(expanded) else Icon(
                ToolWindowIcon.ChevronDown.vector, null, Modifier.size(16.dp), tint = colors.onSurfaceVariant,
            )
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }, modifier = width) {
            val firstFocusable = options.firstOrNull { it.enabled && it.key == selectedKey }
                ?: options.firstOrNull { it.enabled }
            for (option in options) key(option.key) {
                CompactChoiceMenuItem(
                    label = option.label, selected = option.key == selectedKey,
                    autoFocus = option.key == firstFocusable?.key, enabled = enabled && expanded && option.enabled,
                    onClick = {
                        if (mounted && expanded && currentEnabled && currentOptions.any { it.key == option.key && it.enabled }) {
                            expanded = false
                            currentSelect(option.key)
                        }
                    },
                    modifier = Modifier.semantics { contentDescription = "$label: ${option.label}" },
                )
            }
        }
    }
}
