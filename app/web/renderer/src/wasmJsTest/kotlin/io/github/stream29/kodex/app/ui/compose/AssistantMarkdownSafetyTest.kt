package io.github.stream29.kodex.app.ui.compose

import androidx.compose.ui.platform.UriHandler
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.application.contract.resolveWorkspaceFileReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val assistantMarkdownSafetyTest by testSuite {
    test("only well-formed HTTP scheme prefixes are admitted") {
        listOf("https://example.test/a?b=1", "HTTP://example.test").forEach {
            assertTrue(isSafeAssistantMarkdownUrl(it), it)
        }
        listOf("", "javascript:alert(1)", "file:///tmp/a", "data:text/html,x", "//example.test",
            " https://example.test", "https://", "https:///a", "https://@evil", "https://example.test\\@evil",
            "https://example.test/\nnext").forEach {
            assertFalse(isSafeAssistantMarkdownUrl(it), it)
        }
    }
    test("unsafe links and failed navigation never escape the handler") {
        val opened = mutableListOf<String>()
        val handler = AssistantMarkdownUriHandler(object : UriHandler {
            override fun openUri(uri: String) {
                opened += uri
                if (uri.endsWith("/fail")) error("private URL must not be logged")
            }
        })
        handler.openUri("javascript:alert(1)")
        handler.openUri("https://example.test/fail")
        handler.openUri("https://example.test/ok")
        assertEquals(listOf("https://example.test/fail", "https://example.test/ok"), opened)
    }
    test("file URIs route only through workspace resolution and never fall back to the browser") {
        val root = "/Users/stream/ACodeSpace/push/BuildKodex"
        val browserOpened = mutableListOf<String>()
        val workspaceOpened = mutableListOf<String>()
        val handler = AssistantMarkdownUriHandler(
            delegate = object : UriHandler {
                override fun openUri(uri: String) { browserOpened += uri }
            },
            workspaceReference = { ref ->
                val resolved = resolveWorkspaceFileReference(root, ref) ?: return@AssistantMarkdownUriHandler false
                workspaceOpened += resolved
                true
            },
        )
        handler.openUri("file://$root/kanban/planning/2026-12-13-unify-cli-clikt-math-model.md")
        handler.openUri("file://$root/Kodex/settings.gradle.kts#L69-L71")
        handler.openUri("./kanban/planning/2026-12-13-unify-cli-clikt-math-model.md")
        handler.openUri("$root/Kodex/settings.gradle.kts")
        handler.openUri("file://remote-host$root/Kodex/settings.gradle.kts")
        handler.openUri("file:///etc/passwd")
        handler.openUri("file:/$root/Kodex/settings.gradle.kts")
        handler.openUri("https://example.test/docs")
        assertEquals(
            listOf(
                "$root/kanban/planning/2026-12-13-unify-cli-clikt-math-model.md",
                "$root/Kodex/settings.gradle.kts",
                "$root/kanban/planning/2026-12-13-unify-cli-clikt-math-model.md",
                "$root/Kodex/settings.gradle.kts",
            ),
            workspaceOpened,
        )
        assertEquals(listOf("https://example.test/docs"), browserOpened)
    }
}
