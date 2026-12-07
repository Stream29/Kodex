package io.github.stream29.kodex.cli.sessioncatalog

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.app.sessioncatalog.contract.*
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
        assertEquals(SessionDirectoryLabel("No directory", null), labels[null])
        assertEquals(SessionDirectoryLabel("/", null), labels["/"])
        assertEquals(SessionDirectoryLabel("C:\\", null), labels["C:\\"])
        assertEquals(SessionDirectoryLabel("D:/", null), labels["D:/"])
        assertEquals(SessionDirectoryLabel("proj", "one/common"), labels["/one/common/proj/"])
        assertEquals(SessionDirectoryLabel("proj", "two/common"), labels["/two/common/proj"])
        assertEquals(SessionDirectoryLabel("proj", "dev"), labels["C:\\dev\\proj\\"])
        assertEquals(SessionDirectoryLabel("misc", null), labels["projects\\misc"])
        assertEquals(SessionDirectoryLabel("未设置目录", null), labels["未设置目录"])
    }

    test("manual collapse overrides focus; no focused Agent does not expand the null cwd") {
        val state = SessionGroupsState(groups = listOf("/a", "/b", "/c", null).map {
            group(it)
        })
        fun expanded(s: SessionGroupsState, focus: SessionGroupFocus?) = s.rows(focus)
            .filterIsInstance<SessionGroupRow.Header>().filter { it.expanded }.map { it.cwd }
        assertEquals(listOf("/a", "/b"), expanded(state, null))
        val focus = SessionGroupFocus(SessionGroupKey("", null), SessionRef.BuiltIn(AgentId(9)))
        assertEquals(listOf("/a", "/b", null), expanded(state, focus))
        assertEquals(listOf("/b", "/c"), expanded(
            state.copy(
                manualExpansion = mapOf(
                    SessionGroupKey("", "/a") to false,
                    SessionGroupKey("", "/c") to true,
                    SessionGroupKey("", null) to false,
                ),
            ),
            focus,
        ))
    }

    test("retained unbounded pages are immediately capped again; selection uses typed identity") {
        val entries = (10 downTo 2).map { id ->
            row(id + 100).copy(cwd = "/a")
        } + row(108).copy(ref = SessionRef.Acp(AcpSessionId(108)), cwd = "/a")
        val groupA = SessionGroupKey("", "/a")
        val state = SessionGroupsState(
            groups = listOf(group("/a")),
            pages = mapOf(groupA to SessionGroupRows(entries, 0)),
            expandedLimitGroups = setOf(groupA),
        )
        val focused = SessionGroupFocus(groupA, SessionRef.Acp(AcpSessionId(108)))
        val all = state.rows(focused)
        assertEquals(entries, all.filterIsInstance<SessionGroupRow.Entry>().map { it.entry })
        assertEquals(focused.ref, all.filterIsInstance<SessionGroupRow.Entry>().single { it.selected }.entry.ref)
        assertEquals(SessionGroupRow.Limit("/a", null), all.last())
        val limited = state.copy(expandedLimitGroups = emptySet()).rows(focused)
        val envHeader = limited.first() as SessionGroupRow.EnvironmentHeader
        assertEquals(UnboundEnvironmentTitle, envHeader.title)
        assertTrue(envHeader.expanded)
        val visible = limited.filterIsInstance<SessionGroupRow.Entry>()
        assertEquals(listOf(110, 109, 108, 107, 106), visible.map { it.entry.displayId })
        assertFalse(visible.any { it.selected })
        assertEquals(SessionGroupRow.Limit("/a", 5), limited.last())
    }

    test("a group with archived scheduled rows requires both switches") {
        assertEquals(listOf(SessionGroupRow.Loading), SessionGroupsState().rows(null))
        assertEquals(listOf(SessionGroupRow.Empty), SessionGroupsState(groups = emptyList()).rows(null))
        val archived = row(7).copy(archived = true, hasSchedule = true)
        val unsetKey = SessionGroupKey("", null)
        val state = SessionGroupsState(
            groups = listOf(group(null).copy(hasDefaultVisible = false, hasArchivedAndScheduled = true)),
            pages = mapOf(unsetKey to SessionGroupRows(listOf(archived), 0)),
        )
        assertEquals(listOf(SessionGroupRow.Empty), state.rows(SessionGroupFocus(unsetKey, archived.ref)))
        assertEquals(listOf(SessionGroupRow.Empty), state.copy(showArchived = true).rows(null))
        assertEquals(listOf(SessionGroupRow.Empty), state.copy(showScheduled = true).rows(null))
        val rows = state.copy(showArchived = true, showScheduled = true).rows(null)
        val envHeader = rows.first() as SessionGroupRow.EnvironmentHeader
        assertTrue(envHeader.expanded)
        val header = rows[1] as SessionGroupRow.Header
        assertTrue(header.expanded)
        assertEquals(archived, (rows.last() as SessionGroupRow.Entry).entry)
    }

    test("sessionGroupRows groups by environment, disambiguates paths only within the same environment, and collapses env subtrees") {
        val keyA1 = SessionGroupKey(environmentId = "env-a", cwd = "/tmp/push/shared")
        val keyA2 = SessionGroupKey(environmentId = "env-a", cwd = "/tmp/work/shared")
        val keyB = SessionGroupKey(environmentId = "env-b", cwd = "/tmp/push/shared")
        val entryA1 = row(11, "env-a").copy(name = "Alpha push", cwd = keyA1.cwd)
        val entryB = row(22, "env-b").copy(name = "Bravo task", cwd = keyB.cwd)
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
                group(keyA1.cwd, "env-a").copy(hasRunning = true),
                group(keyA2.cwd, "env-a"),
                group(keyB.cwd, "env-b"),
            ),
            pages = mapOf(
                keyA1 to SessionGroupRows(listOf(entryA1), 0),
                keyB to SessionGroupRows(listOf(entryB), 0),
            ),
        )
        val focus = SessionGroupFocus(keyB, entryB.ref)
        val rows = sessionGroupRows(state, focus, environments)
        val envHeaders = rows.filterIsInstance<SessionGroupRow.EnvironmentHeader>()
        assertEquals(listOf("env-a", "env-b"), envHeaders.map { it.environmentId })
        assertEquals("Alpha Mac", envHeaders[0].title)
        assertEquals(EnvironmentStatus.Online, envHeaders[0].status)
        assertTrue(envHeaders[0].hasRunning)
        assertEquals(2, envHeaders[0].directoryCount)
        assertEquals("Bravo Box", envHeaders[1].title)
        assertEquals(EnvironmentStatus.Offline, envHeaders[1].status)
        assertEquals(1, envHeaders[1].directoryCount)

        val headers = rows.filterIsInstance<SessionGroupRow.Header>()
        assertEquals(listOf(keyA1, keyA2, keyB), headers.map { it.key })
        // Duplicate basenames inside env-a disambiguate against each other; env-b has only one "shared" so subtitle is null.
        assertEquals("push", headers[0].subtitle)
        assertEquals("work", headers[1].subtitle)
        assertEquals(null, headers[2].subtitle)
        assertEquals("Alpha Mac", headers[0].environmentLabel)
        assertEquals("Bravo Box", headers[2].environmentLabel)

        val entries = rows.filterIsInstance<SessionGroupRow.Entry>()
        assertEquals(listOf(keyA1, keyB), entries.map { it.key })
        assertFalse(entries[0].selected)
        assertTrue(entries[1].selected)

        // Collapsing env-a hides its child directories and entries while keeping env-a's aggregated header.
        val collapsedEnvRows = sessionGroupRows(
            state.copy(manualEnvironmentExpansion = mapOf("env-a" to false)),
            focus,
            environments,
        )
        assertEquals(listOf(keyB), collapsedEnvRows.filterIsInstance<SessionGroupRow.Header>().map { it.key })
        assertEquals(listOf(keyB), collapsedEnvRows.filterIsInstance<SessionGroupRow.Entry>().map { it.key })
        val collapsedEnvA = collapsedEnvRows.filterIsInstance<SessionGroupRow.EnvironmentHeader>().first()
        assertFalse(collapsedEnvA.expanded)
        assertTrue(collapsedEnvA.hasRunning)
    }

    test("a single historical group retains its daemon label on its environment header even without an inventory match") {
        val group = group("/workspace", "local")
        val rows = SessionGroupsState(groups = listOf(group)).rows(null)
        val envHeader = rows.filterIsInstance<SessionGroupRow.EnvironmentHeader>().single()
        assertEquals("local", envHeader.title)
        assertEquals(null, envHeader.status)
        val header = rows.filterIsInstance<SessionGroupRow.Header>().single()
        assertEquals("local", header.environmentLabel)
        assertEquals(null, header.subtitle)
        assertEquals(null, header.environmentStatus)
    }
}

private fun row(id: Int, environmentId: String = "") = SessionCatalogRow(
    SessionRef.BuiltIn(AgentId(id)), null, null, environmentId, false, false, false, false, false, null, null,
)

private fun group(cwd: String?, environmentId: String = "") =
    UnifiedSessionGroupSummary(environmentId, cwd, null, false, true, false, false, false)
