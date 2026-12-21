package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.app.history.contract.item.HistoryMessageEvent
import io.github.stream29.kodex.app.session.contract.AgentTabRole
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentSummary
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import kotlin.test.*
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
        val resolvingActions = applicationTabMenuEntries(
            AgentId(7), "Loading", AgentTabRole.Resolving, true, null, null, null, true,
            null, {}, {}, {}, {},
        ).filterIsInstance<ApplicationMenuEntry.Action>()
        assertEquals(
            listOf("copy-id", "close", "close-others", "close-right", "close-all"),
            resolvingActions.map { it.key },
        )

        val notReadyRootActions = applicationTabMenuEntries(
            AgentId(8), "Loading root", AgentTabRole.Root, false, null, null, null, true,
            null, {}, {}, {}, {}, sessionLifecycle = SessionLifecycle.Active,
        ).filterIsInstance<ApplicationMenuEntry.Action>()
        assertEquals(
            listOf("copy-id", "close", "close-others", "close-right", "close-all"),
            notReadyRootActions.map { it.key },
        )
    }

    test("subagent tabs offer Resume only after completion and keep tab actions") {
        var resumed = false
        fun actions(completion: AgentStateValue.Completed?, running: Boolean = false) = applicationTabMenuEntries(
            agentId = AgentId(2), title = "Child", role = AgentTabRole.Subagent(AgentId(1), AgentId(1)),
            openReady = true, completion = completion, createdAt = null, updatedAt = null,
            deleteEnabled = false, onCopyText = null, onRename = {}, onClose = {},
            onResume = { resumed = true }, onDelete = {}, running = running,
        ).filterIsInstance<ApplicationMenuEntry.Action>()
        assertEquals(
            listOf("copy-id", "close", "close-others", "close-right", "close-all"),
            actions(null).map { it.key },
        )
        val completed = actions(AgentStateValue.Completed.Success)
        assertEquals(
            listOf("copy-id", "close", "close-others", "close-right", "close-all", "resume"),
            completed.map { it.key },
        )
        completed.last().onClick()
        assertTrue(resumed)
        assertFalse(actions(AgentStateValue.Completed.Success, running = true).last().enabled)
    }

    test("batch close actions stay visible in fixed order and gate callbacks on enabled state") {
        var closedSingle = 0
        var closedOthers = 0
        var closedRight = 0
        var closedAll = 0

        val disabledEntries = applicationTabMenuEntries(
            agentId = AgentId(1),
            title = "Root",
            role = AgentTabRole.Root,
            openReady = true,
            completion = null,
            createdAt = null,
            updatedAt = null,
            deleteEnabled = true,
            onCopyText = null,
            onRename = {},
            onClose = { closedSingle++ },
            onResume = {},
            onDelete = {},
            sessionLifecycle = SessionLifecycle.Active,
            closeOthersEnabled = false,
            closeToRightEnabled = false,
            onCloseOthers = { closedOthers++ },
            onCloseToRight = { closedRight++ },
            onCloseAll = { closedAll++ },
        ).filterIsInstance<ApplicationMenuEntry.Action>()

        assertEquals(
            listOf(
                "copy-id", "rename", "close", "close-others", "close-right", "close-all",
                "archive", "archive-and-close", "delete",
            ),
            disabledEntries.map { it.key },
        )
        val disabledByKey = disabledEntries.associateBy { it.key }
        assertEquals("Close tab", disabledByKey.getValue("close").label)
        assertEquals("Close other tabs", disabledByKey.getValue("close-others").label)
        assertEquals("Close tabs to the right", disabledByKey.getValue("close-right").label)
        assertEquals("Close all tabs", disabledByKey.getValue("close-all").label)
        assertTrue(disabledByKey.getValue("close").enabled)
        assertFalse(disabledByKey.getValue("close-others").enabled)
        assertFalse(disabledByKey.getValue("close-right").enabled)
        assertTrue(disabledByKey.getValue("close-all").enabled)
        assertFalse(disabledByKey.getValue("close-others").destructive)
        assertFalse(disabledByKey.getValue("close-right").destructive)
        assertFalse(disabledByKey.getValue("close-all").destructive)

        disabledByKey.getValue("close-others").onClick()
        disabledByKey.getValue("close-right").onClick()
        assertEquals(0, closedOthers)
        assertEquals(0, closedRight)
        disabledByKey.getValue("close-all").onClick()
        assertEquals(1, closedAll)

        val enabledEntries = applicationTabMenuEntries(
            agentId = AgentId(1),
            title = "Loading",
            role = AgentTabRole.Resolving,
            openReady = false,
            completion = null,
            createdAt = null,
            updatedAt = null,
            deleteEnabled = false,
            onCopyText = null,
            onRename = {},
            onClose = { closedSingle++ },
            onResume = {},
            onDelete = {},
            closeOthersEnabled = true,
            closeToRightEnabled = true,
            onCloseOthers = { closedOthers++ },
            onCloseToRight = { closedRight++ },
            onCloseAll = { closedAll++ },
        ).filterIsInstance<ApplicationMenuEntry.Action>().associateBy { it.key }

        assertTrue(enabledEntries.getValue("close-others").enabled)
        assertTrue(enabledEntries.getValue("close-right").enabled)
        assertTrue(enabledEntries.getValue("close-all").enabled)
        enabledEntries.getValue("close").onClick()
        enabledEntries.getValue("close-others").onClick()
        enabledEntries.getValue("close-right").onClick()
        enabledEntries.getValue("close-all").onClick()
        assertEquals(1, closedSingle)
        assertEquals(1, closedOthers)
        assertEquals(1, closedRight)
        assertEquals(2, closedAll)
    }

    test("only entirely textual user messages round trip without trimming") {
        fun user(content: List<ContentItem>) = HistoryMessageEvent.User(StableUserMessage(content))
        assertEquals("  第一行\n\n第二行  ", user(listOf(ContentItem.InputText("  第一行\n"), ContentItem.OutputText("\n第二行  "))).revertAndEditText())
        assertEquals("", user(emptyList()).revertAndEditText())
        assertNull(user(listOf(ContentItem.InputText("text"), ContentItem.InputImage("https://example.invalid/image"))).revertAndEditText())
        assertNull(HistoryMessageEvent.Assistant(AssistantMessage.Final(listOf(ContentItem.OutputText("text")))).revertAndEditText())
        assertNull(null.revertAndEditText())
    }
}
