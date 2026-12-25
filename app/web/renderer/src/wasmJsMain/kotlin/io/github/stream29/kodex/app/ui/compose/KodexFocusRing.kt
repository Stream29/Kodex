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
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.app.web.renderer.ui.LocalBrowserFocusHost
import io.github.stream29.kodex.app.ui.browser.browserPrimaryFocusColors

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
    primaryShape: Shape? = null,
): Pair<Modifier, BorderStroke?> {
    var focused by remember { mutableStateOf(false) }
    val scope = LocalSceneFocusScope.current
    val colors = MaterialTheme.colorScheme
    val show = focused && enabled && allowsFocusProjection()
    val observer = Modifier.onFocusChanged {
        if (it.isFocused && !focused) scope?.host?.advance()
        focused = it.isFocused
    }
    if (tone == FocusRingTone.OnPrimary) {
        val shape = requireNotNull(primaryShape)
        val ring = browserPrimaryFocusColors()
        return observer.drawWithContent {
            drawContent()
            if (show) {
                val outline = shape.createOutline(size, layoutDirection, this)
                if (outline is Outline.Generic) {
                    clipPath(outline.path) {
                        drawPath(outline.path, ring.inner, style = Stroke(5.dp.toPx()))
                        drawPath(outline.path, ring.outer, style = Stroke(3.dp.toPx()))
                    }
                } else {
                    fun stroke(color: Color, inset: Float, width: Float) {
                        drawOutline(outline.insetForFocus(inset), color, style = Stroke(width))
                    }
                    stroke(ring.outer, 0.75.dp.toPx(), 1.5.dp.toPx())
                    stroke(ring.inner, 2.dp.toPx(), 1.dp.toPx())
                }
            }
        } to if (show) null else idleBorder
    }
    val color = if (tone == FocusRingTone.Error) colors.error else colors.primary
    return observer to if (show) BorderStroke(1.5.dp, color) else idleBorder
}

private fun Outline.insetForFocus(inset: Float): Outline {
    if (this !is Outline.Rounded) return Outline.Rectangle(bounds.deflate(inset))
    fun CornerRadius.shrink() = CornerRadius((x - inset).coerceAtLeast(0f), (y - inset).coerceAtLeast(0f))
    return with(roundRect) {
        Outline.Rounded(RoundRect(
            left + inset, top + inset, right - inset, bottom - inset,
            topLeftCornerRadius.shrink(), topRightCornerRadius.shrink(),
            bottomRightCornerRadius.shrink(), bottomLeftCornerRadius.shrink(),
        ))
    }
}

/** For controls whose modifier bounds are already those of the visible surface. */
@Composable
internal fun Modifier.kodexFocusRing(
    shape: Shape,
    enabled: Boolean = true,
    tone: FocusRingTone = FocusRingTone.Primary,
    idleBorder: BorderStroke? = null,
): Modifier {
    val (observer, border) = kodexFocusBorder(enabled, tone, idleBorder, shape)
    val observed = then(observer)
    return if (border == null) observed else observed.border(border, shape)
}
