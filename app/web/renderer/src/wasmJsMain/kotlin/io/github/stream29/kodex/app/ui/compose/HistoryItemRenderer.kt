@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMediaResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.app.history.contract.item.ContextCompactionHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.MessageCommitHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.MessageCommitHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ReasoningHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.PatchHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.PatchHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.PatchHistoryItemStatus
import io.github.stream29.kodex.app.ui.LocalBrowserDensity
import io.github.stream29.kodex.cli.history.*
import io.github.stream29.kodex.cli.app.ApplicationHistoryMenuPlacement
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlin.time.Duration

internal enum class DisclosureFocusStage { Collapsed, Expanded }

// The item keeps focus while its header is replaced by an asynchronously loaded event.
internal class DisclosureFocusOwner(private val item: HistoryItemViewModel) {
    val requester = FocusRequester()
    var expected by mutableStateOf<DisclosureFocusStage?>(null)
    var primaryStage: DisclosureFocusStage? = null

    fun currentStage(): DisclosureFocusStage? = when (item) {
        is ToolHistoryItemViewModel -> when (item.state.value) {
            is ToolHistoryItemState.Collapsed -> DisclosureFocusStage.Collapsed
            is ToolHistoryItemState.Expanded -> DisclosureFocusStage.Expanded
            else -> null
        }
        is PatchHistoryItemViewModel -> when (item.state.value) {
            is PatchHistoryItemState.Collapsed -> DisclosureFocusStage.Collapsed
            is PatchHistoryItemState.Expanded -> DisclosureFocusStage.Expanded
            else -> null
        }
        else -> null
    }
}

internal val LocalDisclosureFocusOwner = staticCompositionLocalOf<DisclosureFocusOwner?> { null }
internal val LocalPrimaryEntryFocus = staticCompositionLocalOf<FocusRequester?> { null }
internal val LocalHistoryOpenCommitRow = staticCompositionLocalOf { false }

@Composable
internal fun HistoryDisclosureButton(
    onClick: () -> Unit, modifier: Modifier, stage: DisclosureFocusStage?,
    content: @Composable RowScope.() -> Unit,
) {
    val primaryFocus = LocalPrimaryEntryFocus.current
    val owner = LocalDisclosureFocusOwner.current.takeIf { stage != null }
    if (owner == null) {
        val requesterModifier = if (primaryFocus != null) modifier.focusRequester(primaryFocus) else modifier
        CompactTextButton(onClick, requesterModifier, content = content)
        return
    }
    val requester = primaryFocus ?: remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    LaunchedEffect(owner, stage, owner.expected) {
        if (owner.expected == stage) {
            owner.expected = null
            try { requester.requestFocus() } catch (_: IllegalStateException) { }
        }
    }
    CompactTextButton(
        onClick = {
            val next = if (stage == DisclosureFocusStage.Collapsed) DisclosureFocusStage.Expanded
                else DisclosureFocusStage.Collapsed
            if (focused) owner.expected = next
            onClick()
            if (owner.expected == next && owner.currentStage() == stage) {
                owner.expected = null
            }
        },
        modifier = modifier.focusRequester(requester).onFocusChanged {
            focused = it.isFocused
            if (it.isFocused) owner.primaryStage = stage
            else if (owner.primaryStage == stage) owner.primaryStage = null
        },
        content = content,
    )
}

@Composable
internal fun rememberComposeHistoryItemRenderer(
    onOpenContextMenu: ((HistoryItemViewModel, storageIndex: Int, placement: ApplicationHistoryMenuPlacement) -> Unit)? = null,
): HistoryItemRenderer {
    val base = rememberComposeHistoryContentRenderer()
    val callback = rememberUpdatedState(onOpenContextMenu)
    return remember(base) { ComposeHistoryItemRenderer(base, callback) }
}

private class ComposeHistoryItemRenderer(
    base: HistoryContentRenderer, private val contextMenu: State<((HistoryItemViewModel, Int, ApplicationHistoryMenuPlacement) -> Unit)?>,
) : HistoryItemRenderer, HistoryContentRenderer by base {
    @Composable override fun Error(value: String) { RecordedError(value, HistoryTextStyle.Normal) }
    @Composable override fun Error(value: String, onRetry: (() -> Unit)?) {
        if (onRetry == null) {
            Error(value)
            return
        }
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Error(value)
            CompactTextButton(onClick = onRetry, modifier = Modifier.padding(horizontal = 8.dp)) { Text("Retry") }
        }
    }
    @Composable override fun ItemHeading(value: String, elapsed: Duration, style: HistoryTextStyle) {
        rememberComposeHistoryContentRenderer(elapsed).Heading(value, style)
    }
    @Composable override fun ItemHeading(
        value: String, elapsed: Duration, style: HistoryTextStyle, role: HistoryHeadingRole,
    ) {
        rememberComposeHistoryContentRenderer(elapsed).Heading(value, style, role)
    }
    @Composable override fun ReasoningHeading(title: String, elapsed: Duration, expanded: Boolean, onClick: () -> Unit) {
        ComposeReasoningHeading(expanded, onClick) {
            ItemHeading(title, elapsed, HistoryTextStyle.Dim, HistoryHeadingRole.Reasoning)
        }
    }
    @Composable override fun ReasoningHeading(
        title: String, summary: String, elapsed: Duration, expanded: Boolean, onClick: () -> Unit,
    ) {
        ComposeReasoningHeading(summary, elapsed, expanded, onClick)
    }
    @Composable override fun CompactionHeading(title: String, elapsed: Duration, expanded: Boolean, onClick: () -> Unit) {
        val disclosure = if (expanded) HistoryDisclosureState.Expanded else HistoryDisclosureState.Collapsed
        val primaryFocus = LocalPrimaryEntryFocus.current
        CompactTextButton(
            onClick,
            Modifier.fillMaxWidth()
                .then(if (primaryFocus != null) Modifier.focusRequester(primaryFocus) else Modifier)
                .semantics {
                    contentDescription = if (expanded) "Collapse $title" else "Expand $title"
                    stateDescription = disclosure.name
                },
        ) {
            HistoryDisclosureIndicator(disclosure, MaterialTheme.colorScheme.onSurfaceVariant)
            Box(Modifier.weight(1f).padding(start = 4.dp)) {
                CompositionLocalProvider(LocalInsideGroupHeading provides true) {
                    ItemHeading(title, elapsed, HistoryTextStyle.Dim)
                }
            }
        }
    }
    @Composable override fun TurnMarker(duration: Duration) {
        ComposeTurnDivider(
            labels = listOf("Worked for ${duration.formatWebDuration()}"),
            dividerTag = "history-turn-divider",
        )
    }
    @Composable override fun Entry(item: HistoryItemViewModel, storageIndex: Int, content: @Composable () -> Unit) {
        val origin = remember(HistoryOriginKey(item)) { ComposeMenuOrigin() }
        val disclosure = remember(HistoryOriginKey(item)) { DisclosureFocusOwner(item) }
        LaunchedEffect(disclosure, item) {
            val updates: Flow<*>? = when (item) {
                is ToolHistoryItemViewModel -> item.state
                is PatchHistoryItemViewModel -> item.state
                else -> null
            }
            updates?.collect {
                val next = disclosure.currentStage()
                if (disclosure.primaryStage != null && next != null && next != disclosure.primaryStage) {
                    disclosure.expected = next
                }
            }
        }
        val entryFocus = LocalHistoryEntryFocus.current
        DisposableEffect(item, entryFocus, disclosure.requester) {
            entryFocus?.set(item, disclosure.requester)
            onDispose { if (entryFocus?.get(item) === disclosure.requester) entryFocus.remove(item) }
        }
        DisposableEffect(origin) { onDispose { origin.bounds = null } }
        val depth = LocalHistoryNestingDepth.current
        val msgState = (item as? MessageHistoryItemViewModel)?.state?.collectAsState()?.value
        val patchItem = item as? PatchHistoryItemViewModel
        val patchState = patchItem?.state?.collectAsState()?.value
        val readyUser = (msgState as? MessageHistoryItemState.Ready)?.takeIf { it.event is StableUserMessage }
        val hasPrimaryDisclosure = when (item) {
            is ToolHistoryItemViewModel -> item.state.collectAsState().value !is ToolHistoryItemState.Failed
            is PatchHistoryItemViewModel -> patchState !is PatchHistoryItemState.Failed
            is ReasoningHistoryItemViewModel -> item.summary.isNotBlank()
            is ContextCompactionHistoryItemViewModel -> !item.summary.isNullOrBlank()
            is MessageCommitHistoryItemViewModel -> item.state.collectAsState().value != MessageCommitHistoryItemState.Leaf
            is MessageHistoryItemViewModel ->
                (msgState as? MessageHistoryItemState.Ready)?.event is StableTerminalExitedEvent
            else -> false
        }
        val patchReviewAction: (@Composable () -> Unit)? =
            patchItem?.takeIf {
                LocalEnvironmentConversationPreview.current != null &&
                    LocalEnvironmentHistoryGeneration.current != null &&
                    when (patchState) {
                        is PatchHistoryItemState.Collapsed -> patchState.header.status == PatchHistoryItemStatus.Completed
                        is PatchHistoryItemState.Expanded -> patchState.header.status == PatchHistoryItemStatus.Completed
                        else -> false
                    }
            }?.let { target -> { EnvironmentReviewButton(target) } }
        val colors = MaterialTheme.colorScheme
        Box(
            Modifier.fillMaxWidth().semantics { contentDescription = "History entry $storageIndex" }
                .onGloballyPositioned { origin.bounds = it.boundsInWindow() }
                .onPointerEvent(PointerEventType.Press, pass = PointerEventPass.Initial) { event ->
                    val open = contextMenu.value
                    if (open != null && event.buttons.isSecondaryPressed) origin.bounds?.let { bounds ->
                        // One row menu, not an additional SelectionContainer popup over it.
                        event.changes.forEach { it.consume() }
                        open(item, storageIndex, ComposeHistoryMenuPlacement(origin, bounds, event.changes.firstOrNull()?.position))
                    }
                }
                .onPreviewKeyEvent {
                    if (contextMenu.value != null && it.type == KeyEventType.KeyDown &&
                        (it.key == Key.Menu || it.key == Key.F10 && it.isShiftPressed)
                    ) {
                        origin.bounds?.let { bounds ->
                            contextMenu.value?.invoke(item, storageIndex, ComposeHistoryMenuPlacement(origin, bounds, null))
                        }
                        true
                    } else false
                }
                .then(
                    if (hasPrimaryDisclosure) Modifier
                    else Modifier.focusRequester(disclosure.requester)
                        .kodexFocusRing(MaterialTheme.shapes.extraSmall).focusable(),
                ),
        ) {
            CompositionLocalProvider(
                LocalDisclosureFocusOwner provides disclosure,
                LocalPrimaryEntryFocus provides disclosure.requester.takeIf { hasPrimaryDisclosure },
                LocalHistoryPatchTitle provides (item is PatchHistoryItemViewModel),
                LocalHistoryPatchReviewAction provides patchReviewAction,
            ) {
                val row: @Composable () -> Unit = {
                    if (readyUser != null) {
                        val userMessage = readyUser.event as StableUserMessage
                        Column(Modifier.fillMaxWidth()) {
                            UserMessageBubble(
                                parts = userMessage.toUserBubbleParts(),
                                elapsed = readyUser.elapsed,
                                author = userMessage.subagentHistoryTitle(),
                            )
                            readyUser.turnDuration?.let { TurnMarker(it) }
                        }
                    } else if (item is MessageCommitHistoryItemViewModel) {
                        // Keep the retry error below the button, inside the same menu anchor.
                        Column(Modifier.fillMaxWidth()) { content() }
                    } else if (item is PatchHistoryItemViewModel) {
                        Column(Modifier.fillMaxWidth()) {
                            content()
                            EnvironmentReviewFailure(item)
                        }
                    } else {
                        content()
                    }
                }
                if (depth == 0) {
                    row()
                } else {
                    Box(
                        Modifier.fillMaxWidth()
                            .historyNestingGuides(depth, colors.outlineVariant.copy(alpha = HistoryGuideLineAlpha))
                            .testTag(when {
                                LocalHistoryOpenCommitRow.current -> "history-open-commit-guide"
                                depth == 1 -> "history-workgroup-guide"
                                else -> "history-message-commit-guide"
                            }),
                        content = { row() },
                    )
                }
            }
        }
    }
    @Composable override fun GroupHeading(
        group: WorkGroupHistoryItemViewModel, value: String, elapsed: Duration,
        disclosure: HistoryDisclosureState, onClick: () -> Unit,
    ) {
        val colors = MaterialTheme.colorScheme
        CompactTextButton(
            onClick,
            Modifier.fillMaxWidth().semantics {
                contentDescription = "History group: $value"
                stateDescription = disclosure.name
            },
            colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurfaceVariant),
        ) {
            HistoryDisclosureIndicator(disclosure, colors.onSurfaceVariant)
            CompositionLocalProvider(LocalInsideGroupHeading provides true) {
                Box(Modifier.weight(1f).padding(start = 4.dp)) { ItemHeading(value, elapsed, HistoryTextStyle.Dim) }
            }
        }
    }
    @Composable override fun MessageCommitHeading(
        item: MessageCommitHistoryItemViewModel, disclosure: HistoryDisclosureState?, onToggle: () -> Unit,
    ) {
        val browserDensity = LocalBrowserDensity.current
        val colors = MaterialTheme.colorScheme
        val messageStyle = MaterialTheme.typography.bodyLarge
        val firstLineHeight = with(LocalDensity.current) { messageStyle.lineHeight.toDp() }
        if (disclosure == null) {
            Box(
                Modifier.fillMaxWidth()
                    .defaultMinSize(minHeight = browserDensity.minHeight)
                    .padding(horizontal = 8.dp, vertical = browserDensity.verticalPadding),
                contentAlignment = Alignment.CenterStart,
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                    Box(
                        Modifier.width(12.dp).height(firstLineHeight).testTag("history-message-commit-leaf-marker"),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(Modifier.size(6.dp).background(colors.outline, CircleShape))
                    }
                    KodexSelectionContainer(Modifier.weight(1f).padding(start = 4.dp, end = 8.dp)) {
                        Text(item.message, color = colors.onSurface, fontWeight = FontWeight.Bold, style = messageStyle)
                    }
                }
            }
            return
        }
        val expanded = disclosure == HistoryDisclosureState.Expanded
        val metadata = messageCommitMetadata(item, Duration::formatWebElapsedSuffix)
        val primaryFocus = LocalPrimaryEntryFocus.current
        CompactTextButton(
            onToggle,
            Modifier.fillMaxWidth()
                .then(if (primaryFocus != null) Modifier.focusRequester(primaryFocus) else Modifier)
                .semantics {
                    contentDescription = "History commit: ${item.message}"
                    stateDescription = disclosure.name
                },
            colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurfaceVariant),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                Box(
                    Modifier.width(12.dp).height(firstLineHeight).testTag("history-message-commit-disclosure"),
                    contentAlignment = Alignment.Center,
                ) {
                    HistoryDisclosureIndicator(disclosure, colors.onSurfaceVariant)
                }
                HistoryCollapsedPreviewText(
                    text = item.message,
                    expanded = expanded,
                    modifier = Modifier.weight(1f).padding(start = 4.dp, end = 8.dp),
                    color = colors.onSurface,
                    fontWeight = FontWeight.Bold,
                    style = messageStyle,
                )
                if (metadata.isNotEmpty()) Box(Modifier.height(firstLineHeight), contentAlignment = Alignment.CenterEnd) {
                    Text(
                        text = metadata,
                        modifier = Modifier.avoidSkikoTightTextOverflow(),
                        color = colors.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }
    @Composable override fun NestedItems(content: @Composable () -> Unit) {
        CompositionLocalProvider(LocalHistoryNestingDepth provides (LocalHistoryNestingDepth.current + 1)) {
            content()
        }
    }
    @Composable override fun Collapsed(
        summary: String, status: String, elapsed: Duration, onClick: () -> Unit,
    ) {
        val colors = MaterialTheme.colorScheme
        val color = historyToolColor(status, colors.onSurface)
        val elapsedColor = historyToolColor(status, colors.onSurfaceVariant)
        val trailingAction = if (LocalHistoryPatchTitle.current) LocalHistoryPatchReviewAction.current else null
        val disclosureButton: @Composable (Modifier) -> Unit = { buttonModifier ->
            HistoryDisclosureButton(
                onClick, buttonModifier.semantics {
                    contentDescription = "Expand History item: $summary"
                    stateDescription = "$status; ${HistoryDisclosureState.Collapsed.name}"
                },
                stage = DisclosureFocusStage.Collapsed,
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    HistoryToolDisclosureMark(
                        HistoryDisclosureState.Collapsed,
                        if (color == colors.onSurface) colors.onSurfaceVariant else color,
                    )
                    Text(
                        summary, Modifier.weight(1f),
                        style = if (LocalHistoryPatchTitle.current) historyPatchTitleStyle() else historyToolTitleStyle(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = color,
                    )
                    Text(
                        elapsed.formatWebElapsedSuffix(),
                        color = elapsedColor,
                        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    )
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
    }
    @Composable override fun Event(
        event: AgentCommit, elapsed: Duration, onCollapse: (() -> Unit)?,
    ) {
        HistoryEventContent(
            event, rememberComposeHistoryContentRenderer(elapsed, onCollapse?.let { true }, onCollapse),
            elapsed,
        )
        if (event is StableReadMedia && event.result is StableReadMediaResult.Success) {
            val data = (event.result as StableReadMediaResult.Success).output.imageUrl
            AssistantMarkdownImage(
                MarkdownImage("read-media", environmentFileName(event.arguments.path), MarkdownImage.Source.Embedded(data)),
                inline = false,
            )
        }
    }
}

@Composable
internal fun historyWaitingColor(): Color =
    if (MaterialTheme.colorScheme.surface.luminance() < 0.5f) Color(0xFFFFCF77) else Color(0xFF805500)

@Composable
internal fun historyToolColor(status: String, neutral: Color): Color = when (status) {
    "failed", "error" -> MaterialTheme.colorScheme.error
    "pending", "incomplete" -> historyWaitingColor()
    "cancelled" -> MaterialTheme.colorScheme.onSurfaceVariant
    "running", "streaming", "starting", "in_progress", "inprogress" -> MaterialTheme.colorScheme.tertiary
    else -> neutral
}

private class HistoryOriginKey(private val item: HistoryItemViewModel) {
    override fun equals(other: Any?): Boolean = other is HistoryOriginKey && other.item === item
    override fun hashCode(): Int = 0
}

internal sealed interface UserBubblePart {
    data class Text(val value: String) : UserBubblePart
    data class Image(val value: String) : UserBubblePart
    data class Metadata(val value: String) : UserBubblePart
}

private val UserBubbleShape = RoundedCornerShape(
    topStart = 16.dp,
    topEnd = 16.dp,
    bottomStart = 16.dp,
    bottomEnd = 4.dp,
)

private fun StableUserMessage.toUserBubbleParts(): List<UserBubblePart> =
    content.mapNotNull { part ->
        when (part) {
            is ContentItem.InputText -> part.text.takeIf(String::isNotBlank)?.let(UserBubblePart::Text)
            is ContentItem.OutputText -> part.text.takeIf(String::isNotBlank)?.let(UserBubblePart::Text)
            is ContentItem.InputImage -> if (part.imageUrl.startsWith("data:", ignoreCase = true)) {
                UserBubblePart.Image(part.imageUrl)
            } else UserBubblePart.Metadata(
                "Image: ${part.imageUrl.safeUserMediaReference()} ${part.detail?.name?.lowercase() ?: "auto"}",
            )
        }
    }

private fun String.safeUserMediaReference(): String = when {
    startsWith("data:", ignoreCase = true) -> "[inline data, $length characters]"
    length > 160 -> take(157) + "..."
    else -> this
}

@Composable
internal fun UserMessageBubble(
    parts: List<UserBubblePart>,
    elapsed: Duration? = null,
    modifier: Modifier = Modifier,
    author: String? = null,
) {
    val colors = MaterialTheme.colorScheme
    val elapsedLabel = elapsed?.takeIf { parts.isNotEmpty() && it > Duration.ZERO }?.formatWebElapsedSuffix()?.trim()
    val role = if (author == null) "User message" else "Subagent message"
    val roleDescription = if (elapsedLabel != null) "$role, $elapsedLabel" else role
    val contentColor = if (author == null) colors.onSecondaryContainer else colors.onTertiaryContainer
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 4.dp)
            .semantics { contentDescription = roleDescription },
        contentAlignment = Alignment.CenterEnd,
    ) {
        val maxBubbleWidth = minOf(maxWidth * 0.82f, 680.dp)
        Column(
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            if (parts.isEmpty() && author == null) {
                Text(EmptyUserHistoryMessage, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            } else {
                Surface(
                    shape = UserBubbleShape,
                    color = if (author == null) colors.secondaryContainer else colors.tertiaryContainer,
                    contentColor = contentColor,
                    modifier = Modifier
                        .widthIn(max = maxBubbleWidth)
                        .testTag(if (author == null) "history-user-bubble" else "history-subagent-bubble"),
                ) {
                    KodexSelectionContainer(shape = UserBubbleShape) {
                        Column(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            author?.let { Text(it, style = MaterialTheme.typography.labelLarge) }
                            if (parts.isEmpty()) Text(EmptyUserHistoryMessage, style = MaterialTheme.typography.bodySmall)
                            parts.forEach { part ->
                                when (part) {
                                    is UserBubblePart.Text -> Text(
                                        text = part.value,
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = contentColor,
                                    )
                                    is UserBubblePart.Image -> AssistantMarkdownImage(
                                        MarkdownImage("attachment", "Image attachment", MarkdownImage.Source.Embedded(part.value)),
                                        inline = false,
                                    )
                                    is UserBubblePart.Metadata -> Text(
                                        text = part.value,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = contentColor.copy(alpha = 0.82f),
                                    )
                                }
                            }
                        }
                    }
                }
            }
            if (elapsedLabel != null) {
                Text(
                    text = elapsedLabel,
                    modifier = Modifier.padding(horizontal = 4.dp),
                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                    color = colors.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
internal fun ComposeTurnDivider(
    labels: List<String>,
    modifier: Modifier = Modifier,
    dividerTag: String? = null,
) {
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 6.dp),
    ) {
        val maxLabelWidth = (maxWidth - 22.dp).coerceAtLeast(1.dp)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (labels.size == 1) {
                Text(
                    text = labels.single(),
                    modifier = Modifier.widthIn(max = maxLabelWidth).avoidSkikoTightTextOverflow(),
                    style = MaterialTheme.typography.bodySmall.copy(letterSpacing = 0.sp, fontFeatureSettings = "tnum"),
                    color = colors.onSurfaceVariant,
                )
            } else {
                Column(
                    modifier = Modifier.widthIn(max = maxLabelWidth),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    for (label in labels) {
                        Text(
                            text = label,
                            modifier = Modifier.avoidSkikoTightTextOverflow(),
                            style = MaterialTheme.typography.bodySmall.copy(letterSpacing = 0.sp, fontFeatureSettings = "tnum"),
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
            }
            HorizontalDivider(
                modifier = Modifier
                    .weight(1f)
                    .then(if (dividerTag != null) Modifier.testTag(dividerTag) else Modifier),
                thickness = 1.dp,
                color = colors.outlineVariant.copy(alpha = HistoryGuideLineAlpha),
            )
        }
    }
}

internal fun Modifier.avoidSkikoTightTextOverflow(): Modifier = layout { measurable, constraints ->
    val targetWidth = (measurable.maxIntrinsicWidth(constraints.maxHeight) + 2)
        .coerceIn(constraints.minWidth, constraints.maxWidth)
    val placeable = measurable.measure(constraints.copy(minWidth = targetWidth, maxWidth = targetWidth))
    layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
}
