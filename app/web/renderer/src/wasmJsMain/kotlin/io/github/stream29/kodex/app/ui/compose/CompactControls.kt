package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.app.ui.LocalBrowserDensity

internal val LocalCompactRowBoundsObserver = staticCompositionLocalOf<((String, Rect) -> Unit)?> { null }

@Composable
internal fun Modifier.observeCompactRowBounds(key: String): Modifier {
    val observer = LocalCompactRowBoundsObserver.current ?: return this
    return onGloballyPositioned { observer(key, it.boundsInRoot()) }
}

@Composable
internal fun rememberInitialFocusModifier(autoFocus: Boolean, enabled: Boolean): Modifier {
    val requester = remember { FocusRequester() }
    val reveal = remember { BringIntoViewRequester() }
    val admitted by rememberUpdatedState(enabled)
    var placed by remember { mutableStateOf(false) }
    var consumed by remember { mutableStateOf(false) }
    LaunchedEffect(autoFocus, enabled, placed) {
        if (autoFocus && admitted && placed && !consumed) {
            consumed = true
            if (requester.requestFocus()) reveal.bringIntoView()
        }
    }
    return Modifier.focusRequester(requester).bringIntoViewRequester(reveal)
        .onGloballyPositioned { placed = it.isAttached && it.size.width > 0 && it.size.height > 0 }
}

@Composable
internal fun CompactTextButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = RoundedCornerShape(8.dp),
    colors: ButtonColors = ButtonDefaults.textButtonColors(),
    border: BorderStroke? = null,
    contentPadding: PaddingValues = PaddingValues(horizontal = 8.dp, vertical = LocalBrowserDensity.current.verticalPadding),
    interactionSource: MutableInteractionSource? = null,
    focusTone: FocusRingTone = FocusRingTone.Primary,
    content: @Composable RowScope.() -> Unit,
) {
    val density = LocalBrowserDensity.current
    val admitted by rememberUpdatedState(enabled)
    val invoke by rememberUpdatedState(onClick)
    val (focus, resolvedBorder) = kodexFocusBorder(enabled, focusTone, border, primaryShape = shape)
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides density.minHeight) {
        TextButton(
            { if (admitted) invoke() },
            modifier
                .then(focus)
                .defaultMinSize(minWidth = 1.dp, minHeight = density.minHeight),
            enabled = enabled,
            shape = shape,
            colors = colors,
            border = resolvedBorder,
            contentPadding = contentPadding,
            interactionSource = interactionSource,
            content = content,
        )
    }
}

@Composable
internal fun CompactChoiceMenuItem(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    autoFocus: Boolean = false,
    onClick: () -> Unit,
) {
    val density = LocalBrowserDensity.current
    val admitted by rememberUpdatedState(enabled)
    val invoke by rememberUpdatedState(onClick)
    var mounted by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { mounted = false } }
    val shape = RoundedCornerShape(6.dp)
    val colors = MaterialTheme.colorScheme
    Row(
        modifier.then(rememberInitialFocusModifier(autoFocus, enabled))
            .sceneFocusAnchor(enabled && autoFocus).fillMaxWidth().defaultMinSize(minHeight = density.minHeight)
            .clip(shape)
            .background(if (selected) colors.secondaryContainer else Color.Transparent)
            .kodexFocusRing(shape, enabled)
            .semantics { this.selected = selected }
            .clickable(enabled = enabled, role = Role.Button) { if (mounted && admitted) invoke() }
            .padding(horizontal = 8.dp, vertical = density.verticalPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = when {
                !enabled -> colors.onSurface.copy(alpha = .38f)
                selected -> colors.onSecondaryContainer
                else -> colors.onSurface
            },
        )
    }
}
