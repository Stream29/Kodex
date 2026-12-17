package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemState
import io.github.stream29.kodex.app.session.contract.AgentTabRole
import io.github.stream29.kodex.openai.ContentItem
import kotlin.test.*
import kotlin.time.Duration
import kotlin.time.Instant

val applicationMenuContentTest by testSuite {
    test("tab menu truth table strictly separates root archive from subagent completion and renders dot-free status header") {
        val lifecycles = listOf(
            null,
            SessionLifecycle.Active,
            SessionLifecycle.Scheduled,
            SessionLifecycle.Archived(Instant.parse("2026-12-01T00:00:00Z")),
        )
        for (lifecycle in lifecycles) {
            for (ready in listOf(false, true)) {
                for (running in listOf(false, true)) {
                    val calls = mutableListOf<String>()
                    val statusLabels = if (running) listOf("Running", "Error") else emptyList()
                    val entries = applicationTabMenuEntries(
                        agentId = AgentId(42),
                        title = "Build",
                        role = AgentTabRole.Root,
                        openReady = ready,
                        completion = null,
                        createdAt = "created",
                        updatedAt = "updated",
                        deleteEnabled = !running,
                        onCopyText = { text, toast -> calls += "copy:$text:$toast" },
                        onRename = { calls += "rename" },
                        onClose = { calls += "close" },
                        onComplete = { calls += "complete:${it.name}" },
                        onReopen = { calls += "reopen" },
                        onDelete = { calls += "delete" },
                        sessionLifecycle = lifecycle,
                        onSetArchived = { calls += "archive:$it" },
                        onArchiveAndClose = { calls += "archive-and-close" },
                        statusLabels = statusLabels,
                    )
                    val expected = buildList {
                        add("Copy session ID" to "copy:42:Session ID copied")
                        if (ready) add("Rename" to "rename")
                        add("Close tab" to "close")
                        if (ready) {
                            when (lifecycle) {
                                SessionLifecycle.Active -> {
                                    add("Archive" to "archive:true")
                                    add("Archive and close" to "archive-and-close")
                                }
                                is SessionLifecycle.Archived -> add("Unarchive" to "archive:false")
                                SessionLifecycle.Scheduled, null -> Unit
                            }
                            add("Delete" to "delete")
                        }
                    }
                    val lifecycleToken = when (lifecycle) {
                        SessionLifecycle.Active -> "Active"
                        SessionLifecycle.Scheduled -> "Scheduled"
                        is SessionLifecycle.Archived -> "Archived"
                        null -> null
                    }
                    val expectedStatusTokens = listOfNotNull(lifecycleToken) + statusLabels
                    val info = buildList {
                        add("Build")
                        add("Session #42")
                        if (expectedStatusTokens.isNotEmpty()) add("Status: ${expectedStatusTokens.joinToString(", ")}")
                        if (ready) {
                            add("Created at: created")
                            add("Updated at: updated")
                        }
                    }
                    val actualInfo = assertIs<ApplicationMenuEntry.Information>(entries.first()).lines
                    assertEquals(info, actualInfo)
                    assertTrue(actualInfo.none { '\u00B7' in it }, actualInfo.toString())
                    val actions = entries.filterIsInstance<ApplicationMenuEntry.Action>()
                    assertEquals(expected.map { it.first }, actions.map { it.label }, "Root/$lifecycle/ready=$ready/running=$running")
                    assertTrue(actions.none { it.label in setOf("Complete as successful", "Complete as failed", "Reopen", "Stop") })
                    for (action in actions) {
                        assertEquals(action.label == "Delete", action.destructive)
                        assertEquals(!(action.label == "Delete" && running), action.enabled)
                        action.onClick()
                    }
                    assertEquals(
                        expected.map { it.second }.filterNot { running && it == "delete" },
                        calls,
                    )
                }
            }
        }
        for (state in listOf("Open", "Success", "Failure", "Loading", "Failed")) {
            for (running in listOf(false, true)) {
                val ready = state != "Loading" && state != "Failed"
                val outcome = when (state) {
                    "Success" -> AgentStateValue.Completed.Success
                    "Failure" -> AgentStateValue.Completed.Failure(null, false)
                    else -> null
                }
                val calls = mutableListOf<String>()
                val statusLabels = if (running) listOf("Running", "Awaiting reply") else emptyList()
                val entries = applicationTabMenuEntries(
                    agentId = AgentId(77),
                    title = "Worker",
                    role = AgentTabRole.Subagent(parentId = AgentId(42), rootId = AgentId(42)),
                    openReady = ready,
                    completion = outcome,
                    createdAt = "created",
                    updatedAt = "updated",
                    deleteEnabled = !running,
                    onCopyText = { text, toast -> calls += "copy:$text:$toast" },
                    onRename = { calls += "rename" },
                    onClose = { calls += "close" },
                    onComplete = { calls += "complete:${it.name}" },
                    onReopen = { calls += "reopen" },
                    onDelete = { calls += "delete" },
                    sessionLifecycle = null,
                    onSetArchived = { calls += "archive:$it" },
                    onArchiveAndClose = { calls += "archive-and-close" },
                    statusLabels = statusLabels,
                )
                val expected = buildList {
                    add("Copy agent ID" to "copy:77:Agent ID copied")
                    add("Close tab" to "close")
                    if (ready) {
                        if (outcome == null) {
                            add("Complete as successful" to "complete:Success")
                            add("Complete as failed" to "complete:Failure")
                        } else {
                            add("Reopen" to "reopen")
                        }
                    }
                }
                val completionToken = when (outcome) {
                    AgentStateValue.Completed.Success -> "Completed"
                    is AgentStateValue.Completed.Failure -> "Failed"
                    null -> "Open"
                }
                val info = buildList {
                    add("Worker")
                    add("Agent #77")
                    add("Status: ${(listOf(completionToken) + statusLabels).joinToString(", ")}")
                    if (ready) {
                        add("Created at: created")
                        add("Updated at: updated")
                    }
                }
                val actualInfo = assertIs<ApplicationMenuEntry.Information>(entries.first()).lines
                assertEquals(info, actualInfo)
                assertTrue(actualInfo.none { '\u00B7' in it }, actualInfo.toString())
                val actions = entries.filterIsInstance<ApplicationMenuEntry.Action>()
                assertEquals(expected.map { it.first }, actions.map { it.label }, "Child/$state/running=$running")
                assertTrue(actions.none { it.label in setOf("Rename", "Archive", "Archive and close", "Unarchive", "Delete", "Stop") })
                for (action in actions) {
                    assertEquals(action.label == "Complete as failed", action.destructive)
                    assertTrue(action.enabled, "Child completion actions must not be disabled by running: ${action.label}")
                    action.onClick()
                }
                assertEquals(expected.map { it.second }, calls)
            }
        }
    }
    test("non-message history has no optional information and editing is an explicit capability") {
        val calls = mutableListOf<String>()
        val plain = applicationHistoryMenuEntries(null, "not a message timestamp", {}, {}, null)
        assertTrue(plain.all { it is ApplicationMenuEntry.Action })
        assertEquals(listOf("revert-to-here", "fork-from-here"), plain.map { it.key })
        val editable = applicationHistoryMenuEntries(7, "time", { calls += "revert" }, { calls += "fork" }, { calls += "edit" })
        assertEquals(listOf("Index: 7", "Timestamp: time"), assertIs<ApplicationMenuEntry.Information>(editable.first()).lines)
        editable.filterIsInstance<ApplicationMenuEntry.Action>().forEach { it.onClick() }
        assertEquals(listOf("revert", "fork", "edit"), calls)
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
