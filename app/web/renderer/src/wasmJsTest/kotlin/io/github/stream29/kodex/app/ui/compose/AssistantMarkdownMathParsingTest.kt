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
import org.intellij.markdown.parser.EmptyStreamingMarkdownFile
import org.intellij.markdown.parser.MarkdownParser
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

val assistantMarkdownMathParsingTest by testSuite {
    test("invalid inline closers do not consume the opener of a real formula") {
        val text = listOf(
            "价格 \$5，公式 \$x^2\$。",
            "\$100 和 \$50 / \$5 or \$10",
            "Total: \$100\$; wrong: \$x\$2; valid: \$y\$",
            "\$ not math\$ and \$leading\nnewline\$.",
        ).joinToString("\n\n")
        val frame = parseFrame(text)
        assertEquals(listOf("x^2", "100", "y"), frame.math.map { it.tex })
        assertEquals(
            frame.math.map { it.node },
            frame.markdownState.node.descendantsOf(GFMElementTypes.INLINE_MATH),
        )
        assertTrue(frame.math.all { frame.inlineMath(it.node) === it })
        assertTrue(frame.math.all { it.source == text.substring(it.startOffset, it.endOffset) })
    }

    test("code, escapes, links, images and unsupported delimiters keep their Markdown semantics") {
        val text = """
            `§code§` §x `code` § and §good§.

            \§escaped§

            \\§even§

            §outer [page](https://example.org/§url§) § and ![§alt§](photo.png)

            §§same line§§ and §§§three§§§; \(a\); \[a\]; § partial

            ```math
            §fence§
            ```

                §indented code§
        """.trimIndent().replace('§', '$')
        val frame = parseFrame(text)
        assertEquals(listOf("good", "even"), frame.math.map { it.tex })
        val body = frame.markdownState.node
        assertEquals(2, body.descendantsOf(MarkdownElementTypes.CODE_SPAN).size)
        assertEquals(1, body.descendantsOf(MarkdownElementTypes.CODE_FENCE).size)
        assertEquals(1, body.descendantsOf(MarkdownElementTypes.CODE_BLOCK).size)
        assertEquals(
            listOf("https://example.org/\$url\$", "photo.png"),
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

    test("only standalone display delimiters in a paragraph qualify, with container-aware TeX") {
        val text = """
            §§
            \sqrt[3]{x}
            §§

            - §§
              \sum_i x_i
              §§

            > > §§
            > >  x > y
            > > \quad z
            > > §§

            prose
            §§
            x
            §§

            §§
            x
            §§ prose

            §§
            §§
        """.trimIndent().replace('§', '$')
        val frame = parseFrame(text)
        assertEquals(listOf("\\sqrt[3]{x}", "  \\sum_i x_i", " x > y\n\\quad z"), frame.math.map { it.tex })
        assertTrue(frame.math.all { it.mode == AssistantMarkdownMathMode.Block })
        assertTrue(frame.math.all { frame.blockMath(it.host) === it })
        assertTrue(frame.math.all { it.source == text.substring(it.startOffset, it.endOffset) })
        assertTrue(parseFrame("\$\$\r\n\\sum_i i\r\n\$\$").math.single().tex == "\\sum_i i")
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
        val text = "Price \$5, formula \$x^2\$.\n\n\$\$\n\\sum_i i\n\$\$\n\n| \$h\$ |\n| --- |\n| \$c\$ |"
        val whole = parseFrame(text)
        val frames = AssistantMarkdownFrames(0, ParserStreamingState())
        for (end in 1..text.length) assertTrue(frames.append(text.substring(0, end)))
        val streamed = assertNotNull(frames.frameFor(text))
        fun AssistantMarkdownFrame.occurrences() = math.map { Triple(it.startOffset, it.endOffset, it.tex) }
        assertEquals(whole.occurrences(), streamed.occurrences())
        val direct = MarkdownParser(AssistantMarkdownFlavour, cancellationToken = CancellationToken.NonCancellable)
            .buildMarkdownTreeFromString(text as CharSequence)
        assertEquals(
            direct.descendantsOf(GFMElementTypes.INLINE_MATH, GFMElementTypes.BLOCK_MATH).map { it.startOffset },
            streamed.math.map { it.startOffset },
        )
        val extension = "$text\n\nAnother \$n\$."
        val stable = streamed.math.first()
        assertTrue(frames.append(extension))
        val extended = assertNotNull(frames.frameFor(extension))
        assertSame(stable, extended.math.first())
        assertEquals("n", extended.math.last().tex)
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

private suspend fun parseFrame(source: String, revision: Int = 0): AssistantMarkdownFrame {
    val frames = AssistantMarkdownFrames(revision, ParserStreamingState())
    assertTrue(frames.append(source))
    return assertNotNull(frames.frameFor(source))
}

private class ParserStreamingState(
    private val beforePublish: suspend (String) -> Unit = {},
) : StreamingMarkdownState {
    private val file = EmptyStreamingMarkdownFile(AssistantMarkdownFlavour)
    override val content = StringBuilder()
    override val snapshot = MutableStateFlow(StreamingMarkdownState.Snapshot(emptyList(), emptyList()))
    override val links = MutableStateFlow(emptyMap<String, String?>())
    override val referenceLinkHandler = ReferenceLinkHandlerImpl()

    override suspend fun append(chunk: String): StreamingMarkdownState.Snapshot {
        content.append(chunk)
        beforePublish(chunk)
        file.append(chunk)
        return StreamingMarkdownState.Snapshot(file.stableChildren.toList(), file.unstableTail.toList())
            .also { snapshot.value = it }
    }
}

private fun ASTNode.descendantsOf(vararg types: IElementType): List<ASTNode> = buildList {
    fun visit(node: ASTNode) {
        if (node.type in types) add(node)
        node.children.forEach(::visit)
    }
    visit(this@descendantsOf)
}
