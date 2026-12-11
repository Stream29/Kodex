package io.github.stream29.kodex.cli.history

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTurnAborted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.openai.WebSearchAction
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.tool.unifiedexec.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.unifiedexec.SpawnTerminalArguments
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

val builtInHistoryFormattingTest by testSuite {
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

    test("recorded terminal context includes the timeout and notification setting") {
        val args = SpawnTerminalArguments("printf ok", "Check output", timeout = 0, notifyOnExit = false)
        assertEquals("spawn_terminal; timeout=0 seconds; notify_on_exit=false", args.expandedCommandContext())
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
    test("protocol-neutral AgentStreamEvent reducer accumulates text, reasoning, tool, and unknown states") {
        var snapshot = StreamingResponseSnapshot()
        snapshot = snapshot.reduce(AgentStreamEvent.MessageStarted(role = "assistant"))
        snapshot = snapshot.reduce(AgentStreamEvent.TextDelta(slot = "0", delta = "Hello"))
        snapshot = snapshot.reduce(AgentStreamEvent.TextDelta(slot = "0", delta = " world"))
        assertEquals("assistant", snapshot.messageRole)
        assertEquals(listOf(StreamingTextPart("0", "Hello world", true)), snapshot.messageParts)

        snapshot = snapshot.reduce(AgentStreamEvent.ReasoningStarted(initialSummary = "Step 1"))
        snapshot = snapshot.reduce(AgentStreamEvent.ReasoningDelta(slot = "0", delta = " -> 2"))
        assertEquals(listOf(StreamingTextPart("0", "Step 1 -> 2", true)), snapshot.reasoningSummaryParts)

        snapshot = snapshot.reduce(
            AgentStreamEvent.ToolCallStarted(
                callId = "tc-1",
                name = "read_file",
                kind = "read",
                summary = "Read file",
                status = "in_progress",
                initialInput = "{\"path\":",
            ),
        )
        snapshot = snapshot.reduce(AgentStreamEvent.ToolInputDelta(slot = "tc-1", delta = "\"a.kt\"}"))
        snapshot = snapshot.reduce(AgentStreamEvent.ToolStatusChanged(status = "completed", summary = "Read a.kt"))
        assertEquals("Read a.kt", snapshot.toolSummary)
        assertEquals("completed", snapshot.toolStatus)
        assertEquals(listOf(StreamingTextPart("tc-1", "{\"path\":\"a.kt\"}", true)), snapshot.toolInputParts)

        snapshot = snapshot.reduce(AgentStreamEvent.UnknownItem(diagnostic = "opaque"))
        assertEquals("opaque", snapshot.unknownDiagnostic)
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
