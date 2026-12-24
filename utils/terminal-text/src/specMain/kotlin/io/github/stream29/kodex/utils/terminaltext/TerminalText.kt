package io.github.stream29.kodex.utils.terminaltext

/**
 * Returns raw extended-grapheme segments with exact half-open UTF-16 offsets into this string,
 * including standalone zero-width segments.
 */
public expect fun String.terminalCellSegments(): List<TerminalCellSegment>

/** Returns the number of terminal cells occupied by this text. */
public expect fun String.terminalCellWidth(): Int

/**
 * Returns the longest prefix of complete display units within [maximumWidth] terminal cells.
 *
 * When choosing display ranges, leading zero-width graphemes attach to the first positive-width
 * segment and subsequent zero-width graphemes attach to the preceding positive-width segment; a
 * positive-width unit that does not fit excludes its attached zero-width segments. Non-positive
 * budgets return `""`. Pure zero-width strings are returned unchanged for positive budgets, so
 * callers must still advance their source offset.
 */
public expect fun String.takeFirstFittingTerminalWidth(maximumWidth: Int): String

/**
 * Returns `null` when this text fits within [maximumWidth] terminal cells according to
 * [terminalCellWidth], or otherwise returns the prefix kept after leaving [reservedWidth] cells
 * for a suffix.
 *
 * [maximumWidth] accepts any [Int]. The prefix budget is `maximumWidth - reservedWidth` only when
 * `maximumWidth > reservedWidth`; otherwise it is zero without subtraction. Prefix selection
 * follows the same rules as [takeFirstFittingTerminalWidth].
 *
 * @return `null` only when this text fits within [maximumWidth] terminal cells as measured by
 * [terminalCellWidth]; otherwise the prefix that follows the original first-truncation rules
 * after reserving [reservedWidth] columns for a suffix, which may be empty.
 * @throws IllegalArgumentException when [reservedWidth] is negative.
 */
public expect fun String.terminalPrefixOnOverflow(maximumWidth: Int, reservedWidth: Int): String?

/**
 * Returns the longest suffix of complete display units within [maximumWidth] terminal cells.
 *
 * When choosing display ranges, leading zero-width graphemes attach to the first positive-width
 * segment and subsequent zero-width graphemes attach to the preceding positive-width segment; a
 * positive-width unit that does not fit excludes its attached zero-width segments. Non-positive
 * budgets return `""`. Pure zero-width strings are returned unchanged for positive budgets, so
 * callers must still advance their source offset.
 */
public expect fun String.takeLastFittingTerminalWidth(maximumWidth: Int): String
