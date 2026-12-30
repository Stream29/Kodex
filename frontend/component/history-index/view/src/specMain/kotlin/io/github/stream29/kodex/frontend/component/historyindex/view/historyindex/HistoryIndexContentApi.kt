package io.github.stream29.kodex.frontend.component.historyindex.view.historyindex

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.compositionLocalOf
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.frontend.component.agent.contract.*
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.requestuserinput.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.history.view.RequestUserInputHistoryRowModel
import kotlinx.coroutines.flow.Flow

/** Placement only, not Agent identity. */
public enum class HistoryIndexSide { Left, Right }

public data class HistoryIndexRowKey(public val generation: Long, public val revision: Long, public val index: Long)

/** Captured UI admission target; revision is local read invalidation, not a backend credential. */
public class HistoryIndexTarget(
    public val viewModel: HistoryIndexViewModel, public val generation: Long,
    public val index: Long, public val revision: Long,
    public val partIndex: Int? = null,
)

public expect fun HistoryIndexTarget.isCurrent(): Boolean

/** Scrolls the owning History view to this captured entry if it is still current. */
public expect fun HistoryIndexTarget.checkOut(): Boolean

/** The two anchors that a caller may resolve on the same direct parent. */
public enum class HistoryIndexParentAnchor(public val label: String) {
    Creation("Return to creation"), Completion("Return to completion"),
}

/**
 * Read-only completion-anchor capability for one captured direct parent binding.
 * [available] is a cold flow that provides display evidence only, never a navigation credential.
 * [isCurrent] performs a synchronous, I/O-free check that the captured target bindings are still current.
 * When omitted from [HistoryIndexNavigation], the completion return row is not shown.
 */
public class HistoryIndexCompletion(
    public val available: Flow<Boolean>,
    public val isCurrent: () -> Boolean,
)

/** Optional intent handlers bound to one exact Index VM; they do not resolve or activate Agents. */
public class HistoryIndexNavigation(
    public val owner: HistoryIndexViewModel,
    public val enterChild: (HistoryIndexTarget, AgentId) -> Unit,
    public val returnToParent: ((HistoryIndexParentAnchor) -> Unit)? = null,
    public val completion: HistoryIndexCompletion? = null,
)

/** One host selection shared by the two sidebars and the root-level overlay. */
public val LocalHistoryIndexNavigation: ProvidableCompositionLocal<HistoryIndexNavigation?> = compositionLocalOf { null }

/** Opaque renderer placement, with no terminal/pixel geometry in shared composition. */
public interface HistoryIndexInteraction {
    public val target: HistoryIndexTarget
    public val isPlaced: Boolean

    /** Called synchronously on the same interaction only after [HistoryIndexTarget.checkOut] returns `true`. */
    public fun onGoToAccepted(): Unit = Unit
}

/**
 * Attempts [HistoryIndexInteraction.target] checkout once and synchronously invokes
 * [HistoryIndexInteraction.onGoToAccepted] only when checkout returns `true`.
 *
 * @throws kotlinx.coroutines.CancellationException Propagated unchanged without notifying acceptance.
 * @throws RuntimeException Propagated unchanged from checkout or acceptance notification.
 */
public expect fun HistoryIndexInteraction.goTo()

public interface HistoryIndexRowInteraction : HistoryIndexInteraction {
    public fun emitHover(hovered: Boolean)
    public fun emitMenu()
}

/** Fresh object identity is used for target admission and dismissal. */
public class HistoryIndexMenuOpening(public val interaction: HistoryIndexInteraction)

public enum class HistoryIndexCommand { GoTo, Revert, Fork, RevertAndEdit }

public data class HistoryIndexMenuAction(public val key: String, public val label: String, public val onClick: () -> Unit)

/** Position within the current linear window, not an Agent relationship. */
public enum class HistoryIndexRowPosition { Single, First, Middle, Last }

public data class HistoryIndexRowPresentation(
    public val summary: String,
    public val position: HistoryIndexRowPosition,
)

/**
 * Display projection of one History Index entry detail.
 *
 * When [questionRows] is non-null, form rows take precedence and [content] is empty.
 * For [HistoryIndexEntryKind.TurnAborted] without extra detail, [content] is empty.
 *
 * @property questionRows Redacted structured form rows when the entry is a form preview;
 *   `null` when plain-text [content] should be displayed instead.
 */
public data class HistoryIndexDetailPresentation(
    public val title: String,
    public val content: String,
    public val questionRows: List<RequestUserInputHistoryRowModel>?,
    public val kind: HistoryIndexEntryKind,
)

public expect fun historyIndexRowPresentation(
    entry: HistoryIndexEntry, position: HistoryIndexRowPosition,
): HistoryIndexRowPresentation

public expect fun historyIndexDetailPresentation(
    detail: HistoryIndexEntryDetail,
): HistoryIndexDetailPresentation

public interface HistoryIndexListScope {
    /** Render each distinct index from [HistoryIndexWindow.indexes] once, oldest first. */
    public fun Rows(window: HistoryIndexWindow, content: @Composable (index: Long) -> Unit)
    public fun ParentRow(anchor: HistoryIndexParentAnchor, content: @Composable () -> Unit)
    public fun FailureRow(content: @Composable () -> Unit) {}
}

public interface HistoryIndexRenderer {
    public val canShowHover: Boolean
    /**
     * @param parentRowCount 0 without parent actions, 1 with creation before the index groups,
     *   or 2 with creation before the groups and completion after them.
     * @param loadFailure `null` when there is no failure row; an older-page failure is placed
     *   before the index groups, and any other failure is placed after the index groups.
     */
    @Composable public fun List(
        viewModel: HistoryIndexViewModel, window: HistoryIndexWindow, parentRowCount: Int,
        loadFailure: HistoryIndexLoadFailure?, content: (HistoryIndexListScope) -> Unit,
    )
    @Composable public fun ParentAction(anchor: HistoryIndexParentAnchor, onReturn: () -> Unit)
    @Composable public fun Failure(message: String, onRetry: () -> Unit) {}
    @Composable public fun rememberInteraction(target: HistoryIndexTarget, side: HistoryIndexSide): HistoryIndexRowInteraction
    @Composable public fun Row(
        interaction: HistoryIndexRowInteraction, presentation: HistoryIndexRowPresentation,
        onHoverChanged: (Boolean) -> Unit, onOpenMenu: () -> Unit, onEnterChild: (() -> Unit)?,
    )
    /**
     * @param popupMount Layout-free composition slot that must be invoked exactly once inside
     *   the rendered popup content itself, not before opening or outside the popup surface.
     */
    @Composable public fun Hover(
        interaction: HistoryIndexInteraction, presentation: HistoryIndexDetailPresentation, timestamp: String?,
        onHoverChanged: (Boolean) -> Unit,
        popupMount: @Composable () -> Unit,
    )
    /** Actions own admission and dismissal; the renderer must not dismiss before invoking one. */
    @Composable public fun Menu(
        opening: HistoryIndexMenuOpening, timestamp: String?, actions: List<HistoryIndexMenuAction>,
        onDismiss: () -> Unit,
    )
}

/** Borrows the VM and acquires/releases an independent row handle for every composed row. */
@Composable
public expect fun HistoryIndexContent(
    viewModel: HistoryIndexViewModel, side: HistoryIndexSide, renderer: HistoryIndexRenderer,
    navigation: HistoryIndexNavigation? = null,
)

/**
 * @param popupMount Layout-free composition slot forwarded to [HistoryIndexRenderer.Hover] and
 *   invoked exactly once inside the rendered popup content itself.
 */
@Composable
public expect fun HistoryIndexHoverContent(
    interaction: HistoryIndexInteraction?, renderer: HistoryIndexRenderer,
    onHoverChanged: (Boolean) -> Unit, onDismiss: () -> Unit,
    popupMount: @Composable () -> Unit,
)

@Composable
public expect fun HistoryIndexMenuContent(
    opening: HistoryIndexMenuOpening?, renderer: HistoryIndexRenderer,
    canEdit: Boolean = false,
    admit: () -> Boolean = { true },
    edit: (HistoryIndexCommand, HistoryIndexTarget, String?) -> Unit = { _, _, _ -> },
    onDismiss: () -> Unit,
)

/**
 * Read-only viewport snapshot sampled once when paused-follow compensation runs.
 *
 * Host renderers construct this from a single `layoutInfo.visibleItemsInfo` read for synchronous
 * consumption inside [HistoryIndexPrependEffect]; do not retain or reuse the sequence across frames.
 *
 * @property currentFirstIndex Live `firstVisibleItemIndex` of the host list.
 * @property currentFirstOffset Live `firstVisibleItemScrollOffset` of the host list.
 * @property layoutFirstIndex Layout index of the first visible item.
 * @property layoutFirstOffset Layout offset of the first visible item.
 * @property firstIsOlderFailure Whether the first visible item's key is the host's older-page failure key.
 * @property visibleRowKeys Lazy projection of `visibleItemsInfo` in original order using
 *   `key as? HistoryIndexRowKey`; `null` marks a non-group slot (such as a parent action or failure row).
 *   Slot `0` must correspond to the layout first item.
 */
public class HistoryIndexViewport(
    public val currentFirstIndex: Int,
    public val currentFirstOffset: Int,
    public val layoutFirstIndex: Int,
    public val layoutFirstOffset: Int,
    public val firstIsOlderFailure: Boolean,
    public val visibleRowKeys: Sequence<HistoryIndexRowKey?>,
)

/**
 * Shared paused-follow anchor compensation for History Index lists.
 *
 * Tracks the last applied leading group key (generation, revision, commit index; `null` initially
 * or after an empty window) and older-page failure message for the lifetime of this list mount and
 * [viewModel]. Runs only in `SideEffect`, samples [readViewport] at most once when paused and either
 * older groups were prepended or the older-page failure changed from non-null, issues at most one
 * [scrollToItem] request, and always advances the recorded snapshot (even when following, unanchored,
 * or when layout measurements do not match live scroll state). Unmounting or changing [viewModel]
 * discards the remembered state without retaining old windows or layouts.
 *
 * @param viewModel Owning History Index view model scoping the remembered previous state.
 * @param window Current window whose `indexes` list distinct commit groups once from oldest to newest.
 * @param parentRowCount `0` without parent actions, `1` with creation only, or `2` with creation and completion.
 * @param olderFailureMessage Message of the failure slot placed before the index groups;
 *   `null` when no older-page failure row precedes the groups.
 * @param followsLatest Returns the live follow-latest intent evaluated inside `SideEffect`.
 * @param readViewport Reads the current host viewport snapshot; `null` when the layout has no visible item.
 * @param scrollToItem Host positioning callback invoked with `(itemIndex, scrollOffset)`.
 */
@Composable
public expect fun HistoryIndexPrependEffect(
    viewModel: HistoryIndexViewModel,
    window: HistoryIndexWindow,
    parentRowCount: Int,
    olderFailureMessage: String?,
    followsLatest: () -> Boolean,
    readViewport: () -> HistoryIndexViewport?,
    scrollToItem: (Int, Int) -> Unit,
)
