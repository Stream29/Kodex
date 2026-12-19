package io.github.stream29.kodex.cli.sessioncatalog

import io.github.stream29.kodex.app.ui.createAgentSummarySnapshotBridge
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.app.sessioncatalog.contract.*
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.rpc.models.AgentStateValue
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val sessionGroupRowsTest by testSuite {
    test("one snapshot shares tab and catalog fields but a root never displays completion") {
        val id = AgentId(42)
        val bridge = createAgentSummarySnapshotBridge()
        val summary = AgentSummary(id, id, Known(null), Known("same"), running = false,
            durablePosition = AgentStateValue.Completed.Success, lifecycle = Known(SessionLifecycle.Scheduled))
        bridge.publish(mapOf(id to summary))
        val snapshot = androidx.compose.runtime.snapshots.Snapshot.takeSnapshot()
        try {
            bridge.publish(mapOf(id to summary.copy(name = Known("next"))))
            snapshot.enter {
                val tab = bridge.readSummary(id)
                for (status in listOf(null, TaskSessionStatus.Idle)) {
                    val entry = SessionGroupRow.Entry(null, id, false, taskStatus = status)
                    val leaf = CatalogPresentation(entry, checkNotNull(bridge.readSummary(entry.agentId)))
                    assertEquals(tab, leaf.summary)
                    assertEquals("same", leaf.title)
                    assertEquals(null, leaf.completion)
                    assertFalse(sessionCatalogMenuInformationLines(leaf).any { "Completed" in it })
                }
            }
        } finally {
            snapshot.dispose()
        }
    }

    test("only completed children offer Resume and a running child cannot resume again") {
        val resumed = mutableListOf<AgentId>()
        fun presentation(summary: AgentSummary) = CatalogPresentation(SessionGroupRow.Entry(null, summary.agentId, false), summary)
        fun actions(entry: AgentSummary) = sessionCatalogMenuActions(
            presentation(entry), onRename = null, onDelete = null, deleteEnabled = false, onCopyId = null,
            copyIdLabel = "Copy agent ID", onResume = { resumed += it },
        )
        val child = AgentSummary(AgentId(7), AgentId(1), Known(AgentId(1)), running = false)
        assertTrue(actions(child).isEmpty())
        assertTrue(actions(AgentSummary(AgentId(1), AgentId(1), Known(null), durablePosition = AgentStateValue.Completed.Success)).isEmpty())
        val failed = child.copy(durablePosition = AgentStateValue.Completed.Failure("interrupted", cancelled = false))
        assertEquals("Failed", presentation(failed).completionLabel)
        val resume = actions(failed).single()
        assertEquals("Resume", resume.label)
        assertTrue(resume.enabled)
        resume.invoke()
        val busy = actions(failed.copy(running = true)).single()
        assertFalse(busy.enabled)
        busy.invoke()
        assertEquals(listOf(child.agentId), resumed)
    }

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

    test("sessionGroupRows groups by environment, disambiguates paths only within the same environment, and collapses env subtrees") {
        val keyA1 = SessionGroupKey(environmentId = "env-a", cwd = "/tmp/push/shared")
        val keyA2 = SessionGroupKey(environmentId = "env-a", cwd = "/tmp/work/shared")
        val keyB = SessionGroupKey(environmentId = "env-b", cwd = "/tmp/push/shared")
        val entryA1 = row(11, "env-a").copy(cwd = keyA1.cwd)
        val entryB = row(22, "env-b").copy(cwd = keyB.cwd)
        val environments = listOf(
            EnvironmentDescriptor(
                environmentId = EnvironmentId("env-a"),
                displayName = "Alpha Mac",
                osPlatform = OsPlatform.Macos,
                hostname = "alpha.local",
                status = EnvironmentStatus.Online,
            ),
            EnvironmentDescriptor(
                environmentId = EnvironmentId("env-b"),
                displayName = "Bravo Box",
                osPlatform = OsPlatform.Linux,
                hostname = "bravo.local",
                status = EnvironmentStatus.Offline,
            ),
        )
        val state = SessionGroupsState(
            groups = listOf(
                group(keyA1.cwd, "env-a", hasRunning = true, hasError = true),
                group(keyA2.cwd, "env-a"),
                group(keyB.cwd, "env-b"),
            ),
            pages = mapOf(
                keyA1 to SessionGroupRows(listOf(entryA1), 0),
                keyB to SessionGroupRows(listOf(entryB), 0),
            ),
        )
        val focus = SessionGroupFocus(keyB, entryB.agentId)
        val rows = sessionGroupRows(state, focus, environments)
        val envHeaders = rows.filterIsInstance<SessionGroupRow.EnvironmentHeader>()
        assertEquals(listOf("env-a", "env-b"), envHeaders.map { it.environmentId })
        assertEquals("Alpha Mac", envHeaders[0].title)
        assertEquals(EnvironmentStatus.Online, envHeaders[0].status)
        assertTrue(envHeaders[0].hasRunning)
        assertTrue(envHeaders[0].hasError)
        assertEquals(2, envHeaders[0].directoryCount)
        assertEquals("Bravo Box", envHeaders[1].title)
        assertEquals(EnvironmentStatus.Offline, envHeaders[1].status)
        assertFalse(envHeaders[1].hasError)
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

    test("tasksCatalogRows groups by status then environment, isolates collapse keys, and keeps duplicate folders distinct") {
        val macRunning = row(1, "env-mac").copy(cwd = "/Users/dev/BuildKodex")
        val macRunning2 = row(2, "env-mac").copy(cwd = "/Users/dev/Kodex")
        val linuxRunning = row(3, "env-linux").copy(cwd = "/home/dev/BuildKodex")
        val macIdle = row(4, "env-mac").copy(cwd = "/Users/dev/BuildKodex")
        val revokedIdle = row(5, "env-old").copy(cwd = "/old/BuildKodex")
        val unboundIdle = row(6, "").copy(cwd = null)
        val environments = listOf(
            EnvironmentDescriptor(
                environmentId = EnvironmentId("env-mac"),
                displayName = "MacBook Pro",
                osPlatform = OsPlatform.Macos,
                hostname = "mac.local",
                status = EnvironmentStatus.Online,
            ),
            EnvironmentDescriptor(
                environmentId = EnvironmentId("env-linux"),
                displayName = "ThinkPad Ubuntu",
                osPlatform = OsPlatform.Linux,
                hostname = "thinkpad.local",
                status = EnvironmentStatus.Offline,
            ),
            EnvironmentDescriptor(
                environmentId = EnvironmentId("env-old"),
                displayName = "Old Host",
                osPlatform = OsPlatform.Linux,
                hostname = "old.local",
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

        val rows = tasksCatalogRows(state, selected = linuxRunning.agentId, environments = environments)
        assertTrue(rows.filterIsInstance<SessionGroupRow.Header>().isEmpty(), "Tasks must not add cwd sub-group headers")
        val taskHeaders = rows.filterIsInstance<SessionGroupRow.TaskHeader>()
        assertEquals(listOf(3, 3), taskHeaders.map { it.count })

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
        assertEquals(listOf(macRunning.agentId, macRunning2.agentId), envHeaders[0].memberIds)
        assertEquals("ThinkPad Ubuntu", envHeaders[1].title)
        assertEquals(EnvironmentStatus.Offline, envHeaders[1].environmentStatus)
        assertEquals("Old Host", envHeaders[3].title)
        assertEquals(EnvironmentStatus.Revoked, envHeaders[3].environmentStatus)
        assertEquals("Unknown", envHeaders[4].title)
        assertEquals(null, envHeaders[4].environmentStatus)

        val entries = rows.filterIsInstance<SessionGroupRow.Entry>()
        assertEquals(listOf(macRunning.agentId, macRunning2.agentId, linuxRunning.agentId, macIdle.agentId, revokedIdle.agentId, unboundIdle.agentId),
            entries.map { it.agentId })
        assertEquals(linuxRunning.agentId, entries.single { it.selected }.agentId)

        // Collapsing (Running, env-mac) hides only Mac's Running rows, leaving Mac's Idle row and Linux's Running row intact.
        val collapsed = tasksCatalogRows(
            state.copy(manualEnvironmentExpansion = mapOf(TaskEnvironmentKey(TaskSessionStatus.Running, "env-mac") to false)),
            selected = linuxRunning.agentId,
            environments = environments,
        )
        val collapsedEnvHeaders = collapsed.filterIsInstance<SessionGroupRow.TaskEnvironmentHeader>()
        assertFalse(collapsedEnvHeaders.first { it.key == TaskEnvironmentKey(TaskSessionStatus.Running, "env-mac") }.expanded)
        assertTrue(collapsedEnvHeaders.first { it.key == TaskEnvironmentKey(TaskSessionStatus.Idle, "env-mac") }.expanded)
        assertEquals(
            listOf(linuxRunning.agentId, macIdle.agentId, revokedIdle.agentId, unboundIdle.agentId),
            collapsed.filterIsInstance<SessionGroupRow.Entry>().map { it.agentId },
        )
    }
}

private fun row(id: Int, environmentId: String = "") = SessionCatalogRow(
    AgentId(id), null, environmentId, SessionLifecycleKind.Active,
)

private fun group(
    cwd: String?,
    environmentId: String = "",
    hasRunning: Boolean = false,
    hasError: Boolean = false,
) = UnifiedSessionGroupSummary(
    environmentId = environmentId,
    cwd = cwd,
    partitions = mapOf(
        SessionLifecycleKind.Active to UnifiedSessionGroupPartition(
            hasRunning = hasRunning,
            hasError = hasError,
            latestUpdatedAt = null,
        ),
    ),
)
