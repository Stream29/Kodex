package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hrm.latex.renderer.measure.LatexDimensions
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.ui.browser.BrowserTheme
import io.github.stream29.kodex.app.webrenderersmoke.OffscreenScene
import io.github.stream29.kodex.app.webrenderersmoke.offscreenTest
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

val assistantMarkdownMathLayoutTest by testSuite {
    test("uses TeX diagnostics and rejects silent recovery without accepting macro expansion") {
        assertTrue(assertNotNull(describeAssistantMarkdownMath("""\frac{1}{2}+x^2""")).contains("1 over 2"))
        assertNotNull(describeAssistantMarkdownMath("""\sum_{i=1}^{n}i"""))
        assertNotNull(describeAssistantMarkdownMath("""\begin{pmatrix}1&2\\3&4\end{pmatrix}"""))
        assertNotNull(describeAssistantMarkdownMath("""\begin{aligned}a&=b\\c&=d\end{aligned}"""))
        assertNotNull(describeAssistantMarkdownMath("""\left\{x\right\}"""))
        for (invalid in listOf(
            """1+\unknownkodexcommand{2}""",
            """\frac{1}{2""",
            """\frac{1}""",
            "x^",
            "x^2^3",
            "^2",
            """\begin{matrix}1&2\end{pmatrix}""",
            """\def\a{\a}\a""",
            """\begin{array}{c}\multicolumn{999999}{c}{x}\end{array}""",
            "{".repeat(40) + "x" + "}".repeat(40),
            """\sqrt """.repeat(100) + "x",
            "x".repeat(AssistantMarkdownMathMaxInputChars + 1),
            "",
        )) {
            assertNull(describeAssistantMarkdownMath(invalid), invalid.take(80))
        }
    }

    test("rejects nonfinite, oversized, empty, or inconsistent measurements") {
        val box = LatexDimensions(51f, 23f, 16f, 49f, 21f, 15f)
        assertTrue(assistantMarkdownMathDimensionsFit(box))
        for (invalid in listOf(
            box.copy(widthPx = Float.NaN),
            box.copy(heightPx = Float.POSITIVE_INFINITY),
            box.copy(widthPx = 8193f),
            box.copy(heightPx = 2049f),
            box.copy(widthPx = 8192f, heightPx = 2048f),
            box.copy(contentWidthPx = 0f),
            box.copy(baselinePx = 24f),
            box.copy(contentBaselinePx = -1f),
        )) {
            assertFalse(assistantMarkdownMathDimensionsFit(invalid))
        }
    }

    test("only supported generic environments get descriptions and only text primes suppress warnings") {
        for (environment in listOf("equation", "equation*", "displaymath")) {
            val tex = "\\begin{$environment}x^2+1\\end{$environment}"
            assertTrue(assertNotNull(describeAssistantMarkdownMath(tex)).contains("x"))
        }
        assertNull(describeAssistantMarkdownMath("""\begin{tikzpicture}x\end{tikzpicture}"""))
        for (tex in listOf(
            """\sigma(s) = \text{split}(s, \text{'.'})""",
            """\text{join}(\text{NestedPath}, \text{'.'}) = \text{FlatKey}""",
        )) {
            assertTrue(assertNotNull(describeAssistantMarkdownMath(tex)).contains("'.'"))
        }
        assertNull(describeAssistantMarkdownMath("'x"))
        assertNull(describeAssistantMarkdownMath("""'x + \text{'.'}"""))
        assertNull(describeAssistantMarkdownMath("""\text{'.'} + \frac{1}"""))
    }

    test("CJK text and math have bounded dimensions and distinct glyph ink through the browser font fallback") { offscreenTest {
        val specs = listOf(
            """\text{上下文先验}""", """\text{甲乙丙丁戊}""",
            """f(任务类型) \rightarrow 模型""", """f(甲乙丙丁) \rightarrow 戊己""",
        ).map { AssistantMarkdownMathSpec(it, displayMode = true, fontSize = 24.sp) }
        var spec by mutableStateOf(specs.first())
        var measured: AssistantMarkdownMathLayout? = null
        val scene = OffscreenScene.create(width = 380, height = 150) {
            BrowserTheme {
                val layout = rememberAssistantMarkdownMathLayouts(specs)[spec]
                SideEffect { measured = layout }
                if (layout != null) AssistantMarkdownMathBlock(layout, spec.tex)
            }
        }
        try {
            val rasters = specs.map { next ->
                spec = next
                val description = assertNotNull(describeAssistantMarkdownMath(next.tex))
                scene.settle("CJK formula has measured glyphs") { measured != null && scene.hasDescription(description) }
                assertTrue(assistantMarkdownMathDimensionsFit(assertNotNull(measured).dimensions))
                scene.frame()
            }
            // Same surrounding formula and same number of Han characters: identical pixels
            // would indicate missing glyph boxes rather than rendered fallback glyphs.
            assertFalse(rasters[0].contentEquals(rasters[1]))
            assertFalse(rasters[2].contentEquals(rasters[3]))
        } finally { scene.close() }
    } }

    test("deduplicates specifications, caches rejections, and evicts inactive entries before the prefix") {
        val cache = AssistantMarkdownMathLayoutCache()
        val all = List(AssistantMarkdownMathMaxLayouts + 2) { AssistantMarkdownMathSpec("x_$it", false, 14.sp) }
        val wanted = assistantMarkdownMathWanted(listOf(all[0], all[0]) + all)
        assertEquals(all.take(AssistantMarkdownMathMaxLayouts), wanted.toList())
        assertEquals(wanted.toList(), cache.pending(wanted))
        wanted.chunked(AssistantMarkdownMathBatchSize).forEach { batch ->
            cache.store(batch.associateWith { null }, wanted)
        }
        assertTrue(cache.pending(wanted).isEmpty())
        assertTrue(cache.ready(wanted).isEmpty())

        val replacement = assistantMarkdownMathWanted(all.dropLast(3) + all.takeLast(1))
        assertEquals(all.takeLast(1), cache.pending(replacement))
        cache.store(all.takeLast(1).associateWith { null }, replacement)
        assertTrue(cache.pending(replacement).isEmpty())
        assertEquals(wanted.last(), cache.pending(wanted).single())
    }

    test("keeps the full inline box in the line and uses raw alternate text once") { offscreenTest {
        val spec = AssistantMarkdownMathSpec("""\frac{1}{2}+x^2""", false, 18.sp)
        val raw = "$" + spec.tex + "$"
        val prose = "Before $raw after"
        var layout: AssistantMarkdownMathLayout? = null
        var text: TextLayoutResult? = null
        val scene = OffscreenScene.create(width = 320, height = 150) {
            val measured = rememberAssistantMarkdownMathLayouts(listOf(spec))[spec]
            SideEffect { layout = measured }
            if (measured != null) {
                BasicText(
                    text = buildAnnotatedString {
                        append("Before ")
                        appendInlineContent("formula", raw)
                        append(" after")
                    },
                    style = TextStyle(fontSize = spec.fontSize),
                    inlineContent = mapOf("formula" to measured.inlineContent()),
                    onTextLayout = { text = it },
                )
            }
        }
        try {
            scene.settle("inline math placeholder") { text != null && scene.hasText(prose) }
            val formula = assertNotNull(layout)
            val result = assertNotNull(text)
            val box = assertNotNull(result.placeholderRects.single())
            assertTrue(box.width >= formula.dimensions.widthPx - 1f)
            assertTrue(box.height >= formula.dimensions.heightPx - 1f)
            assertTrue(box.top >= 0f && box.bottom <= result.size.height)
            // Compose TextCenter is an approximation, not an arbitrary offset alignment.
            assertTrue(abs(box.top + formula.dimensions.baselinePx - result.firstBaseline) <= box.height / 2)
            assertTrue(formula.fitsInline(formula.widthPx))
            assertFalse(formula.fitsInline(formula.widthPx - 1))
            assertFalse(scene.hasDescription(formula.description))
        } finally {
            scene.close()
        }
    } }

    test("narrow host wraps raw inline math while a wide block gets a bounded scroll viewport") { offscreenTest {
        val tex = (1..22).joinToString("+") { "x_{$it}" }
        val inline = AssistantMarkdownMathSpec(tex, false, 18.sp)
        val block = inline.copy(displayMode = true)
        val rawInline = "$" + tex + "$"
        var lineCount = 0
        var measured = false
        val scene = OffscreenScene.create(width = 300, height = 350) {
            val layouts = rememberAssistantMarkdownMathLayouts(listOf(inline, block))
            SideEffect { measured = layouts.size == 2 }
            Column {
                BoxWithConstraints(Modifier.width(110.dp)) {
                    val formula = layouts[inline]?.takeIf { it.fitsInline(constraints.maxWidth) }
                    BasicText(
                        text = buildAnnotatedString {
                            if (formula == null) append(rawInline) else appendInlineContent("formula", rawInline)
                        },
                        style = TextStyle(fontSize = inline.fontSize),
                        inlineContent = formula?.let { mapOf("formula" to it.inlineContent()) }.orEmpty(),
                        onTextLayout = { lineCount = it.lineCount },
                    )
                }
                Box(Modifier.width(110.dp)) {
                    layouts[block]?.let {
                        AssistantMarkdownMathBlock(it, "$$\n$tex\n$$", Modifier.testTag("math-block"))
                    }
                }
            }
        }
        try {
            scene.settle("wide formula scroll") {
                measured && scene.nodes().any {
                    (it.config.getOrNull(SemanticsProperties.HorizontalScrollAxisRange)?.maxValue() ?: 0f) > 0f
                }
            }
            assertTrue(scene.hasText(rawInline))
            assertTrue(lineCount > 1)
            val scroll = scene.nodes().single {
                (it.config.getOrNull(SemanticsProperties.HorizontalScrollAxisRange)?.maxValue() ?: 0f) > 0f
            }
            val host = scene.nodes().single { it.config.getOrNull(SemanticsProperties.TestTag) == "math-block" }
            assertTrue(scroll.boundsInRoot.width <= host.boundsInRoot.width + 1f)
            assertEquals(1, scene.nodes().count {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.isNotEmpty() == true
            })
        } finally {
            scene.close()
        }
    } }
}
