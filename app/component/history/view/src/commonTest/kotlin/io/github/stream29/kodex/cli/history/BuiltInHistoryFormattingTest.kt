package io.github.stream29.kodex.cli.history

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.WebSearchAction
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.tool.unifiedexec.EnvironmentTerminalRef
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

val builtInHistoryFormattingTest by testSuite {
    test("the ACP await target names the watched session") {
        assertEquals("ACP session #7 stops", AwaitEventInput.AcpSessionStopped(7).description())
        assertEquals("ACP session #7 stops turn turn-2", AwaitEventInput.AcpSessionStopped(7, "turn-2").description())
    }
    test("await history displays Agent IDs and both current and legacy terminal identifiers") {
        val ref = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
        assertEquals("Agent #7 stops", AwaitEventInput.AgentStopped(7).description())
        assertEquals("Terminal ${ref.value} exits", AwaitEventInput.TerminalExited(ref).description())
        assertEquals("Terminal #7 exits", AwaitEventInput.TerminalExited(7).description())
    }
    test("explicit hosted image references exclude opaque payloads") {
        assertNull("aGVsbG8=".readableHostedImageReference())
        assertNull("data:image/png;base64,aGVsbG8=".readableHostedImageReference())
        assertEquals("https://example.test/a.png", "https://example.test/a.png".readableHostedImageReference())
    }
    test("hosted Web retains all queries and explicit unknown actions have no invented operations") {
        assertEquals(
            listOf("Search first", "Search second", "Search third"),
            WebSearchAction.Search("first", listOf("second", "third")).operationTitles(),
        )
        assertTrue(WebSearchAction.Other.operationTitles().isEmpty())
        assertTrue(WebSearchAction.OpenPage().operationTitles().isEmpty())
    }
}
