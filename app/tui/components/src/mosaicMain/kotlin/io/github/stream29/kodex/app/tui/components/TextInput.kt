@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.app.tui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import com.jakewharton.mosaic.focus.FocusRequester
import com.jakewharton.mosaic.focus.focusCursor
import com.jakewharton.mosaic.focus.focusRequester
import com.jakewharton.mosaic.focus.focusable
import com.jakewharton.mosaic.layout.KeyEvent
import com.jakewharton.mosaic.layout.PointerEvent
import com.jakewharton.mosaic.layout.onKeyEvent
import com.jakewharton.mosaic.layout.onPasteEvent
import com.jakewharton.mosaic.layout.onPointerEvent
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.text.AnnotatedString
import com.jakewharton.mosaic.text.buildAnnotatedString
import com.jakewharton.mosaic.ui.Text
import com.jakewharton.mosaic.ui.TextStyle
import io.github.stream29.kodex.frontend.component.widgets.ui.collapseSingleLineBreaks
import io.github.stream29.kodex.utils.terminaltext.TerminalCellSegment
import io.github.stream29.kodex.utils.terminaltext.takeFirstFittingTerminalWidth
import io.github.stream29.kodex.utils.terminaltext.terminalCellSegments
import io.github.stream29.kodex.utils.terminaltext.terminalCellWidth

@Immutable
public actual class TextInputLayout private constructor(
    private val visualLines: List<VisualLine>,
    private val maximumVisibleRows: Int,
    public actual val width: Int,
    public actual val cursorColumn: Int,
    public actual val cursorRow: Int,
    public actual val cursorContentColumn: Int,
) {
    public actual val lines: List<String> = visualLines.map { it.prefix + it.content }

    public actual val rowCount: Int
        get() = visualLines.size

    public actual val visibleRowCount: Int
        get() = minOf(rowCount, maximumVisibleRows).coerceAtLeast(1)

    public actual fun withViewportRows(maximumRows: Int): TextInputLayout {
        require(maximumRows > 0) { "A text-input viewport must contain at least one row." }
        return TextInputLayout(
            visualLines = visualLines,
            maximumVisibleRows = maximumRows,
            width = width,
            cursorColumn = cursorColumn,
            cursorRow = cursorRow,
            cursorContentColumn = cursorContentColumn,
        )
    }

    public actual fun visibleText(
        firstRow: Int,
        rowCount: Int,
    ): AnnotatedString {
        val safeFirst = firstRow.coerceIn(0, (this.rowCount - 1).coerceAtLeast(0))
        val safeEnd = (safeFirst + rowCount.coerceAtLeast(1)).coerceAtMost(this.rowCount)
        return buildAnnotatedString {
            visualLines.subList(safeFirst, safeEnd).forEachIndexed { index, line ->
                if (index > 0) append('\n')
                append(line.prefix)
                append(line.content)
            }
        }
    }

    public actual fun sourceOffsetAt(column: Int, row: Int): Int {
        val line = visualLines[row.coerceIn(0, visualLines.lastIndex)]
        return line.sourceOffsetAt(column)
    }

    internal fun sourceOffsetAtContentColumn(row: Int, contentColumn: Int): Int {
        val clampedRow = row.coerceIn(0, visualLines.lastIndex)
        val line = visualLines[clampedRow]
        val offset = line.sourceOffsetAtContentColumn(contentColumn)
        val nextLine = visualLines.getOrNull(clampedRow + 1)
        return if (nextLine != null && offset == nextLine.sourceStart && line.hasSegments) {
            line.lastSegmentSourceStart
        } else {
            offset
        }
    }

    public actual companion object {
        public actual fun create(
            value: TextInputValue,
            width: Int,
            firstLinePrefix: String,
            continuationLinePrefix: String,
            softWrap: Boolean,
        ): TextInputLayout {
            val safeWidth = width.coerceAtLeast(1)
            val safeOffset = value.cursorOffset.coerceIn(0, value.text.length)
            val visualLines = if (softWrap) {
                softWrappedLines(
                    text = value.text,
                    width = safeWidth,
                    firstLinePrefix = firstLinePrefix,
                    continuationLinePrefix = continuationLinePrefix,
                )
            } else {
                clippedHardLines(
                    text = value.text,
                    cursorOffset = safeOffset,
                    width = safeWidth,
                    firstLinePrefix = firstLinePrefix,
                    continuationLinePrefix = continuationLinePrefix,
                )
            }
            val cursorRow = visualLines.indexOfLast { line ->
                safeOffset in line.sourceStart..line.sourceEnd
            }.coerceAtLeast(0)
            val cursorLine = visualLines[cursorRow]
            val cursorContentColumn = cursorLine.contentColumnAt(safeOffset)
            val cursorColumn = (cursorLine.prefixWidth + cursorContentColumn).coerceIn(0, safeWidth - 1)
            return TextInputLayout(
                visualLines = visualLines,
                maximumVisibleRows = Int.MAX_VALUE,
                width = safeWidth,
                cursorColumn = cursorColumn,
                cursorRow = cursorRow,
                cursorContentColumn = cursorContentColumn,
            )
        }
    }
}

@Composable
public actual fun TextInput(
    state: TextInputState,
    layout: TextInputLayout,
    modifier: Modifier,
    focusRequester: FocusRequester?,
    autoFocus: Boolean,
    enabled: Boolean,
    onKeyEvent: ((KeyEvent) -> Boolean)?,
    onValueChanged: ((TextInputValue) -> Unit)?,
    readOnly: Boolean,
    multiline: Boolean,
    isReadOnly: () -> Boolean,
) {
    val latestOnKeyEvent = rememberUpdatedState(onKeyEvent)
    val latestOnValueChanged = rememberUpdatedState(onValueChanged)
    val latestReadOnly = rememberUpdatedState(readOnly)
    val latestIsReadOnly = rememberUpdatedState(isReadOnly)
    val requesterModifier = if (focusRequester == null) Modifier else Modifier.focusRequester(focusRequester)
    val firstVisibleRow = state.resolvedScrollOffset(layout)
    val cursorViewportRow =
        (layout.cursorRow - firstVisibleRow).coerceIn(0, layout.visibleRowCount - 1)
    val scrollableState = rememberScrollableState(
        consumeScrollDelta = { delta -> state.scrollBy(delta, layout) },
        canScrollBackward = { state.resolvedScrollOffset(layout) > 0 },
        canScrollForward = {
            state.resolvedScrollOffset(layout) <
                (layout.rowCount - layout.visibleRowCount).coerceAtLeast(0)
        },
    )
    var pointerPressed by remember(state) { mutableStateOf(false) }

    SideEffect {
        state.commitViewport(layout, firstVisibleRow)
    }

    fun isLocked(): Boolean = latestReadOnly.value || latestIsReadOnly.value()

    fun notifyIfChanged(changed: Boolean) {
        if (changed && !isLocked()) latestOnValueChanged.value?.invoke(state.value)
    }

    fun applyEdit(edit: TextInputEdit) {
        if (!isLocked()) notifyIfChanged(state.edit(edit))
    }

    fun moveCursor(movement: TextInputMovement) {
        notifyIfChanged(
            state.moveCursor(
                movement = movement,
                layout = layout,
            ),
        )
    }

    fun pointerOffset(event: PointerEvent): Int {
        val row = (firstVisibleRow + event.position.y).coerceIn(0, layout.rowCount - 1)
        return layout.sourceOffsetAt(column = event.position.x, row = row)
    }

    val inputModifier = if (enabled) {
        modifier
            .then(requesterModifier)
            .focusable(autoFocus = autoFocus)
            .focusCursor(layout.cursorColumn, cursorViewportRow)
            .scrollable(state = scrollableState)
            .onPasteEvent { event ->
                if (isLocked()) return@onPasteEvent true
                val inserted = if (multiline) event.text.normalizeLineEndings() else collapseSingleLineBreaks(event.text)
                if (inserted.isNotEmpty()) applyEdit(TextInputEdit.Insert(inserted))
                true
            }
            .onKeyEvent { event ->
                val locked = isLocked()
                when {
                    locked && event.key == "Enter" -> true
                    !locked && latestOnKeyEvent.value?.invoke(event) == true -> true
                    event.matchesControlKey("z") -> {
                        if (!locked) notifyIfChanged(state.undo())
                        true
                    }

                    event.matchesControlKey("y") -> {
                        if (!locked) notifyIfChanged(state.redo())
                        true
                    }

                    event.matchesControlKey("w") -> {
                        applyEdit(TextInputEdit.DeletePreviousWord)
                        true
                    }

                    event.key == "Backspace" && !event.ctrl && !event.alt -> {
                        applyEdit(TextInputEdit.DeleteBeforeCursor)
                        true
                    }

                    event.key == "Delete" && !event.ctrl && !event.alt -> {
                        applyEdit(TextInputEdit.DeleteAtCursor)
                        true
                    }

                    event.key == "ArrowLeft" && !event.ctrl && !event.alt && !event.shift -> {
                        moveCursor(TextInputMovement.Left)
                        true
                    }

                    event.key == "ArrowRight" && !event.ctrl && !event.alt && !event.shift -> {
                        moveCursor(TextInputMovement.Right)
                        true
                    }

                    event.key == "ArrowUp" && !event.ctrl && !event.alt && !event.shift -> {
                        if (layout.cursorRow == 0) {
                            false
                        } else {
                            moveCursor(TextInputMovement.Up)
                            true
                        }
                    }

                    event.key == "ArrowDown" && !event.ctrl && !event.alt && !event.shift -> {
                        if (layout.cursorRow == layout.rowCount - 1) {
                            false
                        } else {
                            moveCursor(TextInputMovement.Down)
                            true
                        }
                    }

                    event.key == "Home" && !event.alt && !event.shift -> {
                        moveCursor(
                            movement = if (event.ctrl) {
                                TextInputMovement.DocumentStart
                            } else {
                                TextInputMovement.LineStart
                            },
                        )
                        true
                    }

                    event.key == "End" && !event.alt && !event.shift -> {
                        moveCursor(
                            movement = if (event.ctrl) {
                                TextInputMovement.DocumentEnd
                            } else {
                                TextInputMovement.LineEnd
                            },
                        )
                        true
                    }

                    !event.ctrl && !event.alt && event.key.isSingleScalar() -> {
                        val inserted = if (multiline) event.key else collapseSingleLineBreaks(event.key)
                        if (inserted.isNotEmpty()) applyEdit(TextInputEdit.Insert(inserted, mergeWithPrevious = true))
                        true
                    }

                    else -> false
                }
            }
            .onPointerEvent { event ->
                when (event.type) {
                    MouseEvent.Type.Press -> {
                        if (event.button != MouseEvent.Button.Left || event.shift) {
                            return@onPointerEvent false
                        }
                        pointerPressed = true
                        notifyIfChanged(state.placeCursor(pointerOffset(event)))
                        true
                    }

                    MouseEvent.Type.Drag -> pointerPressed

                    MouseEvent.Type.Release -> {
                        if (!pointerPressed) return@onPointerEvent false
                        pointerPressed = false
                        true
                    }

                    MouseEvent.Type.Motion -> false
                }
            }
    } else {
        modifier
    }
    Text(
        value = layout.visibleText(firstRow = firstVisibleRow),
        modifier = inputModifier,
        textStyle = if (enabled) TextStyle.Unspecified else TextStyle.Dim,
    )
}

@Immutable
private data class HardLine(
    val sourceStart: Int,
    val sourceEnd: Int,
)

@Immutable
private data class DisplayUnit(
    val start: Int,
    val end: Int,
    val width: Int,
)

@Immutable
private class VisualLine(
    val prefix: String,
    private val sourceBase: Int,
    val content: String = "",
    private val segments: List<TerminalCellSegment> = emptyList(),
    private val segmentStart: Int = 0,
    private val segmentEnd: Int = segments.size,
    val contentWidth: Int = 0,
) {
    // Soft rows share hard-line offsets; clipped rows also slice from the hard line's segments.
    val sourceStart: Int
        get() = if (segmentStart == segmentEnd) sourceBase else sourceBase + segments[segmentStart].sourceStart

    val sourceEnd: Int
        get() = if (segmentStart == segmentEnd) sourceBase else sourceBase + segments[segmentEnd - 1].sourceEnd

    val hasSegments: Boolean
        get() = segmentStart < segmentEnd

    val lastSegmentSourceStart: Int
        get() = sourceBase + segments[segmentEnd - 1].sourceStart

    val prefixWidth: Int = prefix.terminalCellWidth()

    fun contentColumnAt(offset: Int): Int {
        val clamped = offset.coerceIn(sourceStart, sourceEnd)
        if (segmentStart == segmentEnd || clamped <= sourceStart) return 0
        if (clamped >= sourceEnd) return contentWidth
        val localOffset = clamped - sourceBase
        var cellStart = 0
        for (index in segmentStart until segmentEnd) {
            val segment = segments[index]
            if (localOffset <= segment.sourceStart) return cellStart
            // Strict interior of a positive-width raw grapheme displays at its cluster start;
            // zero-width segments add zero cells so both boundaries keep the same column.
            if (localOffset < segment.sourceEnd) return cellStart
            cellStart += segment.cellWidth
            if (localOffset == segment.sourceEnd) return cellStart
        }
        return contentWidth
    }

    fun sourceOffsetAt(column: Int): Int {
        val contentColumn = column - prefixWidth
        if (contentColumn <= 0) return sourceStart
        var cellEnd = 0
        for (index in segmentStart until segmentEnd) {
            val segment = segments[index]
            val cellStart = cellEnd
            cellEnd += segment.cellWidth
            if (segment.cellWidth <= 0 || cellEnd <= contentColumn) continue
            val distance = contentColumn - cellStart
            return sourceBase + if (distance * 2 < segment.cellWidth) segment.sourceStart else segment.sourceEnd
        }
        return sourceEnd
    }

    fun sourceOffsetAtContentColumn(contentColumn: Int): Int {
        if (contentColumn <= 0) return sourceStart
        var cellEnd = 0
        for (index in segmentStart until segmentEnd) {
            val segment = segments[index]
            cellEnd += segment.cellWidth
            if (cellEnd > contentColumn) return sourceBase + segment.sourceStart
            if (cellEnd == contentColumn) return sourceBase + segment.sourceEnd
        }
        return sourceEnd
    }
}

private fun clippedHardLines(
    text: String,
    cursorOffset: Int,
    width: Int,
    firstLinePrefix: String,
    continuationLinePrefix: String,
): List<VisualLine> {
    val hardLines = text.hardLines()
    val cursorHardLine = hardLines.indexOfFirst { cursorOffset <= it.sourceEnd }.coerceAtLeast(0)
    return hardLines.mapIndexed { index, hardLine ->
        val prefix = if (index == 0) firstLinePrefix else continuationLinePrefix
        val available = (width - prefix.terminalCellWidth()).coerceAtLeast(0)
        val cursorInHard = if (index == cursorHardLine) {
            (cursorOffset - hardLine.sourceStart).coerceIn(0, hardLine.sourceEnd - hardLine.sourceStart)
        } else {
            0
        }
        if (hardLine.sourceStart == hardLine.sourceEnd || available <= 0) {
            return@mapIndexed VisualLine(prefix = prefix, sourceBase = hardLine.sourceStart + cursorInHard)
        }

        val hardContent = text.substring(hardLine.sourceStart, hardLine.sourceEnd)
        val segments = hardContent.terminalCellSegments()
        if (index != cursorHardLine) {
            val endSegment = fittingPrefixSegmentEnd(segments, available)
            if (endSegment == 0) {
                return@mapIndexed VisualLine(prefix = prefix, sourceBase = hardLine.sourceStart)
            }
            return@mapIndexed visualLineSlice(prefix, hardLine.sourceStart, hardContent, segments, 0, endSegment)
        }

        val units = displayUnits(segments)
        val limit = available.toLong()
        var leftUnit = 0
        var rightUnit = 0
        var usedWidth = 0L
        var found = false
        for (unitIndex in units.indices) {
            val unit = units[unitIndex]
            val unitStartOffset = segments[unit.start].sourceStart
            val unitEndOffset = segments[unit.end - 1].sourceEnd
            if (cursorInHard < unitStartOffset) {
                leftUnit = unitIndex
                rightUnit = unitIndex
                found = true
                break
            }
            if (cursorInHard == unitStartOffset) {
                leftUnit = unitIndex
                rightUnit = unitIndex
                found = true
                break
            }
            if (cursorInHard < unitEndOffset) {
                if (unit.width.toLong() > limit) {
                    return@mapIndexed VisualLine(prefix = prefix, sourceBase = hardLine.sourceStart + cursorInHard)
                }
                leftUnit = unitIndex
                rightUnit = unitIndex + 1
                usedWidth = unit.width.toLong()
                found = true
                break
            }
        }
        if (!found) {
            leftUnit = units.size
            rightUnit = units.size
        }
        while (leftUnit > 0 && usedWidth + units[leftUnit - 1].width <= limit) {
            leftUnit--
            usedWidth += units[leftUnit].width
        }
        while (rightUnit < units.size && usedWidth + units[rightUnit].width <= limit) {
            usedWidth += units[rightUnit].width
            rightUnit++
        }
        if (leftUnit == rightUnit) {
            VisualLine(prefix = prefix, sourceBase = hardLine.sourceStart + cursorInHard)
        } else {
            visualLineSlice(
                prefix = prefix,
                sourceBase = hardLine.sourceStart,
                hardContent = hardContent,
                segments = segments,
                segmentStart = units[leftUnit].start,
                segmentEnd = units[rightUnit - 1].end,
                contentWidth = usedWidth.toInt(),
            )
        }
    }
}

private fun displayUnits(segments: List<TerminalCellSegment>): List<DisplayUnit> {
    if (segments.isEmpty()) return emptyList()
    val firstPositive = segments.indexOfFirst { it.cellWidth > 0 }
    if (firstPositive < 0) return listOf(DisplayUnit(0, segments.size, 0))
    return buildList {
        var unitStart = 0
        var positive = firstPositive
        for (index in firstPositive + 1 until segments.size) {
            if (segments[index].cellWidth > 0) {
                add(DisplayUnit(unitStart, index, segments[positive].cellWidth))
                unitStart = index
                positive = index
            }
        }
        add(DisplayUnit(unitStart, segments.size, segments[positive].cellWidth))
    }
}

private fun fittingPrefixSegmentEnd(segments: List<TerminalCellSegment>, available: Int): Int {
    if (available <= 0 || segments.isEmpty()) return 0
    var end = 0
    var used = 0L
    var seenPositive = false
    val limit = available.toLong()
    for (index in segments.indices) {
        val segmentWidth = segments[index].cellWidth
        if (segmentWidth > 0) {
            if (used + segmentWidth > limit) return end
            used += segmentWidth
            seenPositive = true
        }
        if (seenPositive) end = index + 1
    }
    return segments.size
}

private fun visualLineSlice(
    prefix: String,
    sourceBase: Int,
    hardContent: String,
    segments: List<TerminalCellSegment>,
    segmentStart: Int,
    segmentEnd: Int,
    contentWidth: Int = (segmentStart until segmentEnd).sumOf { segments[it].cellWidth },
): VisualLine {
    val content = if (segmentStart == 0 && segmentEnd == segments.size) {
        hardContent
    } else {
        hardContent.substring(segments[segmentStart].sourceStart, segments[segmentEnd - 1].sourceEnd)
    }
    return VisualLine(
        prefix = prefix,
        sourceBase = sourceBase,
        content = content,
        segments = segments,
        segmentStart = segmentStart,
        segmentEnd = segmentEnd,
        contentWidth = contentWidth,
    )
}

private fun softWrappedLines(
    text: String,
    width: Int,
    firstLinePrefix: String,
    continuationLinePrefix: String,
): List<VisualLine> = buildList {
    val hardLines = text.hardLines()
    hardLines.forEachIndexed { hardLineIndex, hardLine ->
        if (hardLine.sourceStart == hardLine.sourceEnd) {
            val prefix = fittingPrefix(
                requested = if (isEmpty()) firstLinePrefix else continuationLinePrefix,
                width = width,
                firstContentWidth = 1,
            )
            add(VisualLine(prefix = prefix, sourceBase = hardLine.sourceStart))
            return@forEachIndexed
        }

        val hardContent = text.substring(hardLine.sourceStart, hardLine.sourceEnd)
        val segments = hardContent.terminalCellSegments()
        var segmentIndex = 0
        while (segmentIndex < segments.size) {
            var firstPositiveWidth = 0
            for (index in segmentIndex until segments.size) {
                if (segments[index].cellWidth > 0) {
                    firstPositiveWidth = segments[index].cellWidth
                    break
                }
            }
            val prefix = fittingPrefix(
                requested = if (isEmpty()) firstLinePrefix else continuationLinePrefix,
                width = width,
                firstContentWidth = firstPositiveWidth,
            )
            val available = (width - prefix.terminalCellWidth()).coerceAtLeast(0)
            val rowStartIndex = segmentIndex
            var contentWidth = 0L
            while (segmentIndex < segments.size) {
                val segment = segments[segmentIndex]
                if (segment.cellWidth > 0 && contentWidth > 0L && contentWidth + segment.cellWidth > available.toLong()) {
                    break
                }
                contentWidth += segment.cellWidth
                segmentIndex++
            }
            add(
                visualLineSlice(
                    prefix = prefix,
                    sourceBase = hardLine.sourceStart,
                    hardContent = hardContent,
                    segments = segments,
                    segmentStart = rowStartIndex,
                    segmentEnd = segmentIndex,
                    contentWidth = contentWidth.toInt(),
                ),
            )

            if (
                hardLineIndex == hardLines.lastIndex &&
                segmentIndex == segments.size &&
                contentWidth > 0L &&
                contentWidth >= available.toLong()
            ) {
                val cursorPrefix = fittingPrefix(
                    requested = continuationLinePrefix,
                    width = width,
                    firstContentWidth = 1,
                )
                add(VisualLine(prefix = cursorPrefix, sourceBase = hardLine.sourceEnd))
            }
        }
    }
}

private fun fittingPrefix(requested: String, width: Int, firstContentWidth: Int): String {
    var prefix = requested.takeFirstFittingTerminalWidth(width)
    val available = (width - prefix.terminalCellWidth()).coerceAtLeast(0)
    if (firstContentWidth > available) {
        val reservedContentWidth = minOf(firstContentWidth, width)
        prefix = requested.takeFirstFittingTerminalWidth(width - reservedContentWidth)
    }
    return prefix
}

private fun String.hardLines(): List<HardLine> = buildList {
    var start = 0
    this@hardLines.forEachIndexed { index, character ->
        if (character == '\n') {
            add(HardLine(sourceStart = start, sourceEnd = index))
            start = index + 1
        }
    }
    add(HardLine(sourceStart = start, sourceEnd = length))
}

private fun String.normalizeLineEndings(): String {
    if ('\r' !in this) return this
    return buildString(length) {
        var index = 0
        while (index < this@normalizeLineEndings.length) {
            val character = this@normalizeLineEndings[index]
            if (character == '\r') {
                append('\n')
                if (this@normalizeLineEndings.getOrNull(index + 1) == '\n') index++
            } else {
                append(character)
            }
            index++
        }
    }
}

private fun KeyEvent.matchesControlKey(expected: String): Boolean =
    ctrl && !alt && !shift && key.equals(expected, ignoreCase = true)

private fun String.isSingleScalar(): Boolean = length == 1 ||
    (length == 2 && first().isHighSurrogate() && last().isLowSurrogate())
