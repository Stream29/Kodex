package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.CollectionInfo
import androidx.compose.ui.semantics.CollectionItemInfo
import androidx.compose.ui.semantics.collectionInfo
import androidx.compose.ui.semantics.collectionItemInfo
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mikepenz.markdown.annotator.annotatorSettings
import com.mikepenz.markdown.compose.LocalMarkdownAnnotator
import com.mikepenz.markdown.compose.LocalMarkdownComponents
import com.mikepenz.markdown.compose.LocalMarkdownInlineContent
import com.mikepenz.markdown.compose.LocalReferenceLinkHandler
import com.mikepenz.markdown.compose.Markdown
import com.mikepenz.markdown.compose.MarkdownElement
import com.mikepenz.markdown.compose.components.CurrentComponentsBridge
import com.mikepenz.markdown.compose.components.MarkdownComponent
import com.mikepenz.markdown.compose.components.MarkdownComponents
import com.mikepenz.markdown.compose.components.markdownComponents
import com.mikepenz.markdown.compose.elements.MarkdownCodeBackground
import com.mikepenz.markdown.compose.elements.MarkdownCodeBlock
import com.mikepenz.markdown.compose.elements.MarkdownTableBasicText
import com.mikepenz.markdown.m3.markdownColor
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.MarkdownTypography
import com.mikepenz.markdown.model.NoOpImageTransformerImpl
import com.mikepenz.markdown.model.ReferenceLinkHandler
import com.mikepenz.markdown.model.markdownAnimations
import com.mikepenz.markdown.model.markdownAnnotator
import com.mikepenz.markdown.model.markdownDimens
import com.mikepenz.markdown.model.markdownInlineContent
import com.mikepenz.markdown.model.markdownPadding
import com.mikepenz.markdown.utils.getUnescapedTextInNode
import io.github.stream29.kodex.app.ui.browser.browserMonospaceFontFamily
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.findChildOfType
import org.intellij.markdown.ast.getTextInNode
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.html.HtmlGenerator
import org.intellij.markdown.parser.markerblocks.MarkerBlockProvider
import org.intellij.markdown.flavours.gfm.GFMElementTypes.BLOCK_MATH
import org.intellij.markdown.flavours.gfm.GFMElementTypes.INLINE_MATH
import org.intellij.markdown.flavours.gfm.GFMElementTypes.HEADER
import org.intellij.markdown.flavours.gfm.GFMElementTypes.ROW
import org.intellij.markdown.flavours.gfm.GFMTokenTypes
import org.intellij.markdown.flavours.gfm.GFMTokenTypes.CELL

internal val LocalAssistantMarkdownRaw = staticCompositionLocalOf { false }
internal val LocalAssistantStreamEligibility = staticCompositionLocalOf<(Boolean?) -> Unit> { {} }
internal val LocalAssistantMarkdownCache = staticCompositionLocalOf<AssistantMarkdownCache?> { null }

internal fun assistantMarkdownAnnotator(
    projection: MarkdownImageProjection,
    referenceLinkHandler: ReferenceLinkHandler,
) = markdownAnnotator { source, node ->
    when (node.type) {
        MarkdownElementTypes.IMAGE,
        MarkdownElementTypes.INLINE_LINK,
        MarkdownElementTypes.FULL_REFERENCE_LINK,
        MarkdownElementTypes.SHORT_REFERENCE_LINK -> {
            val image = projection.images[node]
            if (image != null) {
                if (image.hasInlineSlot) {
                    appendInlineContent(image.id, image.label)
                } else {
                    append(image.label)
                }
                true
            } else if (node.type == MarkdownElementTypes.IMAGE) {
                append("Image")
                true
            } else if (node.type == MarkdownElementTypes.FULL_REFERENCE_LINK) {
                if (projection.referenceLabelGroups.isNotEmpty()) {
                    val labelNode = node.findChildOfType(MarkdownElementTypes.LINK_LABEL)
                    if (labelNode != null) {
                        val group = projection.referenceLabelGroupAt(labelNode.startOffset)
                        if (group != null) {
                            group.skipped = referenceLinkHandler.find(labelNode.getUnescapedTextInNode(source)).isNotEmpty()
                        }
                    }
                }
                false
            } else {
                false
            }
        }
        // Keep literal delimiters in code and links, and keep a streaming prefix readable.
        INLINE_MATH_PAREN_OPEN, INLINE_MATH_PAREN_CLOSE, RAW_INLINE_MATH_PARENS, GFMTokenTypes.DOLLAR -> {
            append(node.getTextInNode(source))
            true
        }
        else -> false
    }
}

internal fun isSafeAssistantMarkdownUrl(value: String): Boolean {
    val prefix = when {
        value.startsWith("https://", ignoreCase = true) -> 8
        value.startsWith("http://", ignoreCase = true) -> 7
        else -> return false
    }
    if (value.length == prefix || value[prefix] in "/?#@" ||
        value.any { it.isWhitespace() || it.isISOControl() || it == '\\' }
    ) return false
    return true
}

// The upstream renderer passes the angle-bracket delimiters through LINK_DESTINATION.
private fun String.markdownDestination(): String = removeSurrounding("<", ">")

/** @property environmentReference `null` when no file link action is provided. */
internal class AssistantMarkdownUriHandler(
    private val delegate: UriHandler,
    private val environmentReference: ((String) -> Unit)? = null,
) : UriHandler {
    override fun openUri(uri: String) {
        val destination = uri.markdownDestination()
        if (!isSafeAssistantMarkdownUrl(destination)) {
            environmentReference?.invoke(destination)
            return
        }
        try {
            delegate.openUri(destination)
        } catch (_: Throwable) {
            // This synchronous click has no owned wait; prevent upstream from logging the URL.
        }
    }
}

/** Retained by the owner of one streaming Markdown body, not shared between bodies. */
internal class AssistantStreamingMarkdownHost {
    private var retained by mutableStateOf<AssistantMarkdownFrames?>(null)

    @Composable
    fun frameFor(value: String): AssistantMarkdownFrame? {
        val mountedValue = remember(this) { value }
        val previous = retained
        val previousFrame = previous?.frameFor(value)
        // A newly mounted body must measure the current source, even if it grew offscreen.
        // While mounted, continue to show the last valid prefix until an append is committed.
        val frames = if (previousFrame != null && (value != mountedValue || previousFrame.source == value)) {
            previous
        } else {
            remember(this, previous, value) {
                parseAssistantMarkdownOrNull { AssistantMarkdownFrames.start(value, (previous?.revision ?: -1) + 1) }
            }
        }
        val frame = frames?.frameFor(value)
        if (frames != null && frame != null) {
            SideEffect { retained = frames }
            if (frame.source != value) {
                LaunchedEffect(frames, value) { frames.append(value) }
            }
        }
        return frame
    }
}

@Composable
internal fun AssistantMarkdownText(value: String, streamingHost: AssistantStreamingMarkdownHost? = null) {
    val isStreaming = streamingHost != null || LocalInsideStreamingItem.current
    val raw = LocalAssistantMarkdownRaw.current
    val cache = LocalAssistantMarkdownCache.current
    val host = if (isStreaming) streamingHost ?: remember { AssistantStreamingMarkdownHost() } else null
    val frame = if (raw) null else if (!isStreaming) {
        remember(value, cache) {
            parseAssistantMarkdownOrNull { cache?.get(value) ?: parseAssistantMarkdown(value) }
        }
    } else {
        host?.frameFor(value)
    }
    val delegate = LocalUriHandler.current
    val linkOpener = LocalMarkdownLinkOpener.current
    val imageEnvironment = LocalMarkdownImageEnvironment.current
    val recordedImages = LocalMarkdownRecordedImages.current
    val imageStoreScope = rememberCoroutineScope()
    val imageStateStore = remember(imageStoreScope) { MarkdownImageStateStore(imageStoreScope) }
    DisposableEffect(imageStateStore) {
        onDispose { imageStateStore.disposeAll() }
    }
    val projection = remember(frame, imageEnvironment, recordedImages) {
        projectMarkdownImages(frame, imageEnvironment, recordedImages)
    }
    val images = projection.images
    SideEffect {
        imageStateStore.retainActive(projection.activeOccurrenceKeys, projection.referenceLabelGroups)
    }
    val guarded = remember(delegate, linkOpener) { AssistantMarkdownUriHandler(delegate, linkOpener) }
    val colors = MaterialTheme.colorScheme
    CompositionLocalProvider(
        LocalUriHandler provides guarded,
        LocalMarkdownImageStateStore provides imageStateStore,
    ) {
        val selection = if (frame == null) null else remember { MarkdownSelectionFocus() }
        KodexSelectionContainer(selection?.container ?: Modifier) {
            if (frame == null || selection == null) {
                Text(
                    value,
                    Modifier.fillMaxWidth(),
                    style = MaterialTheme.typography.bodyLarge,
                    color = colors.onSurface,
                )
            } else {
                val typography = assistantMarkdownTypography()
                val math = rememberAssistantMarkdownMath(frame, typography)
                val annotator = remember(projection, frame.markdownState.referenceLinkHandler) {
                    assistantMarkdownAnnotator(projection, frame.markdownState.referenceLinkHandler)
                }
                val imageContent = remember(images) {
                    images.values.filter { it.hasInlineSlot }.associate { it.id to it.inlineContent() }
                }
                val inlineContent = markdownInlineContent(imageContent)
                val animations = markdownAnimations(animateTextSize = { this })
                Markdown(
                    state = frame.markdownState,
                    colors = markdownColor(
                        text = colors.onSurface,
                        codeBackground = colors.surfaceContainer,
                        inlineCodeBackground = colors.surfaceContainerHighest,
                        dividerColor = colors.outlineVariant.copy(alpha = HistoryGuideLineAlpha),
                        tableBackground = colors.surfaceContainerLowest,
                    ),
                    typography = typography,
                    padding = markdownPadding(
                        block = 4.dp,
                        list = 2.dp,
                        listItemTop = 2.dp,
                        listItemBottom = 2.dp,
                        listIndent = 6.dp,
                        codeBlock = PaddingValues(horizontal = 12.dp, vertical = 9.dp),
                    ),
                    dimens = markdownDimens(
                        codeBackgroundCornerSize = 8.dp,
                        tableCellWidth = 84.dp,
                        tableCellPadding = 8.dp,
                        tableCornerSize = 8.dp,
                    ),
                    components = rememberAssistantMarkdownComponents(math, images, projection.referenceLabelGroups),
                    annotator = annotator,
                    inlineContent = inlineContent,
                    animations = animations,
                    modifier = selection.content.fillMaxWidth(),
                    imageTransformer = NoOpImageTransformerImpl(),
                )
            }
        }
    }
}

private class MarkdownSelectionFocus {
    private val requester = FocusRequester()
    private var childFocused = false
    val container = Modifier.focusRequester(requester)
        .onFocusChanged { childFocused = it.hasFocus && !it.isFocused }

    // The parent arms focus in Initial. Transfer it from the toolbar here, before
    // BasicText starts selection in Main, so a late focus loss cannot clear the drag.
    val content = Modifier.pointerInput(requester) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (childFocused && event.type == PointerEventType.Press && event.buttons.isPrimaryPressed) {
                    requester.requestFocus()
                }
            }
        }
    }
}

internal data class AssistantMarkdownMathItem(
    val math: AssistantMarkdownMath,
    val spec: AssistantMarkdownMathSpec,
) {
    val inlineId get() = "kodex-math-${math.startOffset}"
}

internal data class AssistantMarkdownMathContent(
    val inlineByHost: Map<ASTNode, List<AssistantMarkdownMathItem>>,
    val blockByNode: Map<ASTNode, AssistantMarkdownMathItem>,
    val layouts: Map<AssistantMarkdownMathSpec, AssistantMarkdownMathLayout>,
)

private fun ASTNode.assistantMathStyle(typography: MarkdownTypography): TextStyle = when (
    if (type == MarkdownTokenTypes.ATX_CONTENT || type == MarkdownTokenTypes.SETEXT_CONTENT) parent?.type else type
) {
    MarkdownElementTypes.ATX_1, MarkdownElementTypes.SETEXT_1 -> typography.h1
    MarkdownElementTypes.ATX_2, MarkdownElementTypes.SETEXT_2 -> typography.h2
    MarkdownElementTypes.ATX_3 -> typography.h3
    MarkdownElementTypes.ATX_4 -> typography.h4
    MarkdownElementTypes.ATX_5 -> typography.h5
    MarkdownElementTypes.ATX_6 -> typography.h6
    CELL -> typography.table
    else -> typography.paragraph
}

@Composable
private fun rememberAssistantMarkdownMath(
    frame: AssistantMarkdownFrame,
    typography: MarkdownTypography,
): AssistantMarkdownMathContent {
    val inlineByHost = remember(frame, typography) {
        frame.math.asSequence().filter { it.mode == AssistantMarkdownMathMode.Inline }.groupBy({ it.host }) { math ->
            AssistantMarkdownMathItem(
                math, AssistantMarkdownMathSpec(math.tex, false, math.host.assistantMathStyle(typography).fontSize),
            )
        }
    }
    val blockByNode = remember(frame, typography) {
        frame.math.asSequence().filter { it.mode == AssistantMarkdownMathMode.Block }.associate { math ->
            math.node to AssistantMarkdownMathItem(
                math, AssistantMarkdownMathSpec(math.tex, true, typography.paragraph.fontSize),
            )
        }
    }
    val specs = remember(inlineByHost, blockByNode) {
        buildSet {
            inlineByHost.values.forEach { items -> items.forEach { add(it.spec) } }
            blockByNode.values.forEach { add(it.spec) }
        }
    }
    val layouts = if (specs.isEmpty()) emptyMap() else rememberAssistantMarkdownMathLayouts(specs)
    return remember(inlineByHost, blockByNode, layouts) {
        AssistantMarkdownMathContent(inlineByHost, blockByNode, layouts)
    }
}

@Composable
private fun WithAssistantInlineMath(
    items: List<AssistantMarkdownMathItem>,
    layouts: Map<AssistantMarkdownMathSpec, AssistantMarkdownMathLayout>,
    widthPx: Int,
    content: @Composable () -> Unit,
) {
    val fitting = remember(items, layouts, widthPx) {
        items.mapNotNull { item ->
            layouts[item.spec]?.takeIf { it.fitsInline(widthPx) }?.let { item to it }
        }
    }
    if (fitting.isEmpty()) {
        content()
        return
    }
    val baseAnnotator = LocalMarkdownAnnotator.current
    val baseInline = LocalMarkdownInlineContent.current
    val annotator = remember(fitting, baseAnnotator) {
        val byStart = fitting.associate { (item, _) -> item.math.startOffset to item }
        markdownAnnotator(config = baseAnnotator.config) { source, node ->
            val item = byStart[node.startOffset]
            if (item != null && node.type == INLINE_MATH &&
                item.math.endOffset == node.endOffset
            ) {
                appendInlineContent(item.inlineId, item.math.source)
                true
            } else {
                baseAnnotator.annotate?.invoke(this, source, node) == true
            }
        }
    }
    val inlineEntries = remember(fitting, baseInline) {
        baseInline.inlineContent + fitting.associate { (item, layout) ->
            item.inlineId to layout.inlineContent()
        }
    }
    CompositionLocalProvider(
        LocalMarkdownAnnotator provides annotator,
        LocalMarkdownInlineContent provides markdownInlineContent(inlineEntries),
        content = content,
    )
}

internal sealed interface ParagraphSegment {
    data class TextFragment(val node: ASTNode) : ParagraphSegment
    data class BlockImage(val node: ASTNode, val image: MarkdownImage) : ParagraphSegment
}

private class ReadOnlyParagraphFragmentNode(
    original: ASTNode,
    override val children: List<ASTNode>,
) : ASTNode {
    override val type = original.type
    override val startOffset = children.first().startOffset
    override val endOffset = children.last().endOffset
    override val parent: ASTNode? = original.parent
}

private data class ParagraphLineSpan(
    val contentStart: Int,
    val contentEnd: Int,
    val promotedNode: ASTNode?,
    val promotedImage: MarkdownImage?,
)

private fun ASTNode.isIgnorableParagraphBoundaryChild(source: String): Boolean =
    type == MarkdownTokenTypes.BLOCK_QUOTE || getTextInNode(source).isBlank()

internal fun splitParagraphSegments(
    paragraph: ASTNode,
    source: String,
    images: Map<ASTNode, MarkdownImage>,
): List<ParagraphSegment>? {
    if (images.isEmpty()) return null
    val children = paragraph.children
    if (children.isEmpty()) return null
    val lines = mutableListOf<ParagraphLineSpan>()
    var lineStart = 0
    var index = 0
    var hasPromoted = false

    fun flushLine(lineEnd: Int) {
        var matchedNode: ASTNode? = null
        var matchedImage: MarkdownImage? = null
        var onlyIgnorableAndSingleImage = true
        for (i in lineStart until lineEnd) {
            val child = children[i]
            val image = images[child]
            if (image != null) {
                if (matchedNode != null) {
                    onlyIgnorableAndSingleImage = false
                    break
                }
                matchedNode = child
                matchedImage = image
            } else if (!child.isIgnorableParagraphBoundaryChild(source)) {
                onlyIgnorableAndSingleImage = false
                break
            }
        }
        val promotedNode = if (onlyIgnorableAndSingleImage) matchedNode else null
        val promotedImage = if (onlyIgnorableAndSingleImage) matchedImage else null
        if (promotedImage != null) hasPromoted = true
        lines.add(ParagraphLineSpan(lineStart, lineEnd, promotedNode, promotedImage))
    }

    while (index < children.size) {
        val type = children[index].type
        if (type == MarkdownTokenTypes.HARD_LINE_BREAK) {
            flushLine(index)
            index += if (children.getOrNull(index + 1)?.type == MarkdownTokenTypes.EOL) 2 else 1
            lineStart = index
        } else if (type == MarkdownTokenTypes.EOL) {
            flushLine(index)
            index += 1
            lineStart = index
        } else {
            index += 1
        }
    }
    if (lineStart < children.size || lines.isEmpty()) {
        flushLine(children.size)
    }
    if (!hasPromoted) return null

    val segments = mutableListOf<ParagraphSegment>()
    var textFirstLine: ParagraphLineSpan? = null
    var textLastLine: ParagraphLineSpan? = null

    fun flushTextSegment() {
        val first = textFirstLine ?: return
        val last = textLastLine ?: return
        textFirstLine = null
        textLastLine = null
        if (first.contentStart >= last.contentEnd) return
        val slice = children.subList(first.contentStart, last.contentEnd).toList()
        if (slice.all { it.isIgnorableParagraphBoundaryChild(source) }) return
        segments.add(ParagraphSegment.TextFragment(ReadOnlyParagraphFragmentNode(paragraph, slice)))
    }

    for (line in lines) {
        val node = line.promotedNode
        val image = line.promotedImage
        if (node != null && image != null) {
            flushTextSegment()
            segments.add(ParagraphSegment.BlockImage(node, image))
        } else {
            if (textFirstLine == null) textFirstLine = line
            textLastLine = line
        }
    }
    flushTextSegment()
    return segments
}

private fun firstReferenceLabelGroupIndex(
    groups: List<MarkdownImageReferenceLabelGroup>,
    startOffset: Int,
): Int {
    val index = groups.binarySearchBy(startOffset) { it.labelStartOffset }
    return if (index >= 0) index else -index - 1
}

@Composable
private fun SettleReferenceLabelGroups(
    groups: List<MarkdownImageReferenceLabelGroup>,
    startOffset: Int,
    endOffset: Int,
) {
    if (groups.isEmpty() || startOffset >= endOffset) return
    val store = LocalMarkdownImageStateStore.current ?: return
    val firstIndex = remember(groups, startOffset) { firstReferenceLabelGroupIndex(groups, startOffset) }
    var index = firstIndex
    while (index < groups.size) {
        val group = groups[index]
        if (group.labelStartOffset >= endOffset) break
        key(group.labelStartOffset) {
            SettleReferenceLabelGroup(store, groups, group)
        }
        index++
    }
}

@Composable
private fun SettleReferenceLabelGroup(
    store: MarkdownImageStateStore,
    expectedGroups: List<MarkdownImageReferenceLabelGroup>,
    group: MarkdownImageReferenceLabelGroup,
) {
    if (group.skipped) {
        SideEffect {
            store.retireReferenceLabelGroup(expectedGroups, group)
        }
    }
}

@Composable
private fun RenderTextWithInlineMath(
    items: List<AssistantMarkdownMathItem>,
    layouts: Map<AssistantMarkdownMathSpec, AssistantMarkdownMathLayout>,
    referenceLabelGroups: List<MarkdownImageReferenceLabelGroup>,
    nodeStartOffset: Int,
    nodeEndOffset: Int,
    content: @Composable () -> Unit,
) {
    if (items.none { it.spec in layouts }) {
        content()
        SettleReferenceLabelGroups(referenceLabelGroups, nodeStartOffset, nodeEndOffset)
    } else {
        BoxWithConstraints {
            WithAssistantInlineMath(items, layouts, constraints.maxWidth) {
                content()
                SettleReferenceLabelGroups(referenceLabelGroups, nodeStartOffset, nodeEndOffset)
            }
        }
    }
}

private fun AssistantMarkdownMathContent.textComponent(
    fallback: MarkdownComponent,
    referenceLabelGroups: List<MarkdownImageReferenceLabelGroup>,
): MarkdownComponent = { model ->
    val textHost = model.node.findChildOfType(MarkdownTokenTypes.ATX_CONTENT)
        ?: model.node.findChildOfType(MarkdownTokenTypes.SETEXT_CONTENT)
        ?: model.node
    val items = inlineByHost[textHost].orEmpty()
    RenderTextWithInlineMath(
        items,
        layouts,
        referenceLabelGroups,
        textHost.startOffset,
        textHost.endOffset,
    ) { fallback(model) }
}

@Composable
private fun rememberAssistantMarkdownComponents(
    math: AssistantMarkdownMathContent,
    images: Map<ASTNode, MarkdownImage>,
    referenceLabelGroups: List<MarkdownImageReferenceLabelGroup>,
): MarkdownComponents {
    return remember(math, images, referenceLabelGroups) {
        markdownComponents(
            paragraph = { model ->
                val segments = remember(model.node, model.content, images) {
                    splitParagraphSegments(model.node, model.content, images)
                }
                val paragraphMath = math.inlineByHost[model.node].orEmpty()
                when {
                    segments == null -> RenderTextWithInlineMath(
                        paragraphMath,
                        math.layouts,
                        referenceLabelGroups,
                        model.node.startOffset,
                        model.node.endOffset,
                    ) {
                        CurrentComponentsBridge.paragraph(model)
                    }
                    segments.size == 1 && segments[0] is ParagraphSegment.BlockImage -> {
                        AssistantMarkdownImage((segments[0] as ParagraphSegment.BlockImage).image, inline = false)
                    }
                    else -> {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            segments.forEach { segment ->
                                when (segment) {
                                    is ParagraphSegment.BlockImage -> key("img", segment.image.startOffset ?: segment.node.startOffset) {
                                        AssistantMarkdownImage(segment.image, inline = false)
                                    }
                                    is ParagraphSegment.TextFragment -> key("txt", segment.node.startOffset) {
                                        val fragmentMath = remember(paragraphMath, segment.node) {
                                            paragraphMath.filter {
                                                it.math.startOffset >= segment.node.startOffset &&
                                                    it.math.endOffset <= segment.node.endOffset
                                            }
                                        }
                                        RenderTextWithInlineMath(
                                            fragmentMath,
                                            math.layouts,
                                            referenceLabelGroups,
                                            segment.node.startOffset,
                                            segment.node.endOffset,
                                        ) {
                                            CurrentComponentsBridge.paragraph(model.copy(node = segment.node))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            },
            image = { model ->
                val image = images[model.node]
                if (image != null) {
                    AssistantMarkdownImage(image, inline = false)
                } else {
                    AssistantMarkdownImageNode(model.content, model.node)
                }
            },
            heading1 = math.textComponent(CurrentComponentsBridge.heading1, referenceLabelGroups),
            heading2 = math.textComponent(CurrentComponentsBridge.heading2, referenceLabelGroups),
            heading3 = math.textComponent(CurrentComponentsBridge.heading3, referenceLabelGroups),
            heading4 = math.textComponent(CurrentComponentsBridge.heading4, referenceLabelGroups),
            heading5 = math.textComponent(CurrentComponentsBridge.heading5, referenceLabelGroups),
            heading6 = math.textComponent(CurrentComponentsBridge.heading6, referenceLabelGroups),
            setextHeading1 = math.textComponent(CurrentComponentsBridge.setextHeading1, referenceLabelGroups),
            setextHeading2 = math.textComponent(CurrentComponentsBridge.setextHeading2, referenceLabelGroups),
            codeFence = { model ->
                val cache = LocalMermaidCache.current
                val fence = remember(model.node) { extractCodeFenceContent(model.content, model.node) }
                if (fence != null) {
                    if (fence.isMermaid && cache != null) {
                        key(model.node.startOffset, fence.body) {
                            AssistantMermaidBlock(fence.body, model.typography.code, cache)
                        }
                    } else {
                        AssistantCodeBlockBox(
                            code = fence.body,
                            language = fence.language,
                            style = model.typography.code,
                        )
                    }
                }
            },
            codeBlock = { model ->
                MarkdownCodeBlock(content = model.content, node = model.node, style = model.typography.code) { code, language, style ->
                    AssistantCodeBlockBox(code = code, language = language, style = style)
                }
            },
            table = { model ->
                CompositionLocalProvider(LocalMarkdownInlineContent provides markdownInlineContent()) {
                    IdeaWrappingMarkdownTable(
                        content = model.content,
                        node = model.node,
                        style = model.typography.table,
                        math = math,
                        images = images,
                        referenceLabelGroups = referenceLabelGroups,
                    )
                }
            },
            custom = render@{ type, model ->
                if (type == BLOCK_MATH || type == UNCLOSED_BLOCK_MATH || type == EMPTY_BLOCK_MATH) {
                    val item = math.blockByNode[model.node]
                    val source = item?.math?.source ?: remember(model.node, model.content) {
                        displayMathSource(model.content, model.node)
                    }
                    if (item != null) {
                        val scroll = key(item.math.tex) { rememberScrollState() }
                        val layout = math.layouts[item.spec]
                        if (layout != null) return@render AssistantMarkdownMathBlock(layout, source, scroll)
                    }
                    Text(source, style = model.typography.paragraph, color = MaterialTheme.colorScheme.onSurface)
                } else {
                    // In 0.45.0 the non-null custom callback consumes every unknown type.
                    val components = LocalMarkdownComponents.current
                    model.node.children.forEach { child ->
                        MarkdownElement(child, components, model.content, includeSpacer = false)
                    }
                }
            },
        )
    }
}

@Composable
private fun AssistantMarkdownImageNode(source: String, node: ASTNode) {
    val links = LocalReferenceLinkHandler.current
    val imageEnvironment = LocalMarkdownImageEnvironment.current
    val recorded = LocalMarkdownRecordedImages.current
    val image = remember(source, node, links, imageEnvironment, recorded) {
        node.assistantMarkdownImage(source, links, imageEnvironment, recorded)
    }
    AssistantMarkdownImage(image, inline = false)
}

private data class CodeFenceContent(
    val body: String,
    val language: String?,
    val closed: Boolean,
) {
    val isMermaid: Boolean
        get() = closed &&
            language != null &&
            language.trimStart().takeWhile { !it.isWhitespace() }.equals("mermaid", ignoreCase = true) &&
            body.isNotBlank()
}

private fun extractCodeFenceContent(content: String, node: ASTNode): CodeFenceContent? {
    if (node.type != MarkdownElementTypes.CODE_FENCE || node.children.size < 3) return null
    var startNode: ASTNode? = null
    var langNode: ASTNode? = null
    var closed = false
    var skippedOpeningEol = false
    val rawBody = buildString {
        for (child in node.children) {
            when (child.type) {
                MarkdownTokenTypes.CODE_FENCE_START -> if (startNode == null) startNode = child
                MarkdownTokenTypes.FENCE_LANG -> if (langNode == null) langNode = child
                MarkdownTokenTypes.CODE_FENCE_END -> closed = true
                MarkdownTokenTypes.EOL -> {
                    if (!skippedOpeningEol) {
                        skippedOpeningEol = true
                    } else {
                        append(content, child.startOffset, child.endOffset)
                    }
                }
                MarkdownTokenTypes.CODE_FENCE_CONTENT -> append(content, child.startOffset, child.endOffset)
            }
        }
    }
    val trimmedTail = if (closed && rawBody.endsWith('\n')) {
        val tailLength = if (rawBody.length >= 2 && rawBody[rawBody.length - 2] == '\r') 2 else 1
        rawBody.substring(0, rawBody.length - tailLength)
    } else {
        rawBody
    }
    val openingIndent = startNode?.let { MarkerBlockProvider.passSmallIndent(it.getTextInNode(content)) } ?: 0
    val body = HtmlGenerator.trimIndents(trimmedTail, openingIndent).toString()
    val language = langNode?.let { lang ->
        val end = if (lang.endOffset > lang.startOffset &&
            content[lang.endOffset - 1] == '\r' &&
            content.getOrNull(lang.endOffset) == '\n'
        ) lang.endOffset - 1 else lang.endOffset
        content.substring(lang.startOffset, end)
    }
    return CodeFenceContent(body = body, language = language, closed = closed)
}

@Composable
private fun AssistantCodeBlockBox(code: String, language: String?, style: TextStyle) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(8.dp)
    MarkdownCodeBackground(
        color = colors.surfaceContainer,
        shape = shape,
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = HistoryGuideLineAlpha)),
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        showHeader = true,
        language = language?.takeIf { it.isNotBlank() } ?: "code",
        code = code,
    ) {
        AssistantCodeText(code, style)
    }
}

@Composable
internal fun AssistantCodeText(code: String, style: TextStyle) {
    Text(
        text = code,
        style = style,
        color = MaterialTheme.colorScheme.onSurface,
        softWrap = false,
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 9.dp),
    )
}

@Composable
internal fun IdeaWrappingMarkdownTable(
    content: String,
    node: ASTNode,
    style: TextStyle,
    math: AssistantMarkdownMathContent,
    images: Map<ASTNode, MarkdownImage>,
    referenceLabelGroups: List<MarkdownImageReferenceLabelGroup>,
) {
    val colors = MaterialTheme.colorScheme
    val headerNode = remember(node) { node.findChildOfType(HEADER) }
    val rowNodes = remember(node) { node.children.filter { it.type == ROW } }
    val headerCells = remember(headerNode) { headerNode?.children?.filter { it.type == CELL }.orEmpty() }
    val columnCount = headerCells.size
    if (columnCount == 0) return

    val weights = remember(content, node, columnCount) {
        val maxChars = FloatArray(columnCount) { 4f }
        fun inspect(cells: List<ASTNode>) {
            cells.forEachIndexed { idx, cell ->
                if (idx < columnCount) {
                    val raw = cell.getTextInNode(content).trim()
                    val visualLen = raw.sumOf { ch -> if (ch.code > 0x2E80) 2 else 1 }.toFloat()
                    if (visualLen > maxChars[idx]) maxChars[idx] = visualLen
                }
            }
        }
        inspect(headerCells)
        rowNodes.forEach { r -> inspect(r.children.filter { it.type == CELL }) }
        maxChars.map { len -> (len + 2f).coerceIn(7f, 20f) }
    }

    val shape = RoundedCornerShape(6.dp)
    val tabularStyle = style.copy(fontFeatureSettings = "tnum")

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clip(shape)
            .border(1.dp, colors.outlineVariant, shape)
            .background(colors.surfaceContainerLowest)
            .semantics {
                collectionInfo = CollectionInfo(rowCount = rowNodes.size + 1, columnCount = columnCount)
            },
    ) {
        val minRequiredWidth = (columnCount * 76).dp
        val needsHorizontalScroll = maxWidth < minRequiredWidth
        val cellHorizontalPadding = if (maxWidth < 640.dp) 8.dp else 10.dp
        Column(
            modifier = if (needsHorizontalScroll) {
                Modifier.horizontalScroll(rememberScrollState()).width(minRequiredWidth)
            } else {
                Modifier.fillMaxWidth()
            },
        ) {
            if (headerNode != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Max)
                        .background(colors.surfaceContainerLow),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    headerCells.forEachIndexed { colIndex, cell ->
                        if (colIndex > 0) {
                            VerticalDivider(
                                thickness = 0.5.dp,
                                color = colors.outlineVariant.copy(alpha = 0.65f),
                            )
                        }
                        Box(
                            modifier = Modifier
                                .weight(weights[colIndex])
                                .fillMaxHeight()
                                .padding(horizontal = cellHorizontalPadding, vertical = 7.dp)
                                .semantics {
                                    heading()
                                    collectionItemInfo = CollectionItemInfo(
                                        rowIndex = 0, rowSpan = 1,
                                        columnIndex = colIndex, columnSpan = 1,
                                    )
                                },
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            AssistantMarkdownTableCell(
                                content = content,
                                cell = cell,
                                style = tabularStyle.copy(fontWeight = FontWeight.SemiBold),
                                math = math,
                                images = images,
                                referenceLabelGroups = referenceLabelGroups,
                            )
                        }
                    }
                }
                HorizontalDivider(thickness = 1.dp, color = colors.outlineVariant)
            }

            rowNodes.forEachIndexed { rowIdx, rowNode ->
                if (rowIdx > 0) {
                    HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant.copy(alpha = 0.65f))
                }
                val cells = rowNode.children.filter { it.type == CELL }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Max),
                    verticalAlignment = Alignment.Top,
                ) {
                    for (colIndex in 0 until columnCount) {
                        if (colIndex > 0) {
                            VerticalDivider(
                                thickness = 0.5.dp,
                                color = colors.outlineVariant.copy(alpha = 0.5f),
                            )
                        }
                        val cell = cells.getOrNull(colIndex)
                        Box(
                            modifier = Modifier
                                .weight(weights[colIndex])
                                .fillMaxHeight()
                                .padding(horizontal = cellHorizontalPadding, vertical = 6.dp)
                                .semantics {
                                    collectionItemInfo = CollectionItemInfo(
                                        rowIndex = rowIdx + 1, rowSpan = 1,
                                        columnIndex = colIndex, columnSpan = 1,
                                    )
                                },
                            contentAlignment = Alignment.TopStart,
                        ) {
                            if (cell != null) {
                                AssistantMarkdownTableCell(
                                    content = content,
                                    cell = cell,
                                    style = tabularStyle,
                                    math = math,
                                    images = images,
                                    referenceLabelGroups = referenceLabelGroups,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

internal fun pureTableCellImage(
    cell: ASTNode,
    source: String,
    images: Map<ASTNode, MarkdownImage>,
): MarkdownImage? {
    if (images.isEmpty()) return null
    var matched: MarkdownImage? = null
    for (child in cell.children) {
        val image = images[child]
        if (image != null) {
            if (matched != null) return null
            matched = image
        } else if (child.getTextInNode(source).isNotBlank()) {
            return null
        }
    }
    return matched
}

internal fun collectTableCellImages(
    cell: ASTNode,
    images: Map<ASTNode, MarkdownImage>,
): List<MarkdownImage> {
    if (images.isEmpty()) return emptyList()
    val result = mutableListOf<MarkdownImage>()
    val pending = ArrayDeque<ASTNode>()
    cell.children.asReversed().forEach(pending::addLast)
    while (pending.isNotEmpty()) {
        val node = pending.removeLast()
        val image = images[node]
        if (image != null) {
            result.add(image)
        } else {
            node.children.asReversed().forEach(pending::addLast)
        }
    }
    return result
}

@Composable
private fun AssistantMarkdownTableCell(
    content: String,
    cell: ASTNode,
    style: TextStyle,
    math: AssistantMarkdownMathContent,
    images: Map<ASTNode, MarkdownImage>,
    referenceLabelGroups: List<MarkdownImageReferenceLabelGroup>,
) {
    val items = math.inlineByHost[cell].orEmpty()
    val pureImage = remember(cell, content, images) { pureTableCellImage(cell, content, images) }
    val mixedImages = remember(cell, images, pureImage) {
        if (pureImage != null) emptyList() else collectTableCellImages(cell, images)
    }
    val hasFittingMath = items.any { it.spec in math.layouts }
    val renderText: @Composable () -> Unit = {
        MarkdownTableBasicText(
            content = content,
            cell = cell,
            style = style,
            maxLines = Int.MAX_VALUE,
            overflow = TextOverflow.Clip,
            annotatorSettings = annotatorSettings(),
        )
        SettleReferenceLabelGroups(referenceLabelGroups, cell.startOffset, cell.endOffset)
    }
    if (pureImage == null && mixedImages.isEmpty() && !hasFittingMath) {
        renderText()
    } else {
        // Rows use intrinsic height; BoxWithConstraints (subcomposition) cannot answer it.
        // The cell's weighted, padded width does not depend on the content we put inside.
        var widthPx by remember { mutableIntStateOf(0) }
        Box(Modifier.fillMaxWidth().onSizeChanged { widthPx = it.width }) {
            when {
                pureImage != null -> {
                    AssistantMarkdownImage(pureImage, inline = false, tableCellWidthPx = widthPx)
                }
                mixedImages.isNotEmpty() -> {
                    val density = LocalDensity.current
                    val cellInlineEntries: Map<String, InlineTextContent> =
                        remember(mixedImages, widthPx, style.fontSize, density) {
                            val placeholder = tableInlineImagePlaceholder(widthPx, style.fontSize, density)
                            if (placeholder == null) {
                                emptyMap()
                            } else {
                                buildMap {
                                    for (image in mixedImages) {
                                        if (image.hasInlineSlot) {
                                            put(image.id, image.inlineContent(placeholder))
                                        }
                                    }
                                }
                            }
                        }
                    CompositionLocalProvider(LocalMarkdownInlineContent provides markdownInlineContent(cellInlineEntries)) {
                        if (hasFittingMath) {
                            WithAssistantInlineMath(items, math.layouts, widthPx, renderText)
                        } else {
                            renderText()
                        }
                    }
                }
                else -> {
                    WithAssistantInlineMath(items, math.layouts, widthPx, renderText)
                }
            }
        }
    }
}

@Composable
internal fun assistantMarkdownTypography(): MarkdownTypography {
    val mono = browserMonospaceFontFamily()
    val body = MaterialTheme.typography.bodyLarge.copy(
        fontSize = 14.sp,
        lineHeight = 21.sp,
        fontWeight = FontWeight.Normal,
        letterSpacing = 0.sp,
    )
    val codeStyle = body.copy(
        fontFamily = mono,
        fontSize = 13.sp,
        lineHeight = 19.sp,
    )
    val inlineCodeStyle = body.copy(
        fontFamily = mono,
        fontSize = 13.sp,
        lineHeight = 20.sp,
    )
    val h1 = body.copy(fontSize = 18.sp, lineHeight = 25.sp, fontWeight = FontWeight.Bold)
    val h2 = body.copy(fontSize = 16.sp, lineHeight = 23.sp, fontWeight = FontWeight.SemiBold)
    val subheading = body.copy(fontSize = 15.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold)
    return markdownTypography(
        h1 = h1,
        h2 = h2,
        h3 = subheading,
        h4 = subheading,
        h5 = subheading,
        h6 = subheading,
        text = body,
        code = codeStyle,
        inlineCode = inlineCodeStyle,
        paragraph = body,
        ordered = body,
        bullet = body,
        list = body,
        table = body.copy(fontSize = 13.sp, lineHeight = 19.sp),
    )
}
