package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material3.Text as MaterialText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.ui.browser.browserMonospaceFontFamily
import io.github.stream29.kodex.app.web.renderer.ui.success
import io.github.stream29.kodex.app.web.renderer.ui.warning
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentReviewChange
import io.github.stream29.kodex.frontend.component.history.view.*
import io.github.stream29.kodex.frontend.component.history.viewmodel.*
import io.github.stream29.kodex.frontend.component.history.view.patch.*
import io.github.stream29.kodex.utils.applypatch.Patch
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToLong
import kotlin.time.Duration

internal val LocalSuppressAssistantHeading = staticCompositionLocalOf { false }
internal val LocalInsideGroupHeading = staticCompositionLocalOf { false }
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
    val millis = abs(inWholeMilliseconds)
    if (millis < 1_000L) return roundToMilliseconds().toString()
    val prefix = if (isNegative()) "-" else ""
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

internal fun Duration.formatWebElapsedSuffix(): String = " +${formatWebDuration()}"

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
            if (isThink) {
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
        val warning = MaterialTheme.colorScheme.warning
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 4.dp)
                .testTag("history-observation-retry"),
            color = warning.copy(alpha = 0.08f),
            shape = RoundedCornerShape(8.dp),
        ) {
            Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                MaterialText(
                    title,
                    Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Medium,
                    color = warning,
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
        val container = if (isError) colors.errorContainer.copy(alpha = 0.45f) else colors.warning.copy(alpha = 0.13f)
        val titleColor = if (isError) colors.error else colors.warning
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
        var expanded by remember(expansionKey) { mutableStateOf(false) }
        val colors = MaterialTheme.colorScheme
        val isAsk = kind == HistorySubagentEventKind.Ask
        val isDim = kind == HistorySubagentEventKind.Completed || kind == HistorySubagentEventKind.Failed
        val surroundingColor = if (isDim) colors.onSurfaceVariant else colors.onSurface
        val cleanName = if (isAsk) null else agentName?.takeIf(String::isNotBlank)
        val prefixText = if (isAsk) "Question from" else "Subagent"
        val suffixText = when (kind) {
            HistorySubagentEventKind.Created -> "created"
            HistorySubagentEventKind.Completed -> "completed"
            HistorySubagentEventKind.Failed -> "failed"
            HistorySubagentEventKind.Ask -> ""
        }
        val accessibleLabel = if (isAsk) "#${agentId.value}"
            else cleanName?.let { "$it (#${agentId.value})" } ?: "#${agentId.value}"
        val textStyle = MaterialTheme.typography.bodyLarge
        val textMeasurer = rememberTextMeasurer()
        val density = LocalDensity.current
        val linkHorizontalPadding = if (onOpen != null) 3.dp else 0.dp
        val linkHorizontalPaddingPx = with(density) { (linkHorizontalPadding * 2).roundToPx() }
        val metrics = remember(textMeasurer, cleanName, agentId, isAsk, textStyle) {
            val bareId = "#${agentId.value}"
            val parenId = " ($bareId)"
            val fullNameLayout = cleanName?.let {
                textMeasurer.measure(AnnotatedString(it), style = textStyle, maxLines = 1, softWrap = false)
            }
            val parenIdWidth = textMeasurer.measure(AnnotatedString(parenId), style = textStyle, maxLines = 1, softWrap = false).size.width
            val bareIdWidth = textMeasurer.measure(AnnotatedString(bareId), style = textStyle, maxLines = 1, softWrap = false).size.width
            val askWidth = textMeasurer.measure(AnnotatedString("subagent $bareId"), style = textStyle, maxLines = 1, softWrap = false).size.width
            val ellipsisWidth = textMeasurer.measure(AnnotatedString("…"), style = textStyle, maxLines = 1, softWrap = false).size.width
            val firstVisibleIndex = cleanName?.indexOfFirst { !it.isWhitespace() }?.takeIf { it >= 0 } ?: 0
            val firstClusterRight = if (fullNameLayout != null && !cleanName.isNullOrEmpty()) {
                ceil(fullNameLayout.getBoundingBox(firstVisibleIndex).right).toInt().coerceAtLeast(1)
            } else 0
            SubagentIdentityMetrics(
                fullNameWidth = fullNameLayout?.size?.width ?: 0,
                parenIdWidth = parenIdWidth,
                bareIdWidth = bareIdWidth,
                askWidth = askWidth,
                minOneGraphemeWidth = firstClusterRight + ellipsisWidth + parenIdWidth,
            )
        }
        val minIdentityWidthPx = (if (isAsk) metrics.askWidth else metrics.bareIdWidth) + linkHorizontalPaddingPx
        val hasSuffix = suffixText.isNotEmpty()
        val hasElapsed = elapsed != null
        val gapAfterPrefixPx = with(density) { (if (details != null) 0.dp else 4.dp).roundToPx() }
        val gapAfterIdentityPx = with(density) { 4.dp.roundToPx() }
        val gapBeforeElapsedPx = with(density) { 8.dp.roundToPx() }
        val primaryFocus = LocalPrimaryEntryFocus.current

        Column(Modifier.fillMaxWidth().testTag("history-subagent-card")) {
            Layout(
                content = {
                    if (details != null) {
                        HistoryDisclosureButton(
                            onClick = { expanded = !expanded },
                            modifier = Modifier.semantics {
                                contentDescription = "Show prompt for Subagent $accessibleLabel"
                                stateDescription = if (expanded) "Expanded" else "Collapsed"
                            },
                            stage = null,
                        ) {
                            HistoryToolDisclosureMark(
                                if (expanded) HistoryDisclosureState.Expanded else HistoryDisclosureState.Collapsed,
                                colors.onSurfaceVariant,
                            )
                            MaterialText(
                                prefixText,
                                style = textStyle,
                                color = colors.onSurface,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    } else {
                        MaterialText(
                            prefixText,
                            style = textStyle,
                            color = surroundingColor,
                            softWrap = true,
                        )
                    }
                    SubagentIdentityLink(
                        cleanName = cleanName,
                        agentId = agentId,
                        isAsk = isAsk,
                        accessibleLabel = accessibleLabel,
                        textStyle = textStyle,
                        metrics = metrics,
                        horizontalPaddingPx = linkHorizontalPaddingPx,
                        color = if (onOpen != null) colors.primary else surroundingColor,
                        focusRequester = primaryFocus.takeIf { details == null && onOpen != null },
                        onOpen = onOpen,
                    )
                    if (hasSuffix) {
                        MaterialText(
                            suffixText,
                            style = textStyle,
                            color = surroundingColor,
                            softWrap = true,
                        )
                    }
                    if (elapsed != null) {
                        MaterialText(
                            elapsed.formatWebElapsedSuffix().trimStart(),
                            color = colors.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                            softWrap = true,
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth().then(
                    if (details == null) Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                    else Modifier.padding(end = 8.dp),
                ),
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
                    val totalW = pP.width + gapAfterPrefixPx + iP.width +
                        (if (sP != null) gapAfterIdentityPx + sP.width else 0) +
                        (if (eP != null) gapBeforeElapsedPx + eP.width else 0)
                    return@Layout layout(constraints.constrainWidth(totalW), constraints.constrainHeight(rowH)) {
                        var x = 0
                        pP.placeRelative(x, (rowH - pP.height) / 2)
                        x += pP.width + gapAfterPrefixPx
                        iP.placeRelative(x, (rowH - iP.height) / 2)
                        x += iP.width
                        if (sP != null) {
                            x += gapAfterIdentityPx
                            sP.placeRelative(x, (rowH - sP.height) / 2)
                            x += sP.width
                        }
                        if (eP != null) {
                            x += gapBeforeElapsedPx
                            eP.placeRelative(x, (rowH - eP.height) / 2)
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
                val trailingGaps = (if (sP != null) gapAfterIdentityPx else 0) + (if (eP != null) gapBeforeElapsedPx else 0)
                val minSingleLine = pP.width + gapAfterPrefixPx + minIdentityWidthPx + sW + eW + trailingGaps

                if (maxW >= minSingleLine) {
                    val identityBudget = (maxW - pP.width - gapAfterPrefixPx - sW - eW - trailingGaps)
                        .coerceAtLeast(minIdentityWidthPx)
                    val iP = identityM.measure(Constraints(minWidth = 0, maxWidth = identityBudget, minHeight = 0, maxHeight = Constraints.Infinity))
                    val rowH = maxOf(pP.height, iP.height, sP?.height ?: 0, eP?.height ?: 0)
                    return@Layout layout(constraints.constrainWidth(maxW), constraints.constrainHeight(rowH)) {
                        var x = 0
                        pP.placeRelative(x, (rowH - pP.height) / 2)
                        x += pP.width + gapAfterPrefixPx
                        iP.placeRelative(x, (rowH - iP.height) / 2)
                        x += iP.width
                        if (sP != null) {
                            x += gapAfterIdentityPx
                            sP.placeRelative(x, (rowH - sP.height) / 2)
                        }
                        if (eP != null) {
                            eP.placeRelative(maxW - eP.width, (rowH - eP.height) / 2)
                        }
                    }
                }

                val row2Min = minIdentityWidthPx + sW + eW + trailingGaps
                val y2 = pP.height
                if (maxW >= row2Min) {
                    val row2Budget = (maxW - sW - eW - trailingGaps).coerceAtLeast(minIdentityWidthPx)
                    val iP = identityM.measure(Constraints(minWidth = 0, maxWidth = row2Budget, minHeight = 0, maxHeight = Constraints.Infinity))
                    val row2H = maxOf(iP.height, sP?.height ?: 0, eP?.height ?: 0)
                    return@Layout layout(constraints.constrainWidth(maxW), constraints.constrainHeight(y2 + row2H)) {
                        pP.placeRelative(0, 0)
                        var x = 0
                        iP.placeRelative(x, y2 + (row2H - iP.height) / 2)
                        x += iP.width
                        if (sP != null) {
                            x += gapAfterIdentityPx
                            sP.placeRelative(x, y2 + (row2H - sP.height) / 2)
                        }
                        if (eP != null) {
                            eP.placeRelative(maxW - eP.width, y2 + (row2H - eP.height) / 2)
                        }
                    }
                }

                val iP = identityM.measure(tokenConstraints)
                val y3 = y2 + iP.height
                val trailingTogether = sP != null && eP != null && sW + gapBeforeElapsedPx + eW <= maxW
                val trailingH = when {
                    trailingTogether -> maxOf(sP.height, eP.height)
                    else -> (sP?.height ?: 0) + (eP?.height ?: 0)
                }
                layout(constraints.constrainWidth(maxW), constraints.constrainHeight(y3 + trailingH)) {
                    pP.placeRelative(0, 0)
                    iP.placeRelative(0, y2)
                    if (trailingTogether) {
                        val sPlaced = requireNotNull(sP)
                        val ePlaced = requireNotNull(eP)
                        sPlaced.placeRelative(0, y3 + (trailingH - sPlaced.height) / 2)
                        ePlaced.placeRelative(maxW - ePlaced.width, y3 + (trailingH - ePlaced.height) / 2)
                    } else {
                        var y = y3
                        if (sP != null) {
                            sP.placeRelative(0, y)
                            y += sP.height
                        }
                        if (eP != null) {
                            eP.placeRelative(0, y)
                        }
                    }
                }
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

@Composable internal fun HistoryElapsed(elapsed: Duration?, color: Color) {
    if (elapsed != null) MaterialText(
        elapsed.formatWebElapsedSuffix(), color = color,
        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
    )
}

@Composable
internal fun EnvironmentPatchDiff(changes: List<EnvironmentReviewChange>, path: String) {
    changes.forEachIndexed { index, change ->
        val event = change.event
        key(index, event.callId, path) {
            val presentation = remember(change) {
                event.copy(diff = event.diff.copy(hunks = change.hunks))
                    .toStablePatchPresentation()
            }
            PatchDiffLines(presentation, event)
        }
    }
}

@Composable
private fun PatchDiffLines(presentation: PatchPresentation, identity: Any) {
                var visible by remember(identity) { mutableIntStateOf(200) }
                val mono = browserMonospaceFontFamily()
                KodexSelectionContainer {
                    Column {
                        for (index in 0 until minOf(visible, presentation.lines.size)) {
                            val line = presentation.lines[index]
                        val lineBg = when (line.kind) {
                            PatchPresentationLineKind.Addition -> MaterialTheme.colorScheme.success.copy(alpha = 0.08f)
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
                                PatchPresentationLineKind.Addition -> MaterialTheme.colorScheme.success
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

private data class SubagentIdentityMetrics(
    val fullNameWidth: Int,
    val parenIdWidth: Int,
    val bareIdWidth: Int,
    val askWidth: Int,
    val minOneGraphemeWidth: Int,
)

@Composable
private fun SubagentIdentityLink(
    cleanName: String?,
    agentId: AgentId,
    isAsk: Boolean,
    accessibleLabel: String,
    textStyle: TextStyle,
    metrics: SubagentIdentityMetrics,
    horizontalPaddingPx: Int,
    color: Color,
    focusRequester: androidx.compose.ui.focus.FocusRequester?,
    onOpen: (() -> Unit)?,
) {
    if (onOpen == null) {
        SubagentIdentityText(
            cleanName = cleanName,
            agentId = agentId,
            isAsk = isAsk,
            textStyle = textStyle,
            metrics = metrics,
            color = color,
            textDecoration = TextDecoration.None,
        )
        return
    }
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val pressed by interactionSource.collectIsPressedAsState()
    val shape = RoundedCornerShape(4.dp)
    val latestOpen by rememberUpdatedState(onOpen)
    val horizontalPadding = with(LocalDensity.current) { (horizontalPaddingPx / 2f).toDp() }
    Box(
        modifier = Modifier
            .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
            .clip(shape)
            .background(if (pressed) color.copy(alpha = 0.12f) else Color.Transparent)
            .kodexFocusRing(shape)
            .pointerHoverIcon(PointerIcon.Hand)
            .semantics { contentDescription = "Open Subagent $accessibleLabel" }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                role = Role.Button,
                onClick = { latestOpen() },
            )
            .padding(horizontal = horizontalPadding, vertical = 2.dp),
    ) {
        SubagentIdentityText(
            cleanName = cleanName,
            agentId = agentId,
            isAsk = isAsk,
            textStyle = textStyle,
            metrics = metrics,
            color = color,
            textDecoration = if (hovered) TextDecoration.Underline else TextDecoration.None,
        )
    }
}

@Composable
private fun SubagentIdentityText(
    cleanName: String?,
    agentId: AgentId,
    isAsk: Boolean,
    textStyle: TextStyle,
    metrics: SubagentIdentityMetrics,
    color: Color,
    textDecoration: TextDecoration,
) {
    if (isAsk || cleanName == null) {
        MaterialText(
            text = if (isAsk) "subagent #${agentId.value}" else "#${agentId.value}",
            style = textStyle,
            color = color,
            textDecoration = textDecoration,
            softWrap = true,
        )
        return
    }
    val bareId = "#${agentId.value}"
    val parenId = " ($bareId)"
    val fullText = "$cleanName$parenId"
    val fullContent: @Composable () -> Unit = remember(fullText, textStyle, color, textDecoration) {
        {
            MaterialText(
                text = fullText,
                style = textStyle,
                color = color,
                textDecoration = textDecoration,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
    val ellipsizedContent: @Composable () -> Unit = remember(cleanName, parenId, textStyle, color, textDecoration) {
        {
            Row(verticalAlignment = Alignment.CenterVertically) {
                MaterialText(
                    text = cleanName,
                    modifier = Modifier.weight(1f, fill = false),
                    style = textStyle,
                    color = color,
                    textDecoration = textDecoration,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    softWrap = false,
                )
                MaterialText(
                    text = parenId,
                    style = textStyle,
                    color = color,
                    textDecoration = textDecoration,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
    val bareContent: @Composable () -> Unit = remember(bareId, textStyle, color, textDecoration) {
        {
            MaterialText(
                text = bareId,
                style = textStyle,
                color = color,
                textDecoration = textDecoration,
                softWrap = true,
            )
        }
    }
    SubcomposeLayout { constraints ->
        val mode = when {
            !constraints.hasBoundedWidth || metrics.fullNameWidth + metrics.parenIdWidth <= constraints.maxWidth ->
                SubagentIdentityDisplayMode.Full
            metrics.minOneGraphemeWidth <= constraints.maxWidth ->
                SubagentIdentityDisplayMode.Ellipsized
            else -> SubagentIdentityDisplayMode.Bare
        }
        val content = when (mode) {
            SubagentIdentityDisplayMode.Full -> fullContent
            SubagentIdentityDisplayMode.Ellipsized -> ellipsizedContent
            SubagentIdentityDisplayMode.Bare -> bareContent
        }
        val placeable = subcompose(mode, content).single().measure(constraints.copy(minWidth = 0, minHeight = 0))
        layout(constraints.constrainWidth(placeable.width), constraints.constrainHeight(placeable.height)) {
            placeable.placeRelative(0, 0)
        }
    }
}

private enum class SubagentIdentityDisplayMode { Full, Ellipsized, Bare }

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
