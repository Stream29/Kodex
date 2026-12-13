package io.github.stream29.kodex.app.schedules.view

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.schedules.ScheduleSessionGroup
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

val schedulesSessionMenuTest by testSuite {
    test("Schedule session menu truth table excludes archive/completion/runtime controls and emits unified dot-free header") {
        for (running in listOf(false, true)) for (subtreeIdle in listOf(false, true)) for (awaitingEvent in listOf(false, true)) {
            val session = ScheduleSessionGroup(
                rootAgentId = AgentId(47), title = "Nightly build", expanded = !running, running = running,
                hasPendingAsk = awaitingEvent, environmentOnline = !awaitingEvent, items = emptyList(),
                createdAt = Instant.parse("2030-01-01T08:00:00Z"), updatedAt = Instant.parse("2030-02-01T08:00:00Z"),
                awaitingEvent = awaitingEvent, hasError = running,
            )
            val calls = mutableListOf<String>()
            val menu = scheduleSessionMenu(
                session, if (running) "Build host" else " ", subtreeIdle,
                onCopyId = { text, toast -> calls += "copy:$text:$toast" },
                onToggle = { calls += "toggle" }, onRename = { calls += "rename" },
                onDelete = { calls += "delete" },
            )
            val expectedStatus = buildList {
                add("Scheduled")
                if (running) add("Running")
                if (awaitingEvent) {
                    add("Awaiting reply")
                    add("Awaiting event")
                }
                if (running) add("Error")
                if (awaitingEvent) add("Offline")
            }.joinToString(", ")
            assertEquals(
                listOf(
                    "Nightly build",
                    "Session #47",
                    "Status: $expectedStatus",
                    if (running) "Environment: Build host" else "Environment: Unknown",
                ),
                menu.lines.take(4),
            )
            assertTrue(menu.lines[4].startsWith("Created at: "))
            assertTrue(menu.lines[5].startsWith("Updated at: "))
            assertTrue(menu.lines.none { '\u00B7' in it }, menu.lines.toString())
            val expected = listOf(
                (if (running) "Expand" else "Collapse") to "toggle",
                "Copy session ID" to "copy:47:Session ID copied",
                "Rename" to "rename",
                "Delete" to "delete",
            )
            assertEquals(expected.map { it.first }, menu.actions.map { it.label })
            val canDelete = !running && subtreeIdle
            for (action in menu.actions) {
                assertEquals(action.key == "delete", action.destructive)
                assertEquals(action.key != "delete" || canDelete, action.enabled)
                action.onClick()
            }
            assertEquals(expected.map { it.second }.filterNot { it == "delete" && !canDelete }, calls)
        }
    }
}
