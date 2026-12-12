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
        for (id in listOf(ToolWindowId.Tasks, ToolWindowId.Schedules, ToolWindowId.Files)) {
            assertEquals(ToolWindowSide.Left, id.side)
            assertEquals(id, id.toggle(ToolWindowId.Sessions))
            assertEquals(ToolWindowId.Sessions, ToolWindowId.Sessions.toggle(id))
            assertNull(id.toggle(id))
            assertFailsWith<IllegalArgumentException> { id.toggle(ToolWindowId.HistoryIndex) }
        }
        assertEquals(ToolWindowSide.Right, ToolWindowId.SessionConfig.side)
        assertEquals(ToolWindowId.SessionConfig, ToolWindowId.SessionConfig.toggle(null))
        assertEquals(ToolWindowId.SessionConfig, ToolWindowId.SessionConfig.toggle(ToolWindowId.HistoryIndex))
        assertEquals(ToolWindowId.HistoryIndex, ToolWindowId.HistoryIndex.toggle(ToolWindowId.SessionConfig))
        assertNull(ToolWindowId.SessionConfig.toggle(ToolWindowId.SessionConfig))
        assertFailsWith<IllegalArgumentException> { ToolWindowId.SessionConfig.toggle(ToolWindowId.Sessions) }
        assertEquals(ToolWindowSide.Right, ToolWindowId.Subagents.side)
        assertEquals(ToolWindowId.Subagents, ToolWindowId.Subagents.toggle(ToolWindowId.HistoryIndex))
        assertEquals(ToolWindowSide.Right, ToolWindowId.Preview.side)
        assertEquals(ToolWindowId.Preview, ToolWindowId.Preview.toggle(ToolWindowId.HistoryIndex))
        assertNull(ToolWindowId.Preview.toggle(ToolWindowId.Preview))
    }
}
