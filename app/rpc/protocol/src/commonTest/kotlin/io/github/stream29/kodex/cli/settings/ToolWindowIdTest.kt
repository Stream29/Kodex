package io.github.stream29.kodex.cli.settings

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ToolWindowIdTest {
    @Test
    fun toolWindowsKeepJsonNamesAndToggleWithinTheirSide() {
        val names = mapOf(
            ToolWindowId.Sessions to "sessions",
            ToolWindowId.HistoryIndex to "history_index",
            ToolWindowId.TerminalSessions to "terminal_sessions",
            ToolWindowId.Tasks to "tasks",
            ToolWindowId.Schedules to "schedules",
            ToolWindowId.SessionConfig to "session_config",
            ToolWindowId.Subagents to "subagents",
            ToolWindowId.Files to "files",
            ToolWindowId.Preview to "preview",
        )
        for ((id, name) in names) {
            val encoded = "\"$name\""
            assertEquals(encoded, Json.encodeToString(id))
            assertEquals(id, Json.decodeFromString<ToolWindowId>(encoded))
        }
        assertEquals(ToolWindowId.Sessions, Json.decodeFromString<ToolWindowId>("\"acp_sessions\""))
        for (id in ToolWindowId.entries) {
            assertEquals(id, id.toggle(null))
            assertNull(id.toggle(id))
            for (current in ToolWindowId.entries) {
                if (current == id) continue
                if (current.side == id.side) {
                    assertEquals(id, id.toggle(current))
                } else {
                    assertFailsWith<IllegalArgumentException> { id.toggle(current) }
                }
            }
        }
    }
}
