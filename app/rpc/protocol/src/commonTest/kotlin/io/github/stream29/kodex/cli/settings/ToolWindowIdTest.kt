package io.github.stream29.kodex.cli.settings

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ToolWindowIdTest {
    @Test
    fun leftToolsShareTheirSideAndKeepExistingJsonNames() {
        val names = mapOf(
            ToolWindowId.Sessions to "sessions",
            ToolWindowId.HistoryIndex to "history_index",
            ToolWindowId.TerminalSessions to "terminal_sessions",
            ToolWindowId.Tasks to "tasks",
            ToolWindowId.Schedules to "schedules",
        )
        for ((id, name) in names) {
            val encoded = "\"$name\""
            assertEquals(encoded, Json.encodeToString(id))
            assertEquals(id, Json.decodeFromString<ToolWindowId>(encoded))
        }
        assertEquals(ToolWindowId.Sessions, Json.decodeFromString<ToolWindowId>("\"acp_sessions\""))
        for (id in listOf(ToolWindowId.Tasks, ToolWindowId.Schedules)) {
            assertEquals(ToolWindowSide.Left, id.side)
            assertEquals(id, id.toggle(ToolWindowId.Sessions))
            assertEquals(ToolWindowId.Sessions, ToolWindowId.Sessions.toggle(id))
            assertNull(id.toggle(id))
            assertFailsWith<IllegalArgumentException> { id.toggle(ToolWindowId.HistoryIndex) }
        }
    }
}
