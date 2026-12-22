package io.github.stream29.kodex.cli.components

import androidx.compose.runtime.Composable
import com.jakewharton.mosaic.layout.Placeable
import com.jakewharton.mosaic.layout.clipToBounds
import com.jakewharton.mosaic.layout.fillMaxWidth
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.Alignment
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
        content = { WrappingDialogActionRowScope.content() },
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
        val rows = mutableListOf<MutableList<Placeable>>()
        val rowWidths = mutableListOf<Int>()
        for (placeable in placeables) {
            val currentRow = rows.lastOrNull()
            val currentWidth = rowWidths.lastOrNull() ?: 0
            val candidateWidth = if (currentRow == null) placeable.width else currentWidth + 1 + placeable.width
            if (currentRow != null && constraints.hasBoundedWidth && candidateWidth > maxRowWidth) {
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
        val widestRow = rowWidths.maxOrNull() ?: 0
        val layoutWidth = constraints.constrainWidth(if (constraints.hasBoundedWidth) maxRowWidth else widestRow)
        val rowHeights = rows.map { row -> row.maxOfOrNull(Placeable::height) ?: 0 }
        val totalHeight = constraints.constrainHeight(rowHeights.sum())
        layout(width = layoutWidth, height = totalHeight) {
            var y = 0
            rows.forEachIndexed { rowIndex, row ->
                val rowWidth = rowWidths[rowIndex]
                var x = (layoutWidth - rowWidth).coerceAtLeast(0)
                row.forEach { placeable ->
                    placeable.place(x, y)
                    x += placeable.width + 1
                }
                y += rowHeights[rowIndex]
            }
        }
    }
}

private object WrappingDialogActionRowScope : RowScope {
    override fun Modifier.weight(weight: Float, fill: Boolean): Modifier = this
    override fun Modifier.align(alignment: Alignment.Vertical): Modifier = this
}
