@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.*
import io.github.stream29.kodex.app.ui.compose.ComposeTasksCatalog
import io.github.stream29.kodex.app.ui.compose.rememberComposeSessionGroupsRenderer
import io.github.stream29.kodex.cli.sessioncatalog.SessionGroupsContent
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes

val offscreenUnifiedCatalogsTest by testSuite {
    val builtIn = SessionRef.BuiltIn(AgentId(31))
    val acp = SessionRef.Acp(AcpSessionId(31))
    for (tasks in listOf(false, true)) {
        test("${if (tasks) "Tasks" else "Sessions"} has orthogonal filters and routes same-number refs independently") { offscreenTest {
            val entries = listOf(
                unifiedFixtureEntry(acp, "Review pending", TaskSessionStatus.AwaitingReply, running = true, online = false),
                unifiedFixtureEntry(builtIn, "Run build", TaskSessionStatus.Running, updatedMinutesAgo = 5),
                unifiedFixtureEntry(SessionRef.BuiltIn(AgentId(32)), "Wait for build", TaskSessionStatus.AwaitingEvent),
                unifiedFixtureEntry(SessionRef.BuiltIn(AgentId(33)), "Read notes", TaskSessionStatus.Idle),
                unifiedFixtureEntry(SessionRef.BuiltIn(AgentId(34)), "Retired build", TaskSessionStatus.Idle, archived = true),
                unifiedFixtureEntry(SessionRef.BuiltIn(AgentId(35)), "Daily build", TaskSessionStatus.Idle, scheduled = true),
                unifiedFixtureEntry(SessionRef.Acp(AcpSessionId(36)), "Retired reminder", TaskSessionStatus.Idle,
                    archived = true, scheduled = true),
            )
            val fixture = UnifiedCatalogFixture(entries)
            val scope = CoroutineScope(currentCoroutineContext())
            val groups = createSessionGroupsViewModel(scope, fixture, fixture)
            val taskCatalog = createTasksCatalogViewModel(scope, fixture, fixture)
            val scene = OffscreenScene.create(width = 360, height = 750) {
                if (tasks) ComposeTasksCatalog(taskCatalog, acp, 0.dp) { throw it }
                else SessionGroupsContent(groups, SessionGroupFocus(SessionGroupKey("fixture-host", "/work/project"), acp),
                    rememberComposeSessionGroupsRenderer(), onFailure = { throw it })
            }
            try {
                scene.settle { scene.hasText("Review pending") && scene.hasText("Run build") && scene.hasText("Read notes") }
                assertFalse(scene.hasText("Retired build") || scene.hasText("Daily build") || scene.hasText("Retired reminder"))
                assertFalse(scene.hasText("ACP") || scene.hasText("ACP: Review pending"))
                val review = scene.text("Review pending").boundsInWindow
                val time = scene.text("5m").boundsInWindow
                assertTrue(scene.nodes().any {
                    it.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo) == ProgressBarRangeInfo.Indeterminate &&
                        it.boundsInWindow.right <= review.left && it.boundsInWindow.center.y in review.top..review.bottom
                })
                assertTrue(time.left > scene.text("Run build").boundsInWindow.left)
                assertTrue(review.top < scene.text("Run build").boundsInWindow.top)
                if (tasks) {
                    val headings = scene.nodes().filter { it.config.getOrNull(SemanticsProperties.Heading) != null }
                        .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { label -> label.text } }
                    assertEquals(listOf("Tasks", "Awaiting reply", "Running", "Awaiting event", "Idle"), headings)
                    assertTrue(scene.hasText("Offline") && scene.hasText("project") && scene.hasText("fixture-host"))
                } else {
                    scene.clickDescription("New session in fixture-host")
                    scene.clickDescription("New session in /work/project (fixture-host)")
                    scene.settle { fixture.newSessions.size == 2 }
                    assertEquals(listOf<Pair<String?, String?>>("fixture-host" to null, "fixture-host" to "/work/project"), fixture.newSessions)
                    scene.clickDescription("/work/project (fixture-host)")
                    scene.settle { !scene.hasText("Review pending") }
                    scene.clickDescription("/work/project (fixture-host)")
                    scene.settle { scene.hasText("Review pending") }
                }
                scene.click("Review pending")
                scene.click("Run build")
                scene.settle { fixture.opened.size == 2 }
                assertEquals(listOf<SessionRef>(acp, builtIn), fixture.opened)
                val title = scene.text("Review pending")
                scene.scene.sendPointerEvent(PointerEventType.Move, title.boundsInWindow.center)
                scene.settle { scene.descriptionNode("Open menu for Review pending").boundsInWindow.width > 1f }
                scene.clickDescription("Open menu for Review pending")
                scene.settle { scene.hasText("Rename") }
                scene.click("Rename")
                scene.settle { fixture.renamed == listOf(acp) && !scene.hasText("Rename") }
                scene.contextText("Run build")
                scene.settle { scene.hasText("Archive") }
                scene.click("Archive")
                scene.settle { fixture.archived == listOf(builtIn to true) }

                val panel = if (tasks) "Tasks" else "Sessions"
                scene.toggleCatalogFilter(panel, "Show archived")
                scene.settle { scene.hasText("Retired build") }
                assertFalse(scene.hasText("Retired reminder") || scene.hasText("Daily build"))
                scene.toggleCatalogFilter(panel, "Show scheduled")
                if (!tasks) {
                    scene.settle { scene.hasText("Show more (2)") }
                    scene.click("Show more (2)")
                }
                scene.settle { scene.hasText("Retired reminder") && scene.hasText("Daily build") }
                scene.toggleCatalogFilter(panel, "Show archived")
                scene.settle { scene.hasText("Daily build") && !scene.hasText("Retired build") && !scene.hasText("Retired reminder") }
            } finally {
                scene.close()
                groups.close()
                taskCatalog.close()
            }
        } }
    }
}

internal suspend fun OffscreenScene.toggleCatalogFilter(panel: String, label: String) {
    clickDescription("$panel options")
    settle { hasText(label) }
    click(label)
    settle { !hasText(label) }
}

internal fun OffscreenScene.descriptionNode(label: String) = nodes().first {
    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
}

internal fun unifiedFixtureEntry(
    ref: SessionRef, title: String, status: TaskSessionStatus = TaskSessionStatus.Idle,
    running: Boolean = status == TaskSessionStatus.Running, online: Boolean = true,
    archived: Boolean = false, scheduled: Boolean = false, updatedMinutesAgo: Int = 0,
    environmentId: String = "fixture-host", cwd: String = "/work/project",
) = UnifiedSessionEntry(ref, title, cwd, environmentId, archived, scheduled, running,
    status == TaskSessionStatus.AwaitingReply, status == TaskSessionStatus.AwaitingEvent, status, online,
    null, Clock.System.now() - updatedMinutesAgo.minutes)

internal class UnifiedCatalogFixture(private val entries: List<UnifiedSessionEntry>) : SessionGroupReads, SessionGroupActions {
    override val environments = MutableStateFlow<List<EnvironmentDescriptor>>(emptyList())
    val opened = mutableListOf<SessionRef>()
    val renamed = mutableListOf<SessionRef>()
    val archived = mutableListOf<Pair<SessionRef, Boolean>>()
    val deleted = mutableListOf<SessionRef>()
    val newSessions = mutableListOf<Pair<String?, String?>>()
    private val nonce = MutableStateFlow(1L)
    override fun unifiedSessionCatalogNonce() = nonce
    override suspend fun listSessionGroups() = entries.groupBy { it.environmentId to it.cwd }.map { (key, rows) ->
        UnifiedSessionGroupSummary(key.first, key.second, rows.maxOfOrNull { it.updatedAt!! }, rows.any { it.running },
            rows.any { !it.archived && !it.hasSchedule }, rows.any { it.archived && !it.hasSchedule },
            rows.any { !it.archived && it.hasSchedule }, rows.any { it.archived && it.hasSchedule })
    }

    override suspend fun listSessionsInGroup(query: UnifiedSessionGroupQuery): UnifiedSessionGroupPage {
        val matching = entries.filter { it.environmentId == query.environmentId && it.cwd == query.cwd &&
            (query.includeArchived || !it.archived) && (query.includeScheduled || !it.hasSchedule) }
        val visible = matching.take(query.limit ?: matching.size)
        return UnifiedSessionGroupPage(query.environmentId, visible, matching.size - visible.size)
    }

    override suspend fun listTaskSessions(query: UnifiedTasksQuery) = UnifiedTasksSnapshot(
        entries.filter { (query.includeArchived || !it.archived) && (query.includeScheduled || !it.hasSchedule) },
    )

    override suspend fun open(row: SessionCatalogRow) { opened += row.ref }
    override suspend fun rename(row: SessionCatalogRow) { renamed += row.ref }
    override suspend fun setArchived(ref: SessionRef, archived: Boolean) { this.archived += ref to archived }
    override suspend fun requestDelete(row: SessionCatalogRow) { deleted += row.ref }
    override suspend fun requestNewSession(environmentId: String?, cwd: String?) { newSessions += environmentId to cwd }
}
