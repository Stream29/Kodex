package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hrm.latex.renderer.measure.LatexDimensions
import de.infix.testBalloon.framework.core.testSuite
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private class InlineMathProbe(
    val name: String,
    val expectedFontSize: TextUnit,
    val expectedLineHeight: TextUnit,
) {
    var textTop: Float = Float.NaN
    var inlineTop: Float = Float.NaN
    var inlineBottom: Float = Float.NaN
    var layout: TextLayoutResult? = null
}

val assistantMarkdownMathLayoutTest by testSuite {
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

    test("math hosts map to updated typography roles and preserve parse cache across bodyStyle changes") {
        val mathSample = """
            # Title §h_1§

            ## Section §h_2§

            ### Detail §h_3§

            Paragraph with §x^2§ and `code`.

            | §c_1§ | Value |
            | --- | --- |
            | §c_2§ | 123 |

            §§E = mc^2§§
        """.trimIndent().replace('§', '$')
        val proseSample = """
            First paragraph line one.

            Second paragraph line two with `inlineCode`.

            - First item
              - Nested child one
              - Nested child two
            - Second item

            ```kotlin
            val answer = 42
            ```

            | Column | Count |
            | --- | --- |
            | Alpha | 100 |
            | Beta | 200 |
        """.trimIndent()
        val cache = AssistantMarkdownCache()
        val cachedMath = cache.get(mathSample)
        val cachedProse = cache.get(proseSample)
        var hostStylesNormal: List<Pair<String, Pair<TextUnit, TextUnit>>> = emptyList()
        var hostStylesReasoning: List<Pair<String, Pair<TextUnit, TextUnit>>> = emptyList()
        var normalParagraph: Pair<TextUnit, TextUnit>? = null
        var reasoningParagraph: Pair<TextUnit, TextUnit>? = null
        var mathNormalHeight = 0
        var mathReasoningHeight = 0
        var proseNormalHeight = 0
        var proseReasoningHeight = 0
        var rawNormalHeight = 0
        var rawReasoningHeight = 0

        renderOffscreen(width = 900, height = 2400) {
            val theme = MaterialTheme.typography
            val normal = assistantMarkdownTypography(theme.bodyLarge)
            val reasoning = assistantMarkdownTypography(theme.bodyMedium)
            hostStylesNormal = cachedMath.math
                .filter { it.mode == AssistantMarkdownMathMode.Inline }
                .map { math ->
                    val style = math.host.assistantMathStyle(normal)
                    math.tex to (style.fontSize to style.lineHeight)
                }
            hostStylesReasoning = cachedMath.math
                .filter { it.mode == AssistantMarkdownMathMode.Inline }
                .map { math ->
                    val style = math.host.assistantMathStyle(reasoning)
                    math.tex to (style.fontSize to style.lineHeight)
                }
            normalParagraph = normal.paragraph.fontSize to normal.paragraph.lineHeight
            reasoningParagraph = reasoning.paragraph.fontSize to reasoning.paragraph.lineHeight

            CompositionLocalProvider(LocalAssistantMarkdownCache provides cache) {
                Column(Modifier.fillMaxWidth()) {
                    Box(Modifier.fillMaxWidth().onGloballyPositioned { mathNormalHeight = it.size.height }) {
                        AssistantMarkdownText(mathSample, bodyStyle = theme.bodyLarge)
                    }
                    Box(Modifier.fillMaxWidth().onGloballyPositioned { mathReasoningHeight = it.size.height }) {
                        AssistantMarkdownText(mathSample, bodyStyle = theme.bodyMedium)
                    }
                    Box(Modifier.fillMaxWidth().onGloballyPositioned { proseNormalHeight = it.size.height }) {
                        AssistantMarkdownText(proseSample, bodyStyle = theme.bodyLarge)
                    }
                    Box(Modifier.fillMaxWidth().onGloballyPositioned { proseReasoningHeight = it.size.height }) {
                        AssistantMarkdownText(proseSample, bodyStyle = theme.bodyMedium)
                    }
                    CompositionLocalProvider(LocalAssistantMarkdownRaw provides true) {
                        Box(Modifier.fillMaxWidth().onGloballyPositioned { rawNormalHeight = it.size.height }) {
                            AssistantMarkdownText(proseSample, bodyStyle = theme.bodyLarge)
                        }
                        Box(Modifier.fillMaxWidth().onGloballyPositioned { rawReasoningHeight = it.size.height }) {
                            AssistantMarkdownText(proseSample, bodyStyle = theme.bodyMedium)
                        }
                    }
                }
            }
        }

        assertSame(cachedMath, cache.get(mathSample))
        assertSame(cachedProse, cache.get(proseSample))
        assertEquals(
            listOf(
                "h_1" to (18.sp to 22.5.sp),
                "h_2" to (16.sp to 20.sp),
                "h_3" to (15.sp to 19.sp),
                "x^2" to (14.sp to 19.sp),
                "c_1" to (13.sp to 17.5.sp),
                "c_2" to (13.sp to 17.5.sp),
            ),
            hostStylesNormal,
        )
        assertEquals(
            listOf(
                "h_1" to (18.sp to 22.5.sp),
                "h_2" to (16.sp to 20.sp),
                "h_3" to (15.sp to 19.sp),
                "x^2" to (13.sp to 17.5.sp),
                "c_1" to (13.sp to 17.5.sp),
                "c_2" to (13.sp to 17.5.sp),
            ),
            hostStylesReasoning,
        )
        assertEquals(14.sp to 19.sp, normalParagraph)
        assertEquals(13.sp to 17.5.sp, reasoningParagraph)
        assertTrue(mathNormalHeight > 0 && mathReasoningHeight > 0, "math=$mathNormalHeight/$mathReasoningHeight")
        assertTrue(
            proseReasoningHeight in 1 until proseNormalHeight,
            "proseNormal=$proseNormalHeight proseReasoning=$proseReasoningHeight",
        )
        assertTrue(
            rawReasoningHeight in 1 until rawNormalHeight,
            "rawNormal=$rawNormalHeight rawReasoning=$rawReasoningHeight",
        )
        val specs = listOf(18.sp, 16.sp, 15.sp, 14.sp, 13.sp).map { fontSize ->
            AssistantMarkdownMathSpec("x^2", displayMode = false, fontSize = fontSize)
        }
        assertEquals(specs.toSet(), assistantMarkdownMathWanted(specs))
    }

    for (density in listOf(Density(1f), Density(1.5f, 1.25f))) {
        test("inline math placeholders keep formula baseline inside new line boxes at $density") {
            val probes = linkedMapOf<String, InlineMathProbe>()
            val sample = buildAnnotatedString {
                append("中文 ")
                appendInlineContent("math", "\$x^2\$")
                append(" 后文\n第二行 x")
            }

            renderOffscreen(density = density, width = 900, height = 1200) {
                val theme = MaterialTheme.typography
                val normal = assistantMarkdownTypography(theme.bodyLarge)
                val reasoning = assistantMarkdownTypography(theme.bodyMedium)
                val roles = listOf(
                    Triple("h1", normal.h1, 18.sp to 22.5.sp),
                    Triple("h2", normal.h2, 16.sp to 20.sp),
                    Triple("h3", normal.h3, 15.sp to 19.sp),
                    Triple("paragraph", normal.paragraph, 14.sp to 19.sp),
                    Triple("reasoning", reasoning.paragraph, 13.sp to 17.5.sp),
                    Triple("table", normal.table, 13.sp to 17.5.sp),
                )
                Column(Modifier.fillMaxWidth()) {
                    for ((name, style, expected) in roles) {
                        val probe = probes.getOrPut(name) {
                            InlineMathProbe(name, expected.first, expected.second)
                        }
                        val inlineContent = mapOf(
                            "math" to InlineTextContent(
                                Placeholder(
                                    width = (style.fontSize.value * 1.4f).sp,
                                    height = style.fontSize,
                                    placeholderVerticalAlign = PlaceholderVerticalAlign.TextCenter,
                                ),
                            ) {
                                Box(
                                    Modifier.fillMaxSize().onGloballyPositioned { coords ->
                                        val top = coords.positionInRoot().y
                                        probe.inlineTop = top
                                        probe.inlineBottom = top + coords.size.height
                                    },
                                )
                            },
                        )
                        Text(
                            text = sample,
                            style = style,
                            inlineContent = inlineContent,
                            modifier = Modifier.padding(4.dp).onGloballyPositioned { coords ->
                                probe.textTop = coords.positionInRoot().y
                            },
                            onTextLayout = { probe.layout = it },
                        )
                    }
                }
            }

            assertEquals(6, probes.size)
            for (probe in probes.values) {
                val layout = assertNotNull(probe.layout, probe.name)
                assertEquals(2, layout.lineCount, probe.name)
                assertFalse(layout.hasVisualOverflow, probe.name)
                assertEquals(probe.expectedFontSize, layout.layoutInput.style.fontSize, probe.name)
                assertEquals(probe.expectedLineHeight, layout.layoutInput.style.lineHeight, probe.name)
                val top0 = layout.getLineTop(0)
                val bottom0 = layout.getLineBottom(0)
                val baseline0 = layout.getLineBaseline(0)
                val baseline1 = layout.getLineBaseline(1)
                val expectedStep = with(density) { probe.expectedLineHeight.toPx() }
                assertTrue(baseline0 in top0..bottom0, "${probe.name}: baseline=$baseline0 line=$top0..$bottom0")
                assertTrue(
                    abs((baseline1 - baseline0) - expectedStep) <= 1f,
                    "${probe.name}: step=${baseline1 - baseline0} expected=$expectedStep",
                )
                assertTrue(
                    probe.textTop.isFinite() && probe.inlineTop.isFinite() && probe.inlineBottom.isFinite(),
                    "${probe.name}: missing geometry",
                )
                val relTop = probe.inlineTop - probe.textTop
                val relBottom = probe.inlineBottom - probe.textTop
                assertTrue(relBottom > relTop, "${probe.name}: empty inline box $relTop..$relBottom")
                assertTrue(
                    relTop >= top0 - 1f && relBottom <= bottom0 + 1f,
                    "${probe.name}: inline=$relTop..$relBottom line=$top0..$bottom0",
                )
                assertTrue(relTop < baseline0, "${probe.name}: inlineTop=$relTop baseline=$baseline0")
            }
        }
    }
}
