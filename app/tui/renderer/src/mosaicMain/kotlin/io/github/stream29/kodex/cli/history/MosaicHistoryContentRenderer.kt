package io.github.stream29.kodex.cli.history

import androidx.compose.runtime.*
import com.jakewharton.mosaic.layout.padding
import com.jakewharton.mosaic.layout.background
import com.jakewharton.mosaic.layout.fillMaxWidth
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.TextStyle
import com.jakewharton.mosaic.ui.Row as MosaicRow
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.cli.components.*
import io.github.stream29.kodex.cli.patch.PendingPatchToolEventView
import io.github.stream29.kodex.cli.patch.StablePatchToolEventView
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.utils.applypatch.Patch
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
    @Composable override fun subagentNavigation(child: AgentId, creationIndex: Long?): (() -> Unit)? =
        creationIndex?.let { subagentNavigation(child, HistoryRowKey(it, 0)) }
    @Composable override fun subagentNavigation(child: AgentId, rowKey: HistoryRowKey): (() -> Unit)? {
        val navigation = LocalHistorySubagentNavigation.current ?: return null
        return rememberMainHistorySubagentNavigation(navigation.history, child, rowKey, navigation.enterChild)
    }
    @Composable override fun SubagentCard(
        title: String, completed: Boolean, prompt: String?, expansionKey: Any, elapsed: Duration?,
        onOpen: (() -> Unit)?,
    ) {
        val details = prompt.takeUnless { completed }
        var expanded by remember(expansionKey) { mutableStateOf(false) }
        Column(Modifier.fillMaxWidth()) {
            MosaicRow(Modifier.fillMaxWidth()) {
                if (details != null) {
                    TuiPressable({ expanded = !expanded }, Modifier.weight(1f)) { focused, hovered, pressed ->
                        HistoryItemHeader(
                            "${if (expanded) "v" else ">"} $title", elapsed = elapsed,
                            modifier = Modifier.fillMaxWidth(),
                            textStyle = tuiInteractionTextStyle(selected = focused, hovered = hovered, pressed = pressed),
                        )
                    }
                } else {
                    HistoryItemHeader(
                        title, elapsed = elapsed, modifier = Modifier.weight(1f),
                        textStyle = if (completed) TextStyle.Dim else TextStyle.Unspecified,
                    )
                }
                if (onOpen != null) TuiButton("Enter", onClick = onOpen)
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
    @Composable override fun Plan(value: HistoryPlanModel) {
        Column(Modifier.fillMaxWidth()) {
            if (!value.inline) {
                Heading(
                    if (value.pending) "• Updating Plan" else "• Update Plan",
                    if (value.pending) HistoryTextStyle.Dim else HistoryTextStyle.Bold,
                )
                value.explanation?.let { Text("  └ $it", HistoryTextStyle.Dim) }
            }
            PlanSteps(value)
        }
        value.failureMessage?.let { RecordedError(it, HistoryTextStyle.Dim) }
    }
    @Composable private fun PlanSteps(value: HistoryPlanModel) {
        val firstIndent = if (value.inline || value.explanation == null) "  └ " else "    "
        if (value.steps.isEmpty()) {
            value.emptyLabel?.let { Text("$firstIndent$it", HistoryTextStyle.Dim) }
        } else value.steps.forEachIndexed { index, item ->
            val indent = if (index == 0) firstIndent else "    "
            val marker = when (item.status) {
                StepStatus.Pending -> "[ ]"
                StepStatus.InProgress -> "[>]"
                StepStatus.Completed -> "[x]"
            }
            Text("$indent$marker ${item.step}", if (value.pending) HistoryTextStyle.Dim else HistoryTextStyle.Normal)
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

internal fun HistoryTextStyle.mosaicStyle(): TextStyle = when (this) {
    HistoryTextStyle.Normal -> TextStyle.Unspecified
    HistoryTextStyle.Dim -> TextStyle.Dim
    HistoryTextStyle.Bold -> TextStyle.Bold
}
