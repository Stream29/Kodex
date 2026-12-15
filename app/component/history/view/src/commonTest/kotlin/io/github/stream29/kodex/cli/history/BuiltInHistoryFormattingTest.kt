package io.github.stream29.kodex.cli.history

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTurnAborted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.openai.WebSearchAction
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

val builtInHistoryFormattingTest by testSuite {
    test("web.run history ignores retired commands and distinguishes empty from malformed input") {
        fun checkSummaries(input: String, completed: String, failed: String, ongoing: String) {
            assertEquals(completed, customToolSummary("web.run", null, input, failed = false), input)
            assertEquals(failed, customToolSummary("web.run", null, input, failed = true), input)
            assertEquals(ongoing, customToolOngoingSummary("web.run", null, input), input)
        }

        val legacy = """"image_query":[{"q":"old"}]"""
        val find = """"find":[{"ref_id":"p","pattern":"x"}]"""
        val open = """"open":[{"ref_id":"p"}]"""
        for (input in listOf("""{$legacy}""", """{"search_query":[],"response_length":"short"}""")) {
            checkSummaries(input, "Use web search", "Failed to use web search", "Using web search")
        }
        checkSummaries(
            """{$legacy,$find,$open,"search_query":[{"q":"new"}]}""",
            "Search the web: new", "Failed to search the web: new", "Searching the web: new",
        )
        checkSummaries(
            """{$legacy,$find,$open,"search_query":[]}""",
            "Open a web page", "Failed to open a web page", "Opening a web page",
        )
        checkSummaries(
            """{$legacy,$find,"open":[]}""",
            "Search a web page for text", "Failed to search a web page for text", "Searching a web page for text",
        )
        for (input in listOf("{", """{$legacy,"open":false}""")) {
            checkSummaries(input, "Search the web", "Failed to search the web", "Searching the web")
        }
    }

    test("terminal history distinguishes an opaque disconnected terminal from a legacy exited session") {
        val ref = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
        val disconnected = StableTerminalExitedEvent(
            terminalId = ref, name = "Check output", command = "printf ok", status = StableTerminalExitedEvent.Status.Disconnected,
        )
        assertEquals("Check output (terminal ${ref.value}: disconnected (exit code unknown))", disconnected.terminalExitSummary())
        assertEquals("failed", disconnected.terminalExitHistoryStatus())
        val legacy = StableTerminalExitedEvent(7, "Check output", "printf ok", 0)
        assertEquals("Check output (terminal #7: exit 0)", legacy.terminalExitSummary())
        assertEquals("completed", legacy.terminalExitHistoryStatus())
    }

    test("recorded terminal context omits default notify_on_exit=true and keeps explicit notify_on_exit=false") {
        val defaultNotify = SpawnTerminalArguments("printf ok", "Check output", timeout = 0, notifyOnExit = true)
        assertEquals("spawn_terminal; timeout=0 seconds", defaultNotify.expandedCommandContext())
        val explicitFalse = SpawnTerminalArguments("printf ok", "Check output", timeout = 0, notifyOnExit = false)
        assertEquals("spawn_terminal; timeout=0 seconds; notify_on_exit=false", explicitFalse.expandedCommandContext())
    }

    test("spawn_terminal is classified as a redesigned internal tool with a clean ongoing summary") {
        assertTrue(isRedesignedInternalCall("spawn_terminal"))
        assertTrue(isRedesignedInternalCall("exec_command"))
        assertTrue(isRedesignedInternalCall("write_stdin"))
        assertEquals("Running a command", functionToolOngoingSummary("spawn_terminal", null))
    }

    test("work group title falls back to commits only when there are no actions") {
        assertEquals("Take 1 action", workGroupTitle(1, 3))
        assertEquals("Take 2 actions", workGroupTitle(2, 1))
        assertEquals("1 commit", workGroupTitle(0, 1))
        assertEquals("3 commits", workGroupTitle(0, 3))
    }

    test("turn aborted titles map every abort reason cleanly") {
        assertEquals("Turn cancelled", StableTurnAborted(TurnAbortReason.Cancelled).historyTitle())
        assertEquals("Turn interrupted", StableTurnAborted(TurnAbortReason.Interrupted).historyTitle())
        assertEquals("Turn failed", StableTurnAborted(TurnAbortReason.Failed).historyTitle())
        assertEquals(
            "Turn stopped (max_tokens)",
            StableTurnAborted(TurnAbortReason.NonMessageStop, rawStopReason = "max_tokens").historyTitle(),
        )
        assertEquals("Turn stopped", StableTurnAborted(TurnAbortReason.NonMessageStop).historyTitle())
    }
    test("containsInlineMedia only flags genuine media payloads and expandedJsonDetail does not truncate at 512 chars") {
        val longValue = "x".repeat(700)
        val regularPayload = JsonObject(
            mapOf(
                "status" to JsonPrimitive("ok"),
                "data" to JsonObject(
                    mapOf(
                        "rows" to JsonArray(listOf(JsonPrimitive(1), JsonPrimitive(2))),
                        "payload" to JsonPrimitive(longValue),
                    ),
                ),
            ),
        )
        assertFalse(regularPayload.containsInlineMedia())
        val detail = regularPayload.expandedJsonDetail()
        assertTrue(detail.length > 700)
        assertTrue(longValue in detail)

        val plainStringData = JsonObject(mapOf("data" to JsonPrimitive("plain text")))
        assertFalse(plainStringData.containsInlineMedia())

        val imageTyped = JsonObject(mapOf("type" to JsonPrimitive("image"), "data" to JsonPrimitive("AAAA")))
        assertTrue(imageTyped.containsInlineMedia())
        assertEquals("[inline image, 4 characters]", imageTyped.expandedJsonDetail())

        val mimeImage = JsonObject(mapOf("mimeType" to JsonPrimitive("image/png"), "data" to JsonPrimitive("AAAA")))
        assertTrue(mimeImage.containsInlineMedia())
        assertEquals("[inline image, 4 characters]", mimeImage.expandedJsonDetail())

        val dataUri = JsonObject(mapOf("image_url" to JsonPrimitive("data:image/png;base64,AAA")))
        assertTrue(dataUri.containsInlineMedia())
        assertTrue(JsonPrimitive("data:image/png;base64,AAA").containsInlineMedia())
    }
    test("await history displays Agent IDs and both current and legacy terminal identifiers") {
        val ref = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
        assertEquals("Agent #7 stops", AwaitEventInput.AgentStopped(7).description())
        assertEquals("Terminal ${ref.value} exits", AwaitEventInput.TerminalExited(ref).description())
        assertEquals("Terminal legacy session 7 exits", AwaitEventInput.TerminalExited(7).description())
    }
    test("explicit hosted image references exclude opaque payloads") {
        assertNull("aGVsbG8=".readableHostedImageReference())
        assertNull("data:image/png;base64,aGVsbG8=".readableHostedImageReference())
        assertEquals("https://example.test/a.png", "https://example.test/a.png".readableHostedImageReference())
    }
    test("hosted Web retains non-blank queries and explicit unknown actions have no invented operations") {
        assertEquals(
            listOf("Search first", "Search second", "Search third"),
            WebSearchAction.Search("first", listOf("  ", "second", "third")).operationTitles(),
        )
        assertTrue(WebSearchAction.Other.operationTitles().isEmpty())
        assertTrue(WebSearchAction.OpenPage().operationTitles().isEmpty())
        assertTrue(WebSearchAction.OpenPage("   ").operationTitles().isEmpty())
    }
}
