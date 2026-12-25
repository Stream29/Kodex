package io.github.stream29.kodex.app.tui.renderer.history

import io.github.stream29.kodex.app.tui.components.history.WrappedHistoryText
import io.github.stream29.kodex.frontend.component.history.view.HistoryEventContent
import io.github.stream29.kodex.frontend.component.history.view.LocalPendingAcpDisclosure
import io.github.stream29.kodex.frontend.component.history.view.historyElapsedSuffix

import androidx.compose.runtime.*
import com.jakewharton.mosaic.layout.fillMaxWidth
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.*
import com.jakewharton.mosaic.ui.unit.Constraints
import com.jakewharton.mosaic.ui.unit.constrainHeight
import com.jakewharton.mosaic.ui.unit.constrainWidth
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.app.tui.components.*
import io.github.stream29.kodex.app.tui.renderer.components.*
import io.github.stream29.kodex.frontend.component.widgets.components.*
import kotlin.time.Duration

@Composable
internal fun AgentCommit.render() {
    render(expansion = null, elapsed = null)
}

@Composable
internal fun AgentCommit.render(
    expansion: HistoryExpansionBinding?, elapsed: Duration?,
) {
    CompositionLocalProvider(LocalHistoryExpansion provides expansion, LocalHistoryElapsed provides elapsed) {
        HistoryEventContent(this, MosaicHistoryContentRenderer(), elapsed)
    }
}

@Composable
internal fun PendingRecord.render() {
    HistoryEventContent(this, MosaicHistoryContentRenderer())
}

@Stable
internal class HistoryExpansionBinding(val expanded: () -> Boolean, val toggle: () -> Unit)
internal val LocalHistoryExpansion = staticCompositionLocalOf<HistoryExpansionBinding?> { null }
internal val LocalHistoryElapsed = staticCompositionLocalOf<Duration?> { null }

@Composable
internal fun HistoryEventDisclosure(
    summary: String, status: String, expansionKey: Any, expandedSummary: String? = null,
    showElapsed: Boolean = true,
    content: @Composable () -> Unit,
) {
    var localExpanded by remember(expansionKey) { mutableStateOf(false) }
    val externalExpansion = LocalHistoryExpansion.current
    val pending = LocalPendingAcpDisclosure.current
    val expanded = externalExpansion?.expanded?.invoke() ?: pending?.expanded ?: localExpanded
    val headerColor = toolHeaderColor(status)
    val binding = LocalMosaicEntryBinding.current
    Column(Modifier.fillMaxWidth()) {
        TuiPressable(
            onClick = {
                when {
                    externalExpansion != null -> externalExpansion.toggle()
                    pending != null -> pending.toggle()
                    else -> localExpanded = !localExpanded
                }
            },
            focusRequester = binding?.focusRequester,
            onSecondaryClick = binding?.onSecondaryClick,
            modifier = Modifier.fillMaxWidth(),
        ) { isFocused, isHovered, isPressed ->
            val style = tuiInteractionTextStyle(selected = isFocused, hovered = isHovered, pressed = isPressed)
            if (expanded && expandedSummary != null) {
                WrappedHistoryText(
                    "v $expandedSummary" + LocalHistoryElapsed.current?.historyElapsedSuffix().orEmpty(),
                    color = headerColor, textStyle = style,
                )
            } else {
                HistoryItemHeader(
                    "${if (expanded) "v" else ">"} $summary",
                    elapsed = LocalHistoryElapsed.current.takeIf { showElapsed },
                    modifier = Modifier.fillMaxWidth(), color = headerColor, textStyle = style,
                )
            }
        }
        if (expanded) {
            CompositionLocalProvider(LocalMosaicEntryBinding provides null) { content() }
        }
    }
}

@Composable
internal fun toolHeaderColor(status: String): Color = when (status) {
    "failed", "error", "delivery_failed" -> TuiTheme.colorScheme.error
    "pending", "incomplete", "timed_out", "retired" ->
        if (TuiTheme.colorScheme == LightTuiColorScheme) Color(128, 85, 0) else Color(255, 207, 119)
    "cancelled", "interrupted" -> TuiTheme.colorScheme.onSurfaceVariant
    "running", "streaming", "starting", "in_progress", "inprogress" ->
        if (TuiTheme.colorScheme == LightTuiColorScheme) LightTuiColorScheme.onTertiaryContainer
        else DarkTuiColorScheme.onTertiaryContainer
    else -> TuiTheme.colorScheme.onBackground
}

internal class ToolEventDetailsScope(private val detailStyle: TextStyle) {
    @Composable
    internal fun section(label: String, content: @Composable () -> Unit) {
        val expandedState = remember(label) { mutableStateOf(false) }
        val expanded by expandedState
        TuiPressable(
            onClick = { expandedState.value = !expanded }, modifier = Modifier.fillMaxWidth(),
        ) { isFocused, isHovered, isPressed ->
            WrappedHistoryText(
                "${if (expanded) "v" else ">"} $label",
                textStyle = tuiInteractionTextStyle(
                    hovered = isHovered, pressed = isPressed, idleTextStyle = detailStyle, focused = isFocused,
                ),
            )
        }
        ToolDetailBody(expandedState, content)
    }
}

@Composable
private fun ToolDetailBody(expandedState: State<Boolean>, content: @Composable () -> Unit) {
    SubcomposeLayout(Modifier.fillMaxWidth()) { constraints ->
        // Retain the measure slot while collapsed; expansion can add wrapped content later.
        val expanded = expandedState.value
        val placeable = subcompose(ToolDetailBodySlot(expanded)) {
            Column(Modifier.fillMaxWidth()) { if (expanded) content() }
        }.single().measure(constraints.copy(minWidth = 0, minHeight = 0, maxHeight = Constraints.Infinity))
        layout(
            constraints.constrainWidth(placeable.width),
            if (expanded) constraints.constrainHeight(placeable.height) else 0,
        ) { if (expanded) placeable.place(0, 0) }
    }
}

private data class ToolDetailBodySlot(val expanded: Boolean)

@Composable
internal fun HistoryItemHeader(
    value: String, elapsed: Duration? = LocalHistoryElapsed.current, modifier: Modifier = Modifier,
    color: Color = Color.Unspecified, textStyle: TextStyle = TextStyle.Unspecified,
) {
    if (elapsed == null) {
        EllipsizedText(value, modifier, color = color, textStyle = textStyle)
    } else {
        EllipsizedTextWithTrailingContent(value, modifier, color = color, textStyle = textStyle) {
            Text(elapsed.historyElapsedSuffix(), color = color, textStyle = textStyle + TextStyle.Dim)
        }
    }
}
