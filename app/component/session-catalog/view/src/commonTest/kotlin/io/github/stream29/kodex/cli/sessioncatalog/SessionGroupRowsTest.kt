package io.github.stream29.kodex.cli.sessioncatalog

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupFocus
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupKey
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupPage
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupsState
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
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
            SessionGroupSummary(it, null, hasRunning = false, hasUnarchived = true)
        })
        fun expanded(s: SessionGroupsState, focus: SessionGroupFocus?) = s.rows(focus)
            .filterIsInstance<SessionGroupRow.Header>().filter { it.expanded }.map { it.cwd }
        assertEquals(listOf("/a", "/b"), expanded(state, null))
        assertEquals(listOf("/a", "/b", null), expanded(state, SessionGroupFocus(null, AgentId(9))))
        assertEquals(listOf("/b", "/c"), expanded(
            state.copy(
                manualExpansion = mapOf(
                    SessionGroupKey(cwd = "/a") to false,
                    SessionGroupKey(cwd = "/c") to true,
                    SessionGroupKey(cwd = null) to false,
                ),
            ),
            SessionGroupFocus(null, AgentId(9)),
        ))
    }

    test("retained unbounded pages are immediately capped again; archived rows and selected ID are exact") {
        val entries = (10 downTo 2).map { id ->
            SessionCatalogEntry(rootAgentId = AgentId(100 + id), archived = id == 8)
        }
        val groupA = SessionGroupKey(cwd = "/a")
        val state = SessionGroupsState(
            groups = listOf(SessionGroupSummary("/a", null, hasRunning = false, hasUnarchived = true)),
            pages = mapOf(groupA to SessionGroupPage("/a", entries, 0)),
            expandedLimitGroups = setOf(groupA),
            showArchivedGroups = setOf(groupA),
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
        val unsetKey = SessionGroupKey(cwd = null)
        val state = SessionGroupsState(
            groups = listOf(SessionGroupSummary(null, null, hasRunning = false, hasUnarchived = false)),
            pages = mapOf(unsetKey to SessionGroupPage(null, listOf(archived), 0)),
        )
        assertEquals(listOf(SessionGroupRow.OnlyArchived), state.rows(SessionGroupFocus(null, AgentId(7))))
        val rows = state.copy(showArchivedDirectories = true).rows(null)
        val header = rows.first() as SessionGroupRow.Header
        assertTrue(header.expanded)
        assertTrue(header.showArchived)
        assertFalse(header.canToggleArchived)
        assertEquals(archived, (rows.last() as SessionGroupRow.Entry).entry)
    }

    test("sessionGroupRows disambiguates identical cwd across environments and projects environment label and status") {
        val keyA = SessionGroupKey(environmentId = "env-a", cwd = "/tmp/shared")
        val keyB = SessionGroupKey(environmentId = "env-b", cwd = "/tmp/shared")
        val entryA = SessionCatalogEntry(AgentId(11), name = "Alpha task", environmentId = "env-a")
        val entryB = SessionCatalogEntry(AgentId(22), name = "Bravo task", environmentId = "env-b")
        val environments = listOf(
            EnvironmentDescriptor(
                environmentId = EnvironmentId("env-a"),
                displayName = "Alpha Mac",
                osPlatform = OsPlatform.Macos,
                hostname = "alpha.local",
                capabilities = EnvironmentCapabilities(),
                status = EnvironmentStatus.Online,
            ),
            EnvironmentDescriptor(
                environmentId = EnvironmentId("env-b"),
                displayName = "Bravo Box",
                osPlatform = OsPlatform.Linux,
                hostname = "bravo.local",
                capabilities = EnvironmentCapabilities(),
                status = EnvironmentStatus.Offline,
            ),
        )
        val state = SessionGroupsState(
            groups = listOf(
                SessionGroupSummary("/tmp/shared", null, hasRunning = false, hasUnarchived = true, environmentId = "env-a"),
                SessionGroupSummary("/tmp/shared", null, hasRunning = false, hasUnarchived = true, environmentId = "env-b"),
            ),
            pages = mapOf(
                keyA to SessionGroupPage("/tmp/shared", listOf(entryA), 0, environmentId = "env-a"),
                keyB to SessionGroupPage("/tmp/shared", listOf(entryB), 0, environmentId = "env-b"),
            ),
        )
        val focus = SessionGroupFocus(cwd = "/tmp/shared", agentId = AgentId(22), environmentId = "env-b")
        val rows = sessionGroupRows(state, focus, environments)
        val headers = rows.filterIsInstance<SessionGroupRow.Header>()
        assertEquals(listOf(keyA, keyB), headers.map { it.key })
        assertEquals("Alpha Mac", headers[0].environmentLabel)
        assertEquals(EnvironmentStatus.Online, headers[0].environmentStatus)
        assertEquals("Alpha Mac", headers[0].subtitle)
        assertEquals("Bravo Box", headers[1].environmentLabel)
        assertEquals(EnvironmentStatus.Offline, headers[1].environmentStatus)
        assertEquals("Bravo Box (offline)", headers[1].subtitle)

        val entries = rows.filterIsInstance<SessionGroupRow.Entry>()
        assertEquals(listOf(keyA, keyB), entries.map { it.key })
        assertFalse(entries[0].selected)
        assertTrue(entries[1].selected)
    }

    test("a single historical group retains its daemon label even without an inventory match") {
        val group = SessionGroupSummary("/workspace", null, hasRunning = false, hasUnarchived = true, environmentId = "local")
        val header = SessionGroupsState(groups = listOf(group)).rows(null).filterIsInstance<SessionGroupRow.Header>().single()
        assertEquals("local", header.environmentLabel)
        assertEquals("local", header.subtitle)
        assertEquals(null, header.environmentStatus)
    }
}
