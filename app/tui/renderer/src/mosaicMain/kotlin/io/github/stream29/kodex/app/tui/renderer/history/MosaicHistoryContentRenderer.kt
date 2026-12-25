package io.github.stream29.kodex.app.tui.renderer.history

import io.github.stream29.kodex.app.tui.components.history.WrappedHistoryText
import io.github.stream29.kodex.frontend.component.history.view.HistoryContentRenderer
import io.github.stream29.kodex.frontend.component.history.view.HistoryFormValueKind
import io.github.stream29.kodex.frontend.component.history.view.HistoryHeadingRole
import io.github.stream29.kodex.frontend.component.history.view.HistorySubagentEventKind
import io.github.stream29.kodex.frontend.component.history.view.HistoryTextStyle
import io.github.stream29.kodex.frontend.component.history.view.HistoryToolDetails
import io.github.stream29.kodex.frontend.component.history.view.LocalHistorySubagentNavigation
import io.github.stream29.kodex.frontend.component.history.view.RequestUserInputHistoryRowModel
import io.github.stream29.kodex.frontend.component.history.view.RequestUserInputHistoryRowRole
import io.github.stream29.kodex.frontend.component.history.view.historyElapsedSuffix
import io.github.stream29.kodex.frontend.component.history.view.rememberMainHistorySubagentNavigation

import androidx.compose.runtime.*
import com.jakewharton.mosaic.layout.padding
import com.jakewharton.mosaic.layout.background
import com.jakewharton.mosaic.layout.fillMaxWidth
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.Color
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Layout
import com.jakewharton.mosaic.ui.SubcomposeLayout
import com.jakewharton.mosaic.ui.Text
import com.jakewharton.mosaic.ui.TextStyle
import com.jakewharton.mosaic.ui.UnderlineStyle
import com.jakewharton.mosaic.ui.unit.Constraints
import com.jakewharton.mosaic.ui.unit.constrainHeight
import com.jakewharton.mosaic.ui.unit.constrainWidth
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.tui.components.*
import io.github.stream29.kodex.app.tui.renderer.components.*
import io.github.stream29.kodex.frontend.component.widgets.components.*
import io.github.stream29.kodex.app.tui.renderer.patch.PendingPatchToolEventView
import io.github.stream29.kodex.app.tui.renderer.patch.StablePatchToolEventView
import io.github.stream29.kodex.utils.applypatch.Patch
import io.github.stream29.kodex.utils.terminaltext.takeFirstFittingTerminalWidth
import io.github.stream29.kodex.utils.terminaltext.terminalCellWidth
import kotlin.time.Duration

internal class MosaicHistoryContentRenderer : HistoryContentRenderer {
    @Composable override fun Frame(content: @Composable () -> Unit) { Column(Modifier.fillMaxWidth()) { content() } }
    @Composable override fun Row(row: RequestUserInputHistoryRowModel) { RequestUserInputHistoryRow(row) }
    @Composable override fun Heading(value: String, style: HistoryTextStyle) {
        HistoryItemHeader(value, textStyle = style.mosaicStyle())
    }
    @Composable override fun Heading(value: String, style: HistoryTextStyle, role: HistoryHeadingRole) {
        Heading(value, style)
    }
    @Composable override fun Text(value: String, style: HistoryTextStyle) {
        WrappedHistoryText(value, style.mosaicStyle())
    }
    @Composable override fun RecordedError(value: String, fallback: HistoryTextStyle) {
        WrappedHistoryText(
            value.terminalDiagnosticText(),
            textStyle = fallback.mosaicStyle(),
            color = TuiTheme.colorScheme.error,
        )
    }
    @Composable override fun Markdown(value: String) { MosaicHistoryMarkdown(value) }
    @Composable override fun StreamingReasoningHeading(value: String) {
        WrappedHistoryText(value, HistoryTextStyle.Dim.mosaicStyle())
    }
    @Composable override fun StreamingMessageHeading(value: String) {
        WrappedHistoryText(value, HistoryTextStyle.Bold.mosaicStyle())
    }
    @Composable override fun ReasoningDetail(value: String) { Markdown(value) }
    @Composable override fun RetryObservation(title: String, message: String) {
        Column(Modifier.fillMaxWidth()) {
            HistoryItemHeader(title, elapsed = null, color = toolHeaderColor("pending"), textStyle = TextStyle.Bold)
            WrappedHistoryText(message, TextStyle.Dim)
        }
    }
    @Composable override fun Alert(title: String, content: @Composable () -> Unit) {
        Alert(title, isError = false, content = content)
    }
    @Composable override fun Alert(title: String, isError: Boolean, content: @Composable () -> Unit) {
        Column(Modifier.fillMaxWidth().background(TuiTheme.colorScheme.surfaceContainerHigh).padding(horizontal = 1)) {
            HistoryItemHeader(
                "! $title",
                elapsed = null,
                color = if (isError) TuiTheme.colorScheme.error else toolHeaderColor("pending"),
                textStyle = TextStyle.Bold,
            )
            content()
        }
    }
    @Composable override fun subagentNavigation(child: AgentId, rowKey: HistoryRowKey): (() -> Unit)? {
        val navigation = LocalHistorySubagentNavigation.current ?: return null
        return rememberMainHistorySubagentNavigation(navigation.history, child, rowKey, navigation.enterChild)
    }
    @Composable override fun SubagentEvent(
        kind: HistorySubagentEventKind,
        agentId: AgentId,
        agentName: String?,
        prompt: String?,
        expansionKey: Any,
        elapsed: Duration?,
        onOpen: (() -> Unit)?,
    ) {
        val details = prompt?.takeIf { kind == HistorySubagentEventKind.Created && it.isNotBlank() }
        val hasDisclosure = details != null
        var expanded by remember(expansionKey) { mutableStateOf(false) }
        val isAsk = kind == HistorySubagentEventKind.Ask
        val isDim = kind == HistorySubagentEventKind.Completed || kind == HistorySubagentEventKind.Failed
        val surroundingStyle = if (isDim) TextStyle.Dim else TextStyle.Unspecified
        val cleanName = if (isAsk) null else agentName?.takeIf(String::isNotBlank)
        val prefixText = when {
            isAsk -> "Question from"
            hasDisclosure -> "${if (expanded) "v" else ">"} Subagent"
            else -> "Subagent"
        }
        val suffixText = when (kind) {
            HistorySubagentEventKind.Created -> "created"
            HistorySubagentEventKind.Completed -> "completed"
            HistorySubagentEventKind.Failed -> "failed"
            HistorySubagentEventKind.Ask -> ""
        }
        val elapsedText = elapsed?.historyElapsedSuffix()?.trimStart().orEmpty()
        val hasSuffix = suffixText.isNotEmpty()
        val hasElapsed = elapsedText.isNotEmpty()
        val minIdentityWidth = (if (isAsk) "subagent #${agentId.value}" else "#${agentId.value}").terminalCellWidth()
        val binding = LocalMosaicEntryBinding.current
        val identityColor = if (onOpen != null) TuiTheme.colorScheme.primary else Color.Unspecified
        val gap = 1

        Column(Modifier.fillMaxWidth()) {
            Layout(
                content = {
                    if (hasDisclosure) {
                        TuiPressable(
                            onClick = { expanded = !expanded },
                            focusRequester = binding?.focusRequester,
                            onSecondaryClick = null,
                        ) { focused, hovered, pressed ->
                            SubagentCellText(
                                value = prefixText,
                                color = Color.Unspecified,
                                textStyle = tuiInteractionTextStyle(selected = focused, hovered = hovered, pressed = pressed),
                                underlineStyle = UnderlineStyle.Unspecified,
                            )
                        }
                    } else {
                        SubagentCellText(
                            value = prefixText,
                            color = Color.Unspecified,
                            textStyle = surroundingStyle,
                            underlineStyle = UnderlineStyle.Unspecified,
                        )
                    }
                    if (onOpen != null) {
                        TuiPressable(
                            onClick = onOpen,
                            focusRequester = binding?.focusRequester.takeIf { !hasDisclosure },
                            onSecondaryClick = null,
                        ) { focused, hovered, pressed ->
                            val style = tuiInteractionTextStyle(
                                hovered = hovered,
                                pressed = pressed,
                                idleTextStyle = TextStyle.Unspecified,
                                interactionStyle = TuiInteractionStyle.PreserveColors,
                                focused = focused,
                            )
                            val underline = if (focused || hovered) UnderlineStyle.Straight else UnderlineStyle.Unspecified
                            SubagentIdentityText(
                                cleanName = cleanName,
                                agentId = agentId,
                                isAsk = isAsk,
                                color = identityColor,
                                textStyle = style,
                                underlineStyle = underline,
                            )
                        }
                    } else {
                        SubagentIdentityText(
                            cleanName = cleanName,
                            agentId = agentId,
                            isAsk = isAsk,
                            color = Color.Unspecified,
                            textStyle = surroundingStyle,
                            underlineStyle = UnderlineStyle.Unspecified,
                        )
                    }
                    if (hasSuffix) {
                        SubagentCellText(
                            value = suffixText,
                            color = Color.Unspecified,
                            textStyle = surroundingStyle,
                            underlineStyle = UnderlineStyle.Unspecified,
                        )
                    }
                    if (hasElapsed) {
                        SubagentCellText(
                            value = elapsedText,
                            color = Color.Unspecified,
                            textStyle = TextStyle.Dim,
                            underlineStyle = UnderlineStyle.Unspecified,
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                debugInfo = { "SubagentEventRow" },
            ) { measurables, constraints ->
                val prefixM = measurables[0]
                val identityM = measurables[1]
                val suffixM = if (hasSuffix) measurables[2] else null
                val elapsedM = if (hasElapsed) measurables[if (hasSuffix) 3 else 2] else null

                if (!constraints.hasBoundedWidth) {
                    val unbounded = Constraints(minWidth = 0, maxWidth = Constraints.Infinity, minHeight = 0, maxHeight = Constraints.Infinity)
                    val pP = prefixM.measure(unbounded)
                    val iP = identityM.measure(unbounded)
                    val sP = suffixM?.measure(unbounded)
                    val eP = elapsedM?.measure(unbounded)
                    val rowH = maxOf(pP.height, iP.height, sP?.height ?: 0, eP?.height ?: 0)
                    val totalW = pP.width + gap + iP.width +
                        (if (sP != null) gap + sP.width else 0) +
                        (if (eP != null) gap + eP.width else 0)
                    return@Layout layout(constraints.constrainWidth(totalW), constraints.constrainHeight(rowH)) {
                        var x = 0
                        pP.place(x, 0)
                        x += pP.width + gap
                        iP.place(x, 0)
                        x += iP.width
                        if (sP != null) {
                            x += gap
                            sP.place(x, 0)
                            x += sP.width
                        }
                        if (eP != null) {
                            x += gap
                            eP.place(x, 0)
                        }
                    }
                }

                val maxW = constraints.maxWidth.coerceAtLeast(0)
                val tokenConstraints = Constraints(minWidth = 0, maxWidth = maxW, minHeight = 0, maxHeight = Constraints.Infinity)
                val pP = prefixM.measure(tokenConstraints)
                val sP = suffixM?.measure(tokenConstraints)
                val eP = elapsedM?.measure(tokenConstraints)
                val sW = sP?.width ?: 0
                val eW = eP?.width ?: 0
                val trailingW = sW + eW + (if (sP != null) gap else 0) + (if (eP != null) gap else 0)
                val minSingleLine = pP.width + gap + minIdentityWidth + trailingW

                if (maxW >= minSingleLine) {
                    val identityBudget = (maxW - pP.width - gap - trailingW).coerceAtLeast(minIdentityWidth)
                    val iP = identityM.measure(Constraints(minWidth = 0, maxWidth = identityBudget, minHeight = 0, maxHeight = Constraints.Infinity))
                    val rowH = maxOf(pP.height, iP.height, sP?.height ?: 0, eP?.height ?: 0)
                    return@Layout layout(constraints.constrainWidth(maxW), constraints.constrainHeight(rowH)) {
                        var x = 0
                        pP.place(x, 0)
                        x += pP.width + gap
                        iP.place(x, 0)
                        x += iP.width
                        if (sP != null) {
                            x += gap
                            sP.place(x, 0)
                            x += sP.width
                        }
                        if (eP != null) {
                            x += gap
                            eP.place(x, 0)
                        }
                    }
                }

                val y2 = pP.height
                val row2Min = minIdentityWidth + trailingW
                if (maxW >= row2Min) {
                    val row2Budget = (maxW - trailingW).coerceAtLeast(minIdentityWidth)
                    val iP = identityM.measure(Constraints(minWidth = 0, maxWidth = row2Budget, minHeight = 0, maxHeight = Constraints.Infinity))
                    val row2H = maxOf(iP.height, sP?.height ?: 0, eP?.height ?: 0)
                    return@Layout layout(constraints.constrainWidth(maxW), constraints.constrainHeight(y2 + row2H)) {
                        pP.place(0, 0)
                        var x = 0
                        iP.place(x, y2)
                        x += iP.width
                        if (sP != null) {
                            x += gap
                            sP.place(x, y2)
                            x += sP.width
                        }
                        if (eP != null) {
                            x += gap
                            eP.place(x, y2)
                        }
                    }
                }

                val iP = identityM.measure(tokenConstraints)
                val y3 = y2 + iP.height
                val trailingTogether = sP != null && eP != null && sW + gap + eW <= maxW
                val trailingH = if (trailingTogether) maxOf(sP.height, eP.height) else (sP?.height ?: 0) + (eP?.height ?: 0)
                layout(constraints.constrainWidth(maxW), constraints.constrainHeight(y3 + trailingH)) {
                    pP.place(0, 0)
                    iP.place(0, y2)
                    if (trailingTogether) {
                        val sPlaced = requireNotNull(sP)
                        val ePlaced = requireNotNull(eP)
                        sPlaced.place(0, y3)
                        ePlaced.place(sPlaced.width + gap, y3)
                    } else {
                        var y = y3
                        if (sP != null) {
                            sP.place(0, y)
                            y += sP.height
                        }
                        if (eP != null) {
                            eP.place(0, y)
                        }
                    }
                }
            }
            if (expanded && details != null) Markdown(details)
        }
    }
    @Composable override fun SubagentMessage(title: String, content: @Composable () -> Unit) {
        Column(Modifier.fillMaxWidth().background(TuiTheme.colorScheme.surfaceContainerHigh).padding(horizontal = 1)) {
            HistoryItemHeader(title, color = TuiTheme.colorScheme.onTertiaryContainer, textStyle = TextStyle.Dim)
            content()
        }
    }
    @Composable override fun Tool(
        summary: String, rawName: String?, status: String, expansionKey: Any,
        detailStyle: HistoryTextStyle, expandedSummary: String?,
        content: @Composable (HistoryToolDetails) -> Unit,
    ) {
        HistoryEventDisclosure(summary, status, expansionKey, expandedSummary) {
            val style = detailStyle.mosaicStyle()
            rawName?.takeIf(String::isNotBlank)?.let { WrappedHistoryText("Tool: $it", style) }
            content(MosaicHistoryToolDetails(ToolEventDetailsScope(style)))
        }
    }
    @Composable override fun TerminalExit(
        summary: String, status: String, expansionKey: Any, content: @Composable () -> Unit,
    ) {
        HistoryEventDisclosure(summary, status, expansionKey, showElapsed = false, content = content)
    }

    @Composable override fun StablePatch(event: StablePatch) {
        val expansion = LocalHistoryExpansion.current
        StablePatchToolEventView(
            event, expansion?.expanded?.invoke(), expansion?.toggle,
            LocalHistoryElapsed.current?.historyElapsedSuffix(),
        )
    }
    @Composable override fun PendingPatch(diff: Patch) { PendingPatchToolEventView(diff) }
}

@Composable
internal fun RequestUserInputHistoryRow(row: RequestUserInputHistoryRowModel) {
    val textStyle = when (row.role) {
        RequestUserInputHistoryRowRole.Header -> TextStyle.Bold
        RequestUserInputHistoryRowRole.Supporting -> TextStyle.Dim
        RequestUserInputHistoryRowRole.Body -> TextStyle.Unspecified
    }
    WrappedHistoryText(formatHistoryFormRowForTerminal(row), textStyle)
}

internal fun formatHistoryFormRowForTerminal(row: RequestUserInputHistoryRowModel): String = when (row.kind) {
    HistoryFormValueKind.Plain -> row.value
    HistoryFormValueKind.SelectedOption -> "[● ${row.value}]"
    HistoryFormValueKind.OptionDescription -> "  ${row.value}"
    HistoryFormValueKind.FreeText -> row.value.lines().mapIndexed { index, line ->
        "${if (index == 0) "  > " else "    "}$line"
    }.joinToString("\n")
}

private class MosaicHistoryToolDetails(private val original: ToolEventDetailsScope) : HistoryToolDetails {
    @Composable override fun Text(value: String, style: HistoryTextStyle) { WrappedHistoryText(value, style.mosaicStyle()) }
    @Composable override fun Section(label: String, content: @Composable () -> Unit) { original.section(label, content) }
}

private fun formatSubagentIdentity(
    cleanName: String?,
    agentId: AgentId,
    isAsk: Boolean,
    identityBudget: Int,
): String {
    if (isAsk) return "subagent #${agentId.value}"
    val bareId = "#${agentId.value}"
    if (cleanName == null) return bareId
    val parenId = " ($bareId)"
    val full = "$cleanName$parenId"
    if (full.terminalCellWidth() <= identityBudget) return full
    val available = identityBudget - parenId.terminalCellWidth() - "…".terminalCellWidth()
    if (available <= 0) return bareId
    val prefix = cleanName.takeFirstFittingTerminalWidth(available)
    return if (prefix.isEmpty()) bareId else "${prefix}…$parenId"
}

@Composable
private fun SubagentIdentityText(
    cleanName: String?,
    agentId: AgentId,
    isAsk: Boolean,
    color: Color,
    textStyle: TextStyle,
    underlineStyle: UnderlineStyle,
) {
    val contentCache = remember(color, textStyle, underlineStyle) {
        SubagentLinesContentCache { lines ->
            {
                if (lines.size == 1) {
                    Text(value = lines[0], color = color, textStyle = textStyle, underlineStyle = underlineStyle)
                } else {
                    Column {
                        lines.forEach { line ->
                            Text(value = line, color = color, textStyle = textStyle, underlineStyle = underlineStyle)
                        }
                    }
                }
            }
        }
    }
    SubcomposeLayout { constraints ->
        val display = if (!constraints.hasBoundedWidth) {
            if (isAsk) "subagent #${agentId.value}"
            else if (cleanName != null) "$cleanName (#${agentId.value})"
            else "#${agentId.value}"
        } else {
            formatSubagentIdentity(cleanName, agentId, isAsk, constraints.maxWidth)
        }
        val lines = if (!constraints.hasBoundedWidth || display.terminalCellWidth() <= constraints.maxWidth) {
            listOf(display)
        } else {
            display.wrapToTerminalWidth(constraints.maxWidth.coerceAtLeast(1))
        }
        val placeable = subcompose(
            SubagentIdentityTextSlot,
            content = contentCache.contentFor(lines),
        ).single().measure(constraints.copy(minWidth = 0, minHeight = 0))
        layout(constraints.constrainWidth(placeable.width), constraints.constrainHeight(placeable.height)) {
            placeable.place(0, 0)
        }
    }
}

@Composable
private fun SubagentCellText(
    value: String,
    color: Color,
    textStyle: TextStyle,
    underlineStyle: UnderlineStyle,
) {
    val naturalWidth = remember(value) { value.terminalCellWidth() }
    val contentCache = remember(color, textStyle, underlineStyle) {
        SubagentLinesContentCache { lines ->
            {
                if (lines.size == 1) {
                    Text(value = lines[0], color = color, textStyle = textStyle, underlineStyle = underlineStyle)
                } else {
                    Column {
                        lines.forEach { line ->
                            Text(value = line, color = color, textStyle = textStyle, underlineStyle = underlineStyle)
                        }
                    }
                }
            }
        }
    }
    SubcomposeLayout { constraints ->
        val lines = if (!constraints.hasBoundedWidth || naturalWidth <= constraints.maxWidth) {
            listOf(value)
        } else {
            value.wrapToTerminalWidth(constraints.maxWidth.coerceAtLeast(1))
        }
        val placeable = subcompose(
            SubagentCellTextSlot,
            content = contentCache.contentFor(lines),
        ).single().measure(constraints.copy(minWidth = 0, minHeight = 0))
        layout(constraints.constrainWidth(placeable.width), constraints.constrainHeight(placeable.height)) {
            placeable.place(0, 0)
        }
    }
}

// SubcomposeLayout compares content by identity; cache one immutable capture per displayed line list.
private class SubagentLinesContentCache(
    private val createContent: (List<String>) -> (@Composable () -> Unit),
) {
    private var cachedLines: List<String>? = null
    private var cachedContent: (@Composable () -> Unit)? = null

    fun contentFor(lines: List<String>): @Composable () -> Unit {
        val existing = cachedContent
        if (existing != null && cachedLines == lines) return existing
        return createContent(lines).also {
            cachedLines = lines
            cachedContent = it
        }
    }
}

private data object SubagentIdentityTextSlot
private data object SubagentCellTextSlot

internal fun HistoryTextStyle.mosaicStyle(): TextStyle = when (this) {
    HistoryTextStyle.Normal -> TextStyle.Unspecified
    HistoryTextStyle.Dim -> TextStyle.Dim
    HistoryTextStyle.Bold -> TextStyle.Bold
}
