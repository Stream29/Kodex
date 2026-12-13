package io.github.stream29.kodex.app.ui.compose

import com.mikepenz.markdown.model.ReferenceLinkHandlerImpl
import com.mikepenz.markdown.model.StreamingMarkdownState
import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.intellij.markdown.IElementType
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMTokenTypes
import org.intellij.markdown.parser.CancellationToken
import org.intellij.markdown.parser.MarkdownParser
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

val assistantMarkdownMathParsingTest by testSuite {
    test("invalid inline closers do not consume the opener of a real formula") {
        for ((sample, expected) in listOf(
            "价格§5（§x^2§）" to listOf("x^2"),
            "价格 §5，公式§x^2§" to listOf("x^2"),
            """价格 §5，公式§\frac{1}{2}§""" to listOf("""\frac{1}{2}"""),
            "Cost §5 (§x^2§)" to listOf("x^2"),
            "价格 §5，§(a+b)§" to listOf("(a+b)"),
            "公式§x^2§和§y^2§" to listOf("x^2", "y^2"),
            "(§100§)" to listOf("100"),
            "§n§th" to listOf("n"),
            "价格 §5，公式 §x^2§。" to listOf("x^2"),
            "§100 和 §50 / §5 or §10" to emptyList(),
            "Total: §100§; wrong: §x§2; valid: §y§" to listOf("100", "y"),
            "§ not math§ and §leading\nnewline§." to emptyList(),
        )) {
            val text = sample.replace('§', '$')
            val frame = parseFrame(text)
            assertEquals(expected, frame.math.map { it.tex }, text)
            assertEquals(frame.math.map { it.node }, frame.markdownState.node.descendantsOf(GFMElementTypes.INLINE_MATH))
            assertTrue(frame.math.all { frame.inlineMath(it.node) === it })
            assertTrue(frame.math.all { it.source == text.substring(it.startOffset, it.endOffset) })
        }
    }

    test("code, escapes, links, images and unsupported delimiters keep their Markdown semantics") {
        val text = """
            `§code§` §x `\(code\)` § and §good§.

            \§escaped§

            \\§even§

            §outer [page \(literal\)](https://example.org/§url§\(z\)) § and ![§alt§](photo.png)

            §§same line§§ and §§§three§§§; \(a\); \[a\]; § partial

            ```math
            §fence§
            ```

                §indented code§
        """.trimIndent().replace('§', '$')
        val frame = parseFrame(text)
        assertEquals(listOf("good", "even", "a"), frame.math.map { it.tex })
        val body = frame.markdownState.node
        assertEquals(2, body.descendantsOf(MarkdownElementTypes.CODE_SPAN).size)
        assertEquals(1, body.descendantsOf(MarkdownElementTypes.CODE_FENCE).size)
        assertEquals(1, body.descendantsOf(MarkdownElementTypes.CODE_BLOCK).size)
        assertEquals(
            listOf("https://example.org/\$url\$\\(z\\)", "photo.png"),
            body.descendantsOf(MarkdownElementTypes.LINK_DESTINATION).map { text.substring(it.startOffset, it.endOffset) },
        )
        assertEquals(1, body.descendantsOf(MarkdownElementTypes.IMAGE).size)
    }

    test("headers and table cells are the actual inline math hosts") {
        val text = """
            # §h§

            §setext§
            ========

            | §head§ | label |
            | --- | --- |
            | §cell§ | §cell§ |
        """.trimIndent().replace('§', '$')
        val frame = parseFrame(text)
        assertEquals(listOf("h", "setext", "head", "cell", "cell"), frame.math.map { it.tex })
        assertEquals(
            listOf(MarkdownTokenTypes.ATX_CONTENT, MarkdownTokenTypes.SETEXT_CONTENT) + List(3) { GFMTokenTypes.CELL },
            frame.math.map { it.host.type },
        )
        assertEquals(5, frame.math.map { it.startOffset }.distinct().size)
    }

    test("both display delimiters interrupt paragraphs and strip only native container prefixes") {
        for ((open, close) in listOf("$$" to "$$", "\\[" to "\\]")) {
            val single = "${open}x^2$close"
            for (prefix in listOf("", "Before\n", "Before\n\n")) {
                for (suffix in listOf("", "\nAfter", "\n\nAfter")) {
                    val frame = parseFrame(prefix + single + suffix)
                    val block = frame.math.single()
                    assertEquals(listOf(GFMElementTypes.BLOCK_MATH), frame.markdownState.node
                        .descendantsOf(GFMElementTypes.BLOCK_MATH).map { it.type })
                    assertSame(block.node, block.host)
                    assertEquals("x^2", block.tex)
                    assertEquals(single, block.source)
                    assertEquals(prefix.length, block.startOffset)
                    assertEquals(prefix.length + single.length, block.endOffset)
                }
            }
            assertEquals(listOf("x^2", "y"), parseFrame("$single\n${open}y$close").math.map { it.tex })
            val listed = parseFrame("- [x] item\n  $open\n  \\sum_i x_i\n  $close\n- next")
            assertEquals("\\sum_i x_i", listed.math.single().tex)
            assertEquals(1, listed.markdownState.node.descendantsOf(GFMTokenTypes.CHECK_BOX).size)
            assertEquals("$open\n\\sum_i x_i\n$close", listed.math.single().source)
            for (quote in listOf("> ", "> > ", "> [!NOTE]\n> ")) {
                val continuation = quote.substringAfterLast('\n')
                val frame = parseFrame("$quote$open\n${continuation} x > y\n$continuation\\quad z\n$continuation$close")
                assertEquals(" x > y\n\\quad z", frame.math.single().tex, quote)
                if ("NOTE" in quote) assertEquals(1, frame.markdownState.node.descendantsOf(GFMElementTypes.ALERT).size)
            }
            val signs = "$open\nx\n\n-\n>\n---\ny\n$close"
            assertEquals("x\n\n-\n>\n---\ny", parseFrame(signs).math.single().tex)
            assertEquals("\\sum_i i", parseFrame("$open\r\n\\sum_i i\r\n$close").math.single().tex)
            val interrupted = parseFrame("> $open\n> x\n\nbody")
            assertTrue(interrupted.math.isEmpty())
            val raw = interrupted.markdownState.node.descendantsOf(UNCLOSED_BLOCK_MATH).single()
            assertEquals("$open\nx", displayMathSource(interrupted.source, raw))
        }
    }

    test("display bodies isolate Markdown syntax without stealing non-math or code") {
        val examples = listOf(
            "§§\\begin{aligned}\na&=b\\\\\nc&=d\n\\end{aligned}§§" to "\\begin{aligned}\na&=b\\\\\nc&=d\n\\end{aligned}",
            "\\[\\begin{cases}\nx&x>0\\\\\n0&x=0\n\\end{cases}\\]" to "\\begin{cases}\nx&x>0\\\\\n0&x=0\n\\end{cases}",
            "§§E = E_{\\text{Edit}} \\;\\sqcup\\; E_{\\text{Local}}§§" to "E = E_{\\text{Edit}} \\;\\sqcup\\; E_{\\text{Local}}",
            "§§x+\\text{E4****}§§" to "x+\\text{E4****}",
        )
        for ((source, tex) in examples) {
            val frame = parseFrame("Before\n" + source.replace('§', '$') + "\nAfter")
            assertEquals(tex, frame.math.single().tex)
            assertEquals(AssistantMarkdownMathMode.Block, frame.math.single().mode)
            assertTrue(frame.markdownState.node.descendantsOf(MarkdownElementTypes.EMPH, MarkdownElementTypes.STRONG).isEmpty())
        }
        for (source in listOf(
            "§§ is PID\nwith **bold**", "§§§three§§§", "§§§§", "\\[\\]", "§§\n§§", "\\[\n\\]",
            "text §§a§§ text", "text \\[a\\] text", "\\\\[x\\]", "\\[note\n\nnext\\]",
            "    §§code§§\n    \\[code\\]", "```math\n§§code§§\n\\[code\\]\n```",
            "§§note\n```\nends§§\n```", "§§note\n\nends§§",
        )) {
            val frame = parseFrame(source.replace('§', '$'))
            assertTrue(frame.math.isEmpty(), source)
            assertTrue(frame.markdownState.node.descendantsOf(GFMElementTypes.BLOCK_MATH).isEmpty(), source)
        }
        assertEquals(1, parseFrame("$$ is PID\nwith **bold**").markdownState.node.descendantsOf(MarkdownElementTypes.STRONG).size)
        for (source in listOf("§§x^2§§\n---", "§§P(Y | C)§§\n---", "§§P(Y | C)§§\n--- | ---")) {
            val frame = parseFrame(source.replace('§', '$'))
            assertEquals(1, frame.math.size)
            assertTrue(frame.markdownState.node.descendantsOf(MarkdownElementTypes.SETEXT_2, GFMElementTypes.TABLE).isEmpty())
        }
    }

    test("paren math shares inline hosts, requires valid TeX, and does not cross an earlier opener or a GFM gap") {
        for ((source, tex) in listOf(
            """中文\(H\)中文""" to "H",
            """\([0, a]\)""" to "[0, a]",
            """\([a + 1, \text{snapshotIndex}]\)""" to """[a + 1, \text{snapshotIndex}]""",
            """\( x^2 + 1 \)""" to "x^2 + 1",
            """\(f(x)\)""" to "f(x)",
            """\(a\)2""" to "a",
            """$5 与 \(x^2\)""" to "x^2",
            """\(partial \(a\)""" to "a",
            """\\\(a\)""" to "a",
        )) {
            val match = parseFrame(source).math.single()
            assertEquals(tex, match.tex, source)
            assertEquals(AssistantMarkdownMathMode.Inline, match.mode)
            assertEquals(match.source, source.substring(match.startOffset, match.endOffset))
        }
        for (source in listOf(
            """`\(a\)`""", """\\(not math\\)""", """\(   \)""", "\\(a\nb\\)", """\(x^2""",
            """\(a `code` b\)""", """\(a [link](https://example.test/) b\)""",
            """\(\notARealCommand{a}\)""", """\(\frac{1}\)""",
        )) {
            val frame = parseFrame(source)
            assertTrue(frame.math.isEmpty(), source)
            assertTrue(frame.markdownState.node.descendantsOf(GFMElementTypes.INLINE_MATH).isEmpty(), source)
        }
    }

    test("the mutable upstream buffer is not the frame and a replacement cannot display its old tree") {
        coroutineScope {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val upstream = ParserStreamingState { chunk ->
                if (chunk == "\$") {
                    entered.complete(Unit)
                    release.await()
                }
            }
            val frames = AssistantMarkdownFrames(5, upstream)
            val partial = "Inline \$x"
            val complete = "$partial\$"
            assertTrue(frames.append(partial))
            val before = assertNotNull(frames.frameFor(partial))
            val append = launch { assertTrue(frames.append(complete)) }
            try {
                entered.await()
                assertEquals(complete, upstream.content.toString())
                assertSame(before, frames.frameFor(complete))
                assertEquals(partial, before.source)
                assertEquals(partial, before.markdownState.content)
                assertTrue(before.math.isEmpty())
            } finally {
                release.complete(Unit)
            }
            append.join()
            val parsed = assertNotNull(frames.frameFor(complete))
            assertEquals("x", parsed.math.single().tex)
            assertTrue(frames.append(complete))
            assertSame(parsed, frames.frameFor(complete))
            assertFalse(frames.append(partial))
            assertNull(frames.frameFor(partial))
            assertFalse(frames.append("Replacement \$z\$"))
            assertNull(frames.frameFor("Replacement \$z\$"))
            val restarted = parseFrame("Replacement \$z\$", revision = 6)
            assertEquals(6, restarted.revision)
            assertEquals("z", restarted.math.single().tex)
        }
    }

    test("fragmented delimiters converge with a single append and stable formulas retain identity") {
        val parser = MarkdownParser(AssistantMarkdownFlavour, cancellationToken = CancellationToken.NonCancellable)
        val types = arrayOf(GFMElementTypes.INLINE_MATH, GFMElementTypes.BLOCK_MATH, UNCLOSED_BLOCK_MATH, EMPTY_BLOCK_MATH)
        fun ASTNode.occurrences() = descendantsOf(*types).map { Triple(it.type, it.startOffset, it.endOffset) }
        fun AssistantMarkdownFrame.formulas() = math.map { listOf(it.startOffset, it.endOffset, it.mode, it.tex, it.source) }
        for (sample in listOf(
            "Before\n§§x§§\n\\[y\\]\nAfter",
            "§§\nx\n\n> y\n§§",
            "\\[\nx\n\ny\n\\]",
            "Before\n§§\\begin{aligned}\nx&=1\n\\end{aligned}§§\n\\[a\nb\\]",
            "> > \\[\n> > x\n> >\n> > y\n> > \\]\n\n- §a§\n  §§b§§",
            "§§\nx\n\ny", "\\[\n\n\\]", "Inline \\(x^2\\) and §y_1§",
            "| §h§ |\n| --- |\n| \\(c\\) |",
        )) {
            val prefix = "Stable \$s\$\n\n"
            val text = prefix + sample.replace('§', '$')
            val frames = AssistantMarkdownFrames.start(prefix, 0)
            val stable = assertNotNull(frames.frameFor(prefix)).math.single()
            for (end in prefix.length + 1..text.length) {
                // Compare every partial frame too: closing after an internal blank must not
                // make the block disappear before the next external blank arrives.
                val partial = text.substring(0, end)
                assertTrue(frames.append(partial))
                val streamed = assertNotNull(frames.frameFor(partial))
                val direct = parser.buildMarkdownTreeFromString(partial as CharSequence)
                assertEquals(direct.occurrences(), streamed.markdownState.node.occurrences(), partial)
                assertEquals(parseAssistantMarkdown(partial).formulas(), streamed.formulas(), partial)
                assertSame(stable, streamed.math.first())
            }
        }
    }

    test("an upstream failure leaves raw text and never reuses the mutated append buffer") {
        val state = ParserStreamingState { chunk ->
            if (chunk.endsWith("missing")) error("Synthetic append failure")
        }
        val frames = AssistantMarkdownFrames(0, state)
        val initial = "Formula \$x\$"
        val failure = "$initial missing"
        assertTrue(frames.append(initial))
        val committed = assertNotNull(frames.frameFor(initial))
        assertTrue(frames.append(failure))
        assertNull(frames.frameFor(failure))
        assertTrue(frames.append(failure))
        assertFalse(frames.append("$failure again"))
        assertEquals(failure, state.content.toString())
        assertEquals(initial, committed.markdownState.content)
        assertEquals("x", committed.math.single().tex)
    }
}

private fun parseFrame(source: String, revision: Int = 0): AssistantMarkdownFrame =
    parseAssistantMarkdown(source, revision)

private class ParserStreamingState(
    private val beforePublish: suspend (String) -> Unit = {},
) : StreamingMarkdownState {
    private val file = AssistantMarkdownStream()
    override val content = StringBuilder()
    override val snapshot = MutableStateFlow(StreamingMarkdownState.Snapshot(emptyList(), emptyList()))
    override val links = MutableStateFlow(emptyMap<String, String?>())
    override val referenceLinkHandler = ReferenceLinkHandlerImpl()

    override suspend fun append(chunk: String): StreamingMarkdownState.Snapshot {
        content.append(chunk)
        beforePublish(chunk)
        return file.append(chunk).also { snapshot.value = it }
    }
}

private fun ASTNode.descendantsOf(vararg types: IElementType): List<ASTNode> = buildList {
    fun visit(node: ASTNode) {
        if (node.type in types) add(node)
        node.children.forEach(::visit)
    }
    visit(this@descendantsOf)
}
