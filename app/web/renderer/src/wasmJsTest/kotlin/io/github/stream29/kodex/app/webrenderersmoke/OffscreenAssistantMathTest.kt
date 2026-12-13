package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.app.history.contract.HistoryStreamingItem
import io.github.stream29.kodex.app.history.contract.HistoryStreamingKind
import io.github.stream29.kodex.app.history.contract.HistoryStreamingOutput
import io.github.stream29.kodex.app.history.contract.HistoryStreamingPart
import io.github.stream29.kodex.app.ui.browser.BrowserTheme
import io.github.stream29.kodex.app.ui.compose.AssistantMarkdownText
import io.github.stream29.kodex.app.ui.compose.AssistantStreamingMarkdownHost
import io.github.stream29.kodex.app.ui.compose.HistoryReasoningDetail
import io.github.stream29.kodex.app.ui.compose.LocalAssistantMarkdownRaw
import io.github.stream29.kodex.app.ui.compose.describeAssistantMarkdownMath
import io.github.stream29.kodex.app.ui.compose.rememberComposeHistoryContentRenderer
import io.github.stream29.kodex.cli.history.HistoryStreamingContent
import io.github.stream29.kodex.openai.MessagePhase
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

val offscreenAssistantMathTest by testSuite {
    test("history renderer typesets headings, lists, quotes, tables and reasoning") { offscreenTest {
        val source = """
            # Heading ${math("h^2")}

            - List ${math("l_1")}

            > Quote ${math("q_1")}

            | Header ${math("a^2")} | Other |
            | --- | --- |
            | Cell ${math("b_1")} | Body |

            Body ${math("""\frac{1}{2}+x^2""")} end.
        """.trimIndent()
        val scene = OffscreenScene.create(width = 550) {
            val history = rememberComposeHistoryContentRenderer()
            history.AssistantText(source)
            HistoryReasoningDetail("Reasoning ${math("r_1")}")
        }
        try {
            val labels = listOf("Heading", "List", "Quote", "Header", "Cell", "Body $", "Reasoning")
            scene.settle("math in shared Markdown hosts") {
                labels.all { scene.mathPlaceholders(it) == 1 }
            }
            // The text of an inline replacement remains the original source for selection.
            assertTrue(scene.hasText("Body ${math("""\frac{1}{2}+x^2""")} end."))
        } finally { scene.close() }
    } }

    test("history streaming converges through delimiter splits, Raw, replacement and shortening") { offscreenTest {
        val stream = TurnStream(RevertClock(0), TurnClock(1), "math-stream", 0)
        val noLegacy = MutableSharedFlow<AgentStreamEvent>()
        val partial = "Streaming \$x^2"
        val closed = "$partial\$ end"
        var raw by mutableStateOf(false)
        var stored by mutableStateOf<String?>(null)
        var streamText by mutableStateOf("")
        val scene = OffscreenScene.create(width = 420) {
            val renderer = rememberComposeHistoryContentRenderer()
            CompositionLocalProvider(LocalAssistantMarkdownRaw provides raw) {
                val history = stored
                if (history != null) renderer.AssistantText(history) else HistoryStreamingContent(
                    HistoryStreamingItem.Output(
                        HistoryStreamingKind.Message,
                        noLegacy,
                        HistoryStreamingOutput(
                            stream,
                            if (streamText.isEmpty()) emptyList()
                            else listOf(HistoryStreamingPart.Message(0u, MessagePhase.FinalAnswer, streamText)),
                        ),
                    ),
                    renderer,
                )
            }
        }
        try {
            streamText = "Streaming "
            streamText += "\$"
            streamText += "x^2"
            scene.settle("unclosed inline source") { scene.hasText(partial) }
            assertEquals(0, scene.mathPlaceholders("Streaming"))
            streamText += "\$ end"
            scene.settle("closed inline formula") { scene.mathPlaceholders("Streaming") == 1 }
            raw = true
            scene.settle("Raw retains exact Markdown source") {
                scene.hasText(closed) && scene.mathPlaceholders("Streaming") == 0
            }
            raw = false
            scene.settle("rendered again") { scene.mathPlaceholders("Streaming") == 1 }

            val replacement = "Replacement ${math("y_1")} tail"
            streamText = replacement
            scene.settle("replacement formula") { scene.mathPlaceholders("Replacement") == 1 }
            assertFalse(scene.hasText(closed))
            streamText = "Replacement"
            scene.settle("shortened source") { scene.hasText("Replacement") }
            assertEquals(0, scene.mathPlaceholders("Replacement"))
            streamText += replacement.removePrefix("Replacement")
            scene.settle("restored stream formula") { scene.mathPlaceholders("Replacement") == 1 }
            stored = replacement
            scene.settle("stored history formula") { scene.mathPlaceholders("Replacement") == 1 }
        } finally { scene.close() }
    } }

    test("invalid math, currency, escapes and code preserve text and the following formula") { offscreenTest {
        val good = math("x^2")
        val unknown = math("""\notARealCommand{a}""")
        val unbalanced = math("""\frac{a}{b""")
        val scene = OffscreenScene.create(width = 650) {
            AssistantMarkdownText(
                """
                价格 ${'$'}5，公式 $good after

                Currency ${'$'}100 和 ${'$'}50

                Numeric ${math("100")} after

                Code `$good` and \$good and $good after

                Unknown $unknown, then $good after

                Broken $unbalanced, then $good after
                """.trimIndent(),
            )
        }
        try {
            val valid = listOf("价格", "Numeric", "Code", "Unknown", "Broken")
            scene.settle("fallback preserves following formula") { valid.all { scene.mathPlaceholders(it) == 1 } }
            assertTrue(scene.hasText("价格 \$5，公式 $good after"))
            assertTrue(scene.hasText("Currency \$100 和 \$50"))
            assertEquals(0, scene.mathPlaceholders("Currency"))
            assertTrue(scene.hasText("Unknown $unknown, then $good after"))
            assertTrue(scene.hasText("Broken $unbalanced, then $good after"))
        } finally { scene.close() }
    } }

    test("narrow inline text wraps while wide display math scrolls within its host") { offscreenTest {
        val tex = List(15) { "x_{$it}" }.joinToString(" + ")
        val formula = math(tex)
        var width by mutableStateOf(900.dp)
        val scene = OffscreenScene.create(width = 920, height = 700) {
            Box(Modifier.width(width)) {
                AssistantMarkdownText("Inline $formula after\n\n\$\$\n$tex\n\$\$\n\nFollowing text")
            }
        }
        try {
            scene.settle("wide inline host") { scene.mathPlaceholders("Inline") == 1 }
            width = 150.dp
            scene.settle("narrow inline fallback and display scroll") {
                scene.mathPlaceholders("Inline") == 0 && scene.nodes().any {
                    (it.config.getOrNull(SemanticsProperties.HorizontalScrollAxisRange)?.maxValue?.invoke() ?: 0f) > 0f
                }
            }
            val rawLayout = assertNotNull(scene.mathTextLayout("Inline"))
            assertTrue(rawLayout.lineCount > 1)
            assertTrue(rawLayout.size.width <= 150)
            assertTrue(scene.hasText("Following text"))
            val scroll = scene.nodes().first {
                (it.config.getOrNull(SemanticsProperties.HorizontalScrollAxisRange)?.maxValue?.invoke() ?: 0f) > 0f
            }
            assertTrue(scroll.boundsInWindow.width <= 150f)
            val action = assertNotNull(scroll.config.getOrNull(SemanticsActions.ScrollBy)?.action)
            assertTrue(action(60f, 0f))
            scene.settle("display formula scroll moves") {
                (scene.nodes().firstNotNullOfOrNull {
                    it.config.getOrNull(SemanticsProperties.HorizontalScrollAxisRange)
                }?.value?.invoke() ?: 0f) > 0f
            }
        } finally { scene.close() }
    } }

    test("display sums, matrices and alignment use the current theme ink") { offscreenTest {
        val expressions = listOf(
            """\sum_{i=1}^{n} i = \frac{n(n+1)}{2}""",
            """\begin{pmatrix}1&2\\3&4\end{pmatrix}""",
            """\begin{aligned}a&=b\\c&=d\end{aligned}""",
        )
        val source = expressions.joinToString("\n\n") { "\$\$\n$it\n\$\$" }
        suspend fun raster(dark: Boolean): ByteArray {
            val scheme = if (dark) darkColorScheme() else lightColorScheme()
            val scene = OffscreenScene.create(width = 430, height = 400) {
                MaterialTheme(colorScheme = scheme) { AssistantMarkdownText(source) }
            }
            try {
                scene.settle("three described display formulas") {
                    scene.nodes().count {
                        it.config.getOrNull(SemanticsProperties.ContentDescription)?.isNotEmpty() == true
                    } == expressions.size
                }
                return scene.frame()
            } finally { scene.close() }
        }

        // Nothing in this scene draws a background or prose; the painted formula ink changes.
        assertFalse(raster(false).contentEquals(raster(true)))
    } }

    test("adjacent display formulas, paren formulas and CJK use the real Markdown renderer") { offscreenTest {
        val textMode = """p = \text{上下文先验}"""
        val cjk = """f(任务类型) \rightarrow 模型"""
        val listed = """\begin{equation*}p_N p_S\end{equation*}"""
        val alert = """\sigma(s) = \text{split}(s, \text{'.'})"""
        val source = """
            Storage precedes ${parenMath("H")} without an empty line.
            ${displayMath(cjk)}
            ${displayMath(textMode)}
            Body follows directly.

            - Shared miss
              \[$listed\]

            > [!NOTE]
            > ${displayMath(alert)}

            | Result | Meaning |
            | --- | --- |
            | Cell ${parenMath("""a_1""")} | Count |
        """.trimIndent()
        val scene = OffscreenScene.create(width = 680, height = 550) {
            BrowserTheme { AssistantMarkdownText(source) }
        }
        try {
            val descriptions = listOf(cjk, textMode, listed, alert).map { assertNotNull(describeAssistantMarkdownMath(it)) }
            scene.settle("mixed Markdown formula rendering") {
                descriptions.all(scene::hasDescription) &&
                    scene.mathPlaceholders("Storage") == 1 && scene.mathPlaceholders("Cell") == 1
            }
            assertTrue(scene.hasText("Body follows directly."))
            assertTrue(scene.hasText("Shared miss"))
            assertFalse(scene.hasText(displayMath(cjk)))
        } finally { scene.close() }
    } }

    test("unfinished math and invalid TeX show selectable source while other Markdown survives custom blocks") { offscreenTest {
        val partialDollars = "$$\nx_1\n\n+ y"
        val partialBrackets = "\\[\nz^2"
        val invalidDisplay = displayMath("""\notARealCommand{*a*}""")
        val invalidInline = parenMath("""\notARealCommand{_a_}""")
        val code = parenMath("code")
        val linkText = parenMath("label")
        val url = "https://example.test/ref"
        var raw by mutableStateOf(false)
        var streaming by mutableStateOf("""Open \(x^2""")
        val host = AssistantStreamingMarkdownHost()
        val markdown = """
            [ref]: $url

            <!-- an inert HTML block -->

            [Reference][ref] and [ordinary $linkText](https://example.test/).

            - [x] an ordinary list item

            Code `$code`; invalid $invalidInline.

            Not a display: ${displayMath("x")} here.

            > $invalidDisplay
        """.trimIndent()
        val scene = OffscreenScene.create(width = 650, height = 640) {
            CompositionLocalProvider(LocalAssistantMarkdownRaw provides raw) {
                Column {
                    AssistantMarkdownText(partialDollars)
                    AssistantMarkdownText(partialBrackets)
                    AssistantMarkdownText(streaming, host)
                    AssistantMarkdownText(markdown)
                }
            }
        }
        try {
            scene.settle("literal formula and Markdown fallbacks") {
                scene.hasText(partialDollars) && scene.hasText(partialBrackets) &&
                    scene.hasText(streaming) && scene.hasText(invalidDisplay) &&
                    scene.hasText("Reference and ordinary $linkText.") &&
                    scene.hasText("an ordinary list item")
            }
            val links = scene.text("Reference and ordinary $linkText.").config
                .getOrNull(SemanticsProperties.Text).orEmpty()
                .flatMap { it.getLinkAnnotations(0, it.length) }
                .map { (it.item as LinkAnnotation.Url).url }
            assertEquals(listOf(url, "https://example.test/"), links)
            assertFalse(scene.hasText("<!-- an inert HTML block -->"))
            assertFalse(scene.hasText("[ref]: $url"))
            assertTrue(scene.hasText("Not a display: ${displayMath("x")} here."))
            val codeAndInvalid = assertNotNull(scene.mathTextLayout("Code")).layoutInput.text.text
            assertTrue(code in codeAndInvalid)
            assertTrue(invalidInline in codeAndInvalid)
            assertEquals(0, scene.mathPlaceholders("Open"))
            streaming += """\)"""
            scene.settle("streamed paren formula closes") { scene.mathPlaceholders("Open") == 1 }
            raw = true
            scene.settle("Raw keeps literal source including the quote and reference") {
                scene.hasText(markdown) && scene.hasText(streaming) && scene.mathPlaceholders("Open") == 0
            }
        } finally { scene.close() }
    } }
}

private fun math(tex: String) = "\$$tex\$"
private fun parenMath(tex: String) = "\\($tex\\)"
private fun displayMath(tex: String) = "\$\$$tex\$\$"

internal fun OffscreenScene.mathPlaceholders(prefix: String): Int =
    mathTextLayout(prefix)?.placeholderRects?.count { it != null } ?: 0

private fun OffscreenScene.mathTextLayout(prefix: String): TextLayoutResult? {
    val node = nodes().firstOrNull {
        it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { text -> text.text.startsWith(prefix) }
    } ?: return null
    val results = mutableListOf<TextLayoutResult>()
    node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results)
    return results.firstOrNull()
}
