package io.github.stream29.kodex.cli.app

/**
 * Zero-based logical line position (`lineIndex`, `columnUtf16`) within one indexed hover text block.
 *
 * `columnUtf16` measures UTF-16 code units within `lineText(lineIndex)` (excluding any line break).
 */
public data class ContextBlockPosition(
    public val lineIndex: Int,
    public val columnUtf16: Int,
) : Comparable<ContextBlockPosition> {
    init {
        require(lineIndex >= 0) { "ContextBlockPosition.lineIndex must be non-negative: $lineIndex." }
        require(columnUtf16 >= 0) { "ContextBlockPosition.columnUtf16 must be non-negative: $columnUtf16." }
    }

    override fun compareTo(other: ContextBlockPosition): Int {
        lineIndex.compareTo(other.lineIndex).let { if (it != 0) return it }
        return columnUtf16.compareTo(other.columnUtf16)
    }
}

/**
 * Block-scoped UTF-16 selection spanning `[startUtf16, endUtf16)` independent of mounted viewport rows.
 */
public data class ContextBlockSelection(
    public val anchorUtf16: Int,
    public val activeUtf16: Int,
) {
    init {
        require(anchorUtf16 >= 0) { "ContextBlockSelection.anchorUtf16 must be non-negative: $anchorUtf16." }
        require(activeUtf16 >= 0) { "ContextBlockSelection.activeUtf16 must be non-negative: $activeUtf16." }
    }

    public val startUtf16: Int
        get() = minOf(anchorUtf16, activeUtf16)

    public val endUtf16: Int
        get() = maxOf(anchorUtf16, activeUtf16)

    public val isEmpty: Boolean
        get() = anchorUtf16 == activeUtf16
}

/**
 * Highlight intersection of a [ContextBlockSelection] with one logical line.
 *
 * `startColumnUtf16` and `endColumnUtf16` are half-open UTF-16 offsets inside `lineText(lineIndex)`;
 * [includesLineBreak] is `true` when the selection spans across the line's trailing `CRLF`/`CR`/`LF`
 * (allowing renderers to highlight selected empty lines and line-end continuations).
 */
public data class ContextBlockLineHighlight(
    public val startColumnUtf16: Int,
    public val endColumnUtf16: Int,
    public val includesLineBreak: Boolean,
) {
    init {
        require(startColumnUtf16 >= 0 && startColumnUtf16 <= endColumnUtf16) {
            "Invalid ContextBlockLineHighlight columns: [$startColumnUtf16, $endColumnUtf16)."
        }
    }

    public val contentRange: IntRange
        get() = startColumnUtf16 until endColumnUtf16
}

/**
 * Stable cache and copy-verification identity for one arrived hover block (`TextBlock` or
 * `LocalTemplate`), bound to domain [targetKey], owning [contentRevision], and block coordinates.
 *
 * Intentionally excludes axis `entryIndex` so still-valid blocks are preserved across prefix
 * reordering (§6.1).
 */
public data class ContextBlockContentIdentity(
    public val targetKey: ContextAxisTargetKey,
    public val contentRevision: Any?,
    public val block: Int,
    public val startUtf16: Int,
    public val totalUtf16: Int,
) {
    init {
        require(block >= 0) { "ContextBlockContentIdentity.block must be non-negative: $block." }
        require(startUtf16 >= 0) { "ContextBlockContentIdentity.startUtf16 must be non-negative: $startUtf16." }
        require(totalUtf16 >= 0) { "ContextBlockContentIdentity.totalUtf16 must be non-negative: $totalUtf16." }
    }
}

/**
 * Single-pass UTF-16 logical-line boundary index over one arrived hover text block (`TextBlock` or
 * `LocalTemplate`), storing compact integer boundaries without pre-splitting line strings (§6.1).
 *
 * Recognizes `CRLF`, `CR`, and `LF`; preserves original line endings, empty lines, trailing empty
 * lines after a terminating line break, and cross-block partial lines for both Web `LazyColumn`
 * virtual scrolling/selection (§6.2) and TUI visible-row cursors (§6.3).
 */
public interface ContextBlockLineIndex {
    /** Total UTF-16 length of the indexed block text. */
    public val textLength: Int

    /** Total number of logical lines (`>= 1`, even for an empty block). */
    public val lineCount: Int

    /** Index of the final logical line (`lineCount - 1`). */
    public val lastLineIndex: Int
        get() = lineCount - 1

    /** Inclusive UTF-16 start offset of logical line [index]. */
    public fun lineStart(index: Int): Int

    /** Exclusive UTF-16 end offset of logical line [index] content (excluding any line terminator). */
    public fun lineContentEnd(index: Int): Int

    /** Exclusive UTF-16 end offset of logical line [index] including its original line terminator. */
    public fun lineEnd(index: Int): Int

    /** UTF-16 content length of logical line [index] (excluding any line terminator). */
    public fun lineLength(index: Int): Int = lineContentEnd(index) - lineStart(index)

    /** UTF-16 length of the original line terminator on logical line [index] (`0`, `1`, or `2`). */
    public fun lineBreakLength(index: Int): Int = lineEnd(index) - lineContentEnd(index)

    /**
     * Half-open content range `lineStart(index) until lineContentEnd(index)` as a Kotlin [IntRange]
     * (`first == lineStart(index)`, `last + 1 == lineContentEnd(index)`).
     */
    public fun lineRange(index: Int): IntRange = lineStart(index) until lineContentEnd(index)

    /**
     * Half-open raw range `lineStart(index) until lineEnd(index)` including the original line break.
     */
    public fun rawLineRange(index: Int): IntRange = lineStart(index) until lineEnd(index)

    /** Slices logical line [index] content on demand without its trailing line break. */
    public fun lineText(index: Int): String

    /** Slices logical line [index] on demand including its original `CRLF`/`CR`/`LF` terminator. */
    public fun rawLineText(index: Int): String

    /** Binary-searches the logical line index containing [offsetUtf16] (clamped to `[0, textLength]`). */
    public fun lineIndexAtOffset(offsetUtf16: Int): Int

    /** Maps a block UTF-16 [offsetUtf16] (clamped to `[0, textLength]`) to `(lineIndex, columnUtf16)`. */
    public fun positionOfOffset(offsetUtf16: Int): ContextBlockPosition

    /** Maps `(lineIndex, columnUtf16)` (clamping column to `[0, lineLength(lineIndex)]`) to a block UTF-16 offset. */
    public fun offsetOf(lineIndex: Int, columnUtf16: Int): Int

    /** Maps [position] to its block UTF-16 offset. */
    public fun offsetOf(position: ContextBlockPosition): Int = offsetOf(position.lineIndex, position.columnUtf16)

    /** Computes the highlight intersection on logical line [lineIndex] for `[startUtf16, endUtf16)`, or `null` if untouched. */
    public fun lineHighlight(
        lineIndex: Int,
        startUtf16: Int,
        endUtf16: Int,
    ): ContextBlockLineHighlight?

    /** Computes the highlight intersection on logical line [lineIndex] for [selection], or `null` if untouched. */
    public fun lineHighlight(
        lineIndex: Int,
        selection: ContextBlockSelection,
    ): ContextBlockLineHighlight? = lineHighlight(lineIndex, selection.startUtf16, selection.endUtf16)

    /**
     * Extracts the exact original block substring spanning `[min(startUtf16, endUtf16), max(startUtf16, endUtf16))`,
     * preserving original `CRLF`/`CR`/`LF` line breaks without soft-wrap newlines or metadata.
     */
    public fun extractText(startUtf16: Int, endUtf16: Int): String

    /** Extracts the exact original block substring covered by [selection]. */
    public fun extractText(selection: ContextBlockSelection): String =
        extractText(selection.startUtf16, selection.endUtf16)
}

/** Scans [text] once to build a compact UTF-16 logical-line boundary index without pre-splitting strings (§6.1). */
public expect fun buildContextBlockLineIndex(text: String): ContextBlockLineIndex

/**
 * Builds a [ContextBlockLineIndex] only for an arrived [ContextInspectionHoverBodyState.TextBlock]
 * or [ContextInspectionHoverBodyState.LocalTemplate]; returns `null` for loading, error, or
 * placeholder bodies (§6.1).
 */
public expect fun buildContextBlockLineIndexOrNull(
    body: ContextInspectionHoverBodyState,
): ContextBlockLineIndex?

/**
 * Extracts a stable [ContextBlockContentIdentity] for an arrived [ContextInspectionHoverBodyState.TextBlock]
 * or [ContextInspectionHoverBodyState.LocalTemplate], or `null` for non-text bodies (§6.1).
 */
public expect fun contextBlockContentIdentityOrNull(
    targetKey: ContextAxisTargetKey,
    contentRevision: Any?,
    body: ContextInspectionHoverBodyState,
): ContextBlockContentIdentity?
