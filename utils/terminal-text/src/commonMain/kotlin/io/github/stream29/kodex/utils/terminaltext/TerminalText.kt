package io.github.stream29.kodex.utils.terminaltext

import io.github.kotlinmania.unicodesegmentation.graphemes
import io.github.kotlinmania.unicodewidth.unicodeWidth

private fun String.isPrintableAscii(): Boolean = all { it in ' '..'~' }

public actual fun String.terminalCellSegments(): List<TerminalCellSegment> {
    if (isEmpty()) return emptyList()
    if (isPrintableAscii()) return List(length) { index -> TerminalCellSegment(index, index + 1, 1) }

    return buildList {
        var start = 0
        for (cluster in this@terminalCellSegments.graphemes(isExtended = true)) {
            val end = start + cluster.length
            add(TerminalCellSegment(start, end, cluster.unicodeWidth()))
            start = end
        }
    }
}

public actual fun String.terminalCellWidth(): Int =
    if (isPrintableAscii()) length else graphemes(isExtended = true).sumOf { it.unicodeWidth() }

public actual fun String.takeFirstFittingTerminalWidth(maximumWidth: Int): String {
    if (maximumWidth <= 0) return ""
    if (isPrintableAscii()) return if (length <= maximumWidth) this else substring(0, maximumWidth)

    var end = 0
    var width = 0
    for (cluster in graphemes(isExtended = true)) {
        width += cluster.unicodeWidth()
        if (width > maximumWidth) return substring(0, end)
        end += cluster.length
    }
    return this
}

public actual fun String.takeLastFittingTerminalWidth(maximumWidth: Int): String {
    if (maximumWidth <= 0) return ""
    if (isPrintableAscii()) return if (length <= maximumWidth) this else substring(length - maximumWidth)

    val clusters = graphemes(isExtended = true).toList()
    var start = length
    var bestStart = length
    var width = 0
    // Find the earliest fitting boundary without assuming monotonic Int sums.
    for (index in clusters.lastIndex downTo 0) {
        val cluster = clusters[index]
        start -= cluster.length
        width += cluster.unicodeWidth()
        if (width <= maximumWidth) bestStart = start
    }
    return if (bestStart == 0) this else substring(bestStart)
}
