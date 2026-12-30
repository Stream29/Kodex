@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.app.tui.renderer.historyindex

import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexContent
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexMenuAction
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexNavigation
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexRowPosition
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexRowPresentation
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexSide
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexTarget
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.isCurrent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import com.jakewharton.mosaic.layout.background
import com.jakewharton.mosaic.layout.fillMaxWidth
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.BoxScope
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Text
import com.jakewharton.mosaic.ui.TextStyle
import com.jakewharton.mosaic.ui.unit.IntOffset
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.HistoryIndexViewModel
import io.github.stream29.kodex.app.tui.components.EllipsizedText
import io.github.stream29.kodex.app.tui.components.TuiContextMenu
import io.github.stream29.kodex.app.tui.components.TuiPopupAnchor
import io.github.stream29.kodex.app.tui.components.TuiPopupMenuItem
import io.github.stream29.kodex.app.tui.components.TuiPopupMenuState
import io.github.stream29.kodex.app.tui.components.TuiTheme
import io.github.stream29.kodex.app.tui.components.rememberTuiPopupMenuState
import io.github.stream29.kodex.app.tui.components.tuiInteractionTextStyle

/**
 * @property partIndex `null` targets the whole commit group; non-null targets a real part index (including 0).
 */
@Stable
public actual class HistoryIndexInteractionRequest internal constructor(
    public actual val side: HistoryIndexSide,
    internal val sharedTarget: HistoryIndexTarget,
    public actual val anchor: TuiPopupAnchor,
) {
    /**
     * @param partIndex `null` targets the whole commit group; non-null targets a real part index (including 0).
     */
    public actual constructor(
        side: HistoryIndexSide,
        viewModel: HistoryIndexViewModel,
        generation: Long,
        index: Long,
        anchor: TuiPopupAnchor,
        revision: Long,
        partIndex: Int?,
    ) : this(side, HistoryIndexTarget(viewModel, generation, index, revision, partIndex), anchor)

    public actual val viewModel: HistoryIndexViewModel get() = sharedTarget.viewModel
    public actual val generation: Long get() = sharedTarget.generation
    public actual val index: Long get() = sharedTarget.index
    public actual val revision: Long get() = sharedTarget.revision
    public actual val partIndex: Int? get() = sharedTarget.partIndex

    public actual fun isCurrent(): Boolean = sharedTarget.isCurrent()
}

@Composable
internal fun HistoryIndexSidebarBody(
    viewModel: HistoryIndexViewModel,
    columns: Int,
    rows: Int,
    side: HistoryIndexSide = HistoryIndexSide.Left,
    onHoverChanged: (HistoryIndexInteractionRequest, Boolean) -> Unit = { _, _ -> },
    onOpenMenu: (HistoryIndexMenuRequest) -> Unit = {},
    navigation: HistoryIndexNavigation? = null,
) {
    HistoryIndexContent(
        viewModel, side,
        MosaicHistoryIndexRenderer(columns, rows, onHoverChanged = onHoverChanged, onOpenMenu = onOpenMenu),
        navigation,
    )
}

@Composable
internal fun MosaicHistoryIndexRowText(
    presentation: HistoryIndexRowPresentation,
    hovered: Boolean,
    pressed: Boolean,
    graphOverride: String? = null,
    focused: Boolean = false,
) {
    val graph = graphOverride ?: when (presentation.position) {
        HistoryIndexRowPosition.Single -> "●"
        HistoryIndexRowPosition.First -> "┌●"
        HistoryIndexRowPosition.Middle -> "├●"
        HistoryIndexRowPosition.Last -> "└●"
    }
    EllipsizedText(
        value = "$graph ${presentation.summary}",
        modifier = Modifier.fillMaxWidth().background(TuiTheme.colorScheme.surfaceContainer),
        color = TuiTheme.colorScheme.onSurface,
        textStyle = tuiInteractionTextStyle(selected = focused, hovered = hovered, pressed = pressed, idleTextStyle = TextStyle.Dim),
    )
}

@Composable
internal fun BoxScope.HistoryIndexContextMenuPopup(
    anchor: TuiPopupAnchor,
    clickPosition: IntOffset?,
    index: Long,
    timestamp: String?,
    actions: List<HistoryIndexMenuAction>,
    onDismissRequest: () -> Unit,
    state: TuiPopupMenuState = rememberTuiPopupMenuState(),
) {
    TuiContextMenu(
        expanded = true, anchor = anchor, clickPosition = clickPosition,
        onDismissRequest = onDismissRequest, backgroundColor = TuiTheme.colorScheme.surfaceContainer, state = state,
    ) {
        TuiPopupMenuItem(key = "history-index-information", onClick = {}, enabled = false) {
            Column {
                Text("Index: $index")
                if (timestamp != null) Text("Timestamp: $timestamp")
            }
        }
        actions.forEach { action ->
            TuiPopupMenuItem(key = action.key, onClick = action.onClick, dismissOnClick = false) { Text(action.label) }
        }
    }
}
