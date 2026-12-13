package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.material3.Text as MaterialText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.cli.historyindex.HistoryIndexTarget
import io.github.stream29.kodex.cli.historyindex.LocalHistoryIndexNavigation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.app.ui.browser.browserMonospaceFontFamily
import io.github.stream29.kodex.cli.history.*
import io.github.stream29.kodex.cli.patch.*
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.utils.applypatch.Patch
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.time.Duration

internal val LocalSuppressAssistantHeading = staticCompositionLocalOf { false }
internal val LocalInsideGroupHeading = staticCompositionLocalOf { false }
internal val LocalInsideReasoningHeading = staticCompositionLocalOf { false }
internal val LocalInsideStreamingItem = staticCompositionLocalOf { false }
internal val LocalHistoryNestingDepth = staticCompositionLocalOf { 0 }

private val HistoryNestIndent = 16.dp
private val LocalInsideToolDetails = staticCompositionLocalOf { false }

internal fun Modifier.historyNestingGuides(depth: Int, color: Color): Modifier {
    var guides = this
    repeat(depth) { level ->
        guides = guides.historyVerticalGuideLine(color, xOffset = 13.5.dp + HistoryNestIndent * level)
    }
    return guides.padding(start = HistoryNestIndent * depth)
}

internal fun Duration.formatWebDuration(): String {
    if (isInfinite()) return toString()
    val rounded = roundToMilliseconds()
    val roundedMillis = abs(rounded.inWholeMilliseconds)
    if (roundedMillis == 0L) return "0s"
    if (roundedMillis < 1_000L) return rounded.toString()
    val negative = isNegative()
    val millis = abs(inWholeMilliseconds)
    val prefix = if (negative) "-" else ""
    if (millis < 60_000L) {
        val tenths = (millis / 100.0).roundToLong()
        val whole = tenths / 10
        val frac = tenths % 10
        return if (frac == 0L) "${prefix}${whole}s" else "${prefix}${whole}.${frac}s"
    }
    val totalSeconds = (millis / 1000.0).roundToLong()
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return buildString {
        append(prefix)
        if (hours > 0) {
            append("${hours}h ")
            append("${minutes}m")
            if (seconds > 0) append(" ${seconds}s")
        } else {
            append("${minutes}m")
            if (seconds > 0) append(" ${seconds}s")
        }
    }
}

internal fun Duration.formatWebElapsedSuffix(): String {
    if (!isInfinite() && abs(inWholeMilliseconds) in 1L..999L) {
        return historyElapsedSuffix()
    }
    return " +${formatWebDuration()}"
}

@Composable
internal fun rememberComposeHistoryContentRenderer(
    elapsed: Duration? = null, expanded: Boolean? = null, onToggleExpanded: (() -> Unit)? = null,
): HistoryContentRenderer {
    require((expanded == null) == (onToggleExpanded == null)) { "Expansion value and toggle must be supplied together" }
    val current = rememberUpdatedState(elapsed)
    val expansion = rememberUpdatedState(expanded)
    val toggle = rememberUpdatedState(onToggleExpanded)
    return remember { ComposeHistoryContentRenderer(current, expansion, toggle) }
}

private class ComposeHistoryContentRenderer(
    private val elapsed: State<Duration?>, private val expansion: State<Boolean?>,
    private val toggle: State<(() -> Unit)?>,
) : HistoryContentRenderer {
    @Composable override fun Frame(content: @Composable () -> Unit) {
        Column(Modifier.fillMaxWidth()) { content() }
    }
    @Composable override fun Row(row: RequestUserInputHistoryRowModel) { rememberComposeHistoryFormRenderer().Row(row) }
    @Composable override fun Heading(value: String, style: HistoryTextStyle) {
        Heading(value, style, HistoryHeadingRole.Default)
    }
    @Composable override fun Heading(value: String, style: HistoryTextStyle, role: HistoryHeadingRole) {
        if (role == HistoryHeadingRole.Assistant && LocalSuppressAssistantHeading.current) return
        val insideGroupHeader = LocalInsideGroupHeading.current
        val colors = MaterialTheme.colorScheme
        val isThink = role == HistoryHeadingRole.Reasoning
        val isUser = role == HistoryHeadingRole.User
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (insideGroupHeader) Modifier else Modifier.padding(horizontal = 8.dp, vertical = 2.dp)),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isThink && !LocalInsideReasoningHeading.current) {
                Box(
                    Modifier.width(20.dp * LocalDensity.current.fontScale),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Box(
                        Modifier
                            .padding(start = 5.dp)
                            .size(6.dp)
                            .background(colors.outline, CircleShape),
                    )
                }
            }
            MaterialText(
                value,
                Modifier.weight(1f),
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = when {
                    style == HistoryTextStyle.Bold -> FontWeight.Bold
                    isThink -> FontWeight.Medium
                    else -> FontWeight.Normal
                },
                color = when {
                    isUser -> colors.primary
                    style == HistoryTextStyle.Dim -> colors.onSurfaceVariant
                    else -> colors.onSurface
                },
            )
            HistoryElapsed(elapsed.value, colors.onSurfaceVariant)
        }
    }
    @Composable override fun Text(value: String, style: HistoryTextStyle) {
        HistoryPlainText(value, style, modifier = Modifier.padding(horizontal = 8.dp))
    }
    @Composable override fun AssistantText(value: String) {
        Box(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
            AssistantMarkdownText(value, retainedStreamingMarkdownHost())
        }
    }
    @Composable override fun Markdown(value: String) {
        AssistantText(value)
    }
    @Composable override fun StreamingReasoningHeading(value: String) {
        ComposeStreamingReasoningHeading(value)
    }
    @Composable override fun StreamingMessageHeading(value: String) {
        ComposeStreamingMessageHeading(value)
    }
    @Composable override fun ReasoningDetail(value: String) {
        HistoryReasoningDetail(value)
    }
    @Composable override fun RetryObservation(title: String, message: String) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 4.dp)
                .testTag("history-observation-retry"),
            color = historyWaitingColor().copy(alpha = 0.08f),
            shape = RoundedCornerShape(8.dp),
        ) {
            Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                MaterialText(
                    title,
                    Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Medium,
                    color = historyWaitingColor(),
                )
                HistoryPlainText(message, HistoryTextStyle.Dim, modifier = Modifier.padding(horizontal = 8.dp))
            }
        }
    }
    @Composable override fun Alert(title: String, content: @Composable () -> Unit) {
        Alert(title, isError = false, content = content)
    }
    @Composable override fun Alert(title: String, isError: Boolean, content: @Composable () -> Unit) {
        val colors = MaterialTheme.colorScheme
        val container = if (isError) colors.errorContainer.copy(alpha = 0.45f) else historyWaitingColor().copy(alpha = 0.13f)
        val titleColor = if (isError) colors.error else historyWaitingColor()
        Surface(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp).testTag("history-alert"),
            color = container,
            shape = RoundedCornerShape(8.dp),
        ) {
            Column(Modifier.padding(vertical = 6.dp)) {
                MaterialText(title, Modifier.padding(horizontal = 8.dp), color = titleColor,
                    style = MaterialTheme.typography.labelLarge)
                content()
            }
        }
    }
    @Composable override fun subagentNavigation(child: AgentId, creationIndex: Int?): (() -> Unit)? {
        val navigation = LocalHistoryIndexNavigation.current ?: return null
        return rememberSubagentHistoryRowNavigation(navigation.owner, child, creationIndex) { index, ordinal, generation, revision ->
            navigation.enterChild(HistoryIndexTarget(navigation.owner, generation, index, revision, ordinal), child)
        }
    }
    @Composable override fun SubagentCard(
        title: String, completed: Boolean, prompt: String?, expansionKey: Any, elapsed: Duration?,
        onOpen: (() -> Unit)?,
    ) {
        val details = prompt.takeUnless { completed }
        var expanded by remember(expansionKey) { mutableStateOf(false) }
        val colors = MaterialTheme.colorScheme
        Column(Modifier.fillMaxWidth().testTag("history-subagent-card")) {
            Row(
                Modifier.fillMaxWidth().then(
                    if (details == null) Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                    else Modifier.padding(end = 8.dp),
                ),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (details != null) {
                    HistoryDisclosureButton(
                        onClick = { expanded = !expanded },
                        modifier = Modifier.weight(1f).semantics {
                            contentDescription = "Show prompt for $title"
                            stateDescription = if (expanded) "Expanded" else "Collapsed"
                        },
                        stage = null,
                    ) {
                        DisclosureTitle(title, expanded, colors.onSurface, historyToolTitleStyle(), Modifier.weight(1f))
                    }
                } else {
                    MaterialText(
                        title, Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (completed) colors.onSurfaceVariant else colors.onSurface,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                if (onOpen != null) CompactTextButton(onOpen) {
                    MaterialText("Enter", style = MaterialTheme.typography.labelLarge, maxLines = 1)
                }
                HistoryElapsed(elapsed, colors.onSurfaceVariant)
            }
            if (expanded && details != null) {
                HistoryDisclosureDetails { Markdown(details) }
            }
        }
    }
    @Composable override fun AssistantStreamEligibility(isAssistant: Boolean?) {
        val report = LocalAssistantStreamEligibility.current
        SideEffect { report(isAssistant) }
    }
    @Composable override fun RecordedError(value: String, fallback: HistoryTextStyle) {
        HistoryPlainText(
            value, fallback, colorOverride = MaterialTheme.colorScheme.error,
            modifier = if (LocalInsideToolDetails.current) Modifier else Modifier.padding(horizontal = 8.dp),
        )
    }
    @Composable override fun RecordedMetadata(value: String, fallback: HistoryTextStyle) {
        HistoryPlainText(value, HistoryTextStyle.Dim, textStyle = MaterialTheme.typography.bodySmall)
    }
    @Composable override fun RecordedJson(value: String, style: HistoryTextStyle) {
        val mono = browserMonospaceFontFamily()
        Surface(
            shape = RoundedCornerShape(6.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth().border(
                1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f), RoundedCornerShape(6.dp),
            ),
        ) {
            HistoryPlainText(value, style, mono, modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp))
        }
    }
    @Composable override fun RequestUserInput(event: StableAskUserEvent, elapsed: Duration?) {
        HistoryRequestUserInputContent(event, elapsed, ComposeAnsweredQuestionHistoryFormRenderer)
    }
    @Composable override fun Plan(value: HistoryPlanModel) {
        Column(Modifier.fillMaxWidth()) {
            Heading(
                if (value.pending) "Updating Plan" else "Update Plan",
                if (value.pending) HistoryTextStyle.Dim else HistoryTextStyle.Bold,
            )
            ComposeHistoryPlanBody(value)
        }
    }
    @Composable override fun Tool(
        summary: String, rawName: String?, status: String, expansionKey: Any,
        detailStyle: HistoryTextStyle, expandedSummary: String?,
        content: @Composable (HistoryToolDetails) -> Unit,
    ) {
        Disclosure(
            summary, status, expansionKey, "History tool: $summary",
            expandedSummary = expandedSummary,
        ) {
            val details = remember(expansionKey, detailStyle) { ComposeHistoryToolDetails(detailStyle) }
            rawName?.takeIf(String::isNotBlank)?.let {
                HistoryPlainText("Tool: $it", HistoryTextStyle.Dim, textStyle = MaterialTheme.typography.bodySmall)
            }
            content(details)
        }
    }
    @Composable override fun TerminalExit(
        summary: String, status: String, expansionKey: Any, content: @Composable () -> Unit,
    ) {
        Disclosure(summary, status, expansionKey, summary, content = content)
    }

    @Composable private fun Disclosure(
        summary: String, status: String, expansionKey: Any, description: String,
        expandedSummary: String? = null, content: @Composable () -> Unit,
    ) {
        var localExpanded by remember(expansionKey) { mutableStateOf(false) }
        val pending = LocalPendingAcpDisclosure.current
        val expanded = expansion.value ?: pending?.expanded ?: localExpanded
        val colors = MaterialTheme.colorScheme
        val color = historyToolColor(status, colors.onSurface)
        val elapsedColor = historyToolColor(status, colors.onSurfaceVariant)
        val trailingAction = if (LocalHistoryPatchTitle.current && !LocalInsideToolDetails.current) {
            LocalHistoryPatchReviewAction.current
        } else null
        Column(Modifier.fillMaxWidth()) {
            val disclosureButton: @Composable (Modifier) -> Unit = { buttonModifier ->
                HistoryDisclosureButton(
                    onClick = {
                        when {
                            expansion.value != null -> toggle.value?.invoke()
                            pending != null -> pending.toggle()
                            else -> localExpanded = !localExpanded
                        }
                    },
                    modifier = buttonModifier.semantics {
                        contentDescription = description
                        stateDescription = "$status; ${if (expanded) "Expanded" else "Collapsed"}"
                    },
                    stage = if (expansion.value != null) DisclosureFocusStage.Expanded else null,
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        DisclosureTitle(
                            if (expanded) expandedSummary ?: summary else summary, expanded, color,
                            if (LocalHistoryPatchTitle.current) historyPatchTitleStyle() else historyToolTitleStyle(),
                            Modifier.weight(1f),
                        )
                        HistoryElapsed(elapsed.value, elapsedColor)
                    }
                }
            }
            if (trailingAction == null) {
                disclosureButton(Modifier.fillMaxWidth())
            } else {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    disclosureButton(Modifier.weight(1f))
                    trailingAction()
                }
            }
            if (expanded) HistoryDisclosureDetails(content)
        }
    }

    @Composable private fun DisclosureTitle(
        title: String, expanded: Boolean, color: Color, style: TextStyle, modifier: Modifier,
    ) {
        val colors = MaterialTheme.colorScheme
        Row(
            modifier,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.Top,
        ) {
            HistoryToolDisclosureMark(
                if (expanded) HistoryDisclosureState.Expanded else HistoryDisclosureState.Collapsed,
                if (color == colors.onSurface) colors.onSurfaceVariant else color,
            )
            MaterialText(
                title, Modifier.weight(1f), color = color,
                maxLines = if (expanded) Int.MAX_VALUE else 1,
                overflow = if (expanded) TextOverflow.Clip else TextOverflow.Ellipsis,
                style = style,
            )
        }
    }

    @Composable private fun HistoryElapsed(elapsed: Duration?, color: Color) {
        if (elapsed != null) MaterialText(
            elapsed.formatWebElapsedSuffix(), color = color,
            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
        )
    }

    @Composable private fun HistoryDisclosureDetails(content: @Composable () -> Unit) {
        CompositionLocalProvider(LocalInsideToolDetails provides true, LocalPrimaryEntryFocus provides null) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .historyVerticalGuideLine(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = HistoryGuideLineAlpha),
                        xOffset = 15.dp, topInset = 2.dp, bottomInset = 2.dp,
                    )
                    .padding(start = 26.dp, end = 8.dp, top = 2.dp)
                    .testTag("history-tool-detail-guide"),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) { content() }
        }
    }
    @Composable override fun StablePatch(event: StablePatch) {
        val presentation = remember(event) { event.toStablePatchPresentation() }
        PatchContent(presentation, event)
    }
    @Composable override fun PendingPatch(diff: Patch) {
        val presentation = remember(diff) { diff.toPendingPatchPresentation() }
        PatchContent(presentation, diff)
    }
    @Composable private fun PatchContent(presentation: PatchPresentation, identity: Any) {
        CompositionLocalProvider(LocalHistoryPatchTitle provides true) {
            Tool(
                presentation.header, null, when (presentation.status) {
                    PatchPresentationStatus.Running -> "running"
                    PatchPresentationStatus.Completed -> "succeeded"
                    PatchPresentationStatus.Failed -> "failed"
                }, identity, HistoryTextStyle.Normal, null,
            ) {
                RecordedMetadata(presentation.rawToolName, HistoryTextStyle.Dim)
                PatchDiffLines(presentation, identity)
            }
        }
    }
}

@Composable
internal fun WorkspacePatchDiff(patches: List<StablePatch>, path: String) {
    patches.forEachIndexed { index, patch ->
        key(index, patch.callId, path) {
            val presentation = remember(patch, path) {
                patch.copy(diff = patch.diff.copy(hunks = patch.diff.hunks.filter { it.path == path }))
                    .toStablePatchPresentation()
            }
            PatchDiffLines(presentation, patch)
        }
    }
}

@Composable
private fun PatchDiffLines(presentation: PatchPresentation, identity: Any) {
                var visible by remember(identity) { mutableIntStateOf(200) }
                val mono = browserMonospaceFontFamily()
                presentation.lines.take(visible).forEach { line ->
                    val lineBg = when (line.kind) {
                        PatchPresentationLineKind.Addition -> MaterialTheme.colorScheme.tertiary.copy(alpha = 0.08f)
                        PatchPresentationLineKind.Removal -> MaterialTheme.colorScheme.error.copy(alpha = 0.08f)
                        else -> Color.Transparent
                    }
                    SelectionContainer {
                        MaterialText(
                            line.text,
                            Modifier.fillMaxWidth().background(lineBg).padding(horizontal = 4.dp),
                            style = if (line.kind == PatchPresentationLineKind.Metadata)
                                MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium,
                            fontFamily = when (line.kind) {
                                PatchPresentationLineKind.Addition, PatchPresentationLineKind.Removal,
                                PatchPresentationLineKind.Context, PatchPresentationLineKind.File -> mono
                                PatchPresentationLineKind.Metadata, PatchPresentationLineKind.Failure -> null
                            },
                            fontWeight = if (line.kind == PatchPresentationLineKind.File) FontWeight.Bold else FontWeight.Normal,
                            softWrap = true,
                            color = when (line.kind) {
                                PatchPresentationLineKind.Addition -> MaterialTheme.colorScheme.tertiary
                                PatchPresentationLineKind.Removal, PatchPresentationLineKind.Failure -> MaterialTheme.colorScheme.error
                                PatchPresentationLineKind.Metadata, PatchPresentationLineKind.Context -> MaterialTheme.colorScheme.onSurfaceVariant
                                PatchPresentationLineKind.File -> MaterialTheme.colorScheme.onSurface
                            },
                        )
                    }
                }
                val remaining = (presentation.lines.size - visible).coerceAtLeast(0)
                if (remaining > 0) CompactTextButton(
                    onClick = { visible = minOf(visible + 200, presentation.lines.size) },
                    modifier = Modifier.semantics {
                        contentDescription = "Show next ${minOf(200, remaining)} lines, $remaining remaining"
                    },
                ) { MaterialText("Show next ${minOf(200, remaining)} lines ($remaining remaining)",
                    style = MaterialTheme.typography.labelLarge) }
}

private class ComposeHistoryToolDetails(private val style: HistoryTextStyle) : HistoryToolDetails {
    @Composable override fun Text(value: String, style: HistoryTextStyle) {
        val mono = browserMonospaceFontFamily()
        HistoryPlainText(value, style, fontFamily = mono)
    }
    @Composable override fun RecordedMetadata(value: String, fallback: HistoryTextStyle) {
        HistoryPlainText(value, HistoryTextStyle.Dim, textStyle = MaterialTheme.typography.bodySmall)
    }
    @Composable override fun RecordedOutput(value: String, style: HistoryTextStyle) {
        val mono = browserMonospaceFontFamily()
        Surface(
            shape = RoundedCornerShape(6.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth().border(
                1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f), RoundedCornerShape(6.dp),
            ),
        ) {
            HistoryPlainText(
                value, style, mono,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            )
        }
    }
    @Composable override fun Section(label: String, content: @Composable () -> Unit) {
        var expanded by remember(label) { mutableStateOf(false) }
        Column(Modifier.fillMaxWidth()) {
            CompactTextButton(onClick = { expanded = !expanded },
                modifier = Modifier.semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" },
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    HistoryToolDisclosureMark(if (expanded) HistoryDisclosureState.Expanded else HistoryDisclosureState.Collapsed)
                    Box(Modifier.weight(1f)) {
                        MaterialText(
                            label, Modifier.fillMaxWidth(),
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = if (style == HistoryTextStyle.Bold) FontWeight.Bold else FontWeight.Normal,
                            color = if (style == HistoryTextStyle.Dim) MaterialTheme.colorScheme.onSurfaceVariant
                                else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
            if (expanded) content()
        }
    }
}

@Composable
private fun HistoryPlainText(
    value: String, style: HistoryTextStyle, fontFamily: FontFamily? = null, colorOverride: Color? = null,
    textStyle: TextStyle = MaterialTheme.typography.bodyLarge,
    modifier: Modifier = Modifier,
) {
    SelectionContainer {
        MaterialText(
            value, modifier.fillMaxWidth(),
            fontFamily = fontFamily,
            style = textStyle,
            fontWeight = if (style == HistoryTextStyle.Bold) FontWeight.Bold else FontWeight.Normal,
            color = colorOverride ?: if (style == HistoryTextStyle.Dim) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
        )
    }
}

/** Shared by History and Index; status marks are visual, not editable controls. */
@Composable
internal fun ComposeHistoryPlanBody(value: HistoryPlanModel) {
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxWidth().padding(start = 24.dp, end = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        value.explanation?.let { explanation ->
            SelectionContainer { MaterialText(explanation, color = color) }
        }
        if (value.steps.isEmpty()) {
            value.emptyLabel?.let { label -> SelectionContainer { MaterialText(label, color = color) } }
        } else {
            val markerWidth = 20.dp * LocalDensity.current.fontScale
            Column(Modifier.fillMaxWidth()) {
                value.steps.forEach { item ->
                    val status = when (item.status) {
                        StepStatus.Pending -> "Pending"
                        StepStatus.InProgress -> "In progress"
                        StepStatus.Completed -> "Completed"
                    }
                    val mark = when (item.status) {
                        StepStatus.Pending -> null
                        StepStatus.InProgress -> ">"
                        StepStatus.Completed -> "x"
                    }
                    Row(
                        Modifier.fillMaxWidth().semantics(mergeDescendants = true) { stateDescription = status },
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(Modifier.width(markerWidth)) {
                            if (mark != null) MaterialText(mark, color = color)
                        }
                        SelectionContainer(Modifier.weight(1f)) {
                            MaterialText(
                                item.step,
                                color = if (value.pending) color else MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
            }
        }
    }
}
