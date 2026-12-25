package io.github.stream29.kodex.app.tui.components

import androidx.compose.runtime.Composable
import com.jakewharton.mosaic.layout.Placeable
import com.jakewharton.mosaic.layout.clipToBounds
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.Alignment
import com.jakewharton.mosaic.ui.Box
import com.jakewharton.mosaic.ui.Layout
import com.jakewharton.mosaic.ui.RowScope
import com.jakewharton.mosaic.ui.unit.Constraints
import com.jakewharton.mosaic.ui.unit.constrainHeight
import com.jakewharton.mosaic.ui.unit.constrainWidth

internal class WrappedPlaceableRow(
    val placeables: List<Placeable>,
    val width: Int,
    val height: Int,
)

internal fun wrapPlaceableRows(
    placeables: List<Placeable>,
    maxWidth: Int?,
    gap: Int = 1,
): List<WrappedPlaceableRow> {
    if (placeables.isEmpty()) return emptyList()
    val rows = mutableListOf<WrappedPlaceableRow>()
    var currentItems = mutableListOf(placeables.first())
    var currentWidth = placeables.first().width
    var currentHeight = placeables.first().height
    for (index in 1 until placeables.size) {
        val placeable = placeables[index]
        val candidateWidth = currentWidth + gap + placeable.width
        if (maxWidth != null && candidateWidth > maxWidth) {
            rows.add(WrappedPlaceableRow(currentItems, currentWidth, currentHeight))
            currentItems = mutableListOf(placeable)
            currentWidth = placeable.width
            currentHeight = placeable.height
        } else {
            currentItems.add(placeable)
            currentWidth = candidateWidth
            currentHeight = maxOf(currentHeight, placeable.height)
        }
    }
    rows.add(WrappedPlaceableRow(currentItems, currentWidth, currentHeight))
    return rows
}

internal fun Placeable.PlacementScope.placeWrappedRows(
    rows: List<WrappedPlaceableRow>,
    startY: Int,
    layoutWidth: Int,
    alignEnd: Boolean,
    gap: Int = 1,
) {
    var y = startY
    for (row in rows) {
        var x = if (alignEnd) (layoutWidth - row.width).coerceAtLeast(0) else 0
        for (placeable in row.placeables) {
            placeable.place(x, y)
            x += placeable.width + gap
        }
        y += row.height
    }
}

internal object NoOpRowScope : RowScope {
    override fun Modifier.weight(weight: Float, fill: Boolean): Modifier = this
    override fun Modifier.align(alignment: Alignment.Vertical): Modifier = this
}

@Composable
public actual fun LeadingWithWrappingTrailingRow(
    leading: @Composable () -> Unit,
    modifier: Modifier,
    trailing: @Composable () -> Unit,
) {
    Layout(
        content = {
            Box { leading() }
            trailing()
        },
        modifier = modifier.clipToBounds(),
        debugInfo = { "LeadingWithWrappingTrailingRow" },
    ) { measurables, constraints ->
        val maxWidth = if (constraints.hasBoundedWidth) {
            constraints.maxWidth.coerceAtLeast(1)
        } else {
            Constraints.Infinity
        }
        val childConstraints = Constraints(
            minWidth = 0,
            maxWidth = maxWidth,
            minHeight = 0,
            maxHeight = Constraints.Infinity,
        )
        val leadingPlaceable = measurables.first().measure(childConstraints)
        val trailingPlaceables = measurables.drop(1).map { it.measure(childConstraints) }
        if (trailingPlaceables.isEmpty()) {
            val width = constraints.constrainWidth(if (constraints.hasBoundedWidth) maxWidth else leadingPlaceable.width)
            val height = constraints.constrainHeight(leadingPlaceable.height)
            return@Layout layout(width, height) { leadingPlaceable.place(0, 0) }
        }
        val trailingSingleLineWidth = trailingPlaceables.sumOf(Placeable::width) + (trailingPlaceables.size - 1)
        val singleLineWidth = leadingPlaceable.width + 1 + trailingSingleLineWidth
        if (!constraints.hasBoundedWidth || singleLineWidth <= maxWidth) {
            val width = constraints.constrainWidth(if (constraints.hasBoundedWidth) maxWidth else singleLineWidth)
            val height = constraints.constrainHeight(
                maxOf(leadingPlaceable.height, trailingPlaceables.maxOf(Placeable::height)),
            )
            layout(width, height) {
                leadingPlaceable.place(0, 0)
                var x = leadingPlaceable.width + 1
                trailingPlaceables.forEach { placeable ->
                    placeable.place(x, 0)
                    x += placeable.width + 1
                }
            }
        } else {
            val rows = wrapPlaceableRows(trailingPlaceables, maxWidth = maxWidth)
            val totalHeight = constraints.constrainHeight(leadingPlaceable.height + rows.sumOf(WrappedPlaceableRow::height))
            val width = constraints.constrainWidth(maxWidth)
            layout(width, totalHeight) {
                leadingPlaceable.place(0, 0)
                placeWrappedRows(
                    rows = rows,
                    startY = leadingPlaceable.height,
                    layoutWidth = width,
                    alignEnd = false,
                )
            }
        }
    }
}
