package io.github.stream29.kodex.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.app.ui.compose.FocusRingTone
import io.github.stream29.kodex.app.ui.compose.KodexSelectionContainer
import io.github.stream29.kodex.app.ui.compose.LocalSceneFocusScope
import io.github.stream29.kodex.app.ui.compose.sceneFocusAnchor
import io.github.stream29.kodex.app.ui.compose.kodexFocusBorder
import io.github.stream29.kodex.app.ui.compose.rememberInitialFocusModifier

@Composable
internal fun BrowserUiProse(text: String, role: UiTextRole) {
    KodexSelectionContainer { UiText(text, role) }
}

@Composable
internal fun BrowserUiColumn(content: @Composable () -> Unit): Unit =
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }

internal val LocalInlineUiActions: ProvidableCompositionLocal<Boolean> = compositionLocalOf { false }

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
    Text(
        text,
        maxLines = maximumLines,
        overflow = TextOverflow.Ellipsis,
        style = when (role) {
            UiTextRole.Title -> MaterialTheme.typography.titleMedium
            UiTextRole.Supporting -> MaterialTheme.typography.bodySmall
            else -> MaterialTheme.typography.bodyMedium
        },
        color = when (role) {
            UiTextRole.Error -> MaterialTheme.colorScheme.error
            UiTextRole.Supporting -> MaterialTheme.colorScheme.onSurfaceVariant
            else -> MaterialTheme.colorScheme.onSurface
        },
    )
}

@Composable
internal fun BrowserUiAction(
    label: String, onClick: () -> Unit, enabled: Boolean, autoFocus: Boolean, role: UiActionRole,
) {
    val admitted by rememberUpdatedState(enabled)
    val invoke by rememberUpdatedState(onClick)
    val click = { if (admitted) invoke() }
    val buttonShape = RoundedCornerShape(6.dp)
    val (focus, border) = kodexFocusBorder(enabled, when (role) {
        UiActionRole.Primary -> FocusRingTone.OnPrimary
        UiActionRole.Destructive -> FocusRingTone.Error
        else -> FocusRingTone.Primary
    }, primaryShape = buttonShape)
    val modifier = rememberInitialFocusModifier(autoFocus, enabled)
        .sceneFocusAnchor(enabled && (autoFocus || LocalSceneFocusScope.current?.root == false), fallback = !autoFocus)
        .then(focus)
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
        UiActionRole.Destructive -> TextButton(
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
