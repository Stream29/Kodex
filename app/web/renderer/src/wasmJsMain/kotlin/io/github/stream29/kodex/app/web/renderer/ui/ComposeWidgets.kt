package io.github.stream29.kodex.app.web.renderer.ui

import io.github.stream29.kodex.frontend.component.widgets.ui.UiActionRole
import io.github.stream29.kodex.frontend.component.widgets.ui.UiBadgeTone
import io.github.stream29.kodex.frontend.component.widgets.ui.UiText
import io.github.stream29.kodex.frontend.component.widgets.ui.UiTextRole

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.app.ui.browser.browserMonospaceFontFamily
import io.github.stream29.kodex.app.ui.compose.FocusRingTone
import io.github.stream29.kodex.app.ui.compose.KodexSelectionContainer
import io.github.stream29.kodex.app.ui.compose.LocalSceneFocusScope
import io.github.stream29.kodex.app.ui.compose.LocalSettingsVisualScope
import io.github.stream29.kodex.app.ui.compose.sceneFocusAnchor
import io.github.stream29.kodex.app.ui.compose.kodexFocusBorder
import io.github.stream29.kodex.app.ui.compose.rememberInitialFocusModifier

@Composable
internal fun BrowserUiProse(text: String, role: UiTextRole) {
    KodexSelectionContainer { UiText(text, role) }
}

@Composable
internal fun BrowserUiCodeBlock(text: String, role: UiTextRole) {
    val colors = MaterialTheme.colorScheme
    val isError = role == UiTextRole.Error
    val container = if (isError) colors.errorContainer.copy(alpha = 0.30f) else colors.surfaceContainer
    val border = if (isError) colors.error.copy(alpha = 0.45f) else colors.outlineVariant.copy(alpha = 0.65f)
    val textColor = if (isError) colors.error else colors.onSurface
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(6.dp),
        color = container,
        border = BorderStroke(1.dp, border),
    ) {
        KodexSelectionContainer {
            Text(
                text = text,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodyMedium.copy(fontFamily = browserMonospaceFontFamily()),
                color = textColor,
            )
        }
    }
}

@Composable
internal fun BrowserUiProgressBar(
    label: String,
    valueText: String,
    fraction: Float,
    tone: UiBadgeTone,
) {
    val colors = MaterialTheme.colorScheme
    val clamped = fraction.coerceIn(0f, 1f)
    val indicatorColor = when (tone) {
        UiBadgeTone.Error -> colors.error
        UiBadgeTone.Warning -> colors.warning
        UiBadgeTone.Positive -> colors.success
        UiBadgeTone.Neutral -> colors.primary
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = valueText,
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                color = indicatorColor,
                maxLines = 1,
            )
        }
        LinearProgressIndicator(
            progress = { clamped },
            modifier = Modifier
                .fillMaxWidth()
                .height(5.dp)
                .clip(RoundedCornerShape(999.dp)),
            color = indicatorColor,
            trackColor = colors.surfaceContainerHighest,
        )
    }
}

@Composable
internal fun BrowserUiSplitActions(
    leading: @Composable () -> Unit,
    trailing: @Composable () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth >= 420.dp) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FlowRow(
                    Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.Start),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    CompositionLocalProvider(LocalInlineUiActions provides true) { leading() }
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    CompositionLocalProvider(LocalInlineUiActions provides true) { trailing() }
                }
            }
        } else {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.Start),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    CompositionLocalProvider(LocalInlineUiActions provides true) { leading() }
                }
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    CompositionLocalProvider(LocalInlineUiActions provides true) { trailing() }
                }
            }
        }
    }
}

@Composable
internal fun BrowserUiColumn(content: @Composable () -> Unit): Unit =
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }

internal val LocalInlineUiActions: ProvidableCompositionLocal<Boolean> = compositionLocalOf { false }

internal enum class SettingsHeadingLevel {
    PageTitle,
    SectionTitle,
    SubsectionTitle,
}

internal val LocalSettingsHeadingLevel: ProvidableCompositionLocal<SettingsHeadingLevel?> =
    compositionLocalOf { null }

internal val LocalSettingsInModal: ProvidableCompositionLocal<Boolean> =
    compositionLocalOf { false }

@Composable
internal fun BrowserUiActions(content: @Composable () -> Unit): Unit =
    FlowRow(
        if (LocalInlineUiActions.current) Modifier else Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        content()
    }

@Composable
internal fun BrowserUiText(text: String, role: UiTextRole, maximumLines: Int) {
    require(maximumLines > 0)
    val headingLevel = if (role == UiTextRole.Title) LocalSettingsHeadingLevel.current else null
    val style = when (role) {
        UiTextRole.Title -> when (headingLevel) {
            SettingsHeadingLevel.PageTitle -> MaterialTheme.typography.headlineSmall
            SettingsHeadingLevel.SectionTitle, null -> MaterialTheme.typography.titleMedium
            SettingsHeadingLevel.SubsectionTitle -> MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold)
        }
        UiTextRole.Supporting -> MaterialTheme.typography.bodySmall
        else -> MaterialTheme.typography.bodyMedium
    }
    val color = when {
        role == UiTextRole.Error -> MaterialTheme.colorScheme.error
        role == UiTextRole.Supporting -> MaterialTheme.colorScheme.onSurfaceVariant
        role == UiTextRole.Title && headingLevel == SettingsHeadingLevel.SubsectionTitle -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.onSurface
    }
    Text(
        text,
        maxLines = maximumLines,
        overflow = TextOverflow.Ellipsis,
        style = style,
        color = color,
    )
}

@Composable
internal fun BrowserUiAction(
    label: String, onClick: () -> Unit, enabled: Boolean, autoFocus: Boolean, role: UiActionRole,
) {
    val admitted by rememberUpdatedState(enabled)
    val invoke by rememberUpdatedState(onClick)
    val click = { if (admitted) invoke() }
    val settings = LocalSettingsVisualScope.current
    val buttonShape = if (settings) CircleShape else RoundedCornerShape(6.dp)
    val (focus, border) = kodexFocusBorder(enabled, when (role) {
        UiActionRole.Primary -> FocusRingTone.OnPrimary
        UiActionRole.Destructive -> FocusRingTone.Error
        else -> FocusRingTone.Primary
    }, primaryShape = buttonShape, idleBorder = if (settings && role == UiActionRole.Destructive) {
        BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = if (enabled) 1f else 0.38f))
    } else null)
    val modifier = rememberInitialFocusModifier(autoFocus, enabled)
        .sceneFocusAnchor(enabled && (autoFocus || LocalSceneFocusScope.current?.root == false), fallback = !autoFocus)
        .then(focus)
        .then(if (settings) Modifier.height(40.dp) else Modifier)
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 32.dp) {
      when (role) {
        UiActionRole.Primary -> Button(
            click,
            modifier.defaultMinSize(minHeight = 36.dp),
            enabled = enabled,
            shape = buttonShape,
            border = border,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
        ) { Text(label) }
        UiActionRole.Secondary -> FilledTonalButton(
            click,
            modifier.defaultMinSize(minHeight = 36.dp),
            enabled = enabled,
            shape = buttonShape,
            border = border,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
        ) { Text(label) }
        UiActionRole.Normal -> TextButton(
            click,
            modifier.defaultMinSize(minWidth = 1.dp, minHeight = 32.dp),
            enabled = enabled,
            shape = buttonShape,
            border = border,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
        ) { Text(label) }
        UiActionRole.Destructive -> if (settings) OutlinedButton(
            click, modifier, enabled = enabled, shape = buttonShape, border = border,
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
        ) { Text(label) } else TextButton(
            click,
            modifier.padding(start = if (LocalInlineUiActions.current) 4.dp else 0.dp)
                .defaultMinSize(minWidth = 1.dp, minHeight = 32.dp),
            enabled = enabled,
            shape = buttonShape,
            border = border,
            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
        ) { Text(label) }
      }
    }
}
