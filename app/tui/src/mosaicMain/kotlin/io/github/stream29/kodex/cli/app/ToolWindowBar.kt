package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import com.jakewharton.mosaic.focus.FocusRequester
import com.jakewharton.mosaic.layout.background
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.Row
import com.jakewharton.mosaic.ui.Spacer
import com.jakewharton.mosaic.ui.Text
import com.jakewharton.mosaic.ui.UnderlineStyle
import io.github.stream29.kodex.app.tui.components.TuiInteractionStyle
import io.github.stream29.kodex.app.tui.components.TuiPressable
import io.github.stream29.kodex.app.tui.components.TuiTheme
import io.github.stream29.kodex.app.tui.components.tuiInteractionTextStyle
import io.github.stream29.kodex.cli.settings.ToolWindowId
import io.github.stream29.kodex.cli.settings.ToolWindowSide

/** One-row presentation only. The caller owns toggle policy and passes the actual row width. */
@Composable
internal fun ToolWindowBar(
    columns: Int,
    activeLeft: ToolWindowId?,
    activeRight: ToolWindowId?,
    onToggle: (ToolWindowId) -> Unit,
    modifier: Modifier = Modifier,
    subagentsFocus: FocusRequester? = null,
) {
    val colors = TuiTheme.colorScheme
    val buttons = toolWindowBarButtons(columns, activeLeft, activeRight)
    Row(modifier.width(columns.coerceAtLeast(0)).height(1).background(colors.surfaceContainer)) {
        val left = buttons.filter { it.id.side == ToolWindowSide.Left }
        val right = buttons.filter { it.id.side == ToolWindowSide.Right }
        left.forEach { ToolWindowBarButton(it, activeLeft, onToggle) }
        Spacer(Modifier.weight(1f))
        val separateRightButtons = columns - buttons.sumOf { it.label.length } >= right.size - 1
        right.forEachIndexed { index, button ->
            if (index != 0 && separateRightButtons) Spacer(Modifier.width(1))
            ToolWindowBarButton(button, activeRight, onToggle, subagentsFocus.takeIf { button.id == ToolWindowId.Subagents })
        }
    }
}

@Composable
private fun ToolWindowBarButton(
    button: ToolWindowBarItem,
    active: ToolWindowId?,
    onToggle: (ToolWindowId) -> Unit,
    focus: FocusRequester? = null,
) {
    val colors = TuiTheme.colorScheme
    val selected = button.id == active
    TuiPressable(
        modifier = Modifier.background(if (selected) colors.secondaryContainer else colors.surfaceContainer),
        onClick = { onToggle(button.id) },
        focusRequester = focus,
    ) { isFocused, hovered, pressed ->
        Text(
            value = button.label,
            color = if (selected) colors.onSecondaryContainer else colors.onSurface,
            textStyle = tuiInteractionTextStyle(
                hovered = hovered,
                pressed = pressed,
                selected = selected,
                idleTextStyle = TuiTheme.typography.label,
                interactionStyle = TuiInteractionStyle.PreserveColors,
                focused = isFocused,
            ),
            underlineStyle = if (isFocused) UnderlineStyle.Straight else UnderlineStyle.Unspecified,
        )
    }
}

internal data class ToolWindowBarItem(val id: ToolWindowId, val label: String)

/** Full TUI support in display order, with ASCII labels from widest to narrowest. */
private val toolWindowLabels = mapOf(
    ToolWindowId.Sessions to listOf("[Sessions]", "[Sessions]", "[Sess]", "[S]", "S"),
    ToolWindowId.Tasks to listOf("[Tasks]", "[Tasks]", "[Task]", "[T]", "T"),
    ToolWindowId.Schedules to listOf("[Schedules]", "[Sched]", "[Sch]", "[C]", "C"),
    ToolWindowId.HistoryIndex to listOf("[History]", "[History]", "[Idx]", "[H]", "H"),
    ToolWindowId.ContextInspection to listOf("[Context]", "[Ctx]", "[Ctx]", "[I]", "I"),
    ToolWindowId.Subagents to listOf("[Subagents]", "[Subagents]", "[Sub]", "[A]", "A"),
    ToolWindowId.TerminalSessions to listOf("[Script Runs]", "[Runs]", "[Runs]", "[X]", "X"),
)

private val rightToolWindowFallbackPriority: List<ToolWindowId> = listOf(
    ToolWindowId.HistoryIndex,
    ToolWindowId.Subagents,
    ToolWindowId.TerminalSessions,
    ToolWindowId.ContextInspection,
)

internal fun supportedTuiWindow(side: ToolWindowSide, id: ToolWindowId?): ToolWindowId? =
    id?.takeIf { it.side == side && it in toolWindowLabels }

internal fun toolWindowBarButtons(
    columns: Int,
    activeLeft: ToolWindowId?,
    activeRight: ToolWindowId?,
): List<ToolWindowBarItem> {
    if (columns <= 0) return emptyList()
    val (left, right) = toolWindowLabels.keys.partition { it.side == ToolWindowSide.Left }
    val selectedLeft = supportedTuiWindow(ToolWindowSide.Left, activeLeft)
    val selectedRight = supportedTuiWindow(ToolWindowSide.Right, activeRight)
    val leftButton = selectedLeft ?: left.first()
    val rightButton = selectedRight ?: right.first()
    val rightCapacity = (columns - left.size).coerceIn(0, right.size)
    val visible = when (columns) {
        1 -> listOf(if (selectedLeft == null && selectedRight != null) rightButton else leftButton)
        2 -> listOf(leftButton, rightButton)
        3 -> left.filter { it == leftButton || it == left.first { it != leftButton } } + rightButton
        else -> {
            val chosenRight = buildSet(rightCapacity) {
                if (rightCapacity > 0) add(rightButton)
                for (candidate in rightToolWindowFallbackPriority) {
                    if (size >= rightCapacity) break
                    if (candidate in right) add(candidate)
                }
                for (candidate in right) {
                    if (size >= rightCapacity) break
                    add(candidate)
                }
            }
            left + right.filter { it in chosenRight }
        }
    }
    val labelIndex = (0..4).firstOrNull { tier ->
        visible.sumOf { id -> toolWindowLabels.getValue(id)[tier].length } <= columns
    } ?: 4
    return visible.map { id -> ToolWindowBarItem(id, toolWindowLabels.getValue(id)[labelIndex]) }
}
