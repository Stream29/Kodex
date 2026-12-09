package io.github.stream29.kodex.cli.sessioncatalog

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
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
        val focus = SessionGroupFocus(SessionGroupKey("", null), AgentId(9))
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

    test("retained unbounded pages are immediately capped again; selection uses unified AgentId") {
        val entries = (10 downTo 2).map { id ->
            row(id + 100).copy(cwd = "/a")
        } + row(208).copy(cwd = "/a", runnerKind = SessionRunnerKind.Acp, clientConfigId = "acp-1")
        val groupA = SessionGroupKey("", "/a")
        val state = SessionGroupsState(
            groups = listOf(group("/a")),
            pages = mapOf(groupA to SessionGroupRows(entries, 0)),
            expandedLimitGroups = setOf(groupA),
        )
        val focused = SessionGroupFocus(groupA, AgentId(208))
        val all = state.rows(focused)
        assertEquals(entries, all.filterIsInstance<SessionGroupRow.Entry>().map { it.entry })
        assertEquals(focused.rootAgentId, all.filterIsInstance<SessionGroupRow.Entry>().single { it.selected }.entry.rootAgentId)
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
        assertEquals(listOf(SessionGroupRow.Empty), state.rows(SessionGroupFocus(unsetKey, archived.rootAgentId)))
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
        val focus = SessionGroupFocus(keyB, entryB.rootAgentId)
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

    test("tasksCatalogRows handles loading and empty states without emitting environment headers") {
        assertEquals(listOf(SessionGroupRow.Loading), tasksCatalogRows(TasksCatalogState(), selected = null))
        val emptyState = TasksCatalogState(
            groups = TaskSessionStatus.entries.map { TaskSessionGroup(it, emptyList()) },
        )
        val rows = tasksCatalogRows(emptyState, selected = null)
        assertEquals(SessionGroupRow.Empty, rows.first())
        val headers = rows.filterIsInstance<SessionGroupRow.TaskHeader>()
        assertEquals(listOf("Awaiting reply", "Running", "Awaiting event", "Idle"), headers.map { it.title })
        assertTrue(headers.all { it.count == 0 })
        assertTrue(rows.filterIsInstance<SessionGroupRow.TaskEnvironmentHeader>().isEmpty())
    }

    test("tasksCatalogRows groups by status then environment, isolates collapse keys, and keeps duplicate folders distinct") {
        val macRunning = row(1, "env-mac").copy(name = "Build Mac", cwd = "/Users/dev/BuildKodex", running = true)
        val macRunning2 = row(2, "env-mac").copy(name = "Test Mac", cwd = "/Users/dev/Kodex", running = true)
        val linuxRunning = row(3, "env-linux").copy(name = "Build Linux", cwd = "/home/dev/BuildKodex", running = true, offline = true)
        val macIdle = row(4, "env-mac").copy(name = "Notes Mac", cwd = "/Users/dev/BuildKodex")
        val revokedIdle = row(5, "env-old").copy(name = "Legacy", cwd = "/old/BuildKodex", offline = true)
        val unboundIdle = row(6, "").copy(name = "Orphan", cwd = null)
        val environments = listOf(
            EnvironmentDescriptor(
                environmentId = EnvironmentId("env-mac"),
                displayName = "MacBook Pro",
                osPlatform = OsPlatform.Macos,
                hostname = "mac.local",
                capabilities = EnvironmentCapabilities(),
                status = EnvironmentStatus.Online,
            ),
            EnvironmentDescriptor(
                environmentId = EnvironmentId("env-linux"),
                displayName = "ThinkPad Ubuntu",
                osPlatform = OsPlatform.Linux,
                hostname = "thinkpad.local",
                capabilities = EnvironmentCapabilities(),
                status = EnvironmentStatus.Offline,
            ),
            EnvironmentDescriptor(
                environmentId = EnvironmentId("env-old"),
                displayName = "Old Host",
                osPlatform = OsPlatform.Linux,
                hostname = "old.local",
                capabilities = EnvironmentCapabilities(),
                status = EnvironmentStatus.Revoked,
            ),
        )
        val state = TasksCatalogState(
            groups = listOf(
                TaskSessionGroup(TaskSessionStatus.AwaitingReply, emptyList()),
                TaskSessionGroup(TaskSessionStatus.Running, listOf(macRunning, linuxRunning, macRunning2)),
                TaskSessionGroup(TaskSessionStatus.AwaitingEvent, emptyList()),
                TaskSessionGroup(TaskSessionStatus.Idle, listOf(macIdle, revokedIdle, unboundIdle)),
            ),
        )

        val rows = tasksCatalogRows(state, selected = linuxRunning.rootAgentId, environments = environments)
        assertTrue(rows.filterIsInstance<SessionGroupRow.Header>().isEmpty(), "Tasks must not add cwd sub-group headers")
        val taskHeaders = rows.filterIsInstance<SessionGroupRow.TaskHeader>()
        assertEquals(listOf(0, 3, 0, 3), taskHeaders.map { it.count })

        val envHeaders = rows.filterIsInstance<SessionGroupRow.TaskEnvironmentHeader>()
        assertEquals(
            listOf(
                TaskEnvironmentKey(TaskSessionStatus.Running, "env-mac"),
                TaskEnvironmentKey(TaskSessionStatus.Running, "env-linux"),
                TaskEnvironmentKey(TaskSessionStatus.Idle, "env-mac"),
                TaskEnvironmentKey(TaskSessionStatus.Idle, "env-old"),
                TaskEnvironmentKey(TaskSessionStatus.Idle, ""),
            ),
            envHeaders.map { it.key },
        )
        assertEquals("MacBook Pro", envHeaders[0].title)
        assertEquals(EnvironmentStatus.Online, envHeaders[0].environmentStatus)
        assertEquals(2, envHeaders[0].taskCount)
        assertTrue(envHeaders[0].hasRunning)
        assertEquals("ThinkPad Ubuntu", envHeaders[1].title)
        assertEquals(EnvironmentStatus.Offline, envHeaders[1].environmentStatus)
        assertEquals("Old Host", envHeaders[3].title)
        assertEquals(EnvironmentStatus.Revoked, envHeaders[3].environmentStatus)
        assertEquals(UnboundEnvironmentTitle, envHeaders[4].title)
        assertEquals(null, envHeaders[4].environmentStatus)

        val entries = rows.filterIsInstance<SessionGroupRow.Entry>()
        assertEquals(listOf(macRunning.rootAgentId, macRunning2.rootAgentId, linuxRunning.rootAgentId, macIdle.rootAgentId, revokedIdle.rootAgentId, unboundIdle.rootAgentId),
            entries.map { it.entry.rootAgentId })
        assertEquals(linuxRunning.rootAgentId, entries.single { it.selected }.entry.rootAgentId)

        // Collapsing (Running, env-mac) hides only Mac's Running rows, leaving Mac's Idle row and Linux's Running row intact.
        val collapsed = tasksCatalogRows(
            state.copy(manualEnvironmentExpansion = mapOf(TaskEnvironmentKey(TaskSessionStatus.Running, "env-mac") to false)),
            selected = linuxRunning.rootAgentId,
            environments = environments,
        )
        val collapsedEnvHeaders = collapsed.filterIsInstance<SessionGroupRow.TaskEnvironmentHeader>()
        assertFalse(collapsedEnvHeaders.first { it.key == TaskEnvironmentKey(TaskSessionStatus.Running, "env-mac") }.expanded)
        assertTrue(collapsedEnvHeaders.first { it.key == TaskEnvironmentKey(TaskSessionStatus.Idle, "env-mac") }.expanded)
        assertEquals(
            listOf(linuxRunning.rootAgentId, macIdle.rootAgentId, revokedIdle.rootAgentId, unboundIdle.rootAgentId),
            collapsed.filterIsInstance<SessionGroupRow.Entry>().map { it.entry.rootAgentId },
        )
    }
}

private fun row(id: Int, environmentId: String = "") = SessionCatalogRow(
    AgentId(id), null, null, environmentId, false, false, false, false, false, null, null,
)

private fun group(cwd: String?, environmentId: String = "") =
    UnifiedSessionGroupSummary(environmentId, cwd, null, false, true, false, false, false)
