package io.github.stream29.kodex.cli.sessioncatalog

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupFocus
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupPage
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupsState
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val sessionGroupRowsTest by testSuite {
    test("directory labels preserve exact keys and distinguish duplicate basenames by shortest parents") {
        val labels = groupLabels(listOf(null, "/", "C:\\", "D:/", "/one/common/proj/", "/two/common/proj",
            "C:\\dev\\proj\\", "projects\\misc", "未设置目录"))
        assertEquals(SessionDirectoryLabel("未设置目录", null), labels[null])
        assertEquals(SessionDirectoryLabel("/", null), labels["/"])
        assertEquals(SessionDirectoryLabel("C:\\", null), labels["C:\\"])
        assertEquals(SessionDirectoryLabel("D:/", null), labels["D:/"])
        assertEquals(SessionDirectoryLabel("proj", "one/common"), labels["/one/common/proj/"])
        assertEquals(SessionDirectoryLabel("proj", "two/common"), labels["/two/common/proj"])
        assertEquals(SessionDirectoryLabel("proj", "dev"), labels["C:\\dev\\proj\\"])
        assertEquals(SessionDirectoryLabel("misc", null), labels["projects\\misc"])
        assertEquals(SessionDirectoryLabel("未设置目录", "未设置目录"), labels["未设置目录"])
    }

    test("manual collapse overrides focus; no focused Agent does not expand the null cwd") {
        val state = SessionGroupsState(groups = listOf("/a", "/b", "/c", null).map {
            SessionGroupSummary(it, 1, null, hasRunning = false, hasUnarchived = true)
        })
        fun expanded(s: SessionGroupsState, focus: SessionGroupFocus?) = s.rows(focus)
            .filterIsInstance<SessionGroupRow.Header>().filter { it.expanded }.map { it.cwd }
        assertEquals(listOf("/a", "/b"), expanded(state, null))
        assertEquals(listOf("/a", "/b", null), expanded(state, SessionGroupFocus(null, AgentId(9))))
        assertEquals(listOf("/b", "/c"), expanded(
            state.copy(manualExpansion = mapOf("/a" to false, "/c" to true, null to false)), SessionGroupFocus(null, AgentId(9)),
        ))
    }

    test("retained unbounded pages are immediately capped again; archived rows and selected ID are exact") {
        val entries = (10 downTo 2).map { id ->
            SessionCatalogEntry(rootAgentId = AgentId(100 + id), archived = id == 8)
        }
        val state = SessionGroupsState(
            groups = listOf(SessionGroupSummary("/a", 1, null, hasRunning = false, hasUnarchived = true)),
            pages = mapOf("/a" to SessionGroupPage("/a", 1, entries, 0)),
            expandedLimitGroups = setOf("/a"),
            showArchivedGroups = setOf("/a"),
        )
        val focused = SessionGroupFocus("/a", AgentId(108))
        val all = state.rows(focused)
        assertEquals(entries, all.filterIsInstance<SessionGroupRow.Entry>().map { it.entry })
        assertEquals(AgentId(108), all.filterIsInstance<SessionGroupRow.Entry>().single { it.selected }.entry.rootAgentId)
        assertEquals(SessionGroupRow.Limit("/a", null), all.last())
        val limited = state.copy(
            expandedLimitGroups = emptySet(), showArchivedGroups = emptySet(), showArchivedDirectories = true,
        ).rows(focused)
        val header = limited.first() as SessionGroupRow.Header
        assertTrue(header.canToggleArchived)
        assertFalse(header.showArchived)
        val visible = limited.filterIsInstance<SessionGroupRow.Entry>()
        assertEquals(listOf(110, 109, 107, 106, 105).map(::AgentId), visible.map { it.entry.rootAgentId })
        assertFalse(visible.any { it.selected })
        assertEquals(SessionGroupRow.Limit("/a", 3), limited.last())
    }

    test("archive-only empty state differs from no sessions and the panel switch shows archived rows") {
        assertEquals(listOf(SessionGroupRow.Loading), SessionGroupsState().rows(null))
        assertEquals(listOf(SessionGroupRow.Empty), SessionGroupsState(groups = emptyList()).rows(null))
        val archived = SessionCatalogEntry(AgentId(7), archived = true)
        val state = SessionGroupsState(
            groups = listOf(SessionGroupSummary(null, 7, null, hasRunning = false, hasUnarchived = false)),
            pages = mapOf(null to SessionGroupPage(null, 7, listOf(archived), 0)),
        )
        assertEquals(listOf(SessionGroupRow.OnlyArchived), state.rows(SessionGroupFocus(null, AgentId(7))))
        val rows = state.copy(showArchivedDirectories = true).rows(null)
        val header = rows.first() as SessionGroupRow.Header
        assertTrue(header.expanded)
        assertTrue(header.showArchived)
        assertFalse(header.canToggleArchived)
        assertEquals(archived, (rows.last() as SessionGroupRow.Entry).entry)
    }
}
