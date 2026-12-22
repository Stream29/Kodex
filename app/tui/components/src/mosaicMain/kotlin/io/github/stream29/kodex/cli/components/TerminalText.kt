package io.github.stream29.kodex.cli.components

import io.github.stream29.kodex.utils.terminaltext.takeFirstFittingTerminalWidth
import io.github.stream29.kodex.utils.terminaltext.terminalCellSegments
import io.github.stream29.kodex.utils.terminaltext.terminalCellWidth

public actual fun String.wrapToTerminalWidth(width: Int): List<String> {
    if (isEmpty()) return listOf("")

    val wrappedLines = mutableListOf<String>()
    lineSequence().forEach { line ->
        line.appendWrappedTerminalLine(width, wrappedLines, Int.MAX_VALUE)
    }
    return wrappedLines
}

public actual fun String.appendWrappedTerminalLine(
    width: Int,
    destination: MutableList<String>,
    maxLines: Int,
): Boolean {
    if (destination.size >= maxLines) return true
    if (isEmpty()) {
        destination += ""
        return false
    }
    if (all { character -> character in ' '..'~' }) {
        val chunkSize = width.coerceAtLeast(1)
        var start = 0
        while (start < length && destination.size < maxLines) {
            val end = start + chunkSize.coerceAtMost(length - start)
            destination += substring(start, end)
            start = end
        }
        return start < length
    }

    val segments = terminalCellSegments()
    val limit = width.coerceAtLeast(0).toLong()
    var lineStart = 0
    var lineWidth = 0L
    segments.forEach { segment ->
        val segmentWidth = segment.cellWidth
        if (segmentWidth > 0 && lineWidth > 0L && lineWidth + segmentWidth > limit) {
            destination += substring(lineStart, segment.sourceStart)
            if (destination.size >= maxLines) return true
            lineStart = segment.sourceStart
            lineWidth = 0L
        }
        lineWidth += segmentWidth
    }
    destination += substring(lineStart)
    return false
}

public actual fun String.ellipsizeToTerminalWidth(maximumWidth: Int): String {
    if (terminalCellWidth() <= maximumWidth) return this
    val suffix = "..."
    return if (maximumWidth <= suffix.length) {
        takeFirstFittingTerminalWidth(maximumWidth)
    } else {
        takeFirstFittingTerminalWidth(maximumWidth - suffix.length) + suffix
    }
}
