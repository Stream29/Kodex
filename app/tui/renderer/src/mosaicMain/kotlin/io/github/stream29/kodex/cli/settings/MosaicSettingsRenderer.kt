package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.*
import com.jakewharton.mosaic.layout.Placeable
import com.jakewharton.mosaic.layout.background
import com.jakewharton.mosaic.layout.clipToBounds
import com.jakewharton.mosaic.layout.fillMaxWidth
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.BoxScope
import com.jakewharton.mosaic.ui.Color
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Layout
import com.jakewharton.mosaic.ui.Row
import com.jakewharton.mosaic.ui.Text
import com.jakewharton.mosaic.ui.TextStyle
import com.jakewharton.mosaic.ui.UnderlineStyle
import com.jakewharton.mosaic.ui.unit.Constraints
import com.jakewharton.mosaic.ui.unit.constrainHeight
import com.jakewharton.mosaic.ui.unit.constrainWidth
import io.github.stream29.kodex.app.ui.UiActionRole
import io.github.stream29.kodex.app.ui.UiBadgeTone
import io.github.stream29.kodex.app.ui.UiChoiceOption
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.UiTextInput
import io.github.stream29.kodex.app.ui.UiTextRole
import io.github.stream29.kodex.cli.components.EllipsizedText
import io.github.stream29.kodex.cli.components.EllipsizedTextWithTrailingContent
import io.github.stream29.kodex.cli.components.TuiCheckbox
import io.github.stream29.kodex.cli.components.TuiDropdownMenu
import io.github.stream29.kodex.cli.components.TuiDropdownState
import io.github.stream29.kodex.cli.components.TuiDropdownTrigger
import io.github.stream29.kodex.cli.components.TuiInteractionStyle
import io.github.stream29.kodex.cli.components.TuiPopupMenuItem
import io.github.stream29.kodex.cli.components.TuiPressable
import io.github.stream29.kodex.cli.components.TuiTheme
import io.github.stream29.kodex.cli.components.rememberTuiDropdownState
import io.github.stream29.kodex.cli.components.tuiInteractionTextStyle
import io.github.stream29.kodex.cli.history.WrappedHistoryText

/** Retains only field presentation and existing Native anchors; menus remain in the caller's BoxScope. */
internal class MosaicSettingsRenderer(
    private val choices: Map<String, TuiDropdownState> = emptyMap(),
) : PasswordSettingsRenderer {
    private val menus = mutableStateMapOf<String, ChoiceBinding>()

    fun dismissAll() {
        choices.values.forEach(TuiDropdownState::dismiss)
        menus.values.forEach { it.dropdown.dismiss() }
    }

    @Composable
    override fun Section(title: String, content: @Composable () -> Unit) {
        SettingsSection(title = title, content = content)
    }

    @Composable
    override fun SectionHeader(title: String, actions: @Composable () -> Unit) {
        LeadingWithWrappingTrailingRow(
            modifier = Modifier.fillMaxWidth().background(SettingsSectionHeaderBackground),
            leading = {
                EllipsizedText(
                    value = title,
                    color = SettingsForeground,
                    textStyle = TuiTheme.typography.title,
                )
            },
            trailing = actions,
        )
    }

    @Composable
    override fun Item(label: String, supportingText: String?, enabled: Boolean, content: @Composable () -> Unit) {
        SettingsItem(label = label, supportingText = supportingText, enabled = enabled) { content() }
    }

    @Composable
    override fun Entry(label: String, enabled: Boolean, onClick: () -> Unit) {
        SettingsContentButton(label = label, modifier = Modifier.fillMaxWidth(), enabled = enabled, onClick = onClick)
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
        val toneColor = badgeToneColor(trailingTone)
        val badgeTextStyle = if (trailingTone == UiBadgeTone.Neutral) {
            TuiTheme.typography.supporting
        } else {
            TextStyle.Bold
        }
        @Composable
        fun PrimarySurface(isFocused: Boolean, isHovered: Boolean, isPressed: Boolean) {
            val rowBg = if (isFocused) TuiTheme.colorScheme.surfaceContainerHigh else SettingsFieldBackground
            val labelStyle = tuiInteractionTextStyle(
                enabled = enabled,
                hovered = isHovered,
                pressed = isPressed,
                selected = false,
                idleTextStyle = TuiTheme.typography.body,
                interactionStyle = TuiInteractionStyle.PreserveColors,
                focused = isFocused,
            )
            val underline = if (enabled && isFocused) UnderlineStyle.Straight else UnderlineStyle.Unspecified
            val labelColor = if (enabled) SettingsForeground else SettingsSupportingForeground
            Column(modifier = Modifier.fillMaxWidth().background(rowBg)) {
                Row(modifier = Modifier.fillMaxWidth().clipToBounds()) {
                    if (trailingTone != UiBadgeTone.Neutral) {
                        Text(value = "● ", color = toneColor, textStyle = TextStyle.Bold)
                    }
                    EllipsizedTextWithTrailingContent(
                        value = label,
                        modifier = Modifier.weight(1f),
                        color = labelColor,
                        textStyle = labelStyle,
                        underlineStyle = underline,
                    ) {
                        trailingText?.let { status ->
                            Text(
                                value = " $status",
                                color = toneColor,
                                textStyle = badgeTextStyle,
                            )
                        }
                    }
                }
                supportingText?.let { text ->
                    UiText(text, UiTextRole.Supporting, maximumLines = 2)
                }
            }
        }
        if (trailingActions == null) {
            TuiPressable(
                onClick = onClick,
                modifier = Modifier.fillMaxWidth(),
                enabled = enabled,
                autoFocus = autoFocus,
            ) { isFocused, isHovered, isPressed ->
                PrimarySurface(isFocused, isHovered, isPressed)
            }
        } else {
            // Strict TUI invariant: multi-action rows use horizontal siblings, never nested TuiPressable.
            Row(modifier = Modifier.fillMaxWidth().background(SettingsFieldBackground).clipToBounds()) {
                TuiPressable(
                    onClick = onClick,
                    modifier = Modifier.weight(1f),
                    enabled = enabled,
                    autoFocus = autoFocus,
                ) { isFocused, isHovered, isPressed ->
                    PrimarySurface(isFocused, isHovered, isPressed)
                }
                HorizontalSpacedRow(leadingGap = 1, itemGap = 1) {
                    trailingActions()
                }
            }
        }
    }

    @Composable
    override fun Action(
        label: String,
        onClick: () -> Unit,
        enabled: Boolean,
        autoFocus: Boolean,
        role: UiActionRole,
    ) {
        SettingsRoleActionButton(
            label = label,
            role = role,
            enabled = enabled,
            autoFocus = autoFocus,
            onClick = onClick,
        )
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
            val dropdown = choices[menuKey] ?: rememberTuiDropdownState()
            val hasSelectable = options.any { it.enabled }
            val projection = rememberUpdatedState(ChoiceProjection(options, null, onSelect, enabled && hasSelectable))
            val binding = remember(dropdown) { ChoiceBinding(dropdown, projection) }
            DisposableEffect(menuKey, binding) {
                menus[menuKey] = binding
                onDispose {
                    dropdown.dismiss()
                    if (menus[menuKey] === binding) menus.remove(menuKey)
                }
            }
            LaunchedEffect(enabled, hasSelectable) { if (!enabled || !hasSelectable) dropdown.dismiss() }
            val triggerModifier = when (role) {
                UiActionRole.Primary -> Modifier.background(TuiTheme.colorScheme.primary)
                UiActionRole.Secondary -> Modifier.background(TuiTheme.colorScheme.surfaceContainerHighest)
                UiActionRole.Destructive, UiActionRole.Normal -> Modifier
            }
            val triggerColor = when {
                !enabled || !hasSelectable -> TuiTheme.colorScheme.onSurface
                role == UiActionRole.Primary -> TuiTheme.colorScheme.onPrimary
                role == UiActionRole.Destructive -> TuiTheme.colorScheme.error
                else -> TuiTheme.colorScheme.primary
            }
            TuiDropdownTrigger(
                dropdownState = dropdown,
                label = label,
                modifier = triggerModifier,
                color = triggerColor,
                enabled = enabled && hasSelectable,
                interactionStyle = TuiInteractionStyle.PreserveColors,
            )
        }
    }

    @Composable
    override fun StagingBanner(
        message: String,
        actions: @Composable () -> Unit,
    ) {
        LeadingWithWrappingTrailingRow(
            modifier = Modifier.fillMaxWidth().background(TuiTheme.colorScheme.primaryContainer),
            leading = {
                WrappedHistoryText(
                    value = message,
                    color = TuiTheme.colorScheme.onPrimaryContainer,
                    textStyle = TuiTheme.typography.body,
                )
            },
            trailing = actions,
        )
    }

    @Composable
    override fun Toggle(
        label: String,
        checked: Boolean,
        onChange: (Boolean) -> Unit,
        enabled: Boolean,
        supportingText: String?,
    ) {
        SettingsCheckboxItem(
            label, checked, onChange, enabled = enabled, supportingText = supportingText,
        )
    }

    @Composable
    override fun InlineToggle(
        label: String,
        contentDescription: String,
        checked: Boolean,
        onChange: (Boolean) -> Unit,
        enabled: Boolean,
    ) {
        TuiCheckbox(
            label = label,
            checked = checked,
            onCheckedChange = onChange,
            color = SettingsForeground,
            idleTextStyle = TuiTheme.typography.body,
            interactionStyle = TuiInteractionStyle.PreserveColors,
            enabled = enabled,
        )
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
        key(token, label) {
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
        token: Any,
        label: String,
        value: String,
        onChange: (String) -> Unit,
    ) {
        PasswordField(token, label, value, autoFocus = false, onChange = onChange)
    }

    @Composable
    override fun PasswordField(
        token: Any,
        label: String,
        value: String,
        autoFocus: Boolean,
        onChange: (String) -> Unit,
    ) {
        key(token, label) { MosaicPasswordField(label, value, autoFocus = autoFocus, readOnly = false, onChange = onChange) }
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
            val dropdown = choices[fieldKey] ?: rememberTuiDropdownState()
            val projection = rememberUpdatedState(ChoiceProjection(options, selectedKey, onSelect, enabled))
            val binding = remember(dropdown) { ChoiceBinding(dropdown, projection) }
            DisposableEffect(fieldKey, binding) {
                menus[fieldKey] = binding
                onDispose {
                    dropdown.dismiss()
                    if (menus[fieldKey] === binding) menus.remove(fieldKey)
                }
            }
            LaunchedEffect(enabled, options.isEmpty()) { if (!enabled || options.isEmpty()) dropdown.dismiss() }
            val selectedLabel = options.firstOrNull { it.key == selectedKey }?.label ?: selectedKey
            SettingsDropdownField(
                label = label,
                selectedLabel = selectedLabel,
                dropdownState = dropdown,
                enabled = enabled && options.isNotEmpty(),
                supportingText = supportingText,
            )
        }
    }

    @Composable
    fun BoxScope.Menus() {
        menus.values.forEach { binding ->
            key(binding) {
                val projection by binding.projection
                TuiDropdownMenu(
                    dropdownState = binding.dropdown,
                    backgroundColor = PopupMenuBackground,
                ) {
                    projection.options.forEach { option ->
                        TuiPopupMenuItem(
                            key = option.key,
                            selected = projection.selectedKey != null && option.key == projection.selectedKey,
                            enabled = projection.enabled && option.enabled,
                            onClick = {
                                val latest = binding.projection.value
                                if (latest.enabled && latest.options.any { it.key == option.key && it.enabled }) {
                                    latest.onSelect(option.key)
                                }
                            },
                        ) { Text(option.label) }
                    }
                }
            }
        }
    }
}

@Composable
internal fun SettingsRoleActionButton(
    label: String,
    role: UiActionRole,
    enabled: Boolean,
    autoFocus: Boolean,
    onClick: () -> Unit,
) {
    when (role) {
        UiActionRole.Primary -> SettingsPrimaryButton(
            label = label,
            enabled = enabled,
            autoFocus = autoFocus,
            onClick = onClick,
        )
        UiActionRole.Secondary -> SettingsActionButton(
            label = label,
            modifier = Modifier.background(TuiTheme.colorScheme.surfaceContainerHighest),
            enabled = enabled,
            autoFocus = autoFocus,
            onClick = onClick,
        )
        UiActionRole.Destructive -> SettingsDangerButton(
            label = label,
            enabled = enabled,
            autoFocus = autoFocus,
            onClick = onClick,
        )
        UiActionRole.Normal -> SettingsActionButton(
            label = label,
            enabled = enabled,
            autoFocus = autoFocus,
            onClick = onClick,
        )
    }
}

@Composable
private fun LeadingWithWrappingTrailingRow(
    modifier: Modifier,
    leading: @Composable () -> Unit,
    trailing: @Composable () -> Unit,
) {
    Layout(
        content = {
            leading()
            trailing()
        },
        modifier = modifier.clipToBounds(),
        debugInfo = { "LeadingWithWrappingTrailingRow" },
    ) { measurables, constraints ->
        val maxWidth = if (constraints.hasBoundedWidth) constraints.maxWidth.coerceAtLeast(1) else Constraints.Infinity
        val childConstraints = Constraints(minWidth = 0, maxWidth = maxWidth, minHeight = 0, maxHeight = Constraints.Infinity)
        val leadingPlaceable = measurables.first().measure(childConstraints)
        val trailingPlaceables = measurables.drop(1).map { it.measure(childConstraints) }
        if (trailingPlaceables.isEmpty()) {
            val width = constraints.constrainWidth(if (constraints.hasBoundedWidth) maxWidth else leadingPlaceable.width)
            val height = constraints.constrainHeight(leadingPlaceable.height)
            return@Layout layout(width, height) { leadingPlaceable.place(0, 0) }
        }
        val trailingSingleLineWidth = trailingPlaceables.sumOf(Placeable::width) + (trailingPlaceables.size - 1)
        val singleLineWidth = leadingPlaceable.width + 1 + trailingSingleLineWidth
        if (!constraints.hasBoundedWidth || singleLineWidth <= maxWidth) {
            val width = constraints.constrainWidth(if (constraints.hasBoundedWidth) maxWidth else singleLineWidth)
            val height = constraints.constrainHeight(
                maxOf(leadingPlaceable.height, trailingPlaceables.maxOf(Placeable::height)),
            )
            layout(width, height) {
                leadingPlaceable.place(0, 0)
                var x = leadingPlaceable.width + 1
                trailingPlaceables.forEach { placeable ->
                    placeable.place(x, 0)
                    x += placeable.width + 1
                }
            }
        } else {
            val rows = mutableListOf<MutableList<Placeable>>()
            val rowWidths = mutableListOf<Int>()
            for (placeable in trailingPlaceables) {
                val currentRow = rows.lastOrNull()
                val currentWidth = rowWidths.lastOrNull() ?: 0
                val candidateWidth = if (currentRow == null) placeable.width else currentWidth + 1 + placeable.width
                if (currentRow != null && candidateWidth > maxWidth) {
                    rows.add(mutableListOf(placeable))
                    rowWidths.add(placeable.width)
                } else if (currentRow == null) {
                    rows.add(mutableListOf(placeable))
                    rowWidths.add(placeable.width)
                } else {
                    currentRow.add(placeable)
                    rowWidths[rowWidths.lastIndex] = candidateWidth
                }
            }
            val rowHeights = rows.map { row -> row.maxOfOrNull(Placeable::height) ?: 0 }
            val totalHeight = constraints.constrainHeight(leadingPlaceable.height + rowHeights.sum())
            val width = constraints.constrainWidth(maxWidth)
            layout(width, totalHeight) {
                leadingPlaceable.place(0, 0)
                var y = leadingPlaceable.height
                rows.forEachIndexed { rowIndex, row ->
                    var x = 0
                    row.forEach { placeable ->
                        placeable.place(x, y)
                        x += placeable.width + 1
                    }
                    y += rowHeights[rowIndex]
                }
            }
        }
    }
}

private class ChoiceBinding(val dropdown: TuiDropdownState, val projection: State<ChoiceProjection>)
private data class ChoiceProjection(
    val options: List<UiChoiceOption>, val selectedKey: String?, val onSelect: (String) -> Unit, val enabled: Boolean,
)

@Composable
private fun badgeToneColor(tone: UiBadgeTone): Color = when (tone) {
    UiBadgeTone.Neutral -> SettingsSupportingForeground
    UiBadgeTone.Positive -> TuiTheme.colorScheme.success
    UiBadgeTone.Warning -> TuiTheme.colorScheme.primary
    UiBadgeTone.Error -> TuiTheme.colorScheme.error
}

@Composable
private fun HorizontalSpacedRow(
    leadingGap: Int,
    itemGap: Int,
    content: @Composable () -> Unit,
) {
    Layout(
        content = content,
        modifier = Modifier.clipToBounds(),
        debugInfo = { "HorizontalSpacedRow" },
    ) { measurables, constraints ->
        val childConstraints = Constraints(
            minWidth = 0,
            maxWidth = if (constraints.hasBoundedWidth) constraints.maxWidth.coerceAtLeast(1) else Constraints.Infinity,
            minHeight = 0,
            maxHeight = Constraints.Infinity,
        )
        val placeables = measurables.map { it.measure(childConstraints) }
        if (placeables.isEmpty()) {
            return@Layout layout(constraints.constrainWidth(0), constraints.constrainHeight(0)) {}
        }
        val totalWidth = leadingGap + placeables.sumOf(Placeable::width) + itemGap * (placeables.size - 1)
        val width = constraints.constrainWidth(totalWidth)
        val height = constraints.constrainHeight(placeables.maxOf(Placeable::height))
        layout(width, height) {
            var x = leadingGap
            placeables.forEach { placeable ->
                placeable.place(x, 0)
                x += placeable.width + itemGap
            }
        }
    }
}
