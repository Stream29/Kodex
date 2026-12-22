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
    if (maximumWidth <= 0 || isEmpty()) return ""
    if (isPrintableAscii()) return if (length <= maximumWidth) this else substring(0, maximumWidth)

    var offset = 0
    var end = 0
    var width = 0L
    var seenPositive = false
    val limit = maximumWidth.toLong()
    for (cluster in graphemes(isExtended = true)) {
        val clusterWidth = cluster.unicodeWidth()
        if (clusterWidth > 0) {
            if (width + clusterWidth > limit) return substring(0, end)
            width += clusterWidth
            seenPositive = true
        }
        offset += cluster.length
        // Leading zero-width graphemes stay attached to the first positive-width segment.
        if (seenPositive) end = offset
    }
    return this
}

public actual fun String.takeLastFittingTerminalWidth(maximumWidth: Int): String {
    if (maximumWidth <= 0 || isEmpty()) return ""
    if (isPrintableAscii()) return if (length <= maximumWidth) this else substring(length - maximumWidth)

    val segments = terminalCellSegments()
    val firstPositive = segments.indexOfFirst { it.cellWidth > 0 }
    if (firstPositive < 0) return this

    var bestStart = length
    var width = 0L
    val limit = maximumWidth.toLong()
    for (index in segments.lastIndex downTo firstPositive) {
        val segment = segments[index]
        if (segment.cellWidth > 0) {
            width += segment.cellWidth
            if (width > limit) break
            bestStart = if (index == firstPositive) 0 else segment.sourceStart
        }
    }
    return if (bestStart == 0) this else substring(bestStart)
}
