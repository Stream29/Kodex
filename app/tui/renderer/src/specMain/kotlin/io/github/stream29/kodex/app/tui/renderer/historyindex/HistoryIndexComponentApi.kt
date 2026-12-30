@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.app.tui.renderer.historyindex

import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexSide
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.isCurrent

import androidx.compose.runtime.Stable
import com.jakewharton.mosaic.ui.unit.IntOffset
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.HistoryIndexViewModel
import io.github.stream29.kodex.app.tui.components.TuiPopupAnchor

/**
 * Renderer-local anchor/pointer and captured child target; host owns popup arbitration/grace.
 *
 * @param partIndex `null` targets the whole commit group; non-null targets a real part index (including 0).
 * @property partIndex `null` targets the whole commit group; non-null targets a real part index (including 0).
 */
@Stable
public expect class HistoryIndexInteractionRequest(
    side: HistoryIndexSide,
    viewModel: HistoryIndexViewModel,
    generation: Long,
    index: Long,
    anchor: TuiPopupAnchor,
    revision: Long = viewModel.display.value.window.revision,
    partIndex: Int? = null,
) {
    public val side: HistoryIndexSide
    public val viewModel: HistoryIndexViewModel
    public val generation: Long
    public val index: Long
    public val anchor: TuiPopupAnchor
    public val revision: Long
    public val partIndex: Int?

    /** No latest selected-Agent lookup. Host separately checks its selected stable child identity. */
    public fun isCurrent(): Boolean
}

/** Identity (not data equality) distinguishes fresh menu openings for the same row. */
public class HistoryIndexMenuRequest(
    public val target: HistoryIndexInteractionRequest,
    public val clickPosition: IntOffset?,
)
