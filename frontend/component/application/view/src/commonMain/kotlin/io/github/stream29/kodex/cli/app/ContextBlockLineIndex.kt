package io.github.stream29.kodex.cli.app

public actual fun buildContextBlockLineIndex(text: String): ContextBlockLineIndex =
    scanLogicalLineBoundaries(text)

public actual fun buildContextBlockLineIndexOrNull(
    body: ContextInspectionHoverBodyState,
): ContextBlockLineIndex? = when (body) {
    is ContextInspectionHoverBodyState.TextBlock -> scanLogicalLineBoundaries(body.text)
    is ContextInspectionHoverBodyState.LocalTemplate -> scanLogicalLineBoundaries(body.text)
    ContextInspectionHoverBodyState.Loading,
    ContextInspectionHoverBodyState.IdentityMarker,
    is ContextInspectionHoverBodyState.Restricted,
    is ContextInspectionHoverBodyState.Media,
    ContextInspectionHoverBodyState.Unknown,
    ContextInspectionHoverBodyState.InsufficientSpace,
    ContextInspectionHoverBodyState.SnapshotUnavailable,
    ContextInspectionHoverBodyState.SourceUnavailable,
    ContextInspectionHoverBodyState.LoadFailed,
    -> null
}

public actual fun contextBlockContentIdentityOrNull(
    targetKey: ContextAxisTargetKey,
    contentRevision: Any?,
    body: ContextInspectionHoverBodyState,
): ContextBlockContentIdentity? = when (body) {
    is ContextInspectionHoverBodyState.TextBlock -> ContextBlockContentIdentity(
        targetKey = targetKey,
        contentRevision = contentRevision,
        block = body.block,
        startUtf16 = body.startUtf16,
        totalUtf16 = body.totalUtf16,
    )
    is ContextInspectionHoverBodyState.LocalTemplate -> ContextBlockContentIdentity(
        targetKey = targetKey,
        contentRevision = contentRevision,
        block = body.block,
        startUtf16 = body.startUtf16,
        totalUtf16 = body.totalUtf16,
    )
    ContextInspectionHoverBodyState.Loading,
    ContextInspectionHoverBodyState.IdentityMarker,
    is ContextInspectionHoverBodyState.Restricted,
    is ContextInspectionHoverBodyState.Media,
    ContextInspectionHoverBodyState.Unknown,
    ContextInspectionHoverBodyState.InsufficientSpace,
    ContextInspectionHoverBodyState.SnapshotUnavailable,
    ContextInspectionHoverBodyState.SourceUnavailable,
    ContextInspectionHoverBodyState.LoadFailed,
    -> null
}

private class ContextBlockLineIndexImpl(
    private val text: String,
    private val lineStarts: IntArray,
    private val lineContentEnds: IntArray,
) : ContextBlockLineIndex {
    override val textLength: Int
        get() = text.length

    override val lineCount: Int
        get() = lineStarts.size

    override fun lineStart(index: Int): Int {
        checkLineIndex(index)
        return lineStarts[index]
    }

    override fun lineContentEnd(index: Int): Int {
        checkLineIndex(index)
        return lineContentEnds[index]
    }

    override fun lineEnd(index: Int): Int {
        checkLineIndex(index)
        return if (index + 1 < lineStarts.size) lineStarts[index + 1] else text.length
    }

    override fun lineText(index: Int): String {
        checkLineIndex(index)
        val start = lineStarts[index]
        val end = lineContentEnds[index]
        return if (start == end) "" else text.substring(start, end)
    }

    override fun rawLineText(index: Int): String {
        checkLineIndex(index)
        val start = lineStarts[index]
        val end = if (index + 1 < lineStarts.size) lineStarts[index + 1] else text.length
        return if (start == end) "" else text.substring(start, end)
    }

    override fun lineIndexAtOffset(offsetUtf16: Int): Int {
        val clamped = offsetUtf16.coerceIn(0, text.length)
        var low = 0
        var high = lineStarts.size - 1
        while (low < high) {
            val mid = (low + high + 1) ushr 1
            if (lineStarts[mid] <= clamped) {
                low = mid
            } else {
                high = mid - 1
            }
        }
        return low
    }

    override fun positionOfOffset(offsetUtf16: Int): ContextBlockPosition {
        val clamped = offsetUtf16.coerceIn(0, text.length)
        val lineIndex = lineIndexAtOffset(clamped)
        val start = lineStarts[lineIndex]
        val contentLength = lineContentEnds[lineIndex] - start
        val column = (clamped - start).coerceIn(0, contentLength)
        return ContextBlockPosition(lineIndex = lineIndex, columnUtf16 = column)
    }

    override fun offsetOf(lineIndex: Int, columnUtf16: Int): Int {
        checkLineIndex(lineIndex)
        val start = lineStarts[lineIndex]
        val contentLength = lineContentEnds[lineIndex] - start
        return start + columnUtf16.coerceIn(0, contentLength)
    }

    override fun lineHighlight(
        lineIndex: Int,
        startUtf16: Int,
        endUtf16: Int,
    ): ContextBlockLineHighlight? {
        checkLineIndex(lineIndex)
        val selStart = minOf(startUtf16, endUtf16).coerceIn(0, text.length)
        val selEnd = maxOf(startUtf16, endUtf16).coerceIn(0, text.length)
        if (selStart == selEnd) return null
        val start = lineStarts[lineIndex]
        val contentEnd = lineContentEnds[lineIndex]
        val end = if (lineIndex + 1 < lineStarts.size) lineStarts[lineIndex + 1] else text.length
        if (selEnd <= start || selStart >= end) return null
        val contentLength = contentEnd - start
        val localStart = (selStart - start).coerceIn(0, contentLength)
        val localEnd = (selEnd - start).coerceIn(0, contentLength)
        val includesBreak = end > contentEnd && selStart < end && selEnd > contentEnd
        if (localStart == localEnd && !includesBreak) return null
        return ContextBlockLineHighlight(
            startColumnUtf16 = localStart,
            endColumnUtf16 = localEnd,
            includesLineBreak = includesBreak,
        )
    }

    override fun extractText(startUtf16: Int, endUtf16: Int): String {
        val start = minOf(startUtf16, endUtf16).coerceIn(0, text.length)
        val end = maxOf(startUtf16, endUtf16).coerceIn(0, text.length)
        return if (start == end) "" else text.substring(start, end)
    }

    private fun checkLineIndex(index: Int) {
        if (index < 0 || index >= lineStarts.size) {
            throw IndexOutOfBoundsException("Line index $index out of bounds for lineCount ${lineStarts.size}.")
        }
    }
}

private fun scanLogicalLineBoundaries(text: String): ContextBlockLineIndexImpl {
    val length = text.length
    if (length == 0) {
        return ContextBlockLineIndexImpl(
            text = text,
            lineStarts = IntArray(1),
            lineContentEnds = IntArray(1),
        )
    }

    var capacity = (length / 32 + 1).coerceIn(8, 256)
    var starts = IntArray(capacity)
    var contentEnds = IntArray(capacity)
    var count = 0

    fun pushLine(start: Int, contentEnd: Int) {
        if (count == capacity) {
            val nextCapacity = if (capacity > Int.MAX_VALUE / 2) Int.MAX_VALUE else capacity * 2
            starts = starts.copyOf(nextCapacity)
            contentEnds = contentEnds.copyOf(nextCapacity)
            capacity = nextCapacity
        }
        starts[count] = start
        contentEnds[count] = contentEnd
        count += 1
    }

    var lineStart = 0
    var i = 0
    while (i < length) {
        val ch = text[i]
        if (ch == '\n') {
            pushLine(lineStart, i)
            i += 1
            lineStart = i
        } else if (ch == '\r') {
            pushLine(lineStart, i)
            i += if (i + 1 < length && text[i + 1] == '\n') 2 else 1
            lineStart = i
        } else {
            i += 1
        }
    }
    // Always append the final logical line: preserves both trailing partial lines (lineStart < length)
    // and trailing empty lines after a terminating CRLF/CR/LF (lineStart == length).
    pushLine(lineStart, length)

    return ContextBlockLineIndexImpl(
        text = text,
        lineStarts = if (count == starts.size) starts else starts.copyOf(count),
        lineContentEnds = if (count == contentEnds.size) contentEnds else contentEnds.copyOf(count),
    )
}
