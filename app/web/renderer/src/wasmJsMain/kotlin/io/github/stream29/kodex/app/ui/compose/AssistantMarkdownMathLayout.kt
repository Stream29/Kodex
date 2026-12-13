package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import com.hrm.latex.parser.LatexParser
import com.hrm.latex.parser.ParseDiagnostic
import com.hrm.latex.parser.model.LatexNode
import com.hrm.latex.parser.model.SourceRange
import com.hrm.latex.parser.tokenizer.LatexToken
import com.hrm.latex.parser.tokenizer.LatexTokenizer
import com.hrm.latex.parser.visitor.AccessibilityVisitor
import com.hrm.latex.renderer.measure.LatexDimensions
import com.hrm.latex.renderer.measure.LatexMeasurerState
import com.hrm.latex.renderer.measure.rememberLatexMeasurer
import com.hrm.latex.renderer.model.LatexConfig
import com.hrm.latex.renderer.model.LatexFontFamilies
import com.hrm.latex.renderer.model.LatexTheme
import kotlinx.coroutines.CancellationException
import kotlin.math.ceil

internal data class AssistantMarkdownMathSpec(val tex: String, val displayMode: Boolean, val fontSize: TextUnit)

internal class AssistantMarkdownMathLayout(
    private val measured: InlineTextContent,
    val dimensions: LatexDimensions,
    internal val description: String,
) {
    internal val widthPx = ceil(dimensions.widthPx).toInt()

    fun fitsInline(maxWidthPx: Int): Boolean = widthPx <= maxWidthPx

    // BasicText already exposes the exact alternate text to accessibility/selection. Don't
    // attach a second spoken label in its child. TextCenter keeps both ascent and descent in
    // the line box; Compose doesn't expose an arbitrary placeholder baseline offset.
    fun inlineContent(): InlineTextContent = measured
}

@Composable
internal fun AssistantMarkdownMathBlock(
    layout: AssistantMarkdownMathLayout,
    raw: String,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(
        modifier.fillMaxWidth().padding(vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        val scroll = rememberScrollState()
        val wide = constraints.hasBoundedWidth && !layout.fitsInline(constraints.maxWidth)
        Box(
            (if (wide) Modifier.fillMaxWidth().horizontalScroll(scroll) else Modifier)
                .semantics { contentDescription = layout.description.ifBlank { raw } },
        ) {
            layout.inlineContent().children(raw)
        }
    }
}

internal const val AssistantMarkdownMathMaxInputChars = 2_048
internal const val AssistantMarkdownMathMaxLayouts = 128
internal const val AssistantMarkdownMathBatchSize = 4
private const val MaxInputCommands = 96
private const val MaxInputNesting = 32
private const val MaxAstDepth = 48
private const val MaxAstNodes = 1_024
private const val MaxColumnsPerCell = 32
private const val MaxWidthPx = 8_192f
private const val MaxHeightPx = 2_048f
private const val MaxAreaPx = 4_194_304f

/**
 * Holds only derived results, local to this composition. Keep active entries resident so
 * editing a streaming tail doesn't evict and remeasure its stable prefix.
 */
internal class AssistantMarkdownMathLayoutCache {
    private val results = mutableStateMapOf<AssistantMarkdownMathSpec, AssistantMarkdownMathLayout?>()
    private val insertionOrder = linkedSetOf<AssistantMarkdownMathSpec>()

    internal fun pending(wanted: Set<AssistantMarkdownMathSpec>): List<AssistantMarkdownMathSpec> =
        wanted.filterNot(results::containsKey)

    internal fun ready(wanted: Set<AssistantMarkdownMathSpec>): Map<AssistantMarkdownMathSpec, AssistantMarkdownMathLayout> =
        buildMap { for (spec in wanted) results[spec]?.let { put(spec, it) } }

    internal fun store(
        batch: Map<AssistantMarkdownMathSpec, AssistantMarkdownMathLayout?>,
        wanted: Set<AssistantMarkdownMathSpec>,
    ) {
        require(batch.size <= AssistantMarkdownMathBatchSize)
        Snapshot.withMutableSnapshot {
            for ((spec, layout) in batch) {
                check(spec in wanted)
                if (spec !in insertionOrder && insertionOrder.size == AssistantMarkdownMathMaxLayouts) {
                    val evicted = insertionOrder.first { it !in wanted }
                    insertionOrder.remove(evicted)
                    results.remove(evicted)
                }
                insertionOrder.add(spec)
                results[spec] = layout
            }
        }
    }
}

internal fun assistantMarkdownMathWanted(specs: Collection<AssistantMarkdownMathSpec>): Set<AssistantMarkdownMathSpec> =
    specs.asSequence()
        .filter { it.fontSize.isSp && it.fontSize.value.isFinite() && it.fontSize.value > 0f }
        .filter { it.tex.length <= AssistantMarkdownMathMaxInputChars && it.tex.isNotBlank() }
        .distinct()
        .take(AssistantMarkdownMathMaxLayouts)
        .toCollection(linkedSetOf())

@Composable
internal fun rememberAssistantMarkdownMathLayouts(
    specs: Collection<AssistantMarkdownMathSpec>,
): Map<AssistantMarkdownMathSpec, AssistantMarkdownMathLayout> {
    val wanted = remember(specs) { assistantMarkdownMathWanted(specs) }
    if (wanted.isEmpty()) return emptyMap()

    val fonts = rememberReadyKatexFonts() ?: return emptyMap()
    val onSurface = MaterialTheme.colorScheme.onSurface
    val isDark = isSystemInDarkTheme()
    val config = remember(onSurface, fonts) {
        LatexConfig(
            theme = LatexTheme.light(color = onSurface, backgroundColor = Color.Transparent),
            fontFamilies = fonts,
            accessibilityEnabled = false, // Description is supplied once by the host.
        )
    }
    val measurer = rememberLatexMeasurer(config)
    val cache = remember(measurer, isDark) { AssistantMarkdownMathLayoutCache() }
    val currentWanted = rememberUpdatedState(wanted)
    LaunchedEffect(cache) {
        snapshotFlow { cache.pending(currentWanted.value) }.collect { pending ->
            if (pending.isEmpty()) return@collect
            withFrameNanos { }
            // Sample after waiting: a newer streaming frame may have superseded the tail,
            // but its unchanged prefix can still make progress without restarting this job.
            val requested = currentWanted.value
            val batch = cache.pending(requested).take(AssistantMarkdownMathBatchSize)
            cache.store(batch.associateWith { measureAssistantMarkdownMath(it, config, measurer, isDark) }, requested)
        }
    }
    return cache.ready(wanted)
}

// latex-renderer 1.6.3 has no public readiness API. Reuse its font loader instead of
// fetching the same assets twice or displaying a box measured with temporary fonts.
@Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")
@Composable
private fun rememberReadyKatexFonts(): LatexFontFamilies? =
    com.hrm.latex.renderer.model.defaultLatexFontFamilies().takeIf { it.mainBytes != null }

private fun measureAssistantMarkdownMath(
    spec: AssistantMarkdownMathSpec,
    baseConfig: LatexConfig,
    measurer: LatexMeasurerState,
    isDark: Boolean,
): AssistantMarkdownMathLayout? {
    return try {
        val description = describeAssistantMarkdownMath(spec.tex) ?: return null
        val input = if (spec.displayMode) spec.tex else "\\textstyle ${spec.tex}"
        // Direct Skia ink measurement in 1.6.3 sees only the KaTeX face, not glyphs
        // resolved by Compose's fallback (Noto Sans SC in BrowserTheme).
        val families = if (spec.tex.any { it.needsEastAsianFontFallback() }) {
            baseConfig.fontFamilies?.copy(mainBytes = null, mathBytes = null)
        } else baseConfig.fontFamilies
        val config = baseConfig.copy(fontSize = spec.fontSize, fontFamilies = families)
        // inlineContent measures once and captures the reusable drawing; measure() then
        // reads the exact dimensions from the same bounded upstream cache.
        val measured = measurer.inlineContent(input, config, isDark) ?: return null
        val dimensions = measurer.measure(input, config, isDark) ?: return null
        if (!assistantMarkdownMathDimensionsFit(dimensions)) return null
        AssistantMarkdownMathLayout(measured, dimensions, description)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // Neither diagnostic messages nor exceptions may log assistant source.
        null
    }
}

private fun Char.needsEastAsianFontFallback(): Boolean =
    this in '\u2e80'..'\u9fff' || this in '\uac00'..'\ud7ff' || this in '\uf900'..'\ufaff' ||
        this in '\uff00'..'\uffef' || this in '\ud800'..'\udbff'

internal fun assistantMarkdownMathDimensionsFit(box: LatexDimensions): Boolean =
    box.widthPx.isFinite() && box.widthPx > 0f && box.widthPx <= MaxWidthPx &&
        box.heightPx.isFinite() && box.heightPx > 0f && box.heightPx <= MaxHeightPx &&
        box.widthPx * box.heightPx <= MaxAreaPx &&
        box.baselinePx > 0f && box.baselinePx <= box.heightPx &&
        box.contentWidthPx > 0f && box.contentWidthPx <= box.widthPx &&
        box.contentHeightPx > 0f && box.contentHeightPx <= box.heightPx &&
        box.contentBaselinePx >= 0f && box.contentBaselinePx <= box.contentHeightPx

// 1.6.3 limits expansion to 256 nested steps, 10k expansions and 100k emitted tokens.
// That's too much synchronous work on the UI thread. This Markdown subset doesn't execute
// formula-local macro definitions or expansion primitives. Use the upstream tokenizer to
// bound recursive constructs before parsing, rather than treating escaped braces as groups.
private val expansionCommands = setOf(
    "newcommand", "renewcommand", "providecommand", "def", "gdef", "edef", "xdef", "let", "global",
    "DeclareMathOperator", "DeclarePairedDelimiter", "newenvironment", "renewenvironment",
    "noexpand", "expandafter", "csname", "ifdefined", "ifx", "mathpalette",
)

private fun List<LatexToken>.withinAssistantMathLimits(): Boolean {
    val closers = ArrayDeque<String>()
    var commands = 0
    var mayTakeScript = false
    for (token in this) {
        val close = when (token) {
            is LatexToken.RightBrace -> "}"
            is LatexToken.EndEnvironment -> "end:${token.name}"
            is LatexToken.Command -> when (token.name) {
                "egroup" -> "}"
                "endgroup" -> "endgroup"
                "right" -> "right"
                else -> null
            }
            else -> null
        }
        if (close != null && closers.removeLastOrNull() != close) return false
        val open = when (token) {
            is LatexToken.LeftBrace -> "}"
            is LatexToken.BeginEnvironment -> "end:${token.name}"
            is LatexToken.Command -> when (token.name) {
                "bgroup" -> "}"
                "begingroup" -> "endgroup"
                "left" -> "right"
                else -> null
            }
            else -> null
        }
        if (open != null) {
            closers.addLast(open)
            if (closers.size > MaxInputNesting) return false
        }
        when (token) {
            is LatexToken.Command -> {
                if (++commands > MaxInputCommands || token.name in expansionCommands) return false
            }
            is LatexToken.MathShift -> return false // Markdown gives us only the contents.
            is LatexToken.Subscript, is LatexToken.Superscript -> if (!mayTakeScript) return false
            else -> Unit
        }
        if (token !is LatexToken.Whitespace) {
            mayTakeScript = when (token) {
                is LatexToken.LeftBrace, is LatexToken.BeginEnvironment, is LatexToken.Ampersand,
                is LatexToken.NewLine, is LatexToken.Subscript, is LatexToken.Superscript -> false
                is LatexToken.Command -> open == null && token.name != "\\"
                else -> true
            }
        }
    }
    return closers.isEmpty()
}

internal fun describeAssistantMarkdownMath(tex: String): String? {
    if (tex.length > AssistantMarkdownMathMaxInputChars || tex.isBlank()) return null
    if (!LatexTokenizer(tex).tokenize().withinAssistantMathLimits()) return null
    val parse = LatexParser().parseWithDiagnostics(tex)
    val significant = parse.diagnostics.filter { it.severity != ParseDiagnostic.Severity.INFO }
    if (significant.any {
            it.severity != ParseDiagnostic.Severity.WARNING ||
                it.category != ParseDiagnostic.Category.UNEXPECTED_TOKEN || it.message != "Prime requires a base"
        }
    ) return null
    // Unknown control words and missing required arguments can be represented as recovery
    // nodes without a diagnostic in 1.6.3. Reject them before measuring the recovered tree.
    val textRanges = mutableListOf<SourceRange>()
    val environments = mutableListOf<LatexNode.Environment>()
    var nodes = 0
    fun valid(node: LatexNode, depth: Int): Boolean {
        if (++nodes > MaxAstNodes || depth > MaxAstDepth) return false
        when (node) {
            is LatexNode.Error, is LatexNode.Command -> return false
            is LatexNode.Text -> if (node.content.isEmpty() && node.sourceRange == null) return false
            is LatexNode.TextMode -> if (significant.isNotEmpty()) node.sourceRange?.let(textRanges::add)
            is LatexNode.Environment -> {
                if (node.name !in displayMathEnvironments) return false
                environments.add(node)
            }
            is LatexNode.Multicolumn -> if (node.columnCount !in 1..MaxColumnsPerCell) return false
            else -> Unit
        }
        return node.children().all { valid(it, depth + 1) }
    }
    if (!valid(parse.document, 0)) return null
    // The parser reconstructs the apostrophes as text, but may warn before that conversion.
    if (significant.any { diagnostic ->
            textRanges.none { diagnostic.range.start > it.start && diagnostic.range.end < it.end }
        }
    ) return null
    val description = AccessibilityVisitor.describe(parse.document)
    if (environments.isEmpty()) return description.takeIf(String::isNotBlank)
    // AccessibilityVisitor 1.6.3 walks Environment children but discards their descriptions.
    return buildList {
        if (description.isNotBlank()) add(description)
        environments.forEach { environment ->
            environment.content.forEach { child ->
                AccessibilityVisitor.describe(child).takeIf(String::isNotBlank)?.let(::add)
            }
        }
    }.joinToString(" ").takeIf(String::isNotBlank)
}

private val displayMathEnvironments = setOf("equation", "equation*", "displaymath")
