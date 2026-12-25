package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.frontend.component.history.view.HistoryDisclosureState

internal const val HistoryGuideLineAlpha: Float = 0.55f

internal fun Modifier.historyVerticalGuideLine(
    color: Color,
    xOffset: Dp = 13.5.dp,
    topInset: Dp = 0.dp,
    bottomInset: Dp = 0.dp,
): Modifier = drawBehind {
    val strokeWidth = 1.dp.toPx()
    val x = xOffset.toPx()
    val topY = topInset.toPx()
    val height = (size.height - topY - bottomInset.toPx()).coerceAtLeast(0f)
    if (height > 0f) {
        drawRect(
            color = color,
            topLeft = Offset(x, topY),
            size = Size(strokeWidth, height),
        )
    }
}

@Composable
internal fun HistoryDisclosureIndicator(
    state: HistoryDisclosureState,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    iconSize: Dp = 12.dp,
) {
    if (state == HistoryDisclosureState.Loading) {
        CircularProgressIndicator(Modifier.size(12.dp).clearAndSetSemantics { }, color = color, strokeWidth = 2.dp)
    } else {
        val icon = if (state == HistoryDisclosureState.Expanded) {
            ToolWindowIcon.ChevronDown
        } else {
            ToolWindowIcon.ChevronRight
        }
        Icon(
            imageVector = icon.vector,
            contentDescription = null,
            tint = color,
            modifier = Modifier.size(iconSize),
        )
    }
}
