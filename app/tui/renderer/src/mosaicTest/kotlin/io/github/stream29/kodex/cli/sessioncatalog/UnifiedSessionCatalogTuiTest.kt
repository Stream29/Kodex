package io.github.stream29.kodex.cli.sessioncatalog

import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.AnsiLevel
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.testing.TestMosaic
import com.jakewharton.mosaic.testing.runMosaicTest
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.app.sessioncatalog.contract.*
import io.github.stream29.kodex.cli.components.TuiPopupHost
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes

val unifiedSessionCatalogTuiTest by testSuite {
    for (tasks in listOf(false, true)) {
        test("${if (tasks) "Tasks" else "Sessions"} uses 3-partition lifecycle rows, independent badges, and Root-only menu") {
            runMosaicTest {
                val reads = SidebarReads()
                val actions = SidebarActions()
                val scope = CoroutineScope(currentCoroutineContext())
                val sessions = createSessionGroupsViewModel(scope, reads, actions)
                val taskCatalog = createTasksCatalogViewModel(scope, reads, actions)
                try {
                    setContentAndSnapshot {
                        TuiPopupHost(Modifier.width(80).height(28)) {
                            val renderer = rememberMosaicSessionGroupsRenderer(48)
                            if (tasks) TasksCatalogContent(taskCatalog, null, renderer, onFailure = { throw it })
                            else SessionGroupsContent(sessions, null, renderer, onFailure = { throw it })
                            renderer.Overlays()
                        }
                    }
                    val first = screen { "Local draft" in it && "Review" in it && "Broken" in it }
                    assertFalse("[ACP]" in first, first)
                    val reply = first.lines().first { "Review" in it }
                    assertTrue(Regex("[⠋-⠿]\\[Awaiting reply\\] Review \\(Offline\\)").containsMatchIn(reply), first)
                    assertFalse("5m ago" in reply, reply)
                    val localLine = first.lines().first { "Local draft" in it }
                    assertTrue("5m ago" in localLine, localLine)
                    val brokenLine = first.lines().first { "Broken" in it }
                    assertTrue("[Error] Broken" in brokenLine, brokenLine)
                    if (tasks) {
                        val headings = listOf("Awaiting reply (1)", "Error (1)", "Idle (1)")
                        assertEquals(headings, first.lines().map(String::trim).filter { it in headings })
                        assertFalse("Running (" in first || "Awaiting event (" in first, first)
                        assertTrue("▾ Unknown (offline)" in first, first)
                        assertTrue(first.indexOf("Awaiting reply") < first.indexOf("▾ Unknown (offline)"), first)
                        assertTrue(first.indexOf("▾ Unknown (offline)") < first.indexOf("Review"), first)
                        assertTrue(first.indexOf("Review") < first.indexOf("Error (1)"), first)
                        assertTrue(first.indexOf("Error (1)") < first.indexOf("Idle (1)"), first)
                        assertTrue(reply.startsWith(" ["), first)
                        assertFalse("workspace" in first, first)
                    } else {
                        assertEquals(1, first.lines().count { "▾ workspace" in it })
                        assertTrue(reply.startsWith("  ["), first)
                    }

                    suspend fun filters(archived: Boolean, scheduled: Boolean): String {
                        val visible = screen {
                            val failedVisibleOrPaged = if (!tasks && archived && scheduled) {
                                "Show more (1)" in it
                            } else {
                                ("Failed job" in it) == scheduled
                            }
                            ("Old draft" in it) == archived && ("Reminder" in it) == scheduled &&
                                failedVisibleOrPaged && "Show scheduled" !in it
                        }
                        return visible
                    }
                    suspend fun toggle(name: String) {
                        click(screen { "Local draft" in it }, "[…]")
                        click(screen { "Show scheduled" in it }, name)
                    }
                    filters(false, false)
                    toggle("Show archived")
                    val archivedOnly = filters(true, false)
                    assertTrue("[Awaiting event] [Archived] Old draft" in archivedOnly, archivedOnly)
                    assertFalse("[Completed]" in archivedOnly, archivedOnly)
                    toggle("Show scheduled")
                    val all = filters(true, true)
                    assertTrue("[Scheduled] Reminder" in all, all)
                    if (tasks) {
                        assertTrue(all.indexOf("Running") < all.indexOf("Reminder"), all)
                        assertTrue(all.indexOf("Reminder") < all.indexOf("Awaiting event"), all)
                        assertTrue(all.indexOf("Awaiting event") < all.indexOf("Old draft"), all)
                        assertTrue(all.indexOf("Old draft") < all.indexOf("Error (2)"), all)
                        assertTrue(all.indexOf("Error (2)") < all.indexOf("Idle"), all)
                    }
                    click(all, "Reminder", MouseEvent.Button.Right)
                    val scheduledMenu = screen { "Session #6" in it && "Rename" in it }
                    val scheduledMenuBody = scheduledMenu.substringAfter("Session #6")
                    assertTrue("Status: Scheduled, Running" in scheduledMenuBody, scheduledMenu)
                    assertFalse('\u00B7' in scheduledMenuBody, scheduledMenu)
                    assertFalse("Archive" in scheduledMenuBody || "Unarchive" in scheduledMenuBody, scheduledMenu)
                    assertFalse("Complete as successful" in scheduledMenuBody || "Reopen" in scheduledMenuBody || "Stop" in scheduledMenuBody, scheduledMenu)
                    click(scheduledMenu, "Rename")
                    screen { actions.renamed == listOf(AgentId(6)) && "Rename" !in it }

                    toggle("Show archived")
                    filters(false, true)
                    toggle("Show scheduled")
                    click(filters(false, false), "Review")
                    click(screen { actions.opened.size == 1 }, "Local draft")
                    screen { actions.opened.size == 2 }
                    assertEquals(listOf(reads.review.rootAgentId, reads.local.rootAgentId), actions.opened)

                    suspend fun rowAction(title: String, expectedIndex: Int, label: String, expectMenuDates: Boolean = false) {
                        click(screen { title in it }, title, MouseEvent.Button.Right)
                        val menu = screen { "Session #$expectedIndex" in it && "Rename" in it }
                        assertTrue("Status:" in menu, menu)
                        assertFalse('\u00B7' in menu, menu)
                        assertFalse("Complete as successful" in menu || "Complete as failed" in menu || "Reopen" in menu || "Stop" in menu, menu)
                        if (expectMenuDates) {
                            assertTrue("Created at:" in menu, menu)
                            assertTrue("Updated at:" in menu, menu)
                        }
                        click(menu, label)
                    }
                    rowAction("Review", 8, "Rename", expectMenuDates = true)
                    screen { actions.renamed.size == 2 && "Rename" !in it }
                    rowAction("Local draft", 4, "Archive")
                    screen { actions.archived.isNotEmpty() && "Rename" !in it }
                    rowAction("Local draft", 4, "Delete")
                    screen { actions.deleteRequested.isNotEmpty() && "Rename" !in it }
                    assertEquals(listOf(AgentId(6), reads.review.rootAgentId), actions.renamed)
                    assertEquals(listOf(reads.local.rootAgentId to true), actions.archived)
                    assertEquals(listOf(reads.local.rootAgentId), actions.deleteRequested)
                } finally {
                    taskCatalog.close()
                    sessions.close()
                }
            }
        }
    }
}

private class SidebarReads : SessionGroupReads {
    override val environments = MutableStateFlow(emptyList<EnvironmentDescriptor>())
    private val nonce = MutableStateFlow(0L)
    private val fiveMinutesAgo = Clock.System.now() - 5.minutes
    private val tenMinutesAgo = Clock.System.now() - 10.minutes
    val local = entry(AgentId(4), "Local draft").copy(createdAt = tenMinutesAgo, updatedAt = fiveMinutesAgo)
    val review = entry(AgentId(8), "Review", runnerKind = SessionRunnerKind.Acp).copy(
        running = true, hasPendingAsk = true, environmentOnline = false,
        createdAt = tenMinutesAgo, updatedAt = fiveMinutesAgo,
    )
    private val broken = entry(AgentId(9), "Broken").copy(hasError = true)
    private val rows = listOf(
        review, broken, local,
        entry(AgentId(5), "Old draft").copy(
            lifecycle = SessionLifecycle.Archived(tenMinutesAgo),
            awaitingEvent = true,
        ),
        entry(AgentId(6), "Reminder").copy(
            lifecycle = SessionLifecycle.Scheduled,
            running = true,
        ),
        entry(AgentId(7), "Failed job").copy(
            lifecycle = SessionLifecycle.Scheduled,
            hasError = true,
        ),
    )
    override fun unifiedSessionCatalogNonce() = nonce
    override suspend fun listSessionGroups() = listOf(
        UnifiedSessionGroupSummary(
            environmentId = "host",
            cwd = "/workspace",
            partitions = mapOf(
                SessionLifecycleKind.Active to UnifiedSessionGroupPartition(hasRunning = true, hasError = true, latestUpdatedAt = fiveMinutesAgo),
                SessionLifecycleKind.Scheduled to UnifiedSessionGroupPartition(hasRunning = true, hasError = true, latestUpdatedAt = fiveMinutesAgo),
                SessionLifecycleKind.Archived to UnifiedSessionGroupPartition(hasRunning = false, hasError = false, latestUpdatedAt = tenMinutesAgo),
            ),
        ),
    )
    override suspend fun listSessionsInGroup(query: UnifiedSessionGroupQuery): UnifiedSessionGroupPage {
        val matches = visible(query.includeArchived, query.includeScheduled)
        val page = matches.take(query.limit ?: matches.size)
        return UnifiedSessionGroupPage(query.environmentId, page, matches.size - page.size)
    }
    override suspend fun listTaskSessions(query: UnifiedTasksQuery) =
        UnifiedTasksSnapshot(visible(query.includeArchived, query.includeScheduled))
    private fun visible(archived: Boolean, scheduled: Boolean) =
        rows.filter {
            when (it.lifecycle.kind) {
                SessionLifecycleKind.Active -> true
                SessionLifecycleKind.Scheduled -> scheduled
                SessionLifecycleKind.Archived -> archived
            }
        }

    private fun entry(
        rootAgentId: AgentId,
        title: String,
        runnerKind: SessionRunnerKind = SessionRunnerKind.Responses,
    ) = UnifiedSessionEntry(
        rootAgentId = rootAgentId,
        name = title,
        cwd = "/workspace",
        environmentId = "host",
        lifecycle = SessionLifecycle.Active,
        hasError = false,
        running = false,
        hasPendingAsk = false,
        awaitingEvent = false,
        environmentOnline = true,
        createdAt = null,
        updatedAt = null,
        runnerKind = runnerKind,
    )
}

private class SidebarActions : SessionGroupActions {
    val opened = mutableListOf<AgentId>()
    val renamed = mutableListOf<AgentId>()
    val archived = mutableListOf<Pair<AgentId, Boolean>>()
    val deleteRequested = mutableListOf<AgentId>()
    override suspend fun open(row: SessionCatalogRow) { opened += row.rootAgentId }
    override suspend fun rename(row: SessionCatalogRow) { renamed += row.rootAgentId }
    override suspend fun setArchived(rootAgentId: AgentId, archived: Boolean) { this.archived += rootAgentId to archived }
    override suspend fun requestDelete(row: SessionCatalogRow) { deleteRequested += row.rootAgentId }
    override suspend fun requestNewSession(environmentId: String?, cwd: String?) = Unit
}

private suspend fun TestMosaic<String>.screen(matches: (String) -> Boolean): String {
    var snapshot = ""
    repeat(10) {
        snapshot = withTimeoutOrNull(200) { awaitSnapshot() } ?: draw().render(AnsiLevel.NONE, false)
        if (matches(snapshot)) return snapshot
    }
    error("Expected catalog state not rendered:\n$snapshot")
}

private suspend fun TestMosaic<String>.click(snapshot: String, label: String, button: MouseEvent.Button = MouseEvent.Button.Left) {
    val lines = snapshot.lines()
    val row = lines.indexOfFirst { label in it }
    assertTrue(row >= 0, snapshot)
    val column = lines[row].indexOf(label) + 1
    sendMouseEvent(MouseEvent(column, row, MouseEvent.Type.Press, button))
    sendMouseEvent(MouseEvent(column, row, MouseEvent.Type.Release))
    withTimeoutOrNull(100) { awaitSnapshot() }
}
