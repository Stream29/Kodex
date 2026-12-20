package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material3.Text as MaterialText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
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
        if (value.inline) {
            ComposeHistoryPlanBody(value, showGuideLine = false, showExplanation = false)
            return
        }
        val colors = MaterialTheme.colorScheme
        val typography = MaterialTheme.typography
        val failed = value.failureMessage != null
        val waitingColor = historyWaitingColor()
        val inlineNote = value.explanation?.takeIf { !failed && it.isNotBlank() && '\n' !in it }
        var noteExpanded by remember(value.explanation) { mutableStateOf(false) }
        val collapsedNote = inlineNote?.takeUnless { noteExpanded }
        var transferFocus by remember(inlineNote) { mutableStateOf(false) }
        val noteToggle = if (inlineNote == null) Modifier else key(inlineNote, noteExpanded) {
            var focused by remember { mutableStateOf(false) }
            rememberInitialFocusModifier(transferFocus, enabled = true)
                .onFocusChanged { focused = it.isFocused }
                .kodexFocusRing(RoundedCornerShape(4.dp))
                .clickable(
                    onClickLabel = if (noteExpanded) "Collapse plan explanation" else "Expand plan explanation",
                    role = Role.Button,
                ) {
                    transferFocus = focused
                    noteExpanded = !noteExpanded
                }
        }
        val progressing = !failed && !value.pending && value.steps.any { it.status == StepStatus.InProgress }
        Column(Modifier.fillMaxWidth().padding(vertical = 1.dp)) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 1.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BoxWithConstraints(Modifier.weight(1f)) {
                    // Keep part of the measured title area available for the explanation on narrow screens.
                    val titleModifier = if (collapsedNote == null) Modifier else Modifier.widthIn(max = maxWidth * 0.7f)
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        MaterialText(
                            when {
                                failed -> "Plan update failed"
                                value.pending -> "Updating Plan"
                                else -> "Update Plan"
                            },
                            titleModifier,
                            style = typography.bodyLarge,
                            fontWeight = if (failed || value.pending) FontWeight.SemiBold else FontWeight.Bold,
                            color = when {
                                failed -> colors.error
                                value.pending -> waitingColor
                                else -> colors.onSurface
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (collapsedNote != null) {
                            MaterialText(
                                collapsedNote,
                                Modifier.weight(1f).then(noteToggle),
                                style = typography.bodySmall,
                                color = colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                if (failed || value.steps.isNotEmpty()) {
                    MaterialText(
                        if (failed) "Unapplied" else "${value.steps.count { it.status == StepStatus.Completed }}/${value.steps.size}",
                        style = typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                        fontWeight = when {
                            failed || value.pending -> FontWeight.Medium
                            progressing -> FontWeight.SemiBold
                            else -> FontWeight.Normal
                        },
                        color = when {
                            failed -> colors.error
                            value.pending -> waitingColor
                            progressing -> colors.primary
                            else -> colors.onSurfaceVariant
                        },
                    )
                }
                HistoryElapsed(elapsed.value, colors.onSurfaceVariant)
            }
            ComposeHistoryPlanBody(
                value,
                showExplanation = collapsedNote == null,
                explanationModifier = noteToggle,
            )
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
        val displayStatus = status.historyToolDisplayStatus()
        val color = historyToolColor(displayStatus, colors.onSurface)
        val elapsedColor = historyToolColor(displayStatus, colors.onSurfaceVariant)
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
                        val disclosureLabel = if (expanded) "Expanded" else "Collapsed"
                        stateDescription = if (displayStatus.isEmpty()) disclosureLabel else "$displayStatus; $disclosureLabel"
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
                    PatchPresentationStatus.Completed -> ""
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
internal fun EnvironmentPatchDiff(patches: List<StablePatch>, path: String) {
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
                KodexSelectionContainer {
                    Column {
                        presentation.lines.take(visible).forEach { line ->
                        val lineBg = when (line.kind) {
                            PatchPresentationLineKind.Addition -> MaterialTheme.colorScheme.tertiary.copy(alpha = 0.08f)
                            PatchPresentationLineKind.Removal -> MaterialTheme.colorScheme.error.copy(alpha = 0.08f)
                            else -> Color.Transparent
                        }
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
    KodexSelectionContainer {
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
internal fun ComposeHistoryPlanBody(
    value: HistoryPlanModel,
    showGuideLine: Boolean = true,
    showExplanation: Boolean = true,
    explanationModifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val failed = value.failureMessage != null
    val progressColor = if (value.pending) historyWaitingColor() else colors.primary
    val progressBarWidth = 2.5.dp
    val layout = if (showGuideLine) {
        Modifier
            .historyVerticalGuideLine(
                colors.outlineVariant.copy(alpha = HistoryGuideLineAlpha),
                xOffset = 13.5.dp, topInset = 1.dp, bottomInset = 2.dp,
            )
            .padding(start = 26.dp, end = 8.dp, top = 2.dp, bottom = 2.dp)
    } else if (value.inline) {
        Modifier.historyNestingGuides(LocalHistoryNestingDepth.current, colors.outlineVariant.copy(alpha = HistoryGuideLineAlpha))
            .padding(start = 24.dp, end = 8.dp)
    } else {
        Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
    }
    Column(Modifier.fillMaxWidth().then(layout), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        value.failureMessage?.let { message ->
            KodexSelectionContainer {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .drawBehind { drawRect(colors.error, size = Size(2.dp.toPx(), size.height)) }
                        .padding(start = 9.dp, top = 1.dp, bottom = 1.dp),
                    verticalArrangement = Arrangement.spacedBy(1.dp),
                ) {
                    MaterialText(message, style = typography.bodyLarge, color = colors.error)
                    MaterialText(
                        "Not applied; previous plan unchanged.",
                        style = typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            }
        }
        if (showExplanation) value.explanation?.let { explanation ->
            KodexSelectionContainer {
                MaterialText(explanation, explanationModifier, style = typography.bodySmall, color = colors.onSurfaceVariant)
            }
        }
        if (value.steps.isEmpty()) {
            value.emptyLabel?.let { label ->
                KodexSelectionContainer {
                    MaterialText(label, style = typography.bodySmall, color = colors.onSurfaceVariant)
                }
            }
        } else {
            val density = LocalDensity.current
            val iconSlot = Modifier.size(16.dp * density.fontScale, with(density) { typography.bodyMedium.lineHeight.toDp() })
            KodexSelectionContainer {
              Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                value.steps.forEach { item ->
                    val emphasized = !failed && item.status == StepStatus.InProgress
                    val progressBar = if (emphasized) {
                        Modifier.drawBehind {
                            drawRect(progressColor, size = Size(progressBarWidth.toPx(), size.height))
                        }
                    } else {
                        Modifier
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .semantics(mergeDescendants = true) {
                                stateDescription = when (item.status) {
                                    StepStatus.Pending -> "Pending"
                                    StepStatus.InProgress -> "In progress"
                                    StepStatus.Completed -> "Completed"
                                }
                            }
                            .then(progressBar)
                            .padding(start = progressBarWidth + 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        HistoryPlanStatusIcon(
                            item.status,
                            color = when (item.status) {
                                StepStatus.Completed -> colors.onSurfaceVariant.copy(alpha = 0.72f)
                                StepStatus.InProgress -> if (failed) colors.outline else progressColor
                                StepStatus.Pending -> colors.outline.copy(alpha = 0.78f)
                            },
                            slot = iconSlot,
                        )
                        MaterialText(
                            item.step,
                            modifier = Modifier.weight(1f),
                            style = typography.bodyMedium,
                            fontWeight = if (emphasized) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (failed || value.pending || item.status == StepStatus.Completed)
                                colors.onSurfaceVariant else colors.onSurface,
                        )
                    }
                }
              }
            }
        }
    }
}

@Composable
private fun HistoryPlanStatusIcon(status: StepStatus, color: Color, slot: Modifier) {
    val tag = when (status) {
        StepStatus.Completed -> "history-plan-icon-completed"
        StepStatus.InProgress -> "history-plan-icon-in-progress"
        StepStatus.Pending -> "history-plan-icon-pending"
    }
    Canvas(slot.clearAndSetSemantics { testTag = tag }) {
        // Use the prototype's 16-unit view box, centered in the first text line.
        val unit = minOf(14.dp.toPx() * fontScale, size.minDimension) / 16f
        val radius = 6f * unit
        when (status) {
            StepStatus.Completed -> {
                drawCircle(color, radius, style = Stroke(1.3f * unit))
                val check = Path().apply {
                    moveTo(center.x - 2.8f * unit, center.y + 0.1f * unit)
                    lineTo(center.x - 0.9f * unit, center.y + 2f * unit)
                    lineTo(center.x + 3f * unit, center.y - 1.9f * unit)
                }
                drawPath(check, color, style = Stroke(1.55f * unit, cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
            StepStatus.InProgress -> {
                drawCircle(color, radius, alpha = 0.45f, style = Stroke(1.45f * unit))
                drawArc(
                    color, startAngle = -90f, sweepAngle = 90f, useCenter = false,
                    topLeft = center - Offset(radius, radius), size = Size(radius * 2, radius * 2),
                    style = Stroke(1.8f * unit, cap = StrokeCap.Round),
                )
                drawCircle(color, radius = 2.65f * unit)
            }
            StepStatus.Pending -> drawCircle(color, radius = 5.8f * unit, style = Stroke(1.35f * unit))
        }
    }
}
