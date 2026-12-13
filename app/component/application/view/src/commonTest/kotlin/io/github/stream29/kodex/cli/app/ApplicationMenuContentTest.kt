package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemState
import io.github.stream29.kodex.openai.ContentItem
import kotlin.test.*
import kotlin.time.Duration

val applicationMenuContentTest by testSuite {
    test("tab menu truth table covers root and child, completion, binding availability and running") {
        for (root in listOf(true, false)) for (state in listOf("Open", "Success", "Failure", "Loading", "Failed")) {
            for (running in listOf(true, false)) {
                val ready = state != "Loading" && state != "Failed"
                val outcome = AgentCompletionOutcome.entries.firstOrNull { it.name == state }
                val kind = if (root) "Session" else "Agent"
                val calls = mutableListOf<String>()
                val entries = applicationTabMenuEntries(
                    AgentId(42), "Build", root, ready, outcome, "created", "updated", !running,
                    onCopyText = { text, toast -> calls += "copy:$text:$toast" },
                    onRename = { calls += "rename" }, onClose = { calls += "close" },
                    onCompleteAndClose = { calls += it.name }, onReopen = { calls += "reopen" },
                    onDelete = { calls += "delete" },
                )
                val expected = buildList {
                    add("Copy ${kind.lowercase()} ID" to "copy:42:$kind ID copied")
                    if (ready && root) add("Rename" to "rename")
                    add("Close tab" to "close")
                    if (ready) {
                        if (state == "Open") {
                            add((if (root) "Archive and close" else "Complete as successful and close") to "Success")
                            add("Complete as failed and close" to "Failure")
                        } else add("Reopen" to "reopen")
                        if (root) add("Delete" to "delete")
                    }
                }
                val info = listOf("Build", "$kind #42") + if (ready) listOf("Created at: created", "Updated at: updated") else emptyList()
                assertEquals(info, assertIs<ApplicationMenuEntry.Information>(entries.first()).lines)
                val actions = entries.filterIsInstance<ApplicationMenuEntry.Action>()
                assertEquals(expected.map { it.first }, actions.map { it.label }, "$kind/$state/running=$running")
                for (action in actions) {
                    assertEquals(action.label == "Delete" || action.label == "Complete as failed and close", action.destructive)
                    assertEquals(!(action.label == "Delete" && running), action.enabled)
                    action.onClick()
                }
                assertEquals(expected.map { it.second }.filterNot { running && it == "delete" }, calls)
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
