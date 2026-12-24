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

private inline fun String.scanTerminalWidth(
    prefixBudget: Int,
    onPrefixOverflow: (prefixEnd: Int) -> Unit,
): Int {
    if (isPrintableAscii()) {
        if (length > prefixBudget) onPrefixOverflow(prefixBudget)
        return length
    }

    var totalWidth = 0
    var prefixWidth = 0L
    var offset = 0
    var seenPositive = false
    var prefixExceeded = false
    val limit = prefixBudget.toLong()
    for (cluster in graphemes(isExtended = true)) {
        val clusterWidth = cluster.unicodeWidth()
        totalWidth += clusterWidth
        if (clusterWidth > 0 && !prefixExceeded) {
            if (prefixWidth + clusterWidth > limit) {
                prefixExceeded = true
                // Leading zero-width graphemes stay excluded until a positive-width cluster fits.
                onPrefixOverflow(if (seenPositive) offset else 0)
            } else {
                prefixWidth += clusterWidth
                seenPositive = true
            }
        }
        offset += cluster.length
    }
    return totalWidth
}

public actual fun String.takeFirstFittingTerminalWidth(maximumWidth: Int): String {
    if (maximumWidth <= 0 || isEmpty()) return ""
    scanTerminalWidth(maximumWidth) { prefixEnd ->
        return substring(0, prefixEnd)
    }
    return this
}

public actual fun String.terminalPrefixOnOverflow(
    maximumWidth: Int,
    reservedWidth: Int,
): String? {
    require(reservedWidth >= 0)
    val prefixBudget = if (maximumWidth > reservedWidth) maximumWidth - reservedWidth else 0
    var prefixEnd = if (prefixBudget > 0) length else 0
    val fullWidth = scanTerminalWidth(prefixBudget) { prefixEnd = it }
    return if (fullWidth <= maximumWidth) null else substring(0, prefixEnd)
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
