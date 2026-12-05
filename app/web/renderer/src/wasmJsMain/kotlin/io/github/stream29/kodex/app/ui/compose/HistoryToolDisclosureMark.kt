package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.sp
import io.github.stream29.kodex.cli.history.HistoryDisclosureState

@Composable
internal fun HistoryToolDisclosureMark(
    state: HistoryDisclosureState,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    val density = LocalDensity.current
    val widthDp = with(density) { 20.sp.toDp() }
    val heightDp = with(density) { 24.sp.toDp() }
    val iconSizeDp = with(density) { 16.sp.toDp() }
    Box(
        Modifier
            .width(widthDp)
            .height(heightDp)
            .then(
                if (state == HistoryDisclosureState.Loading) {
                    Modifier
                } else {
                    Modifier.clearAndSetSemantics {
                        testTag = "history-tool-disclosure-${state.name}"
                    }
                },
            ),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (state == HistoryDisclosureState.Loading) {
            HistoryDisclosureIndicator(state, color)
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
                modifier = Modifier.size(iconSizeDp),
            )
        }
    }
}
