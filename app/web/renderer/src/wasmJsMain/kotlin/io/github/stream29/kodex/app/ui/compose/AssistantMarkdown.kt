package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import com.mikepenz.markdown.compose.components.MarkdownComponents
import com.mikepenz.markdown.compose.components.markdownComponents
import com.mikepenz.markdown.compose.elements.MarkdownCodeBackground
import com.mikepenz.markdown.compose.elements.MarkdownCodeBlock
import com.mikepenz.markdown.compose.elements.MarkdownCodeFence
import com.mikepenz.markdown.compose.elements.MarkdownTableBasicText
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.m3.markdownColor
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.MarkdownTypography
import com.mikepenz.markdown.model.NoOpImageTransformerImpl
import com.mikepenz.markdown.model.markdownDimens
import com.mikepenz.markdown.model.markdownPadding
import com.mikepenz.markdown.model.rememberStreamingMarkdownState
import io.github.stream29.kodex.app.ui.browser.browserMonospaceFontFamily
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.findChildOfType
import org.intellij.markdown.ast.getTextInNode
import org.intellij.markdown.flavours.gfm.GFMElementTypes.HEADER
import org.intellij.markdown.flavours.gfm.GFMElementTypes.ROW
import org.intellij.markdown.flavours.gfm.GFMTokenTypes.CELL

internal val LocalAssistantMarkdownRaw = staticCompositionLocalOf { false }
internal val LocalAssistantStreamEligibility = staticCompositionLocalOf<(Boolean?) -> Unit> { {} }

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

internal class AssistantMarkdownUriHandler(private val delegate: UriHandler) : UriHandler {
    override fun openUri(uri: String) {
        if (!isSafeAssistantMarkdownUrl(uri)) return
        try {
            delegate.openUri(uri)
        } catch (_: Throwable) {
            // This synchronous click has no owned wait; prevent upstream from logging the URL.
        }
    }
}

@Composable
internal fun AssistantMarkdownText(value: String) {
    var revision by remember { mutableIntStateOf(0) }
    val markdown = key(revision) { rememberStreamingMarkdownState() }
    LaunchedEffect(value, markdown) {
        val current = markdown.content.toString()
        if (!value.startsWith(current)) {
            revision++
        } else if (value.length > current.length) {
            markdown.append(value.substring(current.length))
        }
    }
    val delegate = LocalUriHandler.current
    val guarded = remember(delegate) { AssistantMarkdownUriHandler(delegate) }
    val colors = MaterialTheme.colorScheme
    CompositionLocalProvider(LocalUriHandler provides guarded) {
        SelectionContainer {
            if (LocalAssistantMarkdownRaw.current || !value.startsWith(markdown.content.toString())) {
                Text(
                    value,
                    Modifier.fillMaxWidth(),
                    style = MaterialTheme.typography.bodyLarge,
                    color = colors.onSurface,
                )
            } else {
                Markdown(
                    streamingMarkdownState = markdown,
                    colors = markdownColor(
                        text = colors.onSurface,
                        codeBackground = colors.surfaceContainer,
                        inlineCodeBackground = colors.surfaceContainerHighest,
                        dividerColor = colors.outlineVariant.copy(alpha = HistoryGuideLineAlpha),
                        tableBackground = colors.surfaceContainerLowest,
                    ),
                    typography = assistantMarkdownTypography(),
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
                    components = rememberAssistantMarkdownComponents(),
                    modifier = Modifier.fillMaxWidth(),
                    imageTransformer = NoOpImageTransformerImpl(),
                )
            }
        }
    }
}

@Composable
private fun rememberAssistantMarkdownComponents(): MarkdownComponents {
    val colors = MaterialTheme.colorScheme
    return remember(colors) {
        markdownComponents(
            codeFence = { model ->
                MarkdownCodeFence(content = model.content, node = model.node, style = model.typography.code) { code, language, style ->
                    AssistantCodeBlockBox(code = code, language = language, style = style)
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
                )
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
        Text(
            text = code,
            style = style,
            color = colors.onSurface,
            softWrap = false,
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 9.dp),
        )
    }
}

@Composable
private fun IdeaWrappingMarkdownTable(
    content: String,
    node: ASTNode,
    style: TextStyle,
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
    val annotator = annotatorSettings()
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
                            MarkdownTableBasicText(
                                content = content,
                                cell = cell,
                                style = tabularStyle.copy(fontWeight = FontWeight.SemiBold),
                                maxLines = Int.MAX_VALUE,
                                overflow = TextOverflow.Clip,
                                annotatorSettings = annotator,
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
                                MarkdownTableBasicText(
                                    content = content,
                                    cell = cell,
                                    style = tabularStyle,
                                    maxLines = Int.MAX_VALUE,
                                    overflow = TextOverflow.Clip,
                                    annotatorSettings = annotator,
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
