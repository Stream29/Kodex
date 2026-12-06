package io.github.stream29.kodex.cli.settings

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ToolWindowIdTest {
    @Test
    fun acpSessionsSharesTheLeftSideAndKeepsExistingJsonNames() {
        val names = mapOf(
            ToolWindowId.Sessions to "sessions",
            ToolWindowId.HistoryIndex to "history_index",
            ToolWindowId.TerminalSessions to "terminal_sessions",
            ToolWindowId.AcpSessions to "acp_sessions",
        )
        for ((id, name) in names) {
            val encoded = "\"$name\""
            assertEquals(encoded, Json.encodeToString(id))
            assertEquals(id, Json.decodeFromString<ToolWindowId>(encoded))
        }
        val acp = ToolWindowId.AcpSessions
        assertEquals(ToolWindowSide.Left, acp.side)
        assertEquals(acp, acp.toggle(ToolWindowId.Sessions))
        assertEquals(ToolWindowId.Sessions, ToolWindowId.Sessions.toggle(acp))
        assertNull(acp.toggle(acp))
        assertFailsWith<IllegalArgumentException> { acp.toggle(ToolWindowId.HistoryIndex) }
    }
}
