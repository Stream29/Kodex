package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import com.jakewharton.mosaic.layout.Placeable
import com.jakewharton.mosaic.layout.background
import com.jakewharton.mosaic.layout.clipToBounds
import com.jakewharton.mosaic.layout.fillMaxWidth
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.Alignment
import com.jakewharton.mosaic.ui.Color
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Layout
import com.jakewharton.mosaic.ui.RowScope
import com.jakewharton.mosaic.ui.Spacer
import com.jakewharton.mosaic.ui.SubcomposeLayout
import com.jakewharton.mosaic.ui.Text
import com.jakewharton.mosaic.ui.TextStyle
import com.jakewharton.mosaic.ui.UnderlineStyle
import com.jakewharton.mosaic.ui.unit.Constraints
import com.jakewharton.mosaic.ui.unit.constrainHeight
import com.jakewharton.mosaic.ui.unit.constrainWidth
import io.github.stream29.kodex.cli.components.TuiButton
import io.github.stream29.kodex.cli.components.TuiCheckbox
import io.github.stream29.kodex.cli.components.TuiDropdownState
import io.github.stream29.kodex.cli.components.TuiDropdownTrigger
import io.github.stream29.kodex.cli.components.TuiInteractionStyle
import io.github.stream29.kodex.cli.components.TuiPressable
import io.github.stream29.kodex.cli.components.TuiTheme
import io.github.stream29.kodex.cli.components.ellipsizeToTerminalWidth
import io.github.stream29.kodex.cli.components.tuiInteractionTextStyle
import io.github.stream29.kodex.cli.components.wrapToTerminalWidth

@Composable
public actual fun SettingsDropdownField(
    label: String,
    selectedLabel: String,
    dropdownState: TuiDropdownState,
    modifier: Modifier,
    enabled: Boolean,
    supportingText: String?,
) {
    SettingsItem(label, supportingText, modifier, enabled) {
        TuiDropdownTrigger(
            dropdownState = dropdownState,
            label = selectedLabel,
            color = SettingsForeground,
            interactionStyle = TuiInteractionStyle.PreserveColors,
            enabled = enabled,
        )
    }
}

@Composable
public actual fun SettingsSection(
    title: String,
    modifier: Modifier,
    content: @Composable () -> Unit,
) {
    Column(modifier = modifier.fillMaxWidth().background(SettingsFieldBackground)) {
        SettingsSingleLineHeaderText(
            value = title,
            modifier = Modifier.fillMaxWidth().background(SettingsSectionHeaderBackground),
            color = SettingsForeground,
            textStyle = TuiTheme.typography.title,
        )
        content()
        Spacer(Modifier.height(1))
    }
}

@Composable
public actual fun SettingsItem(
    label: String,
    supportingText: String?,
    modifier: Modifier,
    enabled: Boolean,
    trailing: @Composable RowScope.() -> Unit,
) {
    val labelColor = if (enabled) SettingsForeground else SettingsSupportingForeground
    val labelStyle = SettingsItemTextStyle
    Column(modifier = modifier.fillMaxWidth().background(SettingsFieldBackground)) {
        Layout(
            content = {
                SettingsSingleLineHeaderText(
                    value = label,
                    color = labelColor,
                    textStyle = labelStyle,
                )
                SettingsItemRowScope.trailing()
            },
            modifier = Modifier.fillMaxWidth().clipToBounds(),
            debugInfo = { "SettingsItem" },
        ) { measurables, constraints ->
            val maxWidth = if (constraints.hasBoundedWidth) constraints.maxWidth.coerceAtLeast(1) else Constraints.Infinity
            val childConstraints = Constraints(minWidth = 0, maxWidth = maxWidth, minHeight = 0, maxHeight = Constraints.Infinity)
            val labelPlaceable = measurables.first().measure(childConstraints)
            val trailingPlaceables = measurables.drop(1).map { it.measure(childConstraints) }
            if (trailingPlaceables.isEmpty()) {
                val width = constraints.constrainWidth(if (constraints.hasBoundedWidth) maxWidth else labelPlaceable.width)
                val height = constraints.constrainHeight(labelPlaceable.height)
                return@Layout layout(width, height) { labelPlaceable.place(0, 0) }
            }
            val trailingSingleLineWidth = trailingPlaceables.sumOf(Placeable::width) + (trailingPlaceables.size - 1)
            val singleLineWidth = labelPlaceable.width + 1 + trailingSingleLineWidth
            val fitsSingleLine = !constraints.hasBoundedWidth || singleLineWidth <= maxWidth
            if (fitsSingleLine) {
                val width = constraints.constrainWidth(if (constraints.hasBoundedWidth) maxWidth else singleLineWidth)
                val height = constraints.constrainHeight(
                    maxOf(labelPlaceable.height, trailingPlaceables.maxOf(Placeable::height)),
                )
                layout(width, height) {
                    labelPlaceable.place(0, 0)
                    var x = labelPlaceable.width + 1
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
                val totalHeight = constraints.constrainHeight(labelPlaceable.height + rowHeights.sum())
                val width = constraints.constrainWidth(maxWidth)
                layout(width, totalHeight) {
                    labelPlaceable.place(0, 0)
                    var y = labelPlaceable.height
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
        supportingText?.let { text ->
            SettingsWrappedSupportingText(text = text)
        }
    }
}

@Composable
public actual fun SettingsCheckboxItem(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    supportingText: String?,
    modifier: Modifier,
    enabled: Boolean,
) {
    Column(modifier = modifier.fillMaxWidth().background(SettingsFieldBackground)) {
        TuiCheckbox(
            label = label,
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.fillMaxWidth(),
            color = SettingsForeground,
            idleTextStyle = SettingsItemTextStyle,
            interactionStyle = TuiInteractionStyle.PreserveColors,
            enabled = enabled,
        )
        supportingText?.let { text ->
            SettingsWrappedSupportingText(text = text)
        }
    }
}

@Composable
public actual fun SettingsActionButton(
    label: String,
    modifier: Modifier,
    enabled: Boolean,
    autoFocus: Boolean,
    onClick: () -> Unit,
) {
    SettingsButton(
        label = label,
        modifier = modifier,
        contentColor = TuiTheme.colorScheme.primary,
        enabled = enabled,
        autoFocus = autoFocus,
        onClick = onClick,
    )
}

@Composable
public actual fun SettingsPrimaryButton(
    label: String,
    modifier: Modifier,
    enabled: Boolean,
    autoFocus: Boolean,
    onClick: () -> Unit,
) {
    SettingsButton(
        label = label,
        modifier = modifier,
        containerColor = TuiTheme.colorScheme.primary,
        contentColor = TuiTheme.colorScheme.onPrimary,
        enabled = enabled,
        autoFocus = autoFocus,
        onClick = onClick,
    )
}

@Composable
public actual fun SettingsDangerButton(
    label: String,
    modifier: Modifier,
    prominent: Boolean,
    enabled: Boolean,
    autoFocus: Boolean,
    onClick: () -> Unit,
) {
    SettingsButton(
        label = label,
        modifier = modifier,
        containerColor = if (prominent) TuiTheme.colorScheme.error else null,
        contentColor = if (prominent) {
            TuiTheme.colorScheme.onError
        } else {
            TuiTheme.colorScheme.error
        },
        enabled = enabled,
        autoFocus = autoFocus,
        onClick = onClick,
    )
}

@Composable
public actual fun SettingsContentButton(
    label: String,
    modifier: Modifier,
    idleTextStyle: TextStyle,
    enabled: Boolean,
    autoFocus: Boolean,
    onClick: () -> Unit,
) {
    SettingsButton(
        label = label,
        modifier = modifier,
        contentColor = TuiTheme.colorScheme.onSurface,
        idleTextStyle = idleTextStyle,
        enabled = enabled,
        autoFocus = autoFocus,
        onClick = onClick,
    )
}

@Composable
public actual fun SettingsNavigationButton(
    label: String,
    selected: Boolean,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val containerColor = if (selected) TuiTheme.colorScheme.secondaryContainer else null
    val contentColor = if (selected) {
        TuiTheme.colorScheme.onSecondaryContainer
    } else {
        TuiTheme.colorScheme.onSurface
    }
    val resolvedModifier = containerColor?.let { color -> modifier.background(color) } ?: modifier
    TuiPressable(
        onClick = onClick,
        modifier = resolvedModifier,
        enabled = true,
    ) { isFocused, isHovered, isPressed ->
        val resolvedTextStyle = tuiInteractionTextStyle(
            enabled = true,
            hovered = isHovered,
            pressed = isPressed,
            selected = selected,
            idleTextStyle = TuiTheme.typography.label,
            interactionStyle = TuiInteractionStyle.PreserveColors,
            focused = isFocused,
        )
        val underlineStyle = if (isFocused) UnderlineStyle.Straight else UnderlineStyle.Unspecified
        SettingsEllipsizedBracketText(
            label = label,
            color = contentColor,
            textStyle = resolvedTextStyle,
            underlineStyle = underlineStyle,
        )
    }
}

@Composable
private fun SettingsEllipsizedBracketText(
    label: String,
    color: Color,
    textStyle: TextStyle,
    underlineStyle: UnderlineStyle,
) {
    SubcomposeLayout(modifier = Modifier.fillMaxWidth()) { constraints ->
        val display = if (constraints.hasBoundedWidth) {
            val max = constraints.maxWidth.coerceAtLeast(1)
            if (max <= 2) "[$label]".ellipsizeToTerminalWidth(max)
            else "[${label.ellipsizeToTerminalWidth(max - 2)}]"
        } else {
            "[$label]"
        }
        val placeable = subcompose(Unit) {
            Text(
                value = display,
                color = color,
                textStyle = textStyle,
                underlineStyle = underlineStyle,
            )
        }.single().measure(constraints.copy(minWidth = 0, minHeight = 0))
        layout(
            width = constraints.constrainWidth(placeable.width),
            height = constraints.constrainHeight(placeable.height),
        ) {
            placeable.place(0, 0)
        }
    }
}

@Composable
private fun SettingsSingleLineHeaderText(
    value: String,
    modifier: Modifier = Modifier,
    color: Color,
    textStyle: TextStyle,
) {
    SubcomposeLayout(modifier = modifier) { constraints ->
        val singleLine = value.replace('\r', ' ').replace('\n', ' ')
        val display = if (constraints.hasBoundedWidth) {
            singleLine.ellipsizeToTerminalWidth(constraints.maxWidth.coerceAtLeast(1))
        } else {
            singleLine
        }
        val placeable = subcompose(Unit) {
            Text(value = display, color = color, textStyle = textStyle)
        }.single().measure(constraints.copy(minWidth = 0, minHeight = 0))
        layout(
            width = constraints.constrainWidth(placeable.width),
            height = constraints.constrainHeight(placeable.height),
        ) {
            placeable.place(0, 0)
        }
    }
}

@Composable
private fun SettingsWrappedSupportingText(text: String) {
    val color = SettingsSupportingForeground
    val style = TuiTheme.typography.supporting
    SubcomposeLayout(modifier = Modifier.fillMaxWidth()) { constraints ->
        val width = if (constraints.hasBoundedWidth) constraints.maxWidth.coerceAtLeast(1) else 80
        val lines = text.wrapToTerminalWidth(width)
        val placeable = subcompose(Unit) {
            Column(Modifier.fillMaxWidth()) {
                lines.forEach { line ->
                    Text(value = line, color = color, textStyle = style)
                }
            }
        }.single().measure(constraints.copy(minWidth = 0, minHeight = 0))
        layout(
            width = constraints.constrainWidth(placeable.width),
            height = constraints.constrainHeight(placeable.height),
        ) {
            placeable.place(0, 0)
        }
    }
}

private object SettingsItemRowScope : RowScope {
    override fun Modifier.weight(weight: Float, fill: Boolean): Modifier = this
    override fun Modifier.align(alignment: Alignment.Vertical): Modifier = this
}

@Composable
private fun SettingsButton(
    label: String,
    contentColor: Color,
    modifier: Modifier = Modifier,
    containerColor: Color? = null,
    idleTextStyle: TextStyle = TuiTheme.typography.label,
    selected: Boolean = false,
    enabled: Boolean = true,
    autoFocus: Boolean = false,
    onClick: () -> Unit,
) {
    val resolvedContainer = when {
        enabled -> containerColor
        containerColor != null -> TuiTheme.colorScheme.surfaceContainerHighest
        else -> null
    }
    val resolvedContent = if (enabled) contentColor else TuiTheme.colorScheme.onSurface
    val resolvedModifier = resolvedContainer?.let { color ->
        modifier.background(color)
    } ?: modifier
    TuiButton(
        label = label,
        modifier = resolvedModifier,
        color = resolvedContent,
        idleTextStyle = idleTextStyle,
        interactionStyle = TuiInteractionStyle.PreserveColors,
        selected = selected,
        enabled = enabled,
        autoFocus = autoFocus,
        onClick = onClick,
    )
}

private val SettingsItemTextStyle: TextStyle
    @Composable
    @ReadOnlyComposable
    get() = TuiTheme.typography.body + TextStyle.Bold

public actual val SettingsForeground: Color
    @Composable
    @ReadOnlyComposable
    get() = TuiTheme.colorScheme.onSurface

public actual val SettingsSupportingForeground: Color
    @Composable
    @ReadOnlyComposable
    get() = TuiTheme.colorScheme.onSurfaceVariant

public actual val SettingsErrorForeground: Color
    @Composable
    @ReadOnlyComposable
    get() = TuiTheme.colorScheme.error

public actual val SettingsHeaderBackground: Color
    @Composable
    @ReadOnlyComposable
    get() = TuiTheme.colorScheme.surfaceContainerHigh

public actual val SettingsNavigationBackground: Color
    @Composable
    @ReadOnlyComposable
    get() = Color.Unspecified

public actual val SettingsHomeBackground: Color
    @Composable
    @ReadOnlyComposable
    get() = TuiTheme.colorScheme.surface

public actual val SettingsDialogBackground: Color
    @Composable
    @ReadOnlyComposable
    get() = TuiTheme.colorScheme.surfaceContainer

public actual val SettingsFieldBackground: Color
    @Composable
    @ReadOnlyComposable
    get() = TuiTheme.colorScheme.surface

public actual val SettingsSectionHeaderBackground: Color
    @Composable
    @ReadOnlyComposable
    get() = TuiTheme.colorScheme.surfaceContainerHigh

public actual val SettingsActionBackground: Color
    @Composable
    @ReadOnlyComposable
    get() = TuiTheme.colorScheme.surfaceContainerHigh

public actual val PopupMenuBackground: Color
    @Composable
    @ReadOnlyComposable
    get() = TuiTheme.colorScheme.surfaceContainer
