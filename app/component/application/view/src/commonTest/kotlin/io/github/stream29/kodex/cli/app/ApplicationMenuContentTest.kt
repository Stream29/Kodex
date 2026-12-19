package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemState
import io.github.stream29.kodex.app.session.contract.AgentTabRole
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentSummary
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import kotlin.test.*
import kotlin.time.Duration
import kotlin.time.Instant

val applicationMenuContentTest by testSuite {
    test("tab menu hides Pending tools while running and shows it when idle") {
        val pendingTool = AgentStateValue.ToolPending(
            listOf(PendingReadMedia("call-1", arguments = ReadMediaToolArguments(path = "/tmp/a.png"))),
        )
        val pendingAwait = AgentStateValue.AwaitPending(
            listOf(PendingAwait("call-2", arguments = AwaitEventArguments(message = "wait", timeoutSeconds = 5), timeoutAt = Instant.fromEpochSeconds(5))),
        )
        val toolSummary = AgentSummary(AgentId(10), durablePosition = pendingTool)
        assertEquals(listOf("Running"), tabMenuStatusLabels(toolSummary, null, running = true, completion = null))
        assertEquals(listOf("Pending tools"), tabMenuStatusLabels(toolSummary, null, running = false, completion = null))

        val awaitSummary = AgentSummary(AgentId(11), durablePosition = pendingAwait)
        assertEquals(listOf("Running", "Awaiting event"), tabMenuStatusLabels(awaitSummary, null, running = true, completion = null))
        assertEquals(listOf("Awaiting event"), tabMenuStatusLabels(awaitSummary, null, running = false, completion = null))
    }

    test("unresolved roles never acquire root management actions even with a ready binding") {
        val entries = applicationTabMenuEntries(
            AgentId(7), "Loading", AgentTabRole.Resolving, true, null, null, null, true,
            null, {}, {}, {}, {},
        )
        assertEquals(listOf("copy-id", "close"), entries.filterIsInstance<ApplicationMenuEntry.Action>().map { it.key })
    }

    test("subagent tabs offer Resume only after completion and keep tab actions") {
        var resumed = false
        fun actions(completion: AgentStateValue.Completed?, running: Boolean = false) = applicationTabMenuEntries(
            agentId = AgentId(2), title = "Child", role = AgentTabRole.Subagent(AgentId(1), AgentId(1)),
            openReady = true, completion = completion, createdAt = null, updatedAt = null,
            deleteEnabled = false, onCopyText = null, onRename = {}, onClose = {},
            onResume = { resumed = true }, onDelete = {}, running = running,
        ).filterIsInstance<ApplicationMenuEntry.Action>()
        assertEquals(listOf("copy-id", "close"), actions(null).map { it.key })
        val completed = actions(AgentStateValue.Completed.Success)
        assertEquals(listOf("copy-id", "close", "resume"), completed.map { it.key })
        completed.last().onClick()
        assertTrue(resumed)
        assertFalse(actions(AgentStateValue.Completed.Success, running = true).last().enabled)
    }

    test("only ready entirely textual user messages round trip without trimming") {
        fun ready(content: List<ContentItem>) = MessageHistoryItemState.Ready(StableUserMessage(content), Duration.ZERO)
        assertEquals("  第一行\n\n第二行  ", ready(listOf(ContentItem.InputText("  第一行\n"), ContentItem.OutputText("\n第二行  "))).revertAndEditText())
        assertEquals("", ready(emptyList()).revertAndEditText())
        assertNull(ready(listOf(ContentItem.InputText("text"), ContentItem.InputImage("https://example.invalid/image"))).revertAndEditText())
        assertNull(MessageHistoryItemState.Ready(StableAssistantMessage(listOf(ContentItem.OutputText("text"))), Duration.ZERO).revertAndEditText())
        assertNull(
            MessageHistoryItemState.Failed(
                io.github.stream29.kodex.app.history.contract.HistoryReadFailure(IllegalStateException("History unavailable")),
            ).revertAndEditText(),
        )
        assertNull(null.revertAndEditText())
    }
}
