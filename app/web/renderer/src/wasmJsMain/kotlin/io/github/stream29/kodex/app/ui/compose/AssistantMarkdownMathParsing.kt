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
import org.intellij.markdown.IElementType
import org.intellij.markdown.MarkdownElementType
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.findChildOfType
import org.intellij.markdown.ast.getTextInNode
import org.intellij.markdown.flavours.commonmark.CommonMarkMarkerProcessor
import org.intellij.markdown.flavours.gfm.GFMConstraints
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.flavours.gfm.GFMTokenTypes
import org.intellij.markdown.flavours.gfm.alert.GitHubAlertMarkerProvider
import org.intellij.markdown.flavours.gfm.table.GitHubTableMarkerProvider
import org.intellij.markdown.lexer.GeneratedLexer
import org.intellij.markdown.lexer.MarkdownLexer
import org.intellij.markdown.parser.CancellationToken
import org.intellij.markdown.parser.LookaheadText
import org.intellij.markdown.parser.MarkdownParser
import org.intellij.markdown.parser.MarkerProcessor
import org.intellij.markdown.parser.MarkerProcessorFactory
import org.intellij.markdown.parser.ProductionHolder
import org.intellij.markdown.parser.constraints.MarkdownConstraints
import org.intellij.markdown.parser.constraints.applyToNextLineAndAddModifiers
import org.intellij.markdown.parser.constraints.extendsPrev
import org.intellij.markdown.parser.constraints.getCharsEaten
import org.intellij.markdown.parser.markerblocks.MarkerBlock
import org.intellij.markdown.parser.markerblocks.MarkerBlock.ClosingAction
import org.intellij.markdown.parser.markerblocks.MarkerBlock.ProcessingResult
import org.intellij.markdown.parser.markerblocks.MarkerBlockImpl
import org.intellij.markdown.parser.markerblocks.MarkerBlockProvider
import org.intellij.markdown.parser.markerblocks.providers.CodeFenceProvider
import org.intellij.markdown.parser.sequentialparsers.SequentialParser
import org.intellij.markdown.parser.sequentialparsers.SequentialParserManager
import org.intellij.markdown.parser.sequentialparsers.TokensCache

internal val INLINE_MATH_PAREN_OPEN = IElementType("INLINE_MATH_PAREN_OPEN")
internal val INLINE_MATH_PAREN_CLOSE = IElementType("INLINE_MATH_PAREN_CLOSE")
internal val RAW_INLINE_MATH_PARENS = IElementType("RAW_INLINE_MATH_PARENS")
internal val UNCLOSED_BLOCK_MATH = MarkdownElementType("UNCLOSED_BLOCK_MATH")
internal val EMPTY_BLOCK_MATH = MarkdownElementType("EMPTY_BLOCK_MATH")
private val DISPLAY_MATH_LINE = MarkdownElementType("DISPLAY_MATH_LINE", isToken = true)

internal object AssistantMarkdownFlavour : GFMFlavourDescriptor() {
    override val markerProcessorFactory = object : MarkerProcessorFactory {
        override fun createMarkerProcessor(productionHolder: ProductionHolder): MarkerProcessor<*> =
            AssistantMarkdownMarkerProcessor(productionHolder)
    }

    override fun createInlinesLexer(): MarkdownLexer = MarkdownLexer(MathParenLexer(super.createInlinesLexer()))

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

private class AssistantMarkdownMarkerProcessor(productionHolder: ProductionHolder) :
    CommonMarkMarkerProcessor(productionHolder, GFMConstraints.BASE) {
    private val providers = buildList<MarkerBlockProvider<MarkerProcessor.StateInfo>> {
        val alert = GitHubAlertMarkerProvider()
        val table = GitHubTableMarkerProvider()
        val fence = AssistantCodeFenceProvider()
        add(alert)
        val base = super.getMarkerBlockProviders()
        val fenceIndex = base.indexOfFirst { it is CodeFenceProvider }
        check(fenceIndex >= 0 && base.indexOfLast { it is CodeFenceProvider } == fenceIndex) {
            "Review code fence and display math precedence after upgrading CommonMark"
        }
        val common = base.map { if (it is CodeFenceProvider) fence else it }
        addAll(common.take(fenceIndex + 1))
        add(DisplayMathBlockProvider(common + table))
        addAll(common.drop(fenceIndex + 1))
        add(table)
    }

    override fun getMarkerBlockProviders(): List<MarkerBlockProvider<MarkerProcessor.StateInfo>> = providers

    // Match GFMMarkerProcessor's checkbox tokens, delegating all ordinary prefixes to CommonMark.
    override fun populateConstraintsTokens(
        pos: LookaheadText.Position,
        constraints: MarkdownConstraints,
        productionHolder: ProductionHolder,
    ) {
        if (stateInfo.lastBlock is AssistantCodeFenceMarkerBlock) return
        val line = pos.currentLine
        val checkbox = if (constraints is GFMConstraints && constraints.hasCheckbox()) {
            line.indexOf('[', pos.offsetInCurrentLine)
        } else -1
        if (checkbox < 0) {
            super.populateConstraintsTokens(pos, constraints, productionHolder)
            return
        }
        val type = when (constraints.types.lastOrNull()) {
            '>' -> MarkdownTokenTypes.BLOCK_QUOTE
            '.', ')' -> MarkdownTokenTypes.LIST_NUMBER
            else -> MarkdownTokenTypes.LIST_BULLET
        }
        val lineStart = pos.offset - pos.offsetInCurrentLine
        val middle = lineStart + checkbox
        val end = minOf(lineStart + constraints.getCharsEaten(line), pos.nextLineOrEofOffset)
        productionHolder.addProduction(
            listOf(
                SequentialParser.Node(pos.offset..middle, type),
                SequentialParser.Node(middle..end, GFMTokenTypes.CHECK_BOX),
            ),
        )
    }
}

private class AssistantCodeFenceProvider : CodeFenceProvider() {
    override fun createMarkerBlocks(
        pos: LookaheadText.Position,
        productionHolder: ProductionHolder,
        stateInfo: MarkerProcessor.StateInfo,
    ): List<MarkerBlock> {
        val opening = obtainFenceOpeningInfo(pos, stateInfo.currentConstraints) ?: return emptyList()
        val end = pos.nextLineOrEofOffset
        val infoStart = end - opening.info.length
        productionHolder.addProduction(
            listOf(SequentialParser.Node(pos.offset..infoStart, MarkdownTokenTypes.CODE_FENCE_START)),
        )
        if (opening.info.isNotEmpty()) {
            productionHolder.addProduction(
                listOf(SequentialParser.Node(infoStart..end, MarkdownTokenTypes.FENCE_LANG)),
            )
        }
        return listOf(
            AssistantCodeFenceMarkerBlock(stateInfo.currentConstraints, productionHolder, opening.delimiter),
        )
    }
}

private class AssistantCodeFenceMarkerBlock(
    constraints: MarkdownConstraints,
    private val productionHolder: ProductionHolder,
    private val delimiter: String,
) : MarkerBlockImpl(constraints, productionHolder.mark()) {
    override fun allowsSubBlocks(): Boolean = false
    override fun isInterestingOffset(pos: LookaheadText.Position): Boolean = true
    override fun calcNextInterestingOffset(pos: LookaheadText.Position): Int = pos.nextLineOrEofOffset
    override fun getDefaultAction(): ClosingAction = ClosingAction.DONE
    override fun getDefaultNodeType(): IElementType = MarkdownElementTypes.CODE_FENCE

    override fun doProcessToken(
        pos: LookaheadText.Position,
        currentConstraints: MarkdownConstraints,
    ): ProcessingResult {
        if (pos.offsetInCurrentLine != -1) return ProcessingResult.CANCEL
        val next = constraints.applyToNextLine(pos)
        if (!next.extendsPrev(constraints)) return ProcessingResult.DEFAULT
        val line = pos.currentLine
        val prefix = next.getCharsEaten(line)
        val start = pos.offset + 1
        val end = pos.nextLineOrEofOffset
        if (isClosingLine(line, prefix, pos.nextLineOffset != null)) {
            productionHolder.addProduction(
                listOf(SequentialParser.Node(start..end, MarkdownTokenTypes.CODE_FENCE_END)),
            )
            scheduleProcessingResult(end, ProcessingResult.DEFAULT)
        } else {
            val contentStart = start + prefix
            if (contentStart < end) {
                productionHolder.addProduction(
                    listOf(SequentialParser.Node(contentStart..end, MarkdownTokenTypes.CODE_FENCE_CONTENT)),
                )
            }
        }
        return ProcessingResult.CANCEL
    }

    private fun isClosingLine(line: CharSequence, prefix: Int, hasNextLine: Boolean): Boolean {
        val matchEnd = if (hasNextLine && line.lastOrNull() == '\r') line.length - 1 else line.length
        val start = MarkerBlockProvider.passSmallIndent(line, prefix)
        val fenceChar = delimiter[0]
        var index = start
        while (index < matchEnd && line[index] == fenceChar) index++
        if (index - start < delimiter.length) return false
        while (index < matchEnd && line[index].isHorizontalSpace()) index++
        return index == matchEnd
    }
}

private enum class DisplayMathDelimiter(val open: String, val close: String) {
    Dollars("$$", "$$"),
    Brackets("\\[", "\\]");

    fun matches(line: CharSequence, index: Int, start: Int, text: String): Boolean =
        index >= start && line.startsWith(text, index) && !line.isEscaped(index, start) &&
            (this != Dollars || (line.getOrNull(index - 1) != '$' && line.getOrNull(index + text.length) != '$'))
}

private class DisplayMathBlockProvider(
    private val paragraphProviders: List<MarkerBlockProvider<MarkerProcessor.StateInfo>>,
) : MarkerBlockProvider<MarkerProcessor.StateInfo> {
    override fun createMarkerBlocks(
        pos: LookaheadText.Position,
        productionHolder: ProductionHolder,
        stateInfo: MarkerProcessor.StateInfo,
    ): List<MarkerBlock> {
        val constraints = stateInfo.currentConstraints
        val opening = openingAt(pos, constraints) ?: return emptyList()
        return listOf(DisplayMathMarkerBlock(constraints, productionHolder, pos, opening))
    }

    override fun interruptsParagraph(pos: LookaheadText.Position, constraints: MarkdownConstraints): Boolean =
        openingAt(pos, constraints) != null

    private fun openingAt(pos: LookaheadText.Position, constraints: MarkdownConstraints): DisplayMathOpening? {
        if (!MarkerBlockProvider.isStartOfLineWithConstraints(pos, constraints)) return null
        val line = pos.currentLine
        val start = MarkerBlockProvider.passSmallIndent(line, pos.offsetInCurrentLine)
        val delimiter = DisplayMathDelimiter.entries.firstOrNull { it.matches(line, start, start, it.open) } ?: return null
        val body = start + delimiter.open.length
        val end = line.mathLineEnd()
        if (end == body) return DisplayMathOpening(delimiter)
        val close = end - delimiter.close.length
        if (delimiter.matches(line, close, body, delimiter.close)) {
            if (!line.hasMathContent(body, close)) return null
            return DisplayMathOpening(delimiter, pos.nextLineOrEofOffset)
        }

        var next = pos.nextLinePosition()
        var previous = constraints
        while (next != null) {
            val nextConstraints = previous.applyToNextLineAndAddModifiers(next)
            // A quote marker or a new item is not TeX in this provisional, paragraph-shaped form.
            if (!nextConstraints.extendsPrev(constraints) || nextConstraints.types.size != constraints.types.size) break
            val nextLine = next.currentLine
            val prefix = nextConstraints.getCharsEaten(nextLine)
            val lineEnd = nextLine.mathLineEnd()
            if (prefix >= lineEnd) break
            val nextContent = next.nextPosition(1 + prefix) ?: break
            if (paragraphProviders.any { it.interruptsParagraph(nextContent, nextConstraints) }) break
            val nextStart = MarkerBlockProvider.passSmallIndent(nextLine, prefix)
            // A new opening line must not be stolen by an earlier unmatched opener.
            if (DisplayMathDelimiter.entries.any { candidate ->
                    candidate.matches(nextLine, nextStart, prefix, candidate.open) &&
                        (candidate != delimiter || candidate != DisplayMathDelimiter.Dollars ||
                            nextStart + candidate.open.length < lineEnd)
                }
            ) break
            if (delimiter.matches(nextLine, lineEnd - delimiter.close.length, prefix, delimiter.close)) {
                return DisplayMathOpening(delimiter, next.nextLineOrEofOffset)
            }
            previous = nextConstraints
            next = next.nextLinePosition()
        }
        return null
    }
}

/** A null closing offset means a standalone opening line, whose body may contain blank lines. */
private class DisplayMathOpening(val delimiter: DisplayMathDelimiter, val closingOffset: Int? = null)

private class DisplayMathMarkerBlock(
    constraints: MarkdownConstraints,
    private val productionHolder: ProductionHolder,
    openingPosition: LookaheadText.Position,
    private val opening: DisplayMathOpening,
) : MarkerBlockImpl(constraints, productionHolder.mark()) {
    private var closed = opening.closingOffset == openingPosition.nextLineOrEofOffset
    private var hasContent = opening.closingOffset != null

    init {
        emitLine(openingPosition.offset, openingPosition.nextLineOrEofOffset)
    }

    override fun allowsSubBlocks(): Boolean = false
    override fun isInterestingOffset(pos: LookaheadText.Position): Boolean = true
    override fun calcNextInterestingOffset(pos: LookaheadText.Position): Int = pos.nextLineOrEofOffset
    override fun getDefaultAction(): ClosingAction = ClosingAction.DONE
    override fun getDefaultNodeType(): IElementType = when {
        !closed -> UNCLOSED_BLOCK_MATH
        !hasContent -> EMPTY_BLOCK_MATH
        else -> GFMElementTypes.BLOCK_MATH
    }

    override fun doProcessToken(
        pos: LookaheadText.Position,
        currentConstraints: MarkdownConstraints,
    ): ProcessingResult {
        if (closed) return ProcessingResult.DEFAULT
        if (pos.offsetInCurrentLine != -1) return ProcessingResult.CANCEL
        val nextConstraints = constraints.applyToNextLine(pos)
        if (!nextConstraints.extendsPrev(constraints)) return ProcessingResult.DEFAULT
        val line = pos.currentLine
        val start = nextConstraints.getCharsEaten(line)
        val end = pos.nextLineOrEofOffset
        emitLine(pos.offset + 1 + start, end)
        val delimiter = opening.delimiter
        val close = MarkerBlockProvider.passSmallIndent(line, start)
        closed = if (opening.closingOffset != null) opening.closingOffset == end else
            delimiter.matches(line, close, start, delimiter.close) && close + delimiter.close.length == line.mathLineEnd()
        if (!closed && line.hasMathContent(start, line.length)) {
            hasContent = true
        }
        return ProcessingResult.CANCEL
    }

    private fun emitLine(start: Int, end: Int) {
        if (start < end) productionHolder.addProduction(listOf(SequentialParser.Node(start..end, DISPLAY_MATH_LINE)))
    }
}

private fun CharSequence.mathLineEnd(): Int {
    var end = if (lastOrNull() == '\r') length - 1 else length
    while (end > 0 && this[end - 1].isHorizontalSpace()) end--
    return end
}

private fun CharSequence.hasMathContent(start: Int, end: Int): Boolean =
    (start until end).any { !this[it].isWhitespace() }

private class MathParenLexer(private val upstream: MarkdownLexer) : GeneratedLexer {
    private var buffer: CharSequence = ""
    private var lowerBound = 0
    private var cursor = 0
    private var scanFrom = 0
    override var tokenStart = 0
        private set
    override var tokenEnd = 0
        private set
    override val state: Int get() = upstream.state

    override fun reset(buffer: CharSequence, start: Int, end: Int, initialState: Int) {
        this.buffer = buffer
        lowerBound = start
        upstream.start(buffer, start, end, initialState)
        cursor = start
        scanFrom = start
        tokenStart = start
        tokenEnd = start
    }

    override fun advance(): IElementType? {
        val type = upstream.type ?: return null
        val end = upstream.tokenEnd
        tokenStart = cursor
        if (type == MarkdownTokenTypes.TEXT) {
            while (scanFrom + 1 < end) {
                val index = scanFrom
                val paren = when (buffer[index + 1]) {
                    '(' -> INLINE_MATH_PAREN_OPEN
                    ')' -> INLINE_MATH_PAREN_CLOSE
                    else -> null
                }
                if (paren != null && buffer[index] == '\\' && !buffer.isEscaped(index, lowerBound)) {
                    if (index > cursor) {
                        tokenEnd = index
                        cursor = index
                        return type
                    }
                    finish(index + 2, end)
                    return paren
                }
                scanFrom++
            }
        }
        finish(end, end)
        return type
    }

    private fun finish(offset: Int, end: Int) {
        tokenEnd = offset
        if (offset == end) upstream.advance()
        cursor = offset
        scanFrom = offset
    }
}

private object StrictMathParser : SequentialParser {
    override fun parse(tokens: TokensCache, rangesToGlue: List<IntRange>): SequentialParser.ParsingResult {
        val result = SequentialParser.ParsingResultBuilder()
        val remaining = buildList {
            for (range in rangesToGlue) {
                // Do not pair across a GFM gap (code/link/image/autolink or a quote prefix).
                val last = minOf(range.last, tokens.filteredTokens.lastIndex)
                var unclaimedStart = range.first
                var open: TokensCache.Iterator? = null
                for (index in range.first..last) {
                    val token = tokens.Iterator(index)
                    val start = open
                    val dollar = token.isDollarDelimiter(tokens)
                    val paren = token.type == INLINE_MATH_PAREN_CLOSE
                    val closes = start != null && when {
                        dollar && start.type == GFMTokenTypes.DOLLAR -> closesInline(tokens, start, token)
                        paren && start.type == INLINE_MATH_PAREN_OPEN ->
                            tokens.originalText.hasMathContent(start.end, token.start) &&
                                (start.end until token.start).none { tokens.originalText[it].isLineBreak() }
                        else -> false
                    }
                    if (start != null && closes) {
                        if (unclaimedStart < start.index) add(unclaimedStart until start.index)
                        val type = if (paren && !validParenTex(tokens, start.end, token.start)) RAW_INLINE_MATH_PARENS
                        else GFMElementTypes.INLINE_MATH
                        result.withNode(SequentialParser.Node(start.index..index + 1, type))
                        unclaimedStart = index + 1
                        open = null
                    } else {
                        open = when {
                            // An invalid dollar closer can open the next pair.
                            dollar -> token.takeIf { !tokens.getRawCharAt(it.end).isWhitespace() }
                            token.type == INLINE_MATH_PAREN_OPEN -> token
                            paren || token.type == MarkdownTokenTypes.EOL || token.type == GFMTokenTypes.DOLLAR -> null
                            else -> open
                        }
                    }
                }
                if (unclaimedStart <= last) add(unclaimedStart..last)
            }
        }
        return result.withFurtherProcessing(remaining)
    }

    private fun closesInline(tokens: TokensCache, open: TokensCache.Iterator, close: TokensCache.Iterator): Boolean {
        val before = tokens.getRawCharAt(close.start - 1)
        val after = tokens.getRawCharAt(close.end)
        return open.end < close.start && !before.isWhitespace() && before !in "([{（「『【《“‘，。、；：！？" &&
            after !in '0'..'9' && after != '\\' &&
            !((after in 'a'..'z' || after in 'A'..'Z') && before.code > 127) &&
            (open.end until close.start).none { tokens.originalText[it].isLineBreak() }
    }

    private fun validParenTex(tokens: TokensCache, start: Int, end: Int): Boolean =
        end - start <= AssistantMarkdownMathMaxInputChars &&
            parseAssistantMarkdownOrNull {
                describeAssistantMarkdownMath(tokens.originalText.subSequence(start, end).toString().trim())
            } != null

    private fun TokensCache.Iterator.isDollarDelimiter(tokens: TokensCache): Boolean =
        type == GFMTokenTypes.DOLLAR && length == 1 &&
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

/**
 * @property wrapper `null` for a standalone `IMAGE`; otherwise the enclosing pure-linked-image node.
 * @property referenceLabelStartOffset absolute start offset of the enclosing `FULL_REFERENCE_LINK`'s
 * direct `LINK_LABEL` when this candidate is rendered only if that label is unresolved; `null` when unconditional.
 */
internal class AssistantMarkdownImageCandidate(
    val image: ASTNode,
    val wrapper: ASTNode?,
    val referenceLabelStartOffset: Int? = null,
)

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
            val file = AssistantMarkdownStream()
            return AssistantMarkdownFrames(revision, value, file.append(value)) { file.append(it) }
        }
    }
}

/** Parse a complete, already-available document synchronously for its first measured frame. */
internal fun parseAssistantMarkdown(value: String, revision: Int = 0): AssistantMarkdownFrame {
    return AssistantMarkdownFrameIndex(revision).frame(value, AssistantMarkdownStream().append(value))
}

internal inline fun <T> parseAssistantMarkdownOrNull(parse: () -> T): T? = try {
    parse()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}

// Markdown 0.7.9 can cut a closed multiline block at a blank line *inside* that block.
// Keep its open-marker and blank-line policy but only commit whole top-level nodes.
internal class AssistantMarkdownStream {
    private val parser = MarkdownParser(AssistantMarkdownFlavour, cancellationToken = CancellationToken.NonCancellable)
    private val pending = StringBuilder()
    private val stable = mutableListOf<ASTNode>()
    private var baseOffset = 0
    private var snapshot = StreamingMarkdownState.Snapshot(emptyList(), emptyList())

    @Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")
    fun append(chunk: String): StreamingMarkdownState.Snapshot {
        if (chunk.isEmpty()) return snapshot
        pending.append(chunk)
        val (tree, unstableStart) = parser.parseStreaming(MarkdownElementTypes.MARKDOWN_FILE, pending, true, baseOffset)
        val children = tree.children
        val boundary = children.firstOrNull { it.startOffset < unstableStart && it.endOffset > unstableStart }
            ?.startOffset ?: unstableStart
        val stableCount = children.indexOfFirst { it.endOffset > boundary }.let { if (it < 0) children.size else it }
        stable.addAll(children.take(stableCount))
        pending.deleteRange(0, boundary - baseOffset)
        baseOffset = boundary
        snapshot = StreamingMarkdownState.Snapshot(stable.toList(), children.drop(stableCount))
        return snapshot
    }
}

private class AssistantMarkdownFrameIndex(private val revision: Int) {
    private val stableMath = mutableListOf<AssistantMarkdownMath>()
    private val stableLinks = linkedMapOf<String, String?>()
    private val stableLinkDefinitions = linkedMapOf<String, String>()
    private val stableImageCandidates = mutableListOf<AssistantMarkdownImageCandidate>()
    private var indexedStableBlocks = 0

    fun frame(source: String, snapshot: StreamingMarkdownState.Snapshot): AssistantMarkdownFrame {
        while (indexedStableBlocks < snapshot.stableAst.size) {
            val block = snapshot.stableAst[indexedStableBlocks++]
            collectMath(block, source, stableMath)
            collectLinksAndImages(block, source, stableLinks, stableLinkDefinitions, stableImageCandidates)
        }
        val math = buildList {
            addAll(stableMath)
            snapshot.unstableAstTail.forEach { collectMath(it, source, this) }
        }
        val links = stableLinks.toMutableMap()
        val definitions = stableLinkDefinitions.toMutableMap()
        val imageCandidates = buildList {
            addAll(stableImageCandidates)
            snapshot.unstableAstTail.forEach {
                collectLinksAndImages(it, source, links, definitions, this)
            }
        }
        val handler = ReferenceLinkHandlerImpl()
        links.forEach { (label, destination) -> handler.store(label, destination) }
        return AssistantMarkdownFrame(
            revision,
            source,
            snapshot,
            math,
            handler,
            definitions.toMap(),
            imageCandidates,
        )
    }
}

internal fun normalizeReferenceLinkLabel(label: CharSequence): String {
    val inner = label.toString().trim().removeSurrounding("[", "]").trim()
    if (inner.isEmpty()) return ""
    val collapsed = StringBuilder(inner.length)
    var inWhitespace = false
    for (ch in inner) {
        if (ch.isWhitespace()) {
            if (!inWhitespace) {
                collapsed.append(' ')
                inWhitespace = true
            }
        } else {
            collapsed.append(ch)
            inWhitespace = false
        }
    }
    return collapsed.toString().lowercase()
}

private fun collectLinksAndImages(
    root: ASTNode,
    source: String,
    links: MutableMap<String, String?>,
    definitions: MutableMap<String, String>,
    imageCandidates: MutableList<AssistantMarkdownImageCandidate>,
) {
    // Match the renderer's private 0.45.0 lookup (including inline labels and autolinks) and
    // explicit LINK_DEFINITION targets in one document-order pass. CODE_FENCE has no sub-blocks
    // or inline links under markdown-wasm-js 0.7.9, so skip descending into its body while
    // keeping separate maps per frame so unstable tails can change or disappear safely.
    // Run candidate collection only for blocks that contain an IMAGE node, avoiding both a second
    // pass on image-free blocks and false triggers from "![" inside code fences.
    var hasImage = false
    val pending = ArrayDeque<ASTNode>()
    pending.add(root)
    while (pending.isNotEmpty()) {
        val node = pending.removeLast()
        if (node.type == MarkdownElementTypes.CODE_FENCE) continue
        when (node.type) {
            MarkdownElementTypes.IMAGE -> {
                hasImage = true
            }

            MarkdownElementTypes.AUTOLINK -> {
                val label = (node.children.firstOrNull { it.type.name == MarkdownElementTypes.AUTOLINK.name } ?: node)
                    .getUnescapedTextInNode(source)
                links[label] = label
            }

            MarkdownElementTypes.LINK_DEFINITION, MarkdownElementTypes.INLINE_LINK -> {
                val isDefinition = node.type == MarkdownElementTypes.LINK_DEFINITION
                val labelType = if (isDefinition) MarkdownElementTypes.LINK_LABEL else MarkdownElementTypes.LINK_TEXT
                val labelNode = node.findChildOfType(labelType)
                if (labelNode != null) {
                    val destination = node.findChildOfType(MarkdownElementTypes.LINK_DESTINATION)
                        ?.getUnescapedTextInNode(source)
                    val label = labelNode.getUnescapedTextInNode(source)
                    links[label] = destination
                    if (isDefinition) {
                        val key = normalizeReferenceLinkLabel(labelNode.getTextInNode(source))
                        if (key.isNotEmpty() && key !in definitions) {
                            definitions[key] = destination?.removeSurrounding("<", ">").orEmpty()
                        }
                    }
                }
            }
        }
        node.children.asReversed().forEach(pending::addLast)
    }
    if (hasImage) {
        collectImageCandidates(root, source, imageCandidates)
    }
}

/**
 * @property referenceLabelStartOffset absolute start offset of the enclosing `FULL_REFERENCE_LINK`'s
 * direct `LINK_LABEL`, or `null` when unconditional.
 */
private data class ImageCandidateStackEntry(
    val node: ASTNode,
    val referenceLabelStartOffset: Int?,
)

private fun collectImageCandidates(
    root: ASTNode,
    source: String,
    result: MutableList<AssistantMarkdownImageCandidate>,
) {
    // Preserve document-order image discovery while skipping CODE_FENCE bodies, which cannot
    // contain IMAGE or link nodes under markdown-wasm-js 0.7.9.
    // Only descend into link children that the renderer annotator actually visits.
    val pending = ArrayDeque<ImageCandidateStackEntry>()
    pending.addLast(ImageCandidateStackEntry(root, referenceLabelStartOffset = null))
    while (pending.isNotEmpty()) {
        val (node, labelStartOffset) = pending.removeLast()
        if (node.type == MarkdownElementTypes.CODE_FENCE) continue
        val wrapped = pureLinkedImage(node, source)
        if (wrapped != null) {
            result.add(
                AssistantMarkdownImageCandidate(
                    image = wrapped,
                    wrapper = node,
                    referenceLabelStartOffset = labelStartOffset,
                ),
            )
        } else if (node.type == MarkdownElementTypes.IMAGE) {
            result.add(
                AssistantMarkdownImageCandidate(
                    image = node,
                    wrapper = null,
                    referenceLabelStartOffset = labelStartOffset,
                ),
            )
        } else {
            when (node.type) {
                MarkdownElementTypes.INLINE_LINK -> {
                    node.findChildOfType(MarkdownElementTypes.LINK_TEXT)?.let {
                        pending.addLast(ImageCandidateStackEntry(it, labelStartOffset))
                    }
                }
                MarkdownElementTypes.SHORT_REFERENCE_LINK -> {
                    node.findChildOfType(MarkdownElementTypes.LINK_LABEL)?.let {
                        pending.addLast(ImageCandidateStackEntry(it, labelStartOffset))
                    }
                }
                MarkdownElementTypes.FULL_REFERENCE_LINK -> {
                    node.findChildOfType(MarkdownElementTypes.LINK_LABEL)?.let {
                        pending.addLast(ImageCandidateStackEntry(it, labelStartOffset ?: it.startOffset))
                    }
                    node.findChildOfType(MarkdownElementTypes.LINK_TEXT)?.let {
                        pending.addLast(ImageCandidateStackEntry(it, labelStartOffset))
                    }
                }
                else -> {
                    for (i in node.children.lastIndex downTo 0) {
                        pending.addLast(ImageCandidateStackEntry(node.children[i], labelStartOffset))
                    }
                }
            }
        }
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
    val linkDefinitions: Map<String, String> = emptyMap(),
    val imageCandidates: List<AssistantMarkdownImageCandidate>,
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

    fun linkDefinition(label: CharSequence): String? {
        val key = normalizeReferenceLinkLabel(label)
        if (key.isEmpty()) return null
        return linkDefinitions[key]?.takeIf(String::isNotBlank)
    }

    fun inlineMath(node: ASTNode): AssistantMarkdownMath? =
        mathAt(node.startOffset)?.takeIf { it.mode == AssistantMarkdownMathMode.Inline && it.node === node }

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

            GFMElementTypes.INLINE_MATH -> if (host != null) extractInlineMath(source, node, host)?.let(result::add)
            GFMElementTypes.BLOCK_MATH -> extractDisplayMath(source, node)?.let(result::add)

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

private fun extractInlineMath(text: String, node: ASTNode, host: ASTNode): AssistantMarkdownMath? {
    val start = node.startOffset
    val end = node.endOffset
    val width = if (text[start] == '$') 1 else 2
    val tex = text.substring(start + width, end - width).let { if (width == 2) it.trim() else it }
    if (tex.isBlank()) return null
    return AssistantMarkdownMath(node, host, AssistantMarkdownMathMode.Inline, text.substring(start, end), tex)
}

private fun extractDisplayMath(text: String, node: ASTNode): AssistantMarkdownMath? {
    val source = displayMathSource(text, node)
    val start = MarkerBlockProvider.passSmallIndent(source) + 2
    val end = source.mathLineEnd() - 2
    if (start > end) return null
    var bodyStart = start
    var bodyEnd = end
    val firstBreak = source.indexOf('\n', start)
    val lastBreak = source.lastIndexOf('\n', end - 1)
    // Drop only the line break next to a standalone delimiter, preserving TeX indentation.
    if (firstBreak in start until end && source.substring(start, firstBreak).isBlank()) bodyStart = firstBreak + 1
    if (lastBreak >= bodyStart && source.substring(lastBreak + 1, end).isBlank()) {
        bodyEnd = if (source.getOrNull(lastBreak - 1) == '\r') lastBreak - 1 else lastBreak
    }
    val tex = source.substring(bodyStart, bodyEnd)
    if (tex.isBlank()) return null
    return AssistantMarkdownMath(node, node, AssistantMarkdownMathMode.Block, source, tex)
}

internal fun displayMathSource(text: String, node: ASTNode): String = buildString {
    // At EOF an unclosed block can own a trailing newline. Keep it in raw fallback.
    node.children.forEach { child ->
        // DISPLAY_MATH_LINE has the per-line container prefix already removed by the marker.
        // Retain actual line breaks (and CR, which belongs to the preceding line token).
        if (child.type == DISPLAY_MATH_LINE || child.type == MarkdownTokenTypes.EOL) {
            append(text, child.startOffset, child.endOffset)
        }
    }
}
