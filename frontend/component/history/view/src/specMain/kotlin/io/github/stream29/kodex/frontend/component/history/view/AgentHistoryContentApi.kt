package io.github.stream29.kodex.frontend.component.history.view

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import io.github.stream29.kodex.app.history.contract.*
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel

public val LocalHistoryCwd: androidx.compose.runtime.ProvidableCompositionLocal<String?> = staticCompositionLocalOf { null }

/** Declares lazy rows, not composed/flattened content. Keys and reuse classes are opaque renderer tokens. */
public interface HistoryListScope {
    public fun Row(key: Any, contentType: Any, content: @Composable () -> Unit)
    /** Use window.keyAt(index) for lazy keys, peek for viewport identity and get only in row content. */
    public fun Committed(
        window: HistoryItemWindow, contentType: (HistoryItemViewModel) -> Any,
        content: @Composable (HistoryItemViewModel) -> Unit,
    )
}

public interface HistoryListRenderer : HistoryContentRenderer {
    /**
     * Owns widget state, input classification, real viewport reporting and exact scroll acknowledgment.
     *
     * @param failure Formatted structural history failure eligible to be pinned outside the lazy list;
     *   `null` when there is no failure or when the list has no prefix/committed rows to keep inline.
     */
    @Composable public fun List(
        model: AgentHistoryViewModel, window: HistoryItemWindow, followsLatest: Boolean,
        effect: HistoryScrollEffect?, firstCommittedIndex: Int, latestKey: Any?,
        failure: String?,
        content: (scope: HistoryListScope, pinned: Boolean) -> Unit,
    )
    @Composable public fun StoredItem(
        item: HistoryItemViewModel, generation: Long,
    )
    /** Wraps one virtualized live-tail row in [depth] structural guides. */
    @Composable public fun NestedRow(depth: Int, content: @Composable () -> Unit) { content() }
    /** Heading for a standalone transient streaming work group without fabricating a committed work group item. */
    @Composable public fun StreamingWorkGroupHeading(
        title: String, expanded: Boolean, onToggle: () -> Unit,
    ) {
        Heading("${if (expanded) "v" else ">"} $title", HistoryTextStyle.Dim)
    }
    /** An optional frontend-only wrapper for one exact streaming row. */
    @Composable public fun StreamingItem(
        model: AgentHistoryViewModel, generation: Long, item: HistoryStreamingItem,
        content: @Composable () -> Unit,
    ) { content() }
    @Composable public fun Marker(value: String, failed: Boolean)
    @Composable public fun Marker(value: String, failed: Boolean, onRetry: (() -> Unit)?) { Marker(value, failed) }
    public fun streamingContentChanged(model: AgentHistoryViewModel)
}

/** Returns the frame sampled for [model] and the exact [window] instance, or null when unmatched. */
@Composable
public expect fun currentHistoryPresentation(
    model: AgentHistoryViewModel,
    window: HistoryItemWindow,
): HistoryPresentation?

/** Shared row order, stable keys, structural markers and pending/streaming/committed content wiring. */
@Composable
public expect fun AgentHistoryContent(
    model: AgentHistoryViewModel, renderer: HistoryListRenderer,
)

/**
 * Remembers a per-mount intent to return to the latest edge after user input scrolls toward newer history.
 *
 * The returned input function is bound to the displayed [window] and does not write follow state immediately.
 *
 * @param effect Null if this composition has no published navigation effect. The model may still
 * be resolving a navigation target.
 * @param measuredAtLatest Read-only probe. Null means no usable measurement yet; false means the
 * list was measured away from latest, and true means it was measured at latest.
 */
@Composable
public expect fun rememberHistoryLatestReturn(
    model: AgentHistoryViewModel,
    window: HistoryItemWindow,
    effect: HistoryScrollEffect?,
    measuredAtLatest: () -> Boolean?,
): (towardLatest: Boolean) -> Unit
