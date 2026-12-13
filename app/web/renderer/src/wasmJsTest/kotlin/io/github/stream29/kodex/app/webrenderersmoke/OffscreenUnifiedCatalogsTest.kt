@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.foundation.layout.height
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Modifier
import androidx.compose.runtime.collectAsState
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.app.application.contract.FrontendToastHost
import io.github.stream29.kodex.app.sessioncatalog.contract.*
import io.github.stream29.kodex.app.ui.compose.ComposeTasksCatalog
import io.github.stream29.kodex.app.ui.compose.FrontendToastOverlay
import io.github.stream29.kodex.app.ui.compose.rememberBrowserIdCopy
import io.github.stream29.kodex.app.ui.compose.rememberComposeSessionGroupsRenderer
import io.github.stream29.kodex.cli.sessioncatalog.SessionGroupsContent
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

val offscreenUnifiedCatalogsTest by testSuite {
    val builtIn = AgentId(31)
    val acp = AgentId(30)
    for (tasks in listOf(false, true)) {
        test("${if (tasks) "Tasks" else "Sessions"} has orthogonal filters and routes unified sessions without a runner badge") { offscreenTest {
            val entries = listOf(
                unifiedFixtureEntry(
                    acp, "Review pending", TaskSessionStatus.AwaitingReply, running = true, online = false,
                    awaitingEvent = true, hasError = true, runnerKind = SessionRunnerKind.Acp,
                ),
                unifiedFixtureEntry(builtIn, "Run build", TaskSessionStatus.Running, updatedMinutesAgo = 5),
                unifiedFixtureEntry(AgentId(32), "Wait for build", TaskSessionStatus.AwaitingEvent),
                unifiedFixtureEntry(AgentId(36), "Errored build", TaskSessionStatus.Error, hasError = true),
                unifiedFixtureEntry(AgentId(33), "Read notes", TaskSessionStatus.Idle, updatedMinutesAgo = 5),
                unifiedFixtureEntry(
                    AgentId(34), "Retired build", TaskSessionStatus.Idle,
                    lifecycle = SessionLifecycle.Archived(Instant.DISTANT_PAST),
                ),
                unifiedFixtureEntry(
                    AgentId(35), "Daily build", TaskSessionStatus.Idle,
                    lifecycle = SessionLifecycle.Scheduled,
                ),
            )
            val fixture = UnifiedCatalogFixture(entries)
            fixture.environments.value = listOf(EnvironmentDescriptor(
                environmentId = EnvironmentId("fixture-host"),
                displayName = "Fixture host",
                osPlatform = OsPlatform.Linux,
                hostname = "fixture-host",
                capabilities = EnvironmentCapabilities(),
                status = EnvironmentStatus.Online,
            ))
            val scope = CoroutineScope(currentCoroutineContext())
            val groups = createSessionGroupsViewModel(scope, fixture, fixture)
            val taskCatalog = createTasksCatalogViewModel(scope, fixture, fixture)
            val toastHost = FrontendToastHost(scope)
            val clipboard = mutableListOf<String>()
            val scene = OffscreenScene.create(width = 360, height = 750) {
                val copy = rememberBrowserIdCopy(toastHost) { clipboard += it; true }
                val onCopy: (AgentId) -> Unit = { copy(it.value.toString(), "Session ID copied") }
                if (tasks) ComposeTasksCatalog(taskCatalog, acp, 0.dp, runningRootAgentIds = setOf(builtIn), onCopyId = onCopy) { throw it }
                else SessionGroupsContent(groups, SessionGroupFocus(SessionGroupKey("fixture-host", "/work/project"), acp),
                    rememberComposeSessionGroupsRenderer(runningRootAgentIds = setOf(builtIn)), onFailure = { throw it }, onCopyId = onCopy)
                FrontendToastOverlay(toastHost.toasts.collectAsState().value, toastHost::dismissToast, Modifier.height(44.dp))
            }
            try {
                scene.settle { scene.hasText("Review pending") && scene.hasText("Run build") && scene.hasText("Read notes") }
                assertFalse(scene.hasText("Retired build") || scene.hasText("Daily build"))
                assertTrue(scene.hasText("Errored build"))
                assertFalse(scene.hasText("ACP"))
                assertFalse(scene.hasText("ACP: Review pending"))
                val reviewRowTexts = scene.nodes()
                    .first { it.config.getOrNull(SemanticsProperties.TestTag) == "session-catalog-row-$acp" }
                    .collectDescendantTexts()
                assertTrue("Awaiting reply" in reviewRowTexts, "Awaiting reply badge must render: $reviewRowTexts")
                assertTrue("Awaiting event" in reviewRowTexts, "Awaiting event badge must render independently outside AwaitingEvent bucket: $reviewRowTexts")
                assertTrue("Error" in reviewRowTexts, "Awaiting reply must not hide Error badge: $reviewRowTexts")
                val review = scene.text("Review pending").boundsInWindow
                val runRowAllTexts = scene.nodes()
                    .first { it.config.getOrNull(SemanticsProperties.TestTag) == "session-catalog-row-$builtIn" }
                    .collectDescendantTexts()
                assertFalse("5m" in runRowAllTexts, "Running row must hide relative updated time: $runRowAllTexts")
                val time = scene.text("5m").boundsInWindow
                assertTrue(scene.nodes().any {
                    it.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo) == ProgressBarRangeInfo.Indeterminate &&
                        it.boundsInWindow.right <= review.left && it.boundsInWindow.center.y in review.top..review.bottom
                })
                assertTrue(time.left > scene.text("Read notes").boundsInWindow.left)
                assertTrue(review.top < scene.text("Run build").boundsInWindow.top)
                if (tasks) {
                    val headings = scene.nodes().filter { it.config.getOrNull(SemanticsProperties.Heading) != null }
                        .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { label -> label.text } }
                    assertEquals(listOf("Tasks", "Awaiting reply", "Running", "Awaiting event", "Error", "Idle"), headings)
                    assertTrue(scene.hasText("Offline") && scene.hasText("project") && scene.hasText("Fixture host"))
                    assertTrue(scene.hasDescription("Fixture host (Awaiting reply)"))
                    assertTrue(scene.hasDescription("Fixture host (Running)"))
                    val runRowTexts = scene.nodes()
                        .first { it.config.getOrNull(SemanticsProperties.TestTag) == "session-catalog-row-$builtIn" }
                        .collectDescendantTexts()
                    assertTrue("project" in runRowTexts, "Task row must show folder name: $runRowTexts")
                    assertFalse("Fixture host" in runRowTexts, "Task row must not repeat environment name: $runRowTexts")
                } else {
                    scene.clickDescription("New session in Fixture host")
                    scene.clickDescription("New session in /work/project")
                    scene.settle { fixture.newSessions.size == 2 }
                    assertEquals(listOf<Pair<String?, String?>>("fixture-host" to null, "fixture-host" to "/work/project"), fixture.newSessions)
                    scene.clickDescription("/work/project")
                    scene.settle { !scene.hasText("Review pending") }
                    scene.clickDescription("/work/project")
                    scene.settle { scene.hasText("Review pending") }
                }
                scene.click("Review pending")
                scene.click("Run build")
                scene.settle { fixture.opened.size == 2 }
                assertEquals(listOf(acp, builtIn), fixture.opened)
                val title = scene.text("Review pending")
                scene.scene.sendPointerEvent(PointerEventType.Move, title.boundsInWindow.center)
                scene.settle { scene.descriptionNode("Open menu for Review pending").boundsInWindow.width > 1f }
                scene.clickDescription("Open menu for Review pending")
                scene.settle { scene.hasText("Rename") }
                scene.click("Rename")
                scene.settle { fixture.renamed == listOf(acp) && !scene.hasText("Rename") }
                scene.contextText("Run build")
                scene.settle { scene.overlayTextFocused("Copy session ID") && scene.hasText("Archive") }
                assertTrue(scene.hasText("Session #31") && scene.hasText("Status: Active, Running"))
                assertFalse(scene.hasText("Complete as successful") || scene.hasText("Complete as failed") || scene.hasText("Reopen") || scene.hasText("Stop"))
                val activeMenuTexts = scene.nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }
                assertTrue(activeMenuTexts.none { '\u00B7' in it }, "Catalog menu must not render U+00B7: $activeMenuTexts")
                scene.click("Delete")
                assertTrue(scene.hasText("Copy session ID") && fixture.deleted.isEmpty())
                scene.key(Key.MoveEnd)
                scene.settle { scene.overlayTextFocused("Archive") }
                fixture.entries = fixture.entries.map { if (it.rootAgentId == builtIn) it.copy(name = "Run refreshed") else it }
                fixture.bumpNonce()
                scene.settle {
                    scene.nodes().count { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "Run refreshed" } == true } == 2
                }
                assertTrue(scene.overlayTextFocused("Archive"), "G87 must keep the menu and its focused action")
                scene.key(Key.MoveHome)
                scene.settle { scene.overlayTextFocused("Copy session ID") }
                scene.key(Key.Enter)
                scene.settle {
                    clipboard == listOf(builtIn.value.toString()) && scene.hasText("Session ID copied") &&
                        scene.overlayTextFocused("Run refreshed")
                }
                scene.key(Key.F10, shift = true)
                scene.settle { scene.overlayTextFocused("Copy session ID") }
                scene.click("Archive")
                scene.settle { fixture.archivedCalls == listOf(builtIn to true) }

                val panel = if (tasks) "Tasks" else "Sessions"
                scene.toggleCatalogFilter(panel, "Show archived")
                if (!tasks) {
                    scene.settle { scene.hasText("Show more (1)") }
                    scene.click("Show more (1)")
                }
                scene.settle { scene.hasText("Retired build") && scene.hasText("Archived") }
                assertFalse(scene.hasText("Completed") || scene.hasText("Daily build"))
                scene.toggleCatalogFilter(panel, "Show scheduled")
                scene.settle { scene.hasText("Daily build") && scene.hasText("Retired build") && scene.hasText("Scheduled") }
                scene.contextText("Daily build")
                scene.settle { scene.hasText("Session #35") && scene.hasText("Status: Scheduled") && scene.hasText("Rename") }
                assertFalse(scene.hasText("Archive") || scene.hasText("Unarchive"))
                assertFalse(scene.hasText("Complete as successful") || scene.hasText("Complete as failed") || scene.hasText("Reopen") || scene.hasText("Stop"))
                scene.escape()
                scene.settle { !scene.hasText("Copy session ID") }
                scene.toggleCatalogFilter(panel, "Show archived")
                scene.settle { scene.hasText("Daily build") && !scene.hasText("Retired build") }
            } finally {
                scene.close()
                groups.close()
                taskCatalog.close()
            }
        } }
    }

    test("Tasks groups by environment inside status, isolates collapse across statuses/filters/reloads, and disambiguates duplicate folder names") {
        offscreenTest {
            val macRunningRef = AgentId(41)
            val linuxRunningRef = AgentId(42)
            val macIdleRef = AgentId(43)
            val macArchivedRef = AgentId(44)
            val macScheduledRef = AgentId(45)
            val entries = listOf(
                unifiedFixtureEntry(
                    macRunningRef, "Mac build", TaskSessionStatus.Running, running = true, online = true,
                    environmentId = "env-mac", cwd = "/Users/dev/BuildKodex",
                ),
                unifiedFixtureEntry(
                    linuxRunningRef, "Linux build", TaskSessionStatus.Running, running = true, online = false,
                    environmentId = "env-linux", cwd = "/home/dev/BuildKodex",
                ),
                unifiedFixtureEntry(
                    macIdleRef, "Mac notes", TaskSessionStatus.Idle, running = false, online = true,
                    environmentId = "env-mac", cwd = "/Users/dev/BuildKodex",
                ),
                unifiedFixtureEntry(
                    macArchivedRef, "Mac archived", TaskSessionStatus.Idle, running = false, online = true,
                    lifecycle = SessionLifecycle.Archived(Instant.DISTANT_PAST),
                    environmentId = "env-mac", cwd = "/Users/dev/BuildKodex",
                ),
                unifiedFixtureEntry(
                    macScheduledRef, "Mac scheduled", TaskSessionStatus.AwaitingEvent, running = false, online = true,
                    lifecycle = SessionLifecycle.Scheduled,
                    environmentId = "env-mac", cwd = "/Users/dev/BuildKodex",
                ),
            )
            val fixture = UnifiedCatalogFixture(entries)
            fixture.environments.value = listOf(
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
            )
            val scope = CoroutineScope(currentCoroutineContext())
            val taskCatalog = createTasksCatalogViewModel(scope, fixture, fixture)
            val scene = OffscreenScene.create(width = 360, height = 750) {
                ComposeTasksCatalog(taskCatalog, linuxRunningRef, 0.dp) { throw it }
            }
            try {
                scene.settle(waitForIdle = false) {
                    scene.hasText("Mac build") && scene.hasText("Linux build") && scene.hasText("Mac notes")
                }
                assertTrue(scene.hasDescription("MacBook Pro (Running)"))
                assertTrue(scene.hasDescription("ThinkPad Ubuntu (Running)"))
                assertTrue(scene.hasDescription("MacBook Pro (Idle)"))
                assertEquals(
                    "Expanded; Running; Offline",
                    scene.descriptionNode("ThinkPad Ubuntu (Running)").config.getOrNull(SemanticsProperties.StateDescription),
                )
                // Both rows share the folder basename BuildKodex without repeating environment labels in the row itself.
                for (ref in listOf(macRunningRef, linuxRunningRef)) {
                    val rowTexts = scene.nodes()
                        .first { it.config.getOrNull(SemanticsProperties.TestTag) == "session-catalog-row-$ref" }
                        .collectDescendantTexts()
                    assertTrue("BuildKodex" in rowTexts, "$rowTexts")
                    assertFalse("MacBook Pro" in rowTexts || "ThinkPad Ubuntu" in rowTexts, "$rowTexts")
                }
                // Context menu binds by exact SessionRef even with identical folder names across environments.
                scene.contextText("Linux build")
                scene.settle(waitForIdle = false) { scene.hasText("Rename") }
                scene.click("Rename")
                scene.settle(waitForIdle = false) { fixture.renamed == listOf(linuxRunningRef) && !scene.hasText("Rename") }

                // Collapsing MacBook Pro under Running hides Mac build only, keeping Mac notes under Idle and Linux build visible.
                scene.clickDescription("MacBook Pro (Running)")
                scene.settle(waitForIdle = false) { !scene.hasText("Mac build") && scene.hasText("Linux build") && scene.hasText("Mac notes") }
                assertEquals(
                    "Collapsed; Running",
                    scene.descriptionNode("MacBook Pro (Running)").config.getOrNull(SemanticsProperties.StateDescription),
                )
                assertEquals(
                    "Expanded",
                    scene.descriptionNode("MacBook Pro (Idle)").config.getOrNull(SemanticsProperties.StateDescription),
                )

                // Collapse state and selected focus survive Show archived / Show scheduled toggles and remote nonce reloads.
                scene.toggleCatalogFilter("Tasks", "Show archived")
                scene.settle(waitForIdle = false) { scene.hasText("Mac archived") }
                assertFalse(scene.hasText("Mac build"))
                assertTrue(scene.hasText("Linux build") && scene.hasText("Mac notes"))
                assertEquals(
                    true,
                    scene.nodes()
                        .first { it.config.getOrNull(SemanticsProperties.TestTag) == "session-catalog-row-$linuxRunningRef" }
                        .config.getOrNull(SemanticsProperties.Selected),
                )

                scene.toggleCatalogFilter("Tasks", "Show scheduled")
                scene.settle(waitForIdle = false) { scene.hasText("Mac scheduled") }
                assertFalse(scene.hasText("Mac build"))
                assertTrue(scene.hasDescription("MacBook Pro (Awaiting event)"))

                fixture.bumpNonce()
                scene.settle(waitForIdle = false) { scene.hasText("Mac scheduled") && !scene.hasText("Mac build") }

                // Expanding MacBook Pro under Running restores Mac build cleanly.
                scene.clickDescription("MacBook Pro (Running)")
                scene.settle(waitForIdle = false) { scene.hasText("Mac build") }
            } finally {
                scene.close()
                taskCatalog.close()
            }
        }
    }

    for (tasks in listOf(false, true)) {
        test("${if (tasks) "Tasks" else "Sessions"} hides row relative time while running, restores latest on stop, and preserves menu timestamps") {
            offscreenTest {
                val created = Clock.System.now() - 20.minutes
                val runningBuiltIn = AgentId(61)
                val awaitingAcp = AgentId(62)
                val noTimestamp = AgentId(63)
                val fixture = UnifiedCatalogFixture(
                    listOf(
                        unifiedFixtureEntry(
                            runningBuiltIn, "Deploy service", TaskSessionStatus.Idle, running = false,
                            updatedMinutesAgo = 8, createdAt = created,
                        ),
                        unifiedFixtureEntry(
                            awaitingAcp, "ACP review", TaskSessionStatus.AwaitingReply, running = true,
                            updatedMinutesAgo = 6, createdAt = created, runnerKind = SessionRunnerKind.Acp,
                        ),
                        unifiedFixtureEntry(
                            noTimestamp, "Untimed idle", TaskSessionStatus.Idle, running = false,
                            updatedMinutesAgo = null, createdAt = null,
                        ),
                    ),
                )
                val scope = CoroutineScope(currentCoroutineContext())
                val groups = createSessionGroupsViewModel(scope, fixture, fixture)
                val taskCatalog = createTasksCatalogViewModel(scope, fixture, fixture)
                val scene = OffscreenScene.create(width = 220, height = 750) {
                    if (tasks) ComposeTasksCatalog(taskCatalog, runningBuiltIn, 0.dp) { throw it }
                    else SessionGroupsContent(
                        groups,
                        SessionGroupFocus(SessionGroupKey("fixture-host", "/work/project"), runningBuiltIn),
                        rememberComposeSessionGroupsRenderer(),
                        onFailure = { throw it },
                    )
                }
                fun rowTexts(id: AgentId) = scene.nodes()
                    .first { it.config.getOrNull(SemanticsProperties.TestTag) == "session-catalog-row-$id" }
                    .collectDescendantTexts()
                try {
                    scene.settle(waitForIdle = false) {
                        scene.hasText("Deploy service") && scene.hasText("ACP review") && scene.hasText("Untimed idle")
                    }
                    assertTrue("8m" in rowTexts(runningBuiltIn), "${rowTexts(runningBuiltIn)}")
                    assertFalse("6m" in rowTexts(awaitingAcp), "${rowTexts(awaitingAcp)}")
                    assertFalse("ACP" in rowTexts(awaitingAcp), "${rowTexts(awaitingAcp)}")
                    assertTrue(rowTexts(noTimestamp).none { it.endsWith("m") || it == "Now" }, "${rowTexts(noTimestamp)}")

                    // Running session's context menu still exposes both Created at and Updated at.
                    scene.contextText("ACP review")
                    scene.settle(waitForIdle = false) { scene.hasText("Rename") }
                    assertTrue(
                        scene.nodes().any {
                            it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { t -> t.text.startsWith("Created at: ") }
                        },
                    )
                    assertTrue(
                        scene.nodes().any {
                            it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { t -> t.text.startsWith("Updated at: ") }
                        },
                    )
                    fun deleteDisabled() = generateSequence(scene.text("Delete")) { it.parent }
                        .any { SemanticsProperties.Disabled in it.config }
                    assertTrue(scene.hasText("Delete"))
                    assertTrue(deleteDisabled(), "Running row must show disabled Delete action")
                    fixture.entries = fixture.entries.map {
                        if (it.rootAgentId == awaitingAcp) it.copy(running = false, updatedAt = Clock.System.now() - 4.minutes)
                        else it
                    }
                    fixture.bumpNonce()
                    scene.settle(waitForIdle = false) {
                        scene.hasText("Delete") && !deleteDisabled()
                    }
                    assertTrue(scene.hasText("Rename"), "Refreshing the same row must not close its menu")
                    scene.click("Rename")
                    scene.settle(waitForIdle = false) { !scene.hasText("Rename") }

                    // Built-in starts running -> hides 8m; ACP stops while still AwaitingReply -> shows latest 2m.
                    fixture.entries = listOf(
                        unifiedFixtureEntry(
                            runningBuiltIn, "Deploy service", TaskSessionStatus.Running, running = true,
                            updatedMinutesAgo = 8, createdAt = created,
                        ),
                        unifiedFixtureEntry(
                            awaitingAcp, "ACP review", TaskSessionStatus.AwaitingReply, running = false,
                            updatedMinutesAgo = 2, createdAt = created, runnerKind = SessionRunnerKind.Acp,
                        ),
                        unifiedFixtureEntry(
                            noTimestamp, "Untimed idle", TaskSessionStatus.Idle, running = false,
                            updatedMinutesAgo = null, createdAt = null,
                        ),
                    )
                    fixture.bumpNonce()
                    scene.settle(waitForIdle = false) {
                        "8m" !in rowTexts(runningBuiltIn) && "2m" in rowTexts(awaitingAcp)
                    }

                    // Built-in finishes with newer timestamp (1m ago) -> restores 1m.
                    fixture.entries = fixture.entries.map {
                        if (it.rootAgentId == runningBuiltIn) {
                            unifiedFixtureEntry(
                                runningBuiltIn, "Deploy service", TaskSessionStatus.Idle, running = false,
                                updatedMinutesAgo = 1, createdAt = created,
                            )
                        } else {
                            it
                        }
                    }
                    fixture.bumpNonce()
                    scene.settle(waitForIdle = false) { "1m" in rowTexts(runningBuiltIn) }
                } finally {
                    scene.close()
                    groups.close()
                    taskCatalog.close()
                }
            }
        }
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
    rootAgentId: AgentId, title: String, status: TaskSessionStatus = TaskSessionStatus.Idle,
    running: Boolean = status == TaskSessionStatus.Running, online: Boolean = true,
    lifecycle: SessionLifecycle = SessionLifecycle.Active,
    awaitingEvent: Boolean = status == TaskSessionStatus.AwaitingEvent,
    hasError: Boolean = status == TaskSessionStatus.Error,
    updatedMinutesAgo: Int? = 0,
    environmentId: String = "fixture-host", cwd: String = "/work/project",
    runnerKind: SessionRunnerKind = SessionRunnerKind.Responses,
    createdAt: Instant? = null,
) = UnifiedSessionEntry(
    rootAgentId = rootAgentId,
    runnerKind = runnerKind,
    name = title,
    cwd = cwd,
    environmentId = environmentId,
    lifecycle = lifecycle,
    running = running,
    hasPendingAsk = status == TaskSessionStatus.AwaitingReply,
    awaitingEvent = awaitingEvent,
    hasError = hasError,
    environmentOnline = online,
    createdAt = createdAt,
    updatedAt = updatedMinutesAgo?.let { Clock.System.now() - it.minutes },
)

internal class UnifiedCatalogFixture(var entries: List<UnifiedSessionEntry>) : SessionGroupReads, SessionGroupActions {
    override val environments = MutableStateFlow<List<EnvironmentDescriptor>>(emptyList())
    val opened = mutableListOf<AgentId>()
    val renamed = mutableListOf<AgentId>()
    val archivedCalls = mutableListOf<Pair<AgentId, Boolean>>()
    val deleted = mutableListOf<AgentId>()
    val newSessions = mutableListOf<Pair<String?, String?>>()
    private val nonce = MutableStateFlow(1L)
    fun bumpNonce() { nonce.value += 1 }
    override fun unifiedSessionCatalogNonce() = nonce
    override suspend fun listSessionGroups() = entries.groupBy { it.environmentId to it.cwd }.map { (key, rows) ->
        UnifiedSessionGroupSummary(
            environmentId = key.first,
            cwd = key.second,
            partitions = rows.groupBy { it.lifecycle.kind }.mapValues { (_, partition) ->
                UnifiedSessionGroupPartition(
                    hasRunning = partition.any { it.running },
                    hasError = partition.any { it.hasError },
                    latestUpdatedAt = partition.mapNotNull { it.updatedAt }.maxOrNull(),
                )
            },
        )
    }

    override suspend fun listSessionsInGroup(query: UnifiedSessionGroupQuery): UnifiedSessionGroupPage {
        val matching = entries.filter {
            it.environmentId == query.environmentId && it.cwd == query.cwd &&
                isVisible(it.lifecycle.kind, query.includeArchived, query.includeScheduled)
        }
        val visible = matching.take(query.limit ?: 5)
        return UnifiedSessionGroupPage(query.environmentId, visible, matching.size - visible.size)
    }

    override suspend fun listTaskSessions(query: UnifiedTasksQuery): UnifiedTasksSnapshot {
        val matching = entries.filter { isVisible(it.lifecycle.kind, query.includeArchived, query.includeScheduled) }
        val (idle, active) = matching.partition { it.taskStatus == TaskSessionStatus.Idle }
        val page = idle.take(query.idleLimit ?: 20)
        return UnifiedTasksSnapshot(active + page, idle.size - page.size)
    }

    private fun isVisible(kind: SessionLifecycleKind, includeArchived: Boolean, includeScheduled: Boolean) = when (kind) {
        SessionLifecycleKind.Active -> true
        SessionLifecycleKind.Archived -> includeArchived
        SessionLifecycleKind.Scheduled -> includeScheduled
    }

    override suspend fun open(row: SessionCatalogRow) { opened += row.rootAgentId }
    override suspend fun rename(row: SessionCatalogRow) { renamed += row.rootAgentId }
    override suspend fun setArchived(rootAgentId: AgentId, archived: Boolean) { archivedCalls += rootAgentId to archived }
    override suspend fun requestDelete(row: SessionCatalogRow) { deleted += row.rootAgentId }
    override suspend fun requestNewSession(environmentId: String?, cwd: String?) { newSessions += environmentId to cwd }
}
