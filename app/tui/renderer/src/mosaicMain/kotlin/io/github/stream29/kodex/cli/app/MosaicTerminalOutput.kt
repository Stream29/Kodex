package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.*
import com.jakewharton.mosaic.focus.FocusRequester
import com.jakewharton.mosaic.layout.*
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.ui.Box
import com.jakewharton.mosaic.ui.BoxScope
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Text
import com.jakewharton.mosaic.ui.TextStyle
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.TerminalOutputItem
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.TerminalOutputState
import io.github.stream29.kodex.app.tui.components.*
import io.github.stream29.kodex.app.tui.renderer.components.*
import io.github.stream29.kodex.frontend.component.widgets.components.*
import io.github.stream29.kodex.utils.terminaltext.takeFirstFittingTerminalWidth
import io.github.stream29.kodex.utils.terminaltext.terminalCellSegments
import io.github.stream29.kodex.utils.terminaltext.terminalCellWidth
import kotlinx.coroutines.flow.StateFlow

internal object MosaicTerminalOutputPlacement : SidebarShellOutputPlacement

@Composable
internal fun BoxScope.MosaicTerminalHover(
    anchor: TuiPopupAnchor, side: SessionSidebarSide, columns: Int, rows: Int,
    preview: SidebarTerminalPreview, output: StateFlow<TerminalOutputState>, onHoverChanged: (Boolean) -> Unit,
) {
    val state by output.collectAsState()
    val colors = TuiTheme.colorScheme
    val details = remember(preview) {
        (preview.metadataLines + preview.command).joinToString("\n") { source ->
            buildString {
                source.forEach {
                    when (it) {
                        '\n', '\r' -> append(it)
                        '\t' -> append("    ")
                        in '\u0000'..'\u001f', in '\u007f'..'\u009f' -> append('�')
                        else -> append(it)
                    }
                }
            }
        }
    }
    val width = remember(preview, details, columns) {
        maxOf(36, preview.title.terminalCellWidth(), details.lineSequence().maxOf(String::terminalCellWidth))
            .coerceAtMost(columns)
    }
    val lines = remember(details, width) { details.wrapToTerminalWidth(width) }
    // Reserve space for the live tail without hiding metadata or a short command: both panes scroll independently.
    val height = (lines.size + 6).coerceAtMost(rows)
    val maxDetails = if (height < 4) (height - 1).coerceAtLeast(0) else maxOf((height - 1) / 2, height - 5)
    val detailsHeight = minOf(lines.size, maxDetails)
    val showStatus = height - detailsHeight >= 2
    val outputHeight = (height - 1 - detailsHeight - if (showStatus) 1 else 0).coerceAtLeast(0)
    val summaryCache = remember(output, width) { TerminalContinuationSummaryCache() }
    val layout = remember(state, width, summaryCache) { TerminalCellLines(state, width, summaryCache) }
    var pausedAt by remember(output, anchor) { mutableStateOf<TerminalLineAnchor?>(null) }
    val start = layout.start(pausedAt, outputHeight)
    TuiPopup(
        anchor = anchor,
        onDismissRequest = null,
        positionProvider = remember(side, columns, rows) { SidebarHoverPopupPositionProvider(side, columns, rows) },
        modifier = Modifier.width(width).height(height)
            .drawBehind { drawRect(char = ' ', textStyle = TextStyle.Empty) }
            .background(colors.surfaceContainer)
            .onPointerHover(onPointerEnter = { onHoverChanged(true) }, onPointerExit = { onHoverChanged(false) }),
    ) {
        Column(Modifier.fillMaxSize()) {
            EllipsizedText(
                preview.title, Modifier.fillMaxWidth().background(colors.surfaceContainerHigh), color = colors.onSurface,
            )
            if (detailsHeight > 0) {
                LazyColumn(Modifier.fillMaxWidth().height(detailsHeight)) {
                    items(lines) { line -> Text(line.ifEmpty { " " }, color = colors.onSurface) }
                }
            }
            if (showStatus) EllipsizedText(
                terminalOutputStatus(state.phase, state.items.isNotEmpty()), Modifier.fillMaxWidth(),
                color = colors.onSurfaceVariant,
            )
            if (start != null) Column(
                Modifier.fillMaxWidth().height(outputHeight).onPointerEvent { event ->
                    if (event.type != MouseEvent.Type.Press) return@onPointerEvent false
                    val delta = when (event.button) {
                        MouseEvent.Button.WheelUp -> -3
                        MouseEvent.Button.WheelDown -> 3
                        else -> return@onPointerEvent false
                    }
                    val next = layout.scroll(start, delta, outputHeight)
                    if (delta > 0 && next == layout.start(null, outputHeight)) {
                        if (pausedAt == null && next == start) return@onPointerEvent false
                        pausedAt = null
                        return@onPointerEvent true
                    }
                    if (next == start) return@onPointerEvent false
                    pausedAt = layout.anchor(next)
                    true
                },
            ) {
                layout.visible(start, outputHeight).forEach { line ->
                    Text(
                        line.text,
                        color = when {
                            line.isFailure -> colors.error
                            line.marker -> colors.onSurfaceVariant
                            else -> colors.onSurface
                        },
                    )
                }
            }
        }
    }
}

@Composable
internal fun BoxScope.MosaicTerminalOutput(
    columns: Int, rows: Int, title: String, command: String, output: StateFlow<TerminalOutputState>,
    dismissLabel: String = "Back", onBack: () -> Unit,
) {
    val state by output.collectAsState()
    val width = (columns - 2).coerceIn(1, 84)
    val height = (rows - 2).coerceIn(1, 36)
    val showTitle = height >= 3
    val status = height >= 4
    val showCommand = height >= 6
    var pausedAt by remember(output) { mutableStateOf<TerminalLineAnchor?>(null) }
    val baseBodyHeight = (height - 1 - listOf(showTitle, status, showCommand).count { it }).coerceAtLeast(0)
    val affordance = pausedAt != null && baseBodyHeight >= 2
    val bodyHeight = if (affordance) baseBodyHeight - 1 else baseBodyHeight
    val pausedBodyHeight = if (baseBodyHeight >= 2) baseBodyHeight - 1 else baseBodyHeight
    val summaryCache = remember(output, width) { TerminalContinuationSummaryCache() }
    val layout = remember(state, width, summaryCache) { TerminalCellLines(state, width, summaryCache) }
    val start = layout.start(pausedAt, bodyHeight)
    val back = remember { FocusRequester() }
    val commandLine = remember(command) {
        command.map { if (it in '\u0000'..'\u001f' || it in '\u007f'..'\u009f') ' ' else it }.joinToString("")
    }
    LaunchedEffect(back) {
        repeat(3) {
            withFrameNanos { }
            if (back.requestFocus()) return@LaunchedEffect
        }
    }
    fun scroll(delta: Int): Boolean {
        val current = start ?: return false
        val next = layout.scroll(current, delta, bodyHeight)
        if (delta > 0 && next == layout.start(null, bodyHeight)) {
            if (pausedAt == null && next == current) return false
            pausedAt = null
            return true
        }
        if (next == current) return false
        pausedAt = layout.anchor(next)
        return true
    }
    fun page(event: KeyEvent): Boolean {
        if (event.alt || event.ctrl || event.shift) return false
        val direction = when (event.key) {
            "PageUp" -> -1
            "PageDown" -> 1
            else -> return false
        }
        val step = if (direction < 0 && pausedAt == null) pausedBodyHeight else bodyHeight
        scroll(direction * step.coerceAtLeast(1))
        return true
    }
    TuiDialog(
        onDismissRequest = onBack,
        modifier = Modifier.width(width).height(height).background(TuiTheme.colorScheme.surfaceContainer),
    ) {
        Column(Modifier.fillMaxSize().onPreviewKeyEvent(::page)) {
            if (showTitle) EllipsizedText(
                title,
                Modifier.fillMaxWidth().background(TuiTheme.colorScheme.surfaceContainerHigh),
                color = TuiTheme.colorScheme.onSurface,
            )
            if (showCommand) EllipsizedText(commandLine, Modifier.fillMaxWidth(), color = TuiTheme.colorScheme.onSurface)
            if (status) EllipsizedText(
                terminalOutputStatus(state.phase, state.items.isNotEmpty()), Modifier.fillMaxWidth(),
                color = TuiTheme.colorScheme.onSurface,
            )
            if (bodyHeight > 0) Box(
                Modifier.fillMaxWidth().height(bodyHeight).onPointerEvent { event ->
                    if (event.type != MouseEvent.Type.Press) return@onPointerEvent false
                    when (event.button) {
                        MouseEvent.Button.WheelUp -> scroll(-3)
                        MouseEvent.Button.WheelDown -> scroll(3)
                        else -> false
                    }
                },
            ) {
                Column {
                    if (start != null) layout.visible(start, bodyHeight).forEach { line ->
                        Text(
                            line.text,
                            color = when {
                                line.isFailure -> TuiTheme.colorScheme.error
                                line.marker -> TuiTheme.colorScheme.onSurfaceVariant
                                else -> TuiTheme.colorScheme.onSurface
                            },
                        )
                    }
                }
            }
            if (affordance) MosaicHistorySeparatorRenderer(width).Separator(null, true) {
                back.requestFocus()
                pausedAt = null
            }
            TuiButton(dismissLabel, focusRequester = back, onKeyEvent = ::page, autoFocus = true, onClick = onBack)
        }
    }
}

private data class TerminalLineAnchor(val id: Long, val offset: Int)
private data class TerminalCellPosition(val index: Int, val line: Int) : Comparable<TerminalCellPosition> {
    override fun compareTo(other: TerminalCellPosition): Int =
        if (index != other.index) index.compareTo(other.index) else line.compareTo(other.line)
}
private data class TerminalCellLine(val text: String, val marker: Boolean, val isFailure: Boolean)

private data class TerminalPieceSummary(
    val id: Long,
    val incomingWidth: Int?,
    val outgoingWidth: Int,
    val hasLineStart: Boolean,
)

private class TerminalContinuationSummaryCache {
    private val summaries = HashMap<Long, TerminalPieceSummary>()

    fun get(id: Long): TerminalPieceSummary? = summaries[id]

    fun put(summary: TerminalPieceSummary) {
        summaries[summary.id] = summary
    }

    fun retainSnapshot(items: List<TerminalOutputItem>) {
        if (summaries.isEmpty()) return
        var firstTextId: Long? = null
        for (index in items.indices) {
            val item = items[index]
            if (item is TerminalOutputItem.Text) {
                firstTextId = item.id
                break
            }
        }
        val firstId = firstTextId ?: run {
            summaries.clear()
            return
        }
        var lastTextId = firstId
        for (index in items.lastIndex downTo 0) {
            val item = items[index]
            if (item is TerminalOutputItem.Text) {
                lastTextId = item.id
                break
            }
        }
        summaries.entries.removeAll { (id, _) -> id < firstId || id > lastTextId }
    }
}

private val EmptyIntArray = IntArray(0)

private fun String.isPrintableAscii(): Boolean = all { it in ' '..'~' }

private fun scanTextPiece(
    id: Long,
    text: String,
    incomingWidth: Int?,
    width: Int,
    offsets: MutableList<Int>?,
): TerminalPieceSummary {
    val safeWidth = width.coerceAtLeast(1)
    var hasLineStart = incomingWidth == null
    if (incomingWidth == null) offsets?.add(0)
    if (text.isEmpty()) {
        return TerminalPieceSummary(id, incomingWidth, incomingWidth ?: 0, hasLineStart)
    }
    if (text.isPrintableAscii()) {
        val incoming = incomingWidth ?: 0
        val firstWrap: Int
        val outgoingWidth: Int
        if (incomingWidth != null && incoming > 0 && incoming.toLong() + 1L > safeWidth.toLong()) {
            hasLineStart = true
            firstWrap = 0
            outgoingWidth = ((text.length - 1) % safeWidth) + 1
        } else {
            val remaining = safeWidth - incoming
            if (text.length <= remaining) {
                return TerminalPieceSummary(id, incomingWidth, incoming + text.length, hasLineStart)
            }
            hasLineStart = true
            firstWrap = remaining
            outgoingWidth = ((text.length - remaining - 1) % safeWidth) + 1
        }
        if (offsets != null) {
            var pos = firstWrap
            while (pos < text.length) {
                offsets.add(pos)
                pos += safeWidth
            }
        }
        return TerminalPieceSummary(id, incomingWidth, outgoingWidth, hasLineStart)
    }
    var lineWidth = incomingWidth?.toLong() ?: 0L
    val limit = safeWidth.toLong()
    for (segment in text.terminalCellSegments()) {
        val segmentWidth = segment.cellWidth
        if (segmentWidth > 0 && lineWidth > 0L && lineWidth + segmentWidth > limit) {
            hasLineStart = true
            offsets?.add(segment.sourceStart)
            lineWidth = 0L
        }
        lineWidth += segmentWidth
    }
    return TerminalPieceSummary(id, incomingWidth, lineWidth.toInt(), hasLineStart)
}

/**
 * Group adjacent continuation Text items by visual line starts and compute only rows needed for
 * the bounded viewport and paging, reusing immutable sealed-piece summaries across snapshots.
 */
private class TerminalCellLines(
    state: TerminalOutputState,
    private val width: Int,
    private val summaryCache: TerminalContinuationSummaryCache,
) {
    // Project the failure as a scrollable final row, not into the retained command output.
    private val diagnostic = terminalOutputDiagnostic(state)?.terminalDiagnosticText()
    private val items = state.items
    private val lastIndex = if (diagnostic == null) items.lastIndex else items.size
    private val verified = HashMap<Int, TerminalPieceSummary>()
    private val lineCache = LinkedHashMap<Int, Any>()

    init {
        summaryCache.retainSnapshot(items)
    }

    private fun isContinuation(index: Int): Boolean =
        index > 0 &&
            items.getOrNull(index) is TerminalOutputItem.Text &&
            (items.getOrNull(index - 1) as? TerminalOutputItem.Text)?.endsLine == false

    private fun summaryOf(index: Int, offsets: MutableList<Int>? = null): TerminalPieceSummary {
        verified[index]?.let { return it }
        val item = items[index] as TerminalOutputItem.Text
        if (!isContinuation(index)) {
            return computeAndRecord(index, item, incomingWidth = null, offsets = offsets)
        }
        // Walk iteratively to the retained chain head or a predecessor already verified in this snapshot.
        var start = index
        while (isContinuation(start) && !verified.containsKey(start - 1)) {
            start--
        }
        var previousWidth: Int? = if (isContinuation(start)) {
            checkNotNull(verified[start - 1]).outgoingWidth
        } else {
            null
        }
        lateinit var result: TerminalPieceSummary
        for (cursor in start..index) {
            val cursorItem = items[cursor] as TerminalOutputItem.Text
            result = computeAndRecord(
                cursor,
                cursorItem,
                previousWidth,
                offsets = if (cursor == index) offsets else null,
            )
            previousWidth = result.outgoingWidth
        }
        return result
    }

    private fun computeAndRecord(
        index: Int,
        item: TerminalOutputItem.Text,
        incomingWidth: Int?,
        offsets: MutableList<Int>? = null,
    ): TerminalPieceSummary {
        val sealed = index + 1 < items.size
        val inChain = incomingWidth != null ||
            (!item.endsLine && items.getOrNull(index + 1) is TerminalOutputItem.Text)
        if (!inChain) {
            return TerminalPieceSummary(item.id, incomingWidth = null, outgoingWidth = 0, hasLineStart = true)
                .also { verified[index] = it }
        }
        if (sealed) {
            val cached = summaryCache.get(item.id)
            if (cached != null && cached.incomingWidth == incomingWidth) {
                verified[index] = cached
                return cached
            }
        }
        val computed = scanTextPiece(item.id, item.text, incomingWidth, width, offsets)
        verified[index] = computed
        if (sealed) summaryCache.put(computed)
        return computed
    }

    private fun hasLineStart(index: Int): Boolean =
        if (items.getOrNull(index) is TerminalOutputItem.Text) summaryOf(index).hasLineStart else true

    private fun putCached(index: Int, value: Any) {
        if (lineCache.size >= 96) lineCache.remove(lineCache.keys.first())
        lineCache[index] = value
    }

    private fun lineStarts(index: Int): IntArray {
        (lineCache[index] as? IntArray)?.let { return it }
        val verifiedSummary = verified[index]
        if (verifiedSummary != null && !verifiedSummary.hasLineStart) return EmptyIntArray
        val offsets = ArrayList<Int>()
        val summary = verifiedSummary ?: summaryOf(index, offsets)
        if (!summary.hasLineStart) return EmptyIntArray
        if (offsets.isEmpty()) {
            val item = items[index] as TerminalOutputItem.Text
            scanTextPiece(item.id, item.text, summary.incomingWidth, width, offsets)
        }
        return offsets.toIntArray().also { putCached(index, it) }
    }

    @Suppress("UNCHECKED_CAST")
    private fun wrappedLines(index: Int): List<String> {
        (lineCache[index] as? List<String>)?.let { return it }
        val text = items.getOrNull(index)?.let(::terminalOutputItemLabel) ?: checkNotNull(diagnostic)
        return text.wrapToTerminalWidth(width)
            .ifEmpty { listOf("") }
            .also { putCached(index, it) }
    }

    private fun lineCount(index: Int): Int =
        if (items.getOrNull(index) is TerminalOutputItem.Text) lineStarts(index).size else wrappedLines(index).size

    private fun lineStartIndexAtOrBefore(offsets: IntArray, targetOffset: Int): Int {
        var low = 0
        var high = offsets.lastIndex
        var best = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (offsets[mid] <= targetOffset) {
                best = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return best
    }

    private fun advance(
        position: TerminalCellPosition,
        forward: Boolean,
        collectLineStarts: Boolean = false,
    ): TerminalCellPosition? {
        val (index, line) = position
        if (forward) {
            if (line < lineCount(index) - 1) return position.copy(line = line + 1)
            var next = index + 1
            var inSameChain = collectLineStarts
            while (next <= lastIndex) {
                inSameChain = inSameChain && isContinuation(next)
                val found = if (inSameChain) lineStarts(next).isNotEmpty() else hasLineStart(next)
                if (found) return TerminalCellPosition(next, 0)
                next++
            }
            return null
        }
        if (line > 0) return position.copy(line = line - 1)
        var previous = index - 1
        while (previous >= 0) {
            val count = lineCount(previous)
            if (count > 0) return TerminalCellPosition(previous, count - 1)
            previous--
        }
        return null
    }

    private fun terminalStart(height: Int): TerminalCellPosition {
        var tail = lastIndex
        var count = lineCount(tail)
        while (tail > 0 && count == 0) {
            tail--
            count = lineCount(tail)
        }
        var edge = TerminalCellPosition(tail, count - 1)
        repeat((height - 1).coerceAtLeast(0)) { edge = advance(edge, false) ?: return edge }
        return edge
    }

    fun start(saved: TerminalLineAnchor?, height: Int): TerminalCellPosition? {
        if (lastIndex < 0 || height <= 0) return null
        val end = terminalStart(height)
        if (saved == null) return end
        if (saved.id == Long.MAX_VALUE && diagnostic != null) {
            return minOf(TerminalCellPosition(lastIndex, saved.offset.coerceIn(0, lineCount(lastIndex) - 1)), end)
        }
        val index = items.binarySearchBy(saved.id) { it.id }
        if (index < 0) return TerminalCellPosition(0, 0)
        if (items[index] !is TerminalOutputItem.Text) {
            return minOf(TerminalCellPosition(index, saved.offset.coerceIn(0, lineCount(index) - 1)), end)
        }
        val offsets = lineStarts(index)
        if (offsets.isNotEmpty()) {
            val line = lineStartIndexAtOrBefore(offsets, saved.offset)
            if (line >= 0) return minOf(TerminalCellPosition(index, line), end)
        }
        var previous = index
        while (isContinuation(previous)) {
            previous--
            val count = lineCount(previous)
            if (count > 0) {
                return minOf(TerminalCellPosition(previous, count - 1), end)
            }
        }
        return TerminalCellPosition(previous, 0)
    }

    fun scroll(from: TerminalCellPosition, delta: Int, height: Int): TerminalCellPosition {
        val end = terminalStart(height)
        var target = from
        repeat(kotlin.math.abs(delta)) { target = advance(target, delta > 0) ?: return minOf(target, end) }
        return minOf(target, end)
    }

    fun anchor(position: TerminalCellPosition): TerminalLineAnchor {
        val item = items.getOrNull(position.index) ?: return TerminalLineAnchor(Long.MAX_VALUE, position.line)
        val offset = if (item is TerminalOutputItem.Text) lineStarts(position.index)[position.line] else position.line
        return TerminalLineAnchor(item.id, offset)
    }

    private fun renderTextLine(
        from: TerminalCellPosition,
        next: TerminalCellPosition?,
        startOffsets: IntArray,
    ): String {
        val startItem = items[from.index] as TerminalOutputItem.Text
        val startOffset = startOffsets[from.line]
        if (from.line + 1 < startOffsets.size) {
            return startItem.text.substring(startOffset, startOffsets[from.line + 1])
        }
        val nextIndex = from.index + 1
        if (startItem.endsLine || items.getOrNull(nextIndex) !is TerminalOutputItem.Text) {
            return if (startOffset == 0) startItem.text else startItem.text.substring(startOffset)
        }
        if (next != null && next.index == nextIndex && lineStarts(nextIndex)[0] == 0) {
            return if (startOffset == 0) startItem.text else startItem.text.substring(startOffset)
        }
        return buildString {
            append(startItem.text, startOffset, startItem.text.length)
            var pieceIndex = from.index
            while (true) {
                val current = items[pieceIndex] as TerminalOutputItem.Text
                if (current.endsLine) break
                val followingIndex = pieceIndex + 1
                val following = items.getOrNull(followingIndex) as? TerminalOutputItem.Text ?: break
                if (next != null && followingIndex == next.index) {
                    val stopAt = lineStarts(followingIndex)[next.line]
                    if (stopAt > 0) append(following.text, 0, stopAt)
                    break
                }
                append(following.text)
                pieceIndex = followingIndex
            }
        }
    }

    fun visible(from: TerminalCellPosition, height: Int): List<TerminalCellLine> = buildList {
        var position = from
        repeat(height) {
            val item = items.getOrNull(position.index)
            val startOffsets = if (item is TerminalOutputItem.Text) lineStarts(position.index) else null
            val next = advance(position, true, collectLineStarts = true)
            val rawText = if (startOffsets != null) {
                renderTextLine(position, next, startOffsets)
            } else {
                wrappedLines(position.index)[position.line]
            }
            val text = rawText.takeFirstFittingTerminalWidth(width).ifEmpty { " " }
            add(TerminalCellLine(text, item !is TerminalOutputItem.Text, isFailure = item == null))
            position = next ?: return@buildList
        }
    }
}
