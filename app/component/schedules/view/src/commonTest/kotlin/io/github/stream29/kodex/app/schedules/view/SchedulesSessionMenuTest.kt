package io.github.stream29.kodex.app.schedules.view

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.app.schedules.ScheduleSessionGroup
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

val schedulesSessionMenuTest by testSuite {
    test("Schedule session menu truth table preserves order, exact outcomes and disabled deletion") {
        for (completion in listOf(null, AgentCompletionOutcome.Success, AgentCompletionOutcome.Failure)) {
            for (running in listOf(false, true)) for (subtreeIdle in listOf(false, true)) {
                val session = ScheduleSessionGroup(
                    rootAgentId = AgentId(47), title = "Nightly build", expanded = !running, running = running,
                    hasPendingAsk = false, completionStatus = completion, environmentOnline = true, items = emptyList(),
                    createdAt = Instant.parse("2030-01-01T08:00:00Z"), updatedAt = Instant.parse("2030-02-01T08:00:00Z"),
                )
                val calls = mutableListOf<String>()
                val menu = scheduleSessionMenu(
                    session, if (running) "Build host" else " ", subtreeIdle,
                    onCopyId = { text, toast -> calls += "copy:$text:$toast" },
                    onToggle = { calls += "toggle" }, onRename = { calls += "rename" },
                    onSetCompletion = { calls += "completion:$it" }, onDelete = { calls += "delete" },
                )
                assertEquals(
                    listOf("Nightly build", "Index: 47", if (running) "Environment: Build host" else "Environment: Unknown"),
                    menu.lines.take(3),
                )
                assertTrue(menu.lines[3].startsWith("Created at: "))
                assertTrue(menu.lines[4].startsWith("Updated at: "))
                val expected = buildList {
                    add((if (running) "Expand" else "Collapse") to "toggle")
                    add("Copy session ID" to "copy:47:Session ID copied")
                    add("Rename" to "rename")
                    if (completion == null) {
                        add("Complete as successful" to "completion:Success")
                        add("Complete as failed" to "completion:Failure")
                    } else add("Reopen" to "completion:null")
                    add("Delete" to "delete")
                }
                assertEquals(expected.map { it.first }, menu.actions.map { it.label })
                val canDelete = !running && subtreeIdle
                for (action in menu.actions) {
                    assertEquals(action.key == "delete" || action.key == "complete-failure", action.destructive)
                    assertEquals(action.key != "delete" || canDelete, action.enabled)
                    action.onClick()
                }
                assertEquals(expected.map { it.second }.filterNot { it == "delete" && !canDelete }, calls)
            }
        }
    }
}
