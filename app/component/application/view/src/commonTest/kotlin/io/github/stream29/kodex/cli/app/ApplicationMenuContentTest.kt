package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemState
import io.github.stream29.kodex.cli.components.formatPopupTimestamp
import io.github.stream29.kodex.openai.ContentItem
import kotlinx.datetime.TimeZone
import kotlin.test.*
import kotlin.time.Duration
import kotlin.time.Instant

val applicationMenuContentTest by testSuite {
    test("ACP entries keep four actions, loading and Running only gate the appropriate writes") {
        val id = AcpSessionId(9)
        val created = Instant.fromEpochSeconds(6)
        val updated = Instant.fromEpochSeconds(12)
        val summary = AcpSessionSummary(
            id, "cfg-desktop", "Desktop ACP", "desktop", "/workspace", "Review", online = true,
            state = AcpSessionStateValue.Idle, createdAt = created, updatedAt = updated,
        )
        val calls = mutableListOf<String>()
        fun entries(session: AcpSessionSummary?) = applicationAcpTabMenuEntries(
            id, session, { calls += "rename" }, { calls += "close" }, { calls += "archive" },
            { calls += "unarchive" }, { calls += "delete" },
        )
        val active = entries(summary)
        val zone = TimeZone.currentSystemDefault()
        assertEquals(listOf(
            ApplicationMenuEntry.Information("acp-session-title-information", listOf("Review", "ACP Session #9")),
            ApplicationMenuEntry.Information("acp-session-meta-information", listOf(
                "Environment: desktop", "Created at: ${formatPopupTimestamp(created, zone)}",
                "Updated at: ${formatPopupTimestamp(updated, zone)}",
            )),
        ), active.filterIsInstance<ApplicationMenuEntry.Information>())
        val actions = active.filterIsInstance<ApplicationMenuEntry.Action>()
        assertEquals(listOf("rename", "close", "close-and-archive", "delete"), actions.map { it.key })
        assertEquals(listOf("Rename Session", "Close ACP tab", "Archive Session and close tab", "Delete Session"), actions.map { it.label })
        assertTrue(actions.all { it.enabled })
        actions.forEach { it.onClick() }
        val archived = entries(summary.copy(archived = true, title = " ", environmentName = ""))
        val info = archived.filterIsInstance<ApplicationMenuEntry.Information>()
        assertEquals(listOf("Session 9", "ACP Session #9"), info.first().lines)
        assertEquals(2, info.last().lines.size)
        val unarchive = archived.filterIsInstance<ApplicationMenuEntry.Action>()[2]
        assertEquals("unarchive", unarchive.key)
        assertEquals("Unarchive Session", unarchive.label)
        assertTrue(unarchive.enabled)
        unarchive.onClick()
        assertEquals(listOf("rename", "close", "archive", "delete", "unarchive"), calls)
        val running = entries(summary.copy(state = AcpSessionStateValue.Running("turn", AcpRunningPhase.Started)))
        assertEquals(listOf(true, true, true, false), running.filterIsInstance<ApplicationMenuEntry.Action>().map { it.enabled })
        val stopped = entries(summary.copy(online = false, state = AcpSessionStateValue.Stopped))
        assertTrue("Status: Stopped" in stopped.filterIsInstance<ApplicationMenuEntry.Information>().last().lines)
        assertTrue(stopped.filterIsInstance<ApplicationMenuEntry.Action>().single { it.key == "delete" }.enabled)
        val recovering = entries(summary.copy(online = false, state = AcpSessionStateValue.Detached(), awaitingRecovery = true))
        assertTrue("Status: Awaiting recovery" in recovering.filterIsInstance<ApplicationMenuEntry.Information>().last().lines)
        val loading = entries(null)
        assertEquals(listOf("Session 9", "ACP Session #9"), loading.filterIsInstance<ApplicationMenuEntry.Information>().single().lines)
        assertEquals(listOf(false, true, false, false), loading.filterIsInstance<ApplicationMenuEntry.Action>().map { it.enabled })
    }

    test("tab information is optional and actions retain ordering and exact callbacks") {
        val calls = mutableListOf<String>()
        val entries = applicationTabMenuEntries(
            AgentId(42), "created", null, { calls += "rename" }, { calls += "close" },
            { calls += "archive" }, { calls += "delete" },
        )
        assertEquals(listOf("Session #42", "Created at: created"), assertIs<ApplicationMenuEntry.Information>(entries.first()).lines)
        val actions = entries.filterIsInstance<ApplicationMenuEntry.Action>()
        assertEquals(listOf("rename", "close", "close-and-archive", "delete"), actions.map { it.key })
        assertEquals(listOf("Rename Session", "Close Agent tab", "Archive Session and close tab", "Delete Session"), actions.map { it.label })
        actions.forEach { it.onClick() }
        assertEquals(listOf("rename", "close", "archive", "delete"), calls)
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
        assertNull(MessageHistoryItemState.Failed.revertAndEditText())
        assertNull(null.revertAndEditText())
    }
}
