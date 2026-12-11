package io.github.stream29.kodex.cli.history

import androidx.compose.runtime.Composable
import com.jakewharton.mosaic.focus.FocusRequester
import com.jakewharton.mosaic.layout.fillMaxWidth
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.Text
import com.jakewharton.mosaic.ui.unit.IntOffset
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.app.agent.contract.AgentShellSessionRegistry
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ReasoningHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemViewModel
import io.github.stream29.kodex.cli.components.*
import kotlin.time.Duration

internal class MosaicHistoryItemRenderer(
    private val rootItem: HistoryItemViewModel,
    private val generation: Long,
    private val focusRequester: FocusRequester?,
    private val onOpenContextMenu: ((Long, Int, HistoryItemViewModel, TuiPopupAnchor, IntOffset?) -> Unit)?,
) : HistoryItemRenderer, HistoryContentRenderer by MosaicHistoryContentRenderer() {
    @Composable override fun Error(value: String) {
        WrappedHistoryText(value.terminalDiagnosticText(), color = TuiTheme.colorScheme.error)
    }
    @Composable override fun ItemHeading(value: String, elapsed: Duration, style: HistoryTextStyle) {
        HistoryItemHeader(value, elapsed, Modifier.fillMaxWidth(), textStyle = style.mosaicStyle())
    }
    @Composable override fun TurnMarker(duration: Duration) { HistoryTurnTimeMarkerRow(duration) }
    @Composable override fun Entry(item: HistoryItemViewModel, storageIndex: Int, content: @Composable () -> Unit) {
        val anchor = rememberTuiPopupAnchor()
        TuiPressable(
            onClick = {},
            focusRequester = focusRequester.takeIf {
                item === rootItem && (item !is ReasoningHistoryItemViewModel || item.summary.isBlank())
            },
            onSecondaryClick = onOpenContextMenu?.let { open ->
                { position -> open(generation, storageIndex, item, anchor, position) }
            },
            modifier = Modifier.fillMaxWidth().tuiPopupAnchor(anchor),
        ) { _, _, _ -> content() }
    }
    @Composable override fun GroupHeading(
        group: WorkGroupHistoryItemViewModel, value: String, elapsed: Duration,
        disclosure: HistoryDisclosureState, onClick: () -> Unit,
    ) {
        TuiPressable(
            onClick, Modifier.fillMaxWidth(), focusRequester = focusRequester.takeIf { group === rootItem },
        ) { _, hovered, pressed ->
            HistoryItemHeader(
                "${if (disclosure == HistoryDisclosureState.Expanded) "v" else ">"} $value", elapsed, Modifier.fillMaxWidth(),
                textStyle = tuiInteractionTextStyle(hovered = hovered, pressed = pressed),
            )
        }
    }
    @Composable override fun ReasoningHeading(title: String, elapsed: Duration, expanded: Boolean, onClick: () -> Unit) {
        TuiPressable(
            onClick, Modifier.fillMaxWidth(),
            focusRequester = focusRequester.takeIf { rootItem is ReasoningHistoryItemViewModel },
        ) { focused, hovered, pressed ->
            HistoryItemHeader(
                "${if (expanded) "v" else ">"} $title", elapsed, Modifier.fillMaxWidth(),
                textStyle = tuiInteractionTextStyle(
                    selected = focused, hovered = hovered, pressed = pressed, idleTextStyle = HistoryTextStyle.Dim.mosaicStyle(),
                ),
            )
        }
    }
    @Composable override fun Collapsed(
        summary: String, status: String, elapsed: Duration, onClick: () -> Unit,
    ) {
        CollapsedToolHistoryRow(summary, status, elapsed, onClick)
    }
    @Composable override fun Event(
        event: AgentCommit, elapsed: Duration, onCollapse: (() -> Unit)?, shellSessions: AgentShellSessionRegistry?,
    ) {
        event.render(shellSessions, onCollapse?.let { HistoryExpansionBinding({ true }, it) }, elapsed)
    }
}
