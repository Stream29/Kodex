package io.github.stream29.kodex.cli.acp

internal data class MosaicAcpPageLayout(
    val historyRows: Int,
    val askRows: Int,
    val queueRows: Int,
    val composerRows: Int,
    val showNotice: Boolean,
    val scrollOuter: Boolean,
)

/** Keep the lazy history bounded even when the whole page needs to scroll on a short terminal. */
internal fun measureMosaicAcpPage(
    rows: Int,
    hasAsk: Boolean,
    queuedCount: Int,
    desiredComposerRows: Int,
    hasNotice: Boolean,
): MosaicAcpPageLayout {
    val minimumAsk = if (hasAsk) 2 else 0
    val minimumQueue = if (queuedCount > 0) 2 else 0
    val minimumRows = 4 + minimumAsk + minimumQueue // History, separator, editor and status bar.
    val usable = maxOf(rows, minimumRows)
    var extra = usable - minimumRows
    val askRows = if (hasAsk) minOf((usable / 3).coerceIn(minimumAsk, 12), minimumAsk + extra) else 0
    extra -= askRows - minimumAsk
    val queueRows = if (queuedCount > 0) minOf(queuedCount.coerceAtMost(4) + 1, minimumQueue + extra) else 0
    extra -= queueRows - minimumQueue
    val showNotice = hasNotice && extra >= 2
    if (showNotice) extra--
    val composerRows = minOf(desiredComposerRows.coerceIn(1, 6), 1 + extra / 2)
    extra -= composerRows - 1
    return MosaicAcpPageLayout(1 + extra, askRows, queueRows, composerRows, showNotice, rows < minimumRows)
}
