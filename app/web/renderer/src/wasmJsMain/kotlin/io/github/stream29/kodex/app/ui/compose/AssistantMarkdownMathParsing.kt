package io.github.stream29.kodex.app.ui.compose

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.mikepenz.markdown.model.ReferenceLinkHandler
import com.mikepenz.markdown.model.ReferenceLinkHandlerImpl
import com.mikepenz.markdown.model.State
import com.mikepenz.markdown.model.StreamingMarkdownState
import com.mikepenz.markdown.utils.getUnescapedTextInNode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.findChildOfType
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.flavours.gfm.GFMTokenTypes
import org.intellij.markdown.parser.EmptyStreamingMarkdownFile
import org.intellij.markdown.parser.StreamingMarkdownFile
import org.intellij.markdown.parser.sequentialparsers.SequentialParser
import org.intellij.markdown.parser.sequentialparsers.SequentialParserManager
import org.intellij.markdown.parser.sequentialparsers.TokensCache

internal object AssistantMarkdownFlavour : GFMFlavourDescriptor() {
    // GFM 0.7.9: autolink, code, math, image, inline link, reference link, emphasis.
    // Use the public sequence instead of importing the dependency's implementation classes.
    private val parsers = super.sequentialParserManager.getParserSequence().let { gfm ->
        check(gfm.size == 7) { "Review Assistant Markdown's math stage after upgrading GFM" }
        // Code, images and inline link targets take precedence. Math still precedes shortcut
        // reference links, so TeX like \sqrt[3]{x} is not split at `[3]`.
        gfm.take(2) + gfm.subList(3, 5) + StrictMathParser + gfm.drop(5)
    }
    override val sequentialParserManager = object : SequentialParserManager() {
        override fun getParserSequence(): List<SequentialParser> = parsers
    }
}

private object StrictMathParser : SequentialParser {
    override fun parse(tokens: TokensCache, rangesToGlue: List<IntRange>): SequentialParser.ParsingResult {
        val result = SequentialParser.ParsingResultBuilder()
        displayMath(tokens, rangesToGlue)?.let { return result.withNode(it) }

        val remaining = buildList {
            for (range in rangesToGlue) {
                // Do not pair across a GFM gap (code/link/image/autolink or a quote prefix).
                val last = minOf(range.last, tokens.filteredTokens.lastIndex)
                var unclaimedStart = range.first
                var open: TokensCache.Iterator? = null
                for (index in range.first..last) {
                    val token = tokens.Iterator(index)
                    when {
                        token.isDelimiter(tokens, 1) -> {
                            val start = open
                            if (start != null && closesInline(tokens, start, token)) {
                                if (unclaimedStart < start.index) add(unclaimedStart until start.index)
                                result.withNode(SequentialParser.Node(start.index..index + 1, GFMElementTypes.INLINE_MATH))
                                unclaimedStart = index + 1
                                open = null
                            } else {
                                // An invalid closer can open the next pair; don't search past it.
                                open = token.takeIf { !tokens.getRawCharAt(it.end).isWhitespace() }
                            }
                        }
                        token.type == MarkdownTokenTypes.EOL || token.type == GFMTokenTypes.DOLLAR -> open = null
                    }
                }
                if (unclaimedStart <= last) add(unclaimedStart..last)
            }
        }
        return result.withFurtherProcessing(remaining)
    }

    private fun closesInline(tokens: TokensCache, open: TokensCache.Iterator, close: TokensCache.Iterator): Boolean =
        open.end < close.start &&
            !tokens.getRawCharAt(close.start - 1).isWhitespace() &&
            tokens.getRawCharAt(close.end) !in '0'..'9' &&
            (open.end until close.start).none { tokens.originalText[it].isLineBreak() }

    private fun displayMath(
        tokens: TokensCache,
        ranges: List<IntRange>,
    ): SequentialParser.Node? {
        val start = tokens.RangesListIterator(ranges)
        if (!start.isDelimiter(tokens, 2) || start.index != 0) return null
        val openLineEnd = tokens.originalTextRange.firstLineBreak(tokens.originalText, start.end) ?: return null
        if (!(start.end until openLineEnd).isHorizontalSpace(tokens.originalText)) return null

        var previous = start
        var candidate = start.advance()
        while (candidate.type != null) {
            // GFM excludes quote tokens from its inline ranges, but nothing else may have a
            // higher-priority claim on this paragraph if the whole paragraph is display math.
            if ((previous.index + 1 until candidate.index).any {
                    tokens.filteredTokens[it].type != MarkdownTokenTypes.BLOCK_QUOTE
                }
            ) return null
            if (candidate.isDelimiter(tokens, 2)) {
                if (candidate.index != tokens.filteredTokens.lastIndex) return null
                val lineStart = tokens.originalTextRange.lineStart(tokens.originalText, candidate.start)
                if (lineStart <= openLineEnd ||
                    !(lineStart until candidate.start).all {
                        tokens.originalText[it].let { ch -> ch == '>' || ch.isHorizontalSpace() }
                    } ||
                    !(candidate.end..tokens.originalTextRange.last).isHorizontalSpace(tokens.originalText) ||
                    (openLineEnd until lineStart).none { !tokens.originalText[it].isWhitespace() && tokens.originalText[it] != '>' }
                ) return null
                return SequentialParser.Node(start.index..candidate.index + 1, GFMElementTypes.BLOCK_MATH)
            }
            previous = candidate
            candidate = candidate.advance()
        }
        return null
    }

    private fun TokensCache.Iterator.isDelimiter(tokens: TokensCache, width: Int): Boolean =
        type == GFMTokenTypes.DOLLAR && length == width &&
            tokens.getRawCharAt(start - 1) != '$' && tokens.getRawCharAt(end) != '$' &&
            !tokens.originalText.isEscaped(start, tokens.originalTextRange.first)
}

private fun CharSequence.isEscaped(offset: Int, lowerBound: Int): Boolean {
    var index = offset - 1
    while (index >= lowerBound && this[index] == '\\') index--
    return (offset - index - 1) % 2 == 1
}

private fun Char.isLineBreak() = this == '\n' || this == '\r'
private fun Char.isHorizontalSpace() = this == ' ' || this == '\t'
private fun IntRange.isHorizontalSpace(text: CharSequence) = all { text[it].isHorizontalSpace() }
private fun IntRange.firstLineBreak(text: CharSequence, start: Int) =
    (start..last).firstOrNull { text[it].isLineBreak() }
private fun IntRange.lineStart(text: CharSequence, offset: Int): Int {
    var start = offset
    while (start > first && !text[start - 1].isLineBreak()) start--
    return start
}

internal enum class AssistantMarkdownMathMode { Inline, Block }

internal class AssistantMarkdownMath(
    val node: ASTNode,
    val host: ASTNode,
    val mode: AssistantMarkdownMathMode,
    val source: String,
    val tex: String,
) {
    val startOffset: Int get() = node.startOffset
    val endOffset: Int get() = node.endOffset
}

/** Only [append] mutates the parser after seeding. Consumers render immutable committed frames. */
internal class AssistantMarkdownFrames private constructor(
    val revision: Int,
    initialSource: String,
    initialSnapshot: StreamingMarkdownState.Snapshot,
    private val appendChunk: suspend (String) -> StreamingMarkdownState.Snapshot,
) {
    constructor(revision: Int, markdown: StreamingMarkdownState) :
        this(revision, "", StreamingMarkdownState.Snapshot(emptyList(), emptyList()), markdown::append)

    private val mutex = Mutex()
    private val index = AssistantMarkdownFrameIndex(revision)
    private var committed by mutableStateOf(index.frame(initialSource, initialSnapshot))
    private var failedSource by mutableStateOf<String?>(null)

    fun frameFor(value: String): AssistantMarkdownFrame? =
        committed.takeIf { failedSource == null && value.startsWith(it.source) }

    /** False means the caller must build a fresh parsing revision; never append a replacement. */
    suspend fun append(value: String): Boolean = mutex.withLock {
        val failed = failedSource
        if (failed != null) return@withLock value == failed
        val prefix = committed.source
        if (!value.startsWith(prefix)) return@withLock false
        if (value == prefix) return@withLock true
        try {
            val snapshot = appendChunk(value.substring(prefix.length))
            committed = index.frame(value, snapshot)
        } catch (cancelled: CancellationException) {
            failedSource = value
            throw cancelled
        } catch (_: Exception) {
            // The streaming buffer may already contain the chunk; retry only with a new revision.
            failedSource = value
        }
        true
    }

    companion object {
        fun start(value: String, revision: Int): AssistantMarkdownFrames {
            val file = EmptyStreamingMarkdownFile(AssistantMarkdownFlavour)
            return AssistantMarkdownFrames(revision, value, file.appendSnapshot(value)) { file.appendSnapshot(it) }
        }
    }
}

/** Parse a complete, already-available document synchronously for its first measured frame. */
internal fun parseAssistantMarkdown(value: String, revision: Int = 0): AssistantMarkdownFrame {
    val file = EmptyStreamingMarkdownFile(AssistantMarkdownFlavour)
    return AssistantMarkdownFrameIndex(revision).frame(value, file.appendSnapshot(value))
}

internal inline fun <T> parseAssistantMarkdownOrNull(parse: () -> T): T? = try {
    parse()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}

private fun StreamingMarkdownFile.appendSnapshot(chunk: String): StreamingMarkdownState.Snapshot {
    append(chunk)
    return StreamingMarkdownState.Snapshot(stableChildren.toList(), unstableTail.toList())
}

private class AssistantMarkdownFrameIndex(private val revision: Int) {
    private val stableMath = mutableListOf<AssistantMarkdownMath>()
    private val stableLinks = linkedMapOf<String, String?>()
    private var indexedStableBlocks = 0

    fun frame(source: String, snapshot: StreamingMarkdownState.Snapshot): AssistantMarkdownFrame {
        while (indexedStableBlocks < snapshot.stableAst.size) {
            val block = snapshot.stableAst[indexedStableBlocks++]
            collectMath(block, source, stableMath)
            collectReferenceLinks(block, source, stableLinks)
        }
        val math = buildList {
            addAll(stableMath)
            snapshot.unstableAstTail.forEach { collectMath(it, source, this) }
        }
        val links = stableLinks.toMutableMap()
        snapshot.unstableAstTail.forEach { collectReferenceLinks(it, source, links) }
        val handler = ReferenceLinkHandlerImpl()
        links.forEach { (label, destination) -> handler.store(label, destination) }
        return AssistantMarkdownFrame(revision, source, snapshot, math, handler)
    }
}

private fun collectReferenceLinks(root: ASTNode, source: String, links: MutableMap<String, String?>) {
    // Match the renderer's private 0.45.0 lookup, including inline labels and autolinks.
    // Keep a separate handler for each frame: an unstable definition may change or disappear.
    val pending = ArrayDeque<ASTNode>()
    pending.add(root)
    while (pending.isNotEmpty()) {
        val node = pending.removeLast()
        when (node.type) {
            MarkdownElementTypes.AUTOLINK -> {
                val label = (node.children.firstOrNull { it.type.name == MarkdownElementTypes.AUTOLINK.name } ?: node)
                    .getUnescapedTextInNode(source)
                links[label] = label
            }

            MarkdownElementTypes.LINK_DEFINITION, MarkdownElementTypes.INLINE_LINK -> {
                val labelType = if (node.type == MarkdownElementTypes.LINK_DEFINITION) MarkdownElementTypes.LINK_LABEL
                    else MarkdownElementTypes.LINK_TEXT
                val label = node.findChildOfType(labelType)?.getUnescapedTextInNode(source)
                if (label != null) {
                    links[label] = node.findChildOfType(MarkdownElementTypes.LINK_DESTINATION)
                        ?.getUnescapedTextInNode(source)
                }
            }
        }
        node.children.asReversed().forEach(pending::addLast)
    }
}

internal class AssistantMarkdownCache {
    private var generation: Long? = null
    private var characters = 0
    private val entries = mutableListOf<Pair<String, AssistantMarkdownFrame>>()

    fun retainGeneration(value: Long) {
        if (generation != value) {
            generation = value
            entries.clear()
            characters = 0
        }
    }

    fun get(value: String): AssistantMarkdownFrame {
        entries.indexOfFirst { it.first == value }.takeIf { it >= 0 }?.let { index ->
            val entry = entries.removeAt(index)
            entries.add(entry)
            return entry.second
        }
        val parsed = parseAssistantMarkdown(value)
        if (value.length <= 1_000_000) {
            entries.add(value to parsed)
            characters += value.length
            while (entries.size > 128 || characters > 2_000_000) {
                characters -= entries.removeAt(0).first.length
            }
        }
        return parsed
    }
}

internal class AssistantMarkdownFrame(
    val revision: Int,
    val source: String,
    val snapshot: StreamingMarkdownState.Snapshot,
    val math: List<AssistantMarkdownMath>,
    referenceLinks: ReferenceLinkHandler,
) {
    val markdownState = State.Success(
        node = object : ASTNode {
            override val type = MarkdownElementTypes.MARKDOWN_FILE
            override val startOffset = 0
            override val endOffset = source.length
            override val parent: ASTNode? = null
            // Do not build a CompositeASTNode, which would reparent shared stable nodes.
            override val children = snapshot.stableAst + snapshot.unstableAstTail
        },
        content = source,
        linksLookedUp = true,
        referenceLinkHandler = referenceLinks,
    )

    fun inlineMath(node: ASTNode): AssistantMarkdownMath? =
        mathAt(node.startOffset)?.takeIf { it.mode == AssistantMarkdownMathMode.Inline && it.node === node }

    fun blockMath(paragraph: ASTNode): AssistantMarkdownMath? {
        val first = paragraph.children.firstOrNull { it.type == GFMElementTypes.BLOCK_MATH } ?: return null
        return mathAt(first.startOffset)?.takeIf { it.mode == AssistantMarkdownMathMode.Block && it.host === paragraph }
    }

    private fun mathAt(start: Int): AssistantMarkdownMath? =
        math.binarySearchBy(start) { it.startOffset }.let { math.getOrNull(it) }
}

private fun collectMath(root: ASTNode, source: String, result: MutableList<AssistantMarkdownMath>) {
    val pending = ArrayDeque<Pair<ASTNode, ASTNode?>>()
    pending.add(root to null)
    while (pending.isNotEmpty()) {
        val (node, host) = pending.removeLast()
        when (node.type) {
            MarkdownElementTypes.CODE_SPAN, MarkdownElementTypes.CODE_BLOCK, MarkdownElementTypes.CODE_FENCE,
            MarkdownElementTypes.IMAGE, MarkdownElementTypes.INLINE_LINK, MarkdownElementTypes.AUTOLINK,
            MarkdownElementTypes.FULL_REFERENCE_LINK, MarkdownElementTypes.SHORT_REFERENCE_LINK -> Unit

            GFMElementTypes.INLINE_MATH, GFMElementTypes.BLOCK_MATH -> {
                if (host != null) extractMath(source, node, host)?.let(result::add)
            }

            else -> {
                val nextHost = when (node.type) {
                    MarkdownElementTypes.PARAGRAPH, MarkdownTokenTypes.ATX_CONTENT,
                    MarkdownTokenTypes.SETEXT_CONTENT, GFMTokenTypes.CELL -> node
                    else -> host
                }
                node.children.asReversed().forEach { pending.add(it to nextHost) }
            }
        }
    }
}

private fun extractMath(text: String, node: ASTNode, host: ASTNode): AssistantMarkdownMath? {
    val start = node.startOffset
    val end = node.endOffset
    if (start < 0 || end > text.length || start >= end) return null
    val inline = node.type == GFMElementTypes.INLINE_MATH
    val tex = if (inline) {
        if (end - start < 3) return null
        text.substring(start + 1, end - 1)
    } else {
        if (host.type != MarkdownElementTypes.PARAGRAPH || node.parent !== host ||
            host.children.any { it !== node && !text.substring(it.startOffset, it.endOffset).isBlank() }
        ) return null
        extractBlockBody(text, node) ?: return null
    }
    if (tex.isBlank()) return null
    return AssistantMarkdownMath(
        node = node,
        host = host,
        mode = if (inline) AssistantMarkdownMathMode.Inline else AssistantMarkdownMathMode.Block,
        source = text.substring(start, end),
        tex = tex,
    )
}

private fun extractBlockBody(text: String, node: ASTNode): String? {
    val span = node.startOffset until node.endOffset
    val openBreak = span.firstLineBreak(text, node.startOffset + 2) ?: return null
    val bodyStart = text.afterLineBreak(openBreak)
    val closeLine = span.lineStart(text, node.endOffset - 2)
    if (closeLine <= bodyStart) return null
    val bodyEnd = closeLine - if (text[closeLine - 1] == '\n' && text[closeLine - 2] == '\r') 2 else 1

    val quoteDepth = generateSequence(node.parent) { it.parent }.count { it.type == MarkdownElementTypes.BLOCK_QUOTE }
    if (quoteDepth == 0) return text.substring(bodyStart, bodyEnd)
    // Strip exactly the enclosing quote markers, not a leading '>' that belongs to the TeX.
    // If a continuation doesn't carry the expected markers, leave the whole occurrence raw.
    fun afterQuotePrefix(line: Int, end: Int): Int? {
        var content = line
        repeat(quoteDepth) {
            while (content < end && text[content].isHorizontalSpace()) content++
            if (content >= end || text[content++] != '>') return null
            if (content < end && text[content].isHorizontalSpace()) content++
        }
        return content
    }
    val close = node.endOffset - 2
    val closePrefixEnd = afterQuotePrefix(closeLine, close) ?: return null
    if (!(closePrefixEnd until close).isHorizontalSpace(text)) return null
    return buildString {
        var line = bodyStart
        while (line <= bodyEnd) {
            val nextBreak = (line until bodyEnd).firstLineBreak(text, line) ?: bodyEnd
            val content = afterQuotePrefix(line, nextBreak) ?: return null
            append(text, content, nextBreak)
            if (nextBreak == bodyEnd) break
            val nextLine = text.afterLineBreak(nextBreak)
            append(text, nextBreak, nextLine)
            line = nextLine
        }
    }
}

private fun String.afterLineBreak(offset: Int) =
    if (this[offset] == '\r' && getOrNull(offset + 1) == '\n') offset + 2 else offset + 1
