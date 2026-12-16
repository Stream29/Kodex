package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.CollectionInfo
import androidx.compose.ui.semantics.CollectionItemInfo
import androidx.compose.ui.semantics.collectionInfo
import androidx.compose.ui.semantics.collectionItemInfo
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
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
import com.mikepenz.markdown.compose.elements.MarkdownCodeFence
import com.mikepenz.markdown.compose.elements.MarkdownTableBasicText
import com.mikepenz.markdown.m3.markdownColor
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.MarkdownTypography
import com.mikepenz.markdown.model.NoOpImageTransformerImpl
import com.mikepenz.markdown.model.ReferenceLinkHandler
import com.mikepenz.markdown.model.markdownAnnotator
import com.mikepenz.markdown.model.markdownDimens
import com.mikepenz.markdown.model.markdownInlineContent
import com.mikepenz.markdown.model.markdownPadding
import com.mikepenz.markdown.utils.resolveImageAlt
import com.mikepenz.markdown.utils.resolveImageLink
import io.github.stream29.kodex.app.application.contract.resolveWorkspaceFileReference
import io.github.stream29.kodex.app.ui.browser.browserMonospaceFontFamily
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.findChildOfType
import org.intellij.markdown.ast.getTextInNode
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.flavours.gfm.GFMElementTypes.BLOCK_MATH
import org.intellij.markdown.flavours.gfm.GFMElementTypes.INLINE_MATH
import org.intellij.markdown.flavours.gfm.GFMElementTypes.HEADER
import org.intellij.markdown.flavours.gfm.GFMElementTypes.ROW
import org.intellij.markdown.flavours.gfm.GFMTokenTypes
import org.intellij.markdown.flavours.gfm.GFMTokenTypes.CELL

internal val LocalAssistantMarkdownRaw = staticCompositionLocalOf { false }
internal val LocalAssistantStreamEligibility = staticCompositionLocalOf<(Boolean?) -> Unit> { {} }
internal val LocalAssistantMarkdownCache = staticCompositionLocalOf<AssistantMarkdownCache?> { null }

private fun AnnotatedString.Builder.appendAssistantImageReference(
    source: String,
    node: ASTNode,
    links: ReferenceLinkHandler,
    linkStyles: TextLinkStyles,
    workspace: ConversationWorkspacePreview?,
) {
    val target = node.resolveImageLink(source, links)?.markdownDestination()
    val path = target?.let { reference ->
        workspace?.referenceRoot?.let { resolveWorkspaceFileReference(it, reference) }
    }
    val label = node.resolveImageAlt(source)?.takeIf { it.isNotBlank() }
        ?: (path ?: target?.substringBefore('#')?.substringBefore('?'))
            ?.let(::workspaceFileName)?.takeIf { it.isNotBlank() }
        ?: "Image"
    if (target != null && path != null && workspace != null) {
        withLink(LinkAnnotation.Clickable(target, linkStyles) { workspace.openReference(target) }) { append(label) }
    } else {
        append(label)
    }
}

private fun assistantMarkdownAnnotator(
    links: ReferenceLinkHandler,
    linkStyles: TextLinkStyles,
    workspace: ConversationWorkspacePreview?,
) = markdownAnnotator { source, node ->
    when (node.type) {
        MarkdownElementTypes.IMAGE -> {
            appendAssistantImageReference(source, node, links, linkStyles, workspace)
            true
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

internal class AssistantMarkdownUriHandler(
    private val delegate: UriHandler,
    private val workspaceReference: ((String) -> Boolean)? = null,
) : UriHandler {
    override fun openUri(uri: String) {
        val destination = uri.markdownDestination()
        if (!isSafeAssistantMarkdownUrl(destination)) {
            workspaceReference?.invoke(destination)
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
    val workspace = LocalWorkspaceConversationPreview.current
    val workspaceReference = workspace?.openReference
    val guarded = remember(delegate, workspaceReference) { AssistantMarkdownUriHandler(delegate, workspaceReference) }
    val colors = MaterialTheme.colorScheme
    CompositionLocalProvider(LocalUriHandler provides guarded) {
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
                val links = frame.markdownState.referenceLinkHandler
                val annotator = remember(links, typography.textLink, workspace) {
                    assistantMarkdownAnnotator(links, typography.textLink, workspace)
                }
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
                    components = rememberAssistantMarkdownComponents(math),
                    annotator = annotator,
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

private data class AssistantMarkdownMathItem(
    val math: AssistantMarkdownMath,
    val spec: AssistantMarkdownMathSpec,
) {
    val inlineId get() = "kodex-math-${math.startOffset}"
}

private data class AssistantMarkdownMathContent(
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

private fun AssistantMarkdownMathContent.textComponent(fallback: MarkdownComponent): MarkdownComponent = { model ->
    val textHost = model.node.findChildOfType(MarkdownTokenTypes.ATX_CONTENT)
        ?: model.node.findChildOfType(MarkdownTokenTypes.SETEXT_CONTENT)
        ?: model.node
    val items = inlineByHost[textHost].orEmpty()
    when {
        items.none { it.spec in layouts } -> fallback(model)
        else -> BoxWithConstraints {
            WithAssistantInlineMath(items, layouts, constraints.maxWidth) { fallback(model) }
        }
    }
}

@Composable
private fun rememberAssistantMarkdownComponents(math: AssistantMarkdownMathContent): MarkdownComponents {
    return remember(math) {
        markdownComponents(
            paragraph = math.textComponent(CurrentComponentsBridge.paragraph),
            image = { model ->
                val links = LocalReferenceLinkHandler.current
                val workspace = LocalWorkspaceConversationPreview.current
                Text(
                    buildAnnotatedString {
                        appendAssistantImageReference(model.content, model.node, links, model.typography.textLink, workspace)
                    },
                    style = model.typography.paragraph,
                )
            },
            heading1 = math.textComponent(CurrentComponentsBridge.heading1),
            heading2 = math.textComponent(CurrentComponentsBridge.heading2),
            heading3 = math.textComponent(CurrentComponentsBridge.heading3),
            heading4 = math.textComponent(CurrentComponentsBridge.heading4),
            heading5 = math.textComponent(CurrentComponentsBridge.heading5),
            heading6 = math.textComponent(CurrentComponentsBridge.heading6),
            setextHeading1 = math.textComponent(CurrentComponentsBridge.setextHeading1),
            setextHeading2 = math.textComponent(CurrentComponentsBridge.setextHeading2),
            codeFence = { model ->
                val cache = LocalMermaidCache.current
                val diagram = remember(model.node) { mermaidFenceSource(model.content, model.node) }
                if (diagram != null && cache != null) {
                    key(model.node.startOffset, diagram) {
                        AssistantMermaidBlock(diagram, model.typography.code, cache)
                    }
                } else {
                    MarkdownCodeFence(content = model.content, node = model.node, style = model.typography.code) { code, language, style ->
                        AssistantCodeBlockBox(code = code, language = language, style = style)
                    }
                }
            },
            codeBlock = { model ->
                MarkdownCodeBlock(content = model.content, node = model.node, style = model.typography.code) { code, language, style ->
                    AssistantCodeBlockBox(code = code, language = language, style = style)
                }
            },
            table = { model ->
                IdeaWrappingMarkdownTable(
                    content = model.content,
                    node = model.node,
                    style = model.typography.table,
                    math = math,
                )
            },
            custom = { type, model ->
                if (type == BLOCK_MATH || type == UNCLOSED_BLOCK_MATH || type == EMPTY_BLOCK_MATH) {
                    val item = math.blockByNode[model.node]
                    val layout = item?.let { math.layouts[it.spec] }
                    if (item != null && layout != null) {
                        AssistantMarkdownMathBlock(layout, item.math.source)
                    } else {
                        val source = item?.math?.source ?: remember(model.node, model.content) {
                            displayMathSource(model.content, model.node)
                        }
                        Text(source, style = model.typography.paragraph, color = MaterialTheme.colorScheme.onSurface)
                    }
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
private fun IdeaWrappingMarkdownTable(
    content: String,
    node: ASTNode,
    style: TextStyle,
    math: AssistantMarkdownMathContent,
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
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AssistantMarkdownTableCell(
    content: String,
    cell: ASTNode,
    style: TextStyle,
    math: AssistantMarkdownMathContent,
) {
    val items = math.inlineByHost[cell].orEmpty()
    val render: @Composable () -> Unit = {
        MarkdownTableBasicText(
            content = content,
            cell = cell,
            style = style,
            maxLines = Int.MAX_VALUE,
            overflow = TextOverflow.Clip,
            annotatorSettings = annotatorSettings(),
        )
    }
    if (items.none { it.spec in math.layouts }) {
        render()
    } else {
        // Rows use intrinsic height; BoxWithConstraints (subcomposition) cannot answer it.
        // The cell's weighted, padded width does not depend on the content we put inside.
        var widthPx by remember(cell) { mutableIntStateOf(0) }
        Box(Modifier.fillMaxWidth().onSizeChanged { widthPx = it.width }) {
            WithAssistantInlineMath(items, math.layouts, widthPx, render)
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
