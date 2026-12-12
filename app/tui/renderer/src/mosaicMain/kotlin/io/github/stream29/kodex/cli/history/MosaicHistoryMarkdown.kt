package io.github.stream29.kodex.cli.history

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
import io.github.stream29.kodex.cli.components.TuiTheme
import io.github.stream29.kodex.cli.components.wrapToTerminalWidth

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

internal fun markdownLines(value: String): List<MarkdownLine> {
    var fence: String? = null
    return value.lines().mapNotNull { line ->
        val leadingSpaces = line.takeWhile { it == ' ' }.length
        val rest = if (leadingSpaces <= 3) line.substring(leadingSpaces) else null
        val delimiter = rest?.let {
            it.takeWhile { ch -> ch == '`' }.takeIf { seq -> seq.length >= 3 }
                ?: it.takeWhile { ch -> ch == '~' }.takeIf { seq -> seq.length >= 3 }
        }
        val remainder = if (rest != null && delimiter != null) rest.substring(delimiter.length) else null
        val opensFence = fence == null && delimiter != null && remainder != null &&
            (delimiter.first() == '~' || '`' !in remainder)
        val closesFence = fence != null && delimiter != null && remainder != null &&
            delimiter.first() == fence.first() && delimiter.length >= fence.length && remainder.isBlank()
        when {
            opensFence -> { fence = delimiter; null }
            closesFence -> { fence = null; null }
            fence != null -> MarkdownLine(line, listOf(MarkdownSpan(0, line.length, true)))
            else -> {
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
                MarkdownLine(text, spans)
            }
        }
    }
}
