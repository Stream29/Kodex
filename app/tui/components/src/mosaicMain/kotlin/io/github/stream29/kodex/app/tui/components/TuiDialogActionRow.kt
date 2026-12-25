package io.github.stream29.kodex.app.tui.components

import androidx.compose.runtime.Composable
import com.jakewharton.mosaic.layout.clipToBounds
import com.jakewharton.mosaic.layout.fillMaxWidth
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.Layout
import com.jakewharton.mosaic.ui.RowScope
import com.jakewharton.mosaic.ui.unit.Constraints
import com.jakewharton.mosaic.ui.unit.constrainHeight
import com.jakewharton.mosaic.ui.unit.constrainWidth

@Composable
public actual fun TuiDialogActionRow(
    modifier: Modifier,
    content: @Composable RowScope.() -> Unit,
) {
    Layout(
        content = { NoOpRowScope.content() },
        modifier = modifier.fillMaxWidth().clipToBounds(),
        debugInfo = { "TuiDialogActionRow" },
    ) { measurables, constraints ->
        val maxRowWidth = if (constraints.hasBoundedWidth) {
            constraints.maxWidth.coerceAtLeast(1)
        } else {
            Constraints.Infinity
        }
        val childConstraints = Constraints(
            minWidth = 0,
            maxWidth = maxRowWidth,
            minHeight = 0,
            maxHeight = Constraints.Infinity,
        )
        val placeables = measurables.map { it.measure(childConstraints) }
        if (placeables.isEmpty()) {
            return@Layout layout(
                width = constraints.constrainWidth(0),
                height = constraints.constrainHeight(0),
            ) {}
        }
        val rows = wrapPlaceableRows(
            placeables = placeables,
            maxWidth = if (constraints.hasBoundedWidth) maxRowWidth else null,
        )
        val widestRow = rows.maxOf(WrappedPlaceableRow::width)
        val layoutWidth = constraints.constrainWidth(if (constraints.hasBoundedWidth) maxRowWidth else widestRow)
        val totalHeight = constraints.constrainHeight(rows.sumOf(WrappedPlaceableRow::height))
        layout(width = layoutWidth, height = totalHeight) {
            placeWrappedRows(
                rows = rows,
                startY = 0,
                layoutWidth = layoutWidth,
                alignEnd = true,
            )
        }
    }
}
