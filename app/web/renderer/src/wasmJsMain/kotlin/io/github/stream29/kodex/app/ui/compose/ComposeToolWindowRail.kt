package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.key
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.cli.app.ContextInspectionUiSpec
import io.github.stream29.kodex.cli.settings.ToolWindowId
import io.github.stream29.kodex.cli.settings.ToolWindowSide
import kotlinx.coroutines.delay

@Composable
internal fun ComposeToolWindowRow(
    active: ToolWindowId?,
    onToggle: (ToolWindowId) -> Unit,
    itemFocusRequester: (ToolWindowId) -> FocusRequester?,
    onFocus: (ToolWindowId, Boolean) -> Unit,
    leftFocus: FocusRequester,
    rightFocus: FocusRequester,
    workspaceAvailable: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    val scroll = rememberScrollState()
    BoxWithConstraints(Modifier.fillMaxWidth().height(ToolRowHeight).background(colors.surfaceContainer)) {
        val viewport = maxWidth
        Row(
            Modifier.horizontalScroll(scroll).widthIn(min = viewport).fillMaxHeight(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            for (side in ToolWindowSide.entries) {
                Row(Modifier.focusRequester(if (side == ToolWindowSide.Left) leftFocus else rightFocus)) {
                    ToolWindowItems(side, active, onToggle, itemFocusRequester, onFocus, workspaceAvailable, viewport)
                }
            }
        }
        HorizontalDivider(Modifier.align(Alignment.BottomCenter), color = colors.outlineVariant.copy(alpha = 0.55f))
    }
}

@Composable
internal fun ComposeToolWindowRail(
    side: ToolWindowSide,
    active: ToolWindowId?,
    onToggle: (ToolWindowId) -> Unit,
    modifier: Modifier = Modifier,
    itemFocusRequester: (ToolWindowId) -> FocusRequester?,
    onFocus: (ToolWindowId, Boolean) -> Unit,
    workspaceAvailable: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val isLtr = LocalLayoutDirection.current == LayoutDirection.Ltr
    val outerOnStart = (side == ToolWindowSide.Left) == isLtr
    val hairline = colors.outlineVariant.copy(alpha = 0.55f)
    val scroll = rememberScrollState()
    var viewportHeight by remember { mutableStateOf<Int?>(null) }
    Column(
        modifier.width(ToolRailWidth).fillMaxHeight().background(colors.surfaceContainer)
            .drawBehind {
                val stroke = 1.dp.toPx()
                val x = if (outerOnStart) size.width - stroke / 2f else stroke / 2f
                drawLine(hairline, Offset(x, 0f), Offset(x, size.height), strokeWidth = stroke)
            }
            .onSizeChanged { viewportHeight = it.height }
            .verticalScroll(scroll)
            .padding(top = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        ToolWindowItems(side, active, onToggle, itemFocusRequester, onFocus, workspaceAvailable, null, viewportHeight)
    }
}

@Composable
private fun ToolWindowItems(
    side: ToolWindowSide,
    active: ToolWindowId?,
    onToggle: (ToolWindowId) -> Unit,
    itemFocusRequester: (ToolWindowId) -> FocusRequester?,
    onFocus: (ToolWindowId, Boolean) -> Unit,
    workspaceAvailable: Boolean,
    rowViewport: Dp?,
    verticalViewportHeight: Int? = null,
) {
    val horizontal = rowViewport != null
    val outerOnStart = (side == ToolWindowSide.Left) == (LocalLayoutDirection.current == LayoutDirection.Ltr)
    val colors = MaterialTheme.colorScheme
    var focusedId by remember { mutableStateOf<ToolWindowId?>(null) }
    val ordered = side.canonicalOrder
    for (id in ordered) {
        if (!workspaceAvailable && (id == ToolWindowId.Files || id == ToolWindowId.Preview)) continue
        val label = when (id) {
            ToolWindowId.Sessions -> "Sessions"
            ToolWindowId.Tasks -> "Tasks"
            ToolWindowId.Schedules -> "Schedules"
            ToolWindowId.SessionConfig -> "Session Config"
            ToolWindowId.HistoryIndex -> "History Index"
            ToolWindowId.ContextInspection -> ContextInspectionUiSpec.PanelTitle
            ToolWindowId.Subagents -> "Subagents"
            ToolWindowId.TerminalSessions -> "Script Runs"
            ToolWindowId.Files -> "Files"
            ToolWindowId.Preview -> "Preview"
        }
        val icon = when (id) {
            ToolWindowId.Sessions -> ToolWindowIcon.Sessions
            ToolWindowId.Tasks -> ToolWindowIcon.Tasks
            ToolWindowId.Schedules -> ToolWindowIcon.Schedules
            ToolWindowId.SessionConfig -> ToolWindowIcon.SessionConfig
            ToolWindowId.HistoryIndex -> ToolWindowIcon.History
            ToolWindowId.ContextInspection -> ToolWindowIcon.ContextInspection
            ToolWindowId.Subagents -> ToolWindowIcon.Subagents
            ToolWindowId.TerminalSessions -> ToolWindowIcon.Terminal
            ToolWindowId.Files -> ToolWindowIcon.Folder
            ToolWindowId.Preview -> ToolWindowIcon.Preview
        }
        key(id) {
            val reveal = remember { BringIntoViewRequester() }
            var focused by remember { mutableStateOf(false) }
            val selected = id == active
            LaunchedEffect(rowViewport, verticalViewportHeight, selected, focused, focusedId) {
                if (horizontal) {
                    if (selected || focused) reveal.bringIntoView()
                } else if (verticalViewportHeight != null && (focused || (selected && focusedId == null))) {
                    reveal.bringIntoView()
                }
            }
            val itemModifier = itemFocusRequester(id)?.let { Modifier.focusRequester(it) } ?: Modifier
            val bounds = if (horizontal) Modifier.width(40.dp).fillMaxHeight() else Modifier.fillMaxWidth()
            Box(bounds.bringIntoViewRequester(reveal), contentAlignment = Alignment.Center) {
                ToolWindowIconButton(
                    label, icon, { onToggle(id) },
                    modifier = itemModifier.onFocusChanged {
                        focused = it.isFocused
                        if (it.isFocused) focusedId = id else if (focusedId == id) focusedId = null
                        onFocus(id, focused)
                    }.sceneFocusAnchor(enabled = id == ordered.first(), fallback = true),
                    size = if (horizontal) 40.dp else 32.dp,
                    selected = selected,
                    tooltipSide = side.takeUnless { horizontal },
                )
                if (selected) {
                    val indicator = if (horizontal) {
                        Modifier.align(Alignment.BottomCenter).width(20.dp).height(3.dp)
                    } else {
                        Modifier.align(if (outerOnStart) Alignment.CenterStart else Alignment.CenterEnd)
                            .width(2.5.dp).height(18.dp)
                    }
                    Box(indicator.background(colors.primary, RoundedCornerShape(2.dp)))
                }
            }
        }
    }
}

@Composable
internal fun ToolWindowIconButton(
    label: String,
    icon: ToolWindowIcon,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 32.dp,
    selected: Boolean? = null,
    tooltipSide: ToolWindowSide? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(8.dp)
    val indication = LocalIndication.current
    val action = if (selected == null) {
        Modifier.clickable(interactionSource = interaction, indication = indication, role = Role.Button, onClick = onClick)
    } else {
        Modifier.selectable(
            selected, interactionSource = interaction, indication = indication,
            role = Role.Button, onClick = onClick,
        )
    }
    ToolWindowTooltip(label, tooltipSide) {
        Box(
            modifier.size(size).clip(shape)
                .background(when {
                    selected == true -> colors.secondaryContainer
                    hovered -> colors.onSurface.copy(alpha = 0.08f)
                    else -> Color.Transparent
                })
                .kodexFocusRing(shape)
                .semantics { contentDescription = label }
                .then(action),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                icon.vector, contentDescription = null,
                tint = if (selected == true) colors.onSecondaryContainer else colors.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ToolWindowTooltip(
    label: String,
    side: ToolWindowSide? = null,
    content: @Composable () -> Unit,
) {
    val anchor = when (side) {
        ToolWindowSide.Left -> TooltipAnchorPosition.End
        ToolWindowSide.Right -> TooltipAnchorPosition.Start
        null -> TooltipAnchorPosition.Above
    }
    // Show tooltips on pointer hover only so programmatic focus restoration does not mount a
    // sticky TooltipBox popup layer over the Compose Wasm accessibility root.
    val tooltipState = rememberTooltipState()
    val hoverSource = remember { MutableInteractionSource() }
    val hovered by hoverSource.collectIsHoveredAsState()
    LaunchedEffect(hovered, tooltipState) {
        if (hovered) {
            delay(400)
            tooltipState.show(MutatePriority.UserInput)
        } else {
            tooltipState.dismiss()
        }
    }
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(anchor),
        tooltip = { PlainTooltip { Text(label) } },
        state = tooltipState,
        modifier = Modifier.hoverable(hoverSource),
        focusable = false,
        enableUserInput = false,
        content = content,
    )
}

internal enum class ToolWindowIcon(val vector: ImageVector) {
    Subagents(toolWindowVector("Subagents") {
        moveTo(2f, 2f); lineTo(7f, 2f); lineTo(7f, 7f); lineTo(2f, 7f); close()
        moveTo(4.5f, 7f); lineTo(4.5f, 15.5f); lineTo(12f, 15.5f)
        moveTo(4.5f, 10f); lineTo(12f, 10f)
        moveTo(12f, 7.5f); lineTo(17f, 7.5f); lineTo(17f, 12.5f); lineTo(12f, 12.5f); close()
        moveTo(12f, 13f); lineTo(17f, 13f); lineTo(17f, 18f); lineTo(12f, 18f); close()
    }),
    Sessions(toolWindowVector("Sessions") {
        moveTo(2f, 5f); lineTo(8f, 5f); lineTo(10f, 7f); lineTo(18f, 7f)
        lineTo(18f, 16f); lineTo(2f, 16f); close()
    }),
    Tasks(toolWindowVector("Tasks") {
        moveTo(2f, 5f); lineTo(4f, 7f); lineTo(7f, 3f)
        moveTo(10f, 6f); lineTo(18f, 6f)
        moveTo(2f, 13f); lineTo(4f, 15f); lineTo(7f, 11f)
        moveTo(10f, 14f); lineTo(18f, 14f)
    }),
    Schedules(toolWindowVector("Schedules") {
        moveTo(10f, 2.5f)
        curveTo(14.1f, 2.5f, 17.5f, 5.9f, 17.5f, 10f)
        curveTo(17.5f, 14.1f, 14.1f, 17.5f, 10f, 17.5f)
        curveTo(5.9f, 17.5f, 2.5f, 14.1f, 2.5f, 10f)
        curveTo(2.5f, 5.9f, 5.9f, 2.5f, 10f, 2.5f)
        close()
        moveTo(10f, 6f); lineTo(10f, 10f); lineTo(13f, 12f)
    }),
    SessionConfig(toolWindowVector("Session Config") {
        moveTo(3.5f, 6f); lineTo(6f, 6f)
        moveTo(9.5f, 6f); lineTo(16.5f, 6f)
        moveTo(7.75f, 4.25f)
        curveTo(8.72f, 4.25f, 9.5f, 5.03f, 9.5f, 6f)
        curveTo(9.5f, 6.97f, 8.72f, 7.75f, 7.75f, 7.75f)
        curveTo(6.78f, 7.75f, 6f, 6.97f, 6f, 6f)
        curveTo(6f, 5.03f, 6.78f, 4.25f, 7.75f, 4.25f)
        close()
        moveTo(3.5f, 10f); lineTo(11f, 10f)
        moveTo(14.5f, 10f); lineTo(16.5f, 10f)
        moveTo(12.75f, 8.25f)
        curveTo(13.72f, 8.25f, 14.5f, 9.03f, 14.5f, 10f)
        curveTo(14.5f, 10.97f, 13.72f, 11.75f, 12.75f, 11.75f)
        curveTo(11.78f, 11.75f, 11f, 10.97f, 11f, 10f)
        curveTo(11f, 9.03f, 11.78f, 8.25f, 12.75f, 8.25f)
        close()
        moveTo(3.5f, 14f); lineTo(7f, 14f)
        moveTo(10.5f, 14f); lineTo(16.5f, 14f)
        moveTo(8.75f, 12.25f)
        curveTo(9.72f, 12.25f, 10.5f, 13.03f, 10.5f, 14f)
        curveTo(10.5f, 14.97f, 9.72f, 15.75f, 8.75f, 15.75f)
        curveTo(7.78f, 15.75f, 7f, 14.97f, 7f, 14f)
        curveTo(7f, 13.03f, 7.78f, 12.25f, 8.75f, 12.25f)
        close()
    }),
    History(toolWindowVector("History Index") {
        moveTo(6f, 5f); lineTo(17f, 5f)
        moveTo(6f, 10f); lineTo(17f, 10f)
        moveTo(6f, 15f); lineTo(17f, 15f)
        moveTo(3f, 5f); lineTo(3.1f, 5f)
        moveTo(3f, 10f); lineTo(3.1f, 10f)
        moveTo(3f, 15f); lineTo(3.1f, 15f)
    }),
    ContextInspection(toolWindowVector("Context Inspection") {
        moveTo(4f, 3f); lineTo(8f, 3f); lineTo(8f, 17f); lineTo(4f, 17f); close()
        moveTo(4f, 7f); lineTo(8f, 7f)
        moveTo(4f, 12.5f); lineTo(8f, 12.5f)
        moveTo(10.5f, 5f); lineTo(17f, 5f)
        moveTo(10.5f, 10f); lineTo(16f, 10f)
        moveTo(10.5f, 15f); lineTo(17f, 15f)
    }),
    Terminal(toolWindowVector("Terminal") {
        moveTo(2f, 4f); lineTo(18f, 4f); lineTo(18f, 16f); lineTo(2f, 16f); close()
        moveTo(5f, 7.5f); lineTo(8f, 10f); lineTo(5f, 12.5f)
        moveTo(10f, 12.5f); lineTo(14.5f, 12.5f)
    }),
    Folder(toolWindowVector("Folder") {
        moveTo(2f, 15.5f); lineTo(2f, 4.5f); lineTo(7.5f, 4.5f); lineTo(10f, 7f)
        lineTo(18f, 7f); lineTo(18f, 15.5f); close()
    }),
    File(toolWindowVector("File") {
        moveTo(5f, 2.5f); lineTo(12f, 2.5f); lineTo(16f, 6.5f); lineTo(16f, 17.5f)
        lineTo(5f, 17.5f); close()
        moveTo(12f, 2.5f); lineTo(12f, 6.5f); lineTo(16f, 6.5f)
    }),
    Preview(toolWindowVector("Preview") {
        moveTo(2f, 4f); lineTo(18f, 4f); lineTo(18f, 16f); lineTo(2f, 16f); close()
        moveTo(11.5f, 4f); lineTo(11.5f, 16f)
    }),
    Enlarge(toolWindowVector("Enlarge") {
        moveTo(3f, 8f); lineTo(3f, 3f); lineTo(8f, 3f)
        moveTo(12f, 3f); lineTo(17f, 3f); lineTo(17f, 8f)
        moveTo(17f, 12f); lineTo(17f, 17f); lineTo(12f, 17f)
        moveTo(8f, 17f); lineTo(3f, 17f); lineTo(3f, 12f)
    }),
    Restore(toolWindowVector("Restore") {
        moveTo(3f, 8f); lineTo(8f, 8f); lineTo(8f, 3f)
        moveTo(12f, 3f); lineTo(12f, 8f); lineTo(17f, 8f)
        moveTo(17f, 12f); lineTo(12f, 12f); lineTo(12f, 17f)
        moveTo(8f, 17f); lineTo(8f, 12f); lineTo(3f, 12f)
    }),
    Details(toolWindowVector("Details") {
        moveTo(17.5f, 10f)
        curveTo(17.5f, 14.14f, 14.14f, 17.5f, 10f, 17.5f)
        curveTo(5.86f, 17.5f, 2.5f, 14.14f, 2.5f, 10f)
        curveTo(2.5f, 5.86f, 5.86f, 2.5f, 10f, 2.5f)
        curveTo(14.14f, 2.5f, 17.5f, 5.86f, 17.5f, 10f)
        moveTo(10f, 9f); lineTo(10f, 13.5f)
        moveTo(10f, 6.3f); lineTo(10.1f, 6.3f)
    }),
    Refresh(toolWindowVector("Refresh") {
        moveTo(16f, 4f); lineTo(16f, 8f); lineTo(12f, 8f)
        moveTo(16f, 8f)
        curveTo(14.9f, 5.4f, 12.9f, 4f, 10f, 4f)
        curveTo(6.7f, 4f, 4f, 6.7f, 4f, 10f)
        curveTo(4f, 13.3f, 6.7f, 16f, 10f, 16f)
        curveTo(12.9f, 16f, 15.2f, 14f, 15.8f, 11.6f)
    }),
    Collapse(toolWindowVector("Collapse") { moveTo(5f, 10f); lineTo(15f, 10f) }),
    New(toolWindowVector("New") {
        moveTo(5f, 10f); lineTo(15f, 10f)
        moveTo(10f, 5f); lineTo(10f, 15f)
    }),
    Settings(toolWindowVector("Settings") {
        moveTo(3f, 5f); lineTo(7f, 5f)
        moveTo(11f, 5f); lineTo(17f, 5f)
        moveTo(7f, 3f); lineTo(11f, 3f); lineTo(11f, 7f); lineTo(7f, 7f); close()
        moveTo(3f, 10f); lineTo(11f, 10f)
        moveTo(15f, 10f); lineTo(17f, 10f)
        moveTo(11f, 8f); lineTo(15f, 8f); lineTo(15f, 12f); lineTo(11f, 12f); close()
        moveTo(3f, 15f); lineTo(5f, 15f)
        moveTo(9f, 15f); lineTo(17f, 15f)
        moveTo(5f, 13f); lineTo(9f, 13f); lineTo(9f, 17f); lineTo(5f, 17f); close()
    }),
    Options(toolWindowVector("Options", strokeWidth = 2f) {
        moveTo(5f, 10f); lineTo(5.1f, 10f)
        moveTo(10f, 10f); lineTo(10.1f, 10f)
        moveTo(15f, 10f); lineTo(15.1f, 10f)
    }),
    ChevronRight(toolWindowVector("Expand") {
        moveTo(8f, 5f); lineTo(13f, 10f); lineTo(8f, 15f)
    }),
    ChevronDown(toolWindowVector("Fold") {
        moveTo(5f, 8f); lineTo(10f, 13f); lineTo(15f, 8f)
    }),
    Check(toolWindowVector("Checked") {
        moveTo(4.5f, 10f); lineTo(8.5f, 14f); lineTo(15.5f, 6f)
    }),
    Close(toolWindowVector("Close") {
        moveTo(6f, 6f); lineTo(14f, 14f)
        moveTo(14f, 6f); lineTo(6f, 14f)
    }),
}

private fun toolWindowVector(
    name: String,
    strokeWidth: Float = 1.5f,
    draw: PathBuilder.() -> Unit,
): ImageVector =
    ImageVector.Builder(name, 20.dp, 20.dp, 20f, 20f).apply {
        path(
            stroke = SolidColor(Color.Black), strokeLineWidth = strokeWidth,
            strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round,
            pathBuilder = draw,
        )
    }.build()
