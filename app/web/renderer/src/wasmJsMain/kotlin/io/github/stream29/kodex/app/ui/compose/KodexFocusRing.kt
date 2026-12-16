package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.app.ui.LocalBrowserFocusHost

@Composable
internal fun allowsFocusProjection(): Boolean =
    LocalBrowserFocusHost.current?.hostAllowsProjection != false && !isCoveredByModalSceneOverlay()

internal enum class FocusRingTone { Primary, OnPrimary, Error }

/**
 * Observe the control's own focus target. Pass the border to Material controls' native
 * border parameter so it follows the visible surface, not the minimum touch target.
 * An existing container border is replaced, not drawn under a second stroke.
 */
@Composable
internal fun kodexFocusBorder(
    enabled: Boolean = true,
    tone: FocusRingTone = FocusRingTone.Primary,
    idleBorder: BorderStroke? = null,
): Pair<Modifier, BorderStroke?> {
    var focused by remember { mutableStateOf(false) }
    val scope = LocalSceneFocusScope.current
    val colors = MaterialTheme.colorScheme
    val border = if (focused && enabled && allowsFocusProjection()) {
        BorderStroke(1.5.dp, when (tone) {
            FocusRingTone.Primary -> colors.primary
            FocusRingTone.OnPrimary -> colors.onPrimary
            FocusRingTone.Error -> colors.error
        })
    } else idleBorder
    return Modifier.onFocusChanged {
        if (it.isFocused && !focused) scope?.host?.advance()
        focused = it.isFocused
    } to border
}

/** For controls whose modifier bounds are already those of the visible surface. */
@Composable
internal fun Modifier.kodexFocusRing(
    shape: Shape,
    enabled: Boolean = true,
    tone: FocusRingTone = FocusRingTone.Primary,
    idleBorder: BorderStroke? = null,
): Modifier {
    val (observer, border) = kodexFocusBorder(enabled, tone, idleBorder)
    val observed = then(observer)
    return if (border == null) observed else observed.border(border, shape)
}
