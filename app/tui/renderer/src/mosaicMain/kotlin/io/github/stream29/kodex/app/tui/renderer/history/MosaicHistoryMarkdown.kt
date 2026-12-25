package io.github.stream29.kodex.app.tui.renderer.history

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.jakewharton.mosaic.layout.fillMaxWidth
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.text.SpanStyle
import com.jakewharton.mosaic.text.buildAnnotatedString
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.SubcomposeLayout
import com.jakewharton.mosaic.ui.Text
import com.jakewharton.mosaic.ui.TextStyle
import com.jakewharton.mosaic.ui.unit.Constraints
import com.jakewharton.mosaic.ui.unit.constrainHeight
import com.jakewharton.mosaic.ui.unit.constrainWidth
import io.github.stream29.kodex.app.tui.components.TuiTheme
import io.github.stream29.kodex.app.tui.components.wrapToTerminalWidth

/** Mosaic uses terminal spans for Markdown emphasis and code, retaining every hard line. */
@Composable
internal fun MosaicHistoryMarkdown(value: String) {
    val lines = remember(value) { markdownLines(value) }
    val colors = TuiTheme.colorScheme
    SubcomposeLayout(Modifier.fillMaxWidth()) { constraints ->
        val width = constraints.maxWidth.coerceAtLeast(1)
        val body = subcompose(Unit) {
            Column {
                lines.forEach { line ->
                    var offset = 0
                    line.text.wrapToTerminalWidth(width).forEach { wrapped ->
                        val start = offset
                        val end = start + wrapped.length
                        val styled = buildAnnotatedString {
                            append(wrapped)
                            line.spans.forEach { span ->
                                val from = maxOf(span.start, start)
                                val to = minOf(span.end, end)
                                if (from < to) {
                                    addStyle(
                                        if (span.code) SpanStyle(color = colors.primary, textStyle = TextStyle.Invert)
                                        else SpanStyle(textStyle = TextStyle.Bold),
                                        from - start, to - start,
                                    )
                                }
                            }
                        }
                        Text(styled)
                        offset = end
                    }
                }
            }
        }.single().measure(constraints.copy(minWidth = 0, minHeight = 0, maxHeight = Constraints.Infinity))
        layout(constraints.constrainWidth(body.width), constraints.constrainHeight(body.height)) { body.place(0, 0) }
    }
}

internal data class MarkdownSpan(val start: Int, val end: Int, val code: Boolean)
internal data class MarkdownLine(val text: String, val spans: List<MarkdownSpan> = emptyList())
private val InlineMarkdown = Regex(
    """(?<!`)(`+)(?!`)(.+?)(?<!`)\1(?!`)|\*\*(.+?)\*\*|(?<![\p{L}\p{N}_])__(?![\s_])(.+?)(?<![\s_])__(?![\p{L}\p{N}_])""",
)
private val MarkdownHeading = Regex("""^ {0,3}#{1,6}[ \t]+""")

private const val BlockQuoteContainer = 0

internal fun markdownLines(value: String): List<MarkdownLine> {
    val containers = mutableListOf<Int>()
    var quoteCount = 0
    var fenceChar = '\u0000'
    var fenceLength = 0
    return value.lines().mapNotNull { line ->
        val lastNonBlank = line.indexOfLast { !it.isWhitespace() }
        var cursor = 0
        var depth = 0
        var quotesMatched = 0
        while (depth < containers.size) {
            if (cursor > lastNonBlank) {
                if (quotesMatched == quoteCount) {
                    cursor = line.length
                    depth = containers.size
                } else {
                    while (containers[depth] != BlockQuoteContainer) depth++
                }
                break
            }
            val expected = containers[depth]
            if (expected == BlockQuoteContainer) {
                val spaces = countLeadingSpaces(line, cursor)
                val marker = cursor + spaces
                if (spaces > 3 || line[marker] != '>') break
                cursor = if (marker + 1 < line.length && line[marker + 1] == ' ') marker + 2 else marker + 1
                quotesMatched++
            } else {
                if (!hasSpaces(line, cursor, expected)) break
                cursor += expected
            }
            depth++
        }

        if (depth < containers.size) {
            for (i in depth until containers.size) {
                if (containers[i] == BlockQuoteContainer) quoteCount--
            }
            containers.subList(depth, containers.size).clear()
            fenceChar = '\u0000'
            fenceLength = 0
            if (cursor > lastNonBlank) cursor = line.length
        }

        if (fenceLength == 0) {
            var dashBreakStart = -1
            var dashBreakThird = -1
            var starBreakStart = -1
            var starBreakThird = -1
            while (cursor <= lastNonBlank) {
                val spaces = countLeadingSpaces(line, cursor)
                if (spaces > 3) break
                val markerStart = cursor + spaces
                val ch = line[markerStart]
                if (ch == '>') {
                    containers += BlockQuoteContainer
                    quoteCount++
                    cursor = if (markerStart + 1 < line.length && line[markerStart + 1] == ' ') {
                        markerStart + 2
                    } else {
                        markerStart + 1
                    }
                    continue
                }
                val markerEnd = when (ch) {
                    '-', '*', '+' -> {
                        if (ch == '-' || ch == '*') {
                            val isDash = ch == '-'
                            val cachedStart = if (isDash) dashBreakStart else starBreakStart
                            val start: Int
                            val third: Int
                            if (cachedStart >= 0) {
                                start = cachedStart
                                third = if (isDash) dashBreakThird else starBreakThird
                            } else {
                                val bounds = thematicBreakBounds(line, ch)
                                start = bounds.first
                                third = bounds.second
                                if (isDash) {
                                    dashBreakStart = start
                                    dashBreakThird = third
                                } else {
                                    starBreakStart = start
                                    starBreakThird = third
                                }
                            }
                            if (markerStart in start..third) break
                        }
                        markerStart + 1
                    }
                    in '0'..'9' -> orderedListMarkerEnd(line, markerStart)
                    else -> -1
                }
                if (markerEnd < 0 || (markerEnd < line.length && line[markerEnd] != ' ')) break
                val afterMarkerBlank = markerEnd > lastNonBlank
                val separatorSpaces = if (afterMarkerBlank) 1 else countLeadingSpaces(line, markerEnd).let {
                    if (it > 4) 1 else it
                }
                containers += (markerEnd - cursor) + separatorSpaces
                if (afterMarkerBlank) {
                    cursor = line.length
                    break
                }
                cursor = markerEnd + separatorSpaces
            }
        }

        val fenceSpaces = if (cursor <= lastNonBlank) countLeadingSpaces(line, cursor) else 4
        val delimStart = cursor + fenceSpaces
        val delimChar = if (fenceSpaces <= 3 && delimStart < line.length) line[delimStart] else '\u0000'
        val delimLength = if (delimChar == '`' || delimChar == '~') {
            var end = delimStart
            while (end < line.length && line[end] == delimChar) end++
            end - delimStart
        } else {
            0
        }
        val delimEnd = delimStart + delimLength
        val opensFence = fenceLength == 0 && delimLength >= 3 &&
            (delimChar == '~' || line.indexOf('`', delimEnd) == -1)
        val closesFence = fenceLength > 0 && delimChar == fenceChar && delimLength >= fenceLength &&
            delimEnd > lastNonBlank

        when {
            opensFence -> {
                fenceChar = delimChar
                fenceLength = delimLength
                if (containers.isEmpty()) null else MarkdownLine(line)
            }
            closesFence -> {
                fenceChar = '\u0000'
                fenceLength = 0
                if (containers.isEmpty()) null else MarkdownLine(line)
            }
            fenceLength > 0 -> MarkdownLine(line, listOf(MarkdownSpan(0, line.length, true)))
            else -> renderInlineMarkdownLine(line)
        }
    }
}

private fun countLeadingSpaces(line: String, start: Int): Int {
    var index = start
    while (index < line.length && line[index] == ' ') index++
    return index - start
}

private fun hasSpaces(line: String, start: Int, count: Int): Boolean {
    if (start + count > line.length) return false
    for (index in start until start + count) {
        if (line[index] != ' ') return false
    }
    return true
}

private fun orderedListMarkerEnd(line: String, start: Int): Int {
    var index = start
    val limit = minOf(line.length, start + 9)
    while (index < limit && line[index] in '0'..'9') index++
    return if (index > start && index < line.length && (line[index] == '.' || line[index] == ')')) {
        index + 1
    } else {
        -1
    }
}

private fun thematicBreakBounds(line: String, ch: Char): Pair<Int, Int> {
    var count = 0
    var thirdFromEnd = -1
    var index = line.length - 1
    while (index >= 0) {
        val current = line[index]
        if (current == ch) {
            count++
            if (count == 3) thirdFromEnd = index
        } else if (current != ' ') {
            break
        }
        index--
    }
    return (index + 1) to thirdFromEnd
}

private fun renderInlineMarkdownLine(line: String): MarkdownLine {
    val heading = MarkdownHeading.find(line)
    val source = if (heading == null) line else line.substring(heading.range.last + 1)
    val spans = mutableListOf<MarkdownSpan>()
    val text = buildString {
        var cursor = 0
        for (match in InlineMarkdown.findAll(source)) {
            append(source, cursor, match.range.first)
            val start = length
            val code = match.groups[1] != null
            append(match.groups[2]?.value ?: match.groups[3]?.value ?: match.groups[4]?.value.orEmpty())
            spans += MarkdownSpan(start, length, code)
            cursor = match.range.last + 1
        }
        append(source, cursor, source.length)
    }
    if (heading != null) spans.add(0, MarkdownSpan(0, text.length, false))
    return MarkdownLine(text, spans)
}
