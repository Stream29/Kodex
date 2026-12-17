package io.github.stream29.kodex.app.ui.compose

import androidx.compose.ui.geometry.Rect
import de.infix.testBalloon.framework.core.testSuite
import org.intellij.markdown.ast.ASTNode
import kotlin.test.*

private fun AssistantMarkdownFrame.diagrams(): List<String> = buildList {
    fun visit(node: ASTNode) {
        mermaidFenceSource(source, node)?.let { add(it) }
        node.children.forEach(::visit)
    }
    visit(markdownState.node)
}

val assistantMermaidBlockTest by testSuite {
    test("only a complete nonempty Mermaid fence in the current AST qualifies") {
        val body = "flowchart LR\n  A --> B"
        assertEquals(listOf(body), parseAssistantMarkdown("```MeRmAiD title\n$body\n````").diagrams())
        assertEquals(listOf(body), parseAssistantMarkdown("> ~~~~mermaid\n> flowchart LR\n>   A --> B\n> ~~~~").diagrams())
        assertEquals(listOf(body), parseAssistantMarkdown("- ```mermaid\n  flowchart LR\n    A --> B\n  ```").diagrams())
        for (text in listOf(
            "````mermaid\n$body\n```", "~~~mermaid\n$body\n```", "```mermaid\n \n```",
            "```mermaid-extra\n$body\n```", "```kotlin mermaid\n$body\n```", "    ```mermaid\n    A\n    ```",
        )) assertTrue(parseAssistantMarkdown(text).diagrams().isEmpty(), text)
    }
    test("a streamed EOF fence starts immediately and is withdrawn when its closing line changes") {
        var text = "intro\n\n```mermaid\ngraph LR\nA-->B\n``"
        val frames = AssistantMarkdownFrames.start(text, 1)
        assertTrue(assertNotNull(frames.frameFor(text)).diagrams().isEmpty())
        text += "`"
        assertTrue(frames.append(text))
        assertEquals(listOf("graph LR\nA-->B"), assertNotNull(frames.frameFor(text)).diagrams())
        text += "invalid"
        assertTrue(frames.append(text))
        assertTrue(assertNotNull(frames.frameFor(text)).diagrams().isEmpty())
    }
    test("preview requests only intersecting or adjacent blocks relative to its clipped origin") {
        val clip = Rect(0f, 50f, 300f, 150f)
        assertEquals(MermaidVisibility.Outside, mermaidVisibility(-80f, -50f, clip))
        assertEquals(MermaidVisibility.Nearby, mermaidVisibility(-80f, 50f, clip))
        assertEquals(MermaidVisibility.Visible, mermaidVisibility(49f, 51f, clip))
        assertEquals(MermaidVisibility.Nearby, mermaidVisibility(150f, 260f, clip))
        assertEquals(MermaidVisibility.Outside, mermaidVisibility(250f, 260f, clip))
        assertEquals(MermaidVisibility.Outside, mermaidVisibility(1f, 2f, Rect.Zero))
    }
}
