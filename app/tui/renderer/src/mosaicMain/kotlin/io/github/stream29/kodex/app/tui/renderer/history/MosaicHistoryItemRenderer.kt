package io.github.stream29.kodex.app.tui.renderer.history

import io.github.stream29.kodex.app.tui.components.history.WrappedHistoryText
import io.github.stream29.kodex.frontend.component.history.view.HistoryContentRenderer
import io.github.stream29.kodex.frontend.component.history.view.HistoryDisclosureState
import io.github.stream29.kodex.frontend.component.history.view.HistoryHeadingRole
import io.github.stream29.kodex.frontend.component.history.view.HistoryItemRenderer
import io.github.stream29.kodex.frontend.component.history.view.HistoryTextStyle
import io.github.stream29.kodex.frontend.component.history.view.LocalHistorySubagentNavigation
import io.github.stream29.kodex.frontend.component.history.view.progressNoteMetadata

import io.github.stream29.kodex.app.history.contract.item.WorkEventHistoryItemViewModel
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import com.jakewharton.mosaic.focus.FocusRequester
import com.jakewharton.mosaic.focus.focusCursor
import com.jakewharton.mosaic.focus.focusRequester
import com.jakewharton.mosaic.focus.focusable
import com.jakewharton.mosaic.layout.KeyEvent
import com.jakewharton.mosaic.layout.fillMaxWidth
import com.jakewharton.mosaic.layout.onKeyEvent
import com.jakewharton.mosaic.layout.onPlaced
import com.jakewharton.mosaic.layout.onPointerEvent
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.ui.Box
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Row
import com.jakewharton.mosaic.ui.Text
import com.jakewharton.mosaic.ui.TextStyle
import com.jakewharton.mosaic.ui.unit.IntOffset
import com.jakewharton.mosaic.ui.unit.IntSize
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScriptRunExitedEvent
import io.github.stream29.kodex.app.history.contract.item.ContextCompactionHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.PatchHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.PatchHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ProgressNoteHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ReasoningHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.SubagentEventHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemViewModel
import io.github.stream29.kodex.app.tui.components.*
import io.github.stream29.kodex.app.tui.renderer.components.*
import io.github.stream29.kodex.frontend.component.widgets.components.*
import kotlin.time.Duration

internal class MosaicEntryBinding(
    val focusRequester: FocusRequester?,
    val onSecondaryClick: ((IntOffset?) -> Unit)?,
)

internal val LocalMosaicEntryBinding = staticCompositionLocalOf<MosaicEntryBinding?> { null }

internal class MosaicHistoryItemRenderer(
    private val rootItem: HistoryItemViewModel,
    private val generation: Long,
    private val focusRequester: FocusRequester?,
    private val onOpenContextMenu: ((Long, Long, HistoryItemViewModel, TuiPopupAnchor, IntOffset?) -> Unit)?,
) : HistoryItemRenderer, HistoryContentRenderer by MosaicHistoryContentRenderer() {
    @Composable override fun Error(value: String) {
        WrappedHistoryText(value.terminalDiagnosticText(), color = TuiTheme.colorScheme.error)
    }
    @Composable override fun Error(value: String, onRetry: (() -> Unit)?) {
        if (onRetry == null) {
            Error(value)
            return
        }
        Column(Modifier.fillMaxWidth()) {
            Error(value)
            TuiButton("Retry", onClick = onRetry)
        }
    }
    @Composable override fun ItemHeading(value: String, elapsed: Duration, style: HistoryTextStyle) {
        HistoryItemHeader(value, elapsed, Modifier.fillMaxWidth(), textStyle = style.mosaicStyle())
    }
    @Composable override fun ItemHeading(
        value: String, elapsed: Duration, style: HistoryTextStyle, role: HistoryHeadingRole,
    ) {
        ItemHeading(value, elapsed, style)
    }
    @Composable override fun TurnMarker(duration: Duration) { HistoryTurnTimeMarkerRow(duration) }
    @Composable override fun Entry(item: HistoryItemViewModel, storageIndex: Long, content: @Composable () -> Unit) {
        if (item is ProgressNoteHistoryItemViewModel) {
            // The note heading owns both activation and its menu; don't add a second focus stop.
            content()
            return
        }
        val rowFocus = focusRequester.takeIf { item === rootItem }
        val anchor = rememberTuiPopupAnchor()
        val secondary = onOpenContextMenu?.let { open ->
            { position: IntOffset? -> open(generation, storageIndex, item, anchor, position) }
        }
        val hasSubagentNav = LocalHistorySubagentNavigation.current != null
        val isSubagentEntry = item is SubagentEventHistoryItemViewModel
        val hasPrimaryDisclosure = when (item) {
            is ToolHistoryItemViewModel -> item.state.collectAsState().value !is ToolHistoryItemState.Failed
            is PatchHistoryItemViewModel -> item.state.collectAsState().value !is PatchHistoryItemState.Failed
            is ReasoningHistoryItemViewModel -> item.summary.isNotBlank()
            is ContextCompactionHistoryItemViewModel -> !item.summary.isNullOrBlank()
            is WorkEventHistoryItemViewModel -> item.event is StableScriptRunExitedEvent
            is SubagentEventHistoryItemViewModel -> when (val event = item.event) {
                is IndexEvent.NoSteer.SubagentCreated -> event.prompt.isNotBlank() || hasSubagentNav
                else -> hasSubagentNav
            }
            else -> false
        }
        if (hasPrimaryDisclosure) {
            val childSecondary = secondary.takeUnless { isSubagentEntry }
            val binding = remember(rowFocus, childSecondary) { MosaicEntryBinding(rowFocus, childSecondary) }
            val containerModifier = Modifier.fillMaxWidth().tuiPopupAnchor(anchor).let { base ->
                if (isSubagentEntry) base.entrySecondaryMenu(secondary) else base
            }
            Box(containerModifier) {
                CompositionLocalProvider(LocalMosaicEntryBinding provides binding) { content() }
            }
        } else {
            MosaicEntryFocusBox(
                focusRequester = rowFocus,
                onSecondaryClick = secondary,
                modifier = Modifier.fillMaxWidth().tuiPopupAnchor(anchor),
                content = content,
            )
        }
    }

    @Composable private fun EntryPressable(
        item: HistoryItemViewModel,
        storageIndex: Long,
        focus: FocusRequester?,
        onClick: () -> Unit,
        content: @Composable (Boolean, Boolean, Boolean) -> Unit,
    ) {
        val anchor = rememberTuiPopupAnchor()
        TuiPressable(
            onClick = onClick,
            focusRequester = focus,
            onSecondaryClick = onOpenContextMenu?.let { open ->
                { position -> open(generation, storageIndex, item, anchor, position) }
            },
            modifier = Modifier.fillMaxWidth().tuiPopupAnchor(anchor),
            content = content,
        )
    }
    @Composable override fun GroupHeading(
        group: WorkGroupHistoryItemViewModel, value: String, elapsed: Duration,
        disclosure: HistoryDisclosureState, onClick: () -> Unit,
    ) {
        TuiPressable(
            onClick, Modifier.fillMaxWidth(), focusRequester = focusRequester.takeIf { group === rootItem },
        ) { focused, hovered, pressed ->
            val marker = when (disclosure) {
                HistoryDisclosureState.Collapsed -> ">"
                HistoryDisclosureState.Loading -> "~"
                HistoryDisclosureState.Expanded -> "v"
            }
            HistoryItemHeader(
                "$marker $value", elapsed, Modifier.fillMaxWidth(),
                textStyle = tuiInteractionTextStyle(selected = focused, hovered = hovered, pressed = pressed),
            )
        }
    }

    @Composable override fun ProgressNoteHeading(
        item: ProgressNoteHistoryItemViewModel,
        disclosure: HistoryDisclosureState?,
        onToggle: () -> Unit,
    ) {
        if (disclosure == null) {
            val anchor = rememberTuiPopupAnchor()
            val secondary = onOpenContextMenu?.let { open ->
                { position: IntOffset? -> open(generation, item.commitIndex, item, anchor, position) }
            }
            MosaicEntryFocusBox(
                focusRequester = focusRequester.takeIf { item === rootItem },
                onSecondaryClick = secondary,
                modifier = Modifier.fillMaxWidth().tuiPopupAnchor(anchor),
            ) {
                Row(Modifier.fillMaxWidth()) {
                    Text("• ", textStyle = TextStyle.Dim)
                    Box(Modifier.weight(1f)) { WrappedHistoryText(item.message, TextStyle.Bold) }
                }
            }
            return
        }
        EntryPressable(
            item, item.commitIndex, focusRequester.takeIf { item === rootItem },
            onClick = onToggle,
        ) { focused, hovered, pressed ->
            val style = tuiInteractionTextStyle(
                selected = focused, hovered = hovered, pressed = pressed,
                idleTextStyle = TextStyle.Bold,
            )
            val metadata = progressNoteMetadata(item)
            val metadataStyle = style + TextStyle.Dim
            when (disclosure) {
                HistoryDisclosureState.Collapsed, HistoryDisclosureState.Loading -> {
                    val marker = if (disclosure == HistoryDisclosureState.Loading) "~ " else "> "
                    EllipsizedTextWithTrailingContent(
                        "$marker${item.message}", Modifier.fillMaxWidth(), textStyle = style,
                    ) {
                        if (metadata.isNotEmpty()) Text(" $metadata", textStyle = metadataStyle)
                    }
                }
                HistoryDisclosureState.Expanded -> {
                    Row(Modifier.fillMaxWidth()) {
                        Text("v ", textStyle = style)
                        Box(Modifier.weight(1f, fill = false)) {
                            WrappedHistoryText(item.message, style)
                        }
                        if (metadata.isNotEmpty()) Text(" $metadata", textStyle = metadataStyle)
                    }
                }
            }
        }
    }

    @Composable override fun ReasoningHeading(title: String, elapsed: Duration, expanded: Boolean, onClick: () -> Unit) {
        SummaryHeadingButton(
            title, elapsed, expanded, onClick,
            fallbackFocus = focusRequester.takeIf { rootItem is ReasoningHistoryItemViewModel },
        )
    }
    @Composable override fun CompactionHeading(title: String, elapsed: Duration, expanded: Boolean, onClick: () -> Unit) {
        SummaryHeadingButton(
            title, elapsed, expanded, onClick,
            fallbackFocus = focusRequester.takeIf { rootItem is ContextCompactionHistoryItemViewModel },
        )
    }

    /**
     * @param fallbackFocus Requester for the matching root item when the entry binding has none;
     * `null` when the row is not that root item or has no requester, leaving only the entry binding
     * requester or focus traversal.
     */
    @Composable private fun SummaryHeadingButton(
        title: String,
        elapsed: Duration,
        expanded: Boolean,
        onClick: () -> Unit,
        fallbackFocus: FocusRequester?,
    ) {
        val binding = LocalMosaicEntryBinding.current
        TuiPressable(
            onClick, Modifier.fillMaxWidth(),
            focusRequester = binding?.focusRequester ?: fallbackFocus,
            onSecondaryClick = binding?.onSecondaryClick,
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
        event: AgentCommit, elapsed: Duration, onCollapse: (() -> Unit)?,
    ) {
        event.render(onCollapse?.let { HistoryExpansionBinding({ true }, it) }, elapsed)
    }
}

@Composable
private fun Modifier.entrySecondaryMenu(onSecondaryClick: ((IntOffset?) -> Unit)?): Modifier {
    val latestSecondary = rememberUpdatedState(onSecondaryClick)
    val state = remember { EntryPointerState() }
    return this
        .onKeyEvent { event ->
            if ((event == EntryShiftF10 || event == EntryContextMenu) && latestSecondary.value != null) {
                latestSecondary.value?.invoke(null)
                true
            } else false
        }
        .onPlaced { coordinates -> state.size = coordinates.size }
        .onPointerEvent { event ->
            when (event.type) {
                MouseEvent.Type.Press -> if (event.button == MouseEvent.Button.Right && latestSecondary.value != null) {
                    state.rightPressed = true
                    true
                } else false
                MouseEvent.Type.Drag -> state.rightPressed
                MouseEvent.Type.Release -> if (state.rightPressed) {
                    state.rightPressed = false
                    if (state.contains(event.position)) latestSecondary.value?.invoke(event.position)
                    true
                } else false
                MouseEvent.Type.Motion -> false
            }
        }
}

@Composable
private fun MosaicEntryFocusBox(
    focusRequester: FocusRequester?,
    onSecondaryClick: ((IntOffset?) -> Unit)?,
    modifier: Modifier,
    content: @Composable () -> Unit,
) {
    val requesterModifier = if (focusRequester == null) Modifier else Modifier.focusRequester(focusRequester)
    Box(
        modifier = modifier
            .then(requesterModifier)
            .focusable()
            .focusCursor(column = 0)
            .entrySecondaryMenu(onSecondaryClick),
        content = { content() },
    )
}

private class EntryPointerState {
    var rightPressed: Boolean = false
    var size: IntSize = IntSize(0, 0)
    fun contains(position: IntOffset): Boolean =
        position.x in 0 until size.width && position.y in 0 until size.height
}

private val EntryShiftF10: KeyEvent = KeyEvent("F10", shift = true)
private val EntryContextMenu: KeyEvent = KeyEvent("ContextMenu")
