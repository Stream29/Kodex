package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogRow
import io.github.stream29.kodex.app.ui.compose.rememberComposeApplicationPopupRenderer
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupKey
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskEnvironmentKey
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.app.sessiondelete.contract.SessionDeleteViewModel
import io.github.stream29.kodex.app.sessiondelete.createSessionDeleteViewModel
import io.github.stream29.kodex.app.ui.compose.ComposeToolWindowRail
import io.github.stream29.kodex.app.ui.compose.rememberComposeSessionGroupsRenderer
import io.github.stream29.kodex.cli.components.formatPopupTimestamp
import io.github.stream29.kodex.cli.sessioncatalog.SessionCatalogMenuOrigin
import io.github.stream29.kodex.cli.sessioncatalog.SessionGroupRow
import io.github.stream29.kodex.cli.settings.ToolWindowId
import io.github.stream29.kodex.cli.settings.ToolWindowSide
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import kotlinx.coroutines.delay
import kotlinx.datetime.TimeZone
import kotlin.test.*
import kotlin.time.Instant

val offscreenSessionGroupsTest by testSuite {
    test("group hover uses the sidebar edge, preserves heading semantics, and clears for actions") { offscreenTest {
        val path = "/workspace/" + "very-long-directory-segment/".repeat(6) + "project"
        val header = SessionGroupRow.Header(path, "project", null, true, false)
        val entry = SessionGroupRow.Entry(path, catalogFixtureRow(AgentId(7), "Adjacent session"), false)
        val created = mutableListOf<String?>()
        var menu by mutableStateOf<Pair<SessionGroupRow.Entry, SessionCatalogMenuOrigin>?>(null)
        val scene = OffscreenScene.create(width = 780, height = 260) {
            val renderer = rememberComposeSessionGroupsRenderer()
            Row(Modifier.fillMaxSize()) {
                Box(Modifier.width(240.dp)) {
                    renderer.Panel(
                        listOf(header, entry), "Sessions", false, "Show archived", false, {}, {}, {}, {}, { created += it.cwd }, {}, {},
                        { row, origin -> menu = row to origin }, {}, {}, {}, {}, {}, null,
                    )
                }
            }
            menu?.let { (row, origin) ->
                renderer.ContextMenu(row, origin, { menu = null }, {}, {}, true, null, "Copy session ID", { _, _ -> }, null)
            }
        }
        try {
            val plus = "New session in $path"
            val options = "Sessions options"
            scene.settle { scene.hasDescription(options) && scene.hasText("Adjacent session") }
            fun hover(label: String) =
                scene.scene.sendPointerEvent(PointerEventType.Move, scene.control(label).boundsInWindow.center)
            val heading = scene.control(path)
            assertNotNull(heading.config.getOrNull(SemanticsProperties.Heading))
            assertEquals("Expanded", heading.config.getOrNull(SemanticsProperties.StateDescription))
            assertNotNull(heading.config.getOrNull(SemanticsActions.OnClick))

            hover(path)
            scene.advance()
            assertFalse(scene.hasText(path), "Group path must not appear immediately on hover")
            scene.settle("delayed group path") { scene.hasText(path) }
            val popup = scene.text(path).boundsInWindow
            assertTrue(popup.left >= 240f, "$popup")
            assertTrue(popup.width > 200f && popup.right <= 720f, "$popup")
            assertTrue(scene.control(plus).boundsInWindow.right < popup.left)

            scene.clickDescription(plus)
            assertEquals(listOf<String?>(path), created)
            hover(plus)
            scene.settle("pointer exited the title") { !scene.hasText(path) }

            hover(path)
            scene.settle { scene.hasText(path) }
            assertTrue(scene.control(options).config[SemanticsActions.RequestFocus].action!!.invoke())
            scene.key(Key.Enter)
            scene.settle("keyboard archive menu replaces group path") {
                scene.overlayTextFocused("Show archived") && !scene.hasText(path)
            }
            scene.escape()
            scene.settle { !scene.hasText("Show archived") }

            scene.scene.sendPointerEvent(PointerEventType.Move, Offset(700f, 230f))
            hover(path)
            scene.settle { scene.hasText(path) }
            assertTrue(scene.control("Adjacent session").config[SemanticsActions.RequestFocus].action!!.invoke())
            scene.key(Key.F10, shift = true)
            scene.settle("keyboard context menu replaces group path") {
                scene.overlayTextFocused("Rename") && !scene.hasText(path)
            }
        } finally { scene.close() }
    } }

    test("group path hover wraps on the other side of a narrow viewport row") { offscreenTest {
        val path = "/workspace/" + "long-segment/".repeat(5) + "project"
        val scene = OffscreenScene.create(width = 350, height = 330) {
            Row(Modifier.fillMaxSize()) {
                Spacer(Modifier.width(72.dp))
                Box(Modifier.width(240.dp)) {
                    rememberComposeSessionGroupsRenderer().Panel(
                        listOf(SessionGroupRow.Header(path, "project", null, true, false)),
                        "Sessions", false, "Show archived", false, {}, {}, {}, {}, {}, {}, {}, { _, _ -> }, {}, {}, {}, {}, {}, null,
                    )
                }
            }
        }
        try {
            scene.settle { scene.hasDescription(path) }
            val title = scene.control(path).boundsInWindow
            scene.scene.sendPointerEvent(PointerEventType.Move, title.center)
            scene.settle("narrow group path flips") { scene.hasText(path) }
            val popup = scene.text(path).boundsInWindow
            assertTrue(popup.left >= 0f && popup.right <= 72f && popup.right < title.left, "$popup")
            assertTrue(popup.height > title.height && popup.bottom <= 330f, "$popup")
            scene.scene.sendPointerEvent(PointerEventType.Move, Offset(345f, 300f))
            scene.settle { !scene.hasText(path) }
        } finally { scene.close() }
    } }

    test("group path hover stays hidden when a full-width sidebar leaves no outside space") { offscreenTest {
        val path = "/workspace/project"
        val scene = OffscreenScene.create(width = 240, height = 210) {
            rememberComposeSessionGroupsRenderer().Panel(
                listOf(SessionGroupRow.Header(path, "project", null, true, false)),
                "Sessions", false, "Show archived", false, {}, {}, {}, {}, {}, {}, {}, { _, _ -> }, {}, {}, {}, {}, {}, null,
            )
        }
        try {
            scene.settle { scene.hasDescription(path) }
            scene.scene.sendPointerEvent(PointerEventType.Move, scene.control(path).boundsInWindow.center)
            scene.advance()
            delay(400)
            scene.advance()
            assertFalse(scene.hasText(path))
            assertEquals(1, scene.semanticsOwnerCount(), "Hover must not layer over a full-width sidebar")
        } finally { scene.close() }
    } }

    for (dark in listOf(false, true)) {
        test("tool windows have square named controls and independently selectable rails, dark=$dark") { offscreenTest {
            var left by mutableStateOf<ToolWindowId?>(null)
            var right by mutableStateOf<ToolWindowId?>(null)
            val neutralFocus = FocusRequester()
            val neutralSurface = "Neutral test surface"
            val controls = mapOf(
                "Sessions" to ToolWindowId.Sessions,
                "Tasks" to ToolWindowId.Tasks,
                "Schedules" to ToolWindowId.Schedules,
                "History Index" to ToolWindowId.HistoryIndex,
                "Subagents" to ToolWindowId.Subagents,
                "Terminal" to ToolWindowId.TerminalSessions,
            )
            val scene = OffscreenScene.create(width = 240, height = 180) {
                MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                    Row(Modifier.fillMaxSize()) {
                        ComposeToolWindowRail(ToolWindowSide.Left, left, { left = it.takeUnless { it == left } })
                        Box(Modifier.weight(1f).fillMaxHeight().focusRequester(neutralFocus).focusable()
                            .semantics { contentDescription = neutralSurface })
                        ComposeToolWindowRail(ToolWindowSide.Right, right, { right = it.takeUnless { it == right } })
                    }
                }
            }
            try {
                suspend fun expectSelection(action: String, expectedLeft: ToolWindowId?, expectedRight: ToolWindowId?) {
                    assertEquals(expectedLeft, left, "$action: left rail selection")
                    assertEquals(expectedRight, right, "$action: right rail selection")
                    // Measure the rails after pointer and keyboard focus have both left their tooltips.
                    scene.scene.sendPointerEvent(PointerEventType.Move, Offset(120f, 90f))
                    assertTrue(neutralFocus.requestFocus(), "$action: neutral focus accepted")
                    scene.settle("$action: neutral focus and tooltip-free rail semantics") {
                        scene.hasDescription(neutralSurface) && scene.isFocused(neutralSurface) &&
                            controls.keys.all { scene.hasDescription(it) && !scene.hasText(it) }
                    }
                    for ((label, id) in controls) {
                        assertEquals(id == expectedLeft || id == expectedRight,
                            scene.control(label).config.getOrNull(SemanticsProperties.Selected), "$action: $label selected")
                    }
                }

                scene.settle { controls.keys.all(scene::hasDescription) }
                for (label in controls.keys) {
                    val node = scene.control(label)
                    assertEquals(Role.Button, node.config.getOrNull(SemanticsProperties.Role))
                    assertEquals(false, node.config.getOrNull(SemanticsProperties.Selected))
                    assertEquals(32f, node.boundsInWindow.width)
                    assertEquals(32f, node.boundsInWindow.height)
                    assertFalse(scene.hasText(label))
                }
                assertTrue(scene.control("Sessions").boundsInWindow.right <= 40)
                assertTrue(scene.control("Tasks").boundsInWindow.right <= 40)
                assertTrue(scene.control("Schedules").boundsInWindow.right <= 40)
                assertTrue(scene.control("History Index").boundsInWindow.left >= 200)
                scene.clickDescription("Sessions")
                expectSelection("Click Sessions", ToolWindowId.Sessions, null)
                assertTrue(scene.control("History Index").config[SemanticsActions.RequestFocus].action!!.invoke())
                assertTrue(scene.isFocused("History Index"))
                scene.key(Key.Enter)
                expectSelection("Enter on History Index", ToolWindowId.Sessions, ToolWindowId.HistoryIndex)
                scene.clickDescription("Tasks")
                expectSelection("Click Tasks", ToolWindowId.Tasks, ToolWindowId.HistoryIndex)
                scene.clickDescription("Schedules")
                expectSelection("Click Schedules", ToolWindowId.Schedules, ToolWindowId.HistoryIndex)
                scene.clickDescription("Sessions")
                expectSelection("Return to Sessions", ToolWindowId.Sessions, ToolWindowId.HistoryIndex)
                scene.clickDescription("Subagents")
                expectSelection("Click Subagents", ToolWindowId.Sessions, ToolWindowId.Subagents)
                scene.clickDescription("History Index")
                expectSelection("Return to History Index", ToolWindowId.Sessions, ToolWindowId.HistoryIndex)
                scene.clickDescription("Terminal")
                expectSelection("Click Terminal", ToolWindowId.Sessions, ToolWindowId.TerminalSessions)
                scene.clickDescription("Terminal")
                expectSelection("Click Terminal again", ToolWindowId.Sessions, null)
                scene.frame()
            } finally { scene.close() }
        } }
    }

    test("narrow panel keeps group actions visible, filters independent, and row open does not collapse") { offscreenTest {
        val path = "/one/very/long/directory/project"
        val other = "/two/project"
        var expanded by mutableStateOf(true)
        var showAll by mutableStateOf(false)
        var archived by mutableStateOf(false)
        var scheduled by mutableStateOf(false)
        val events = mutableListOf<Pair<String, String?>>()
        val entry = SessionGroupRow.Entry(path, catalogFixtureRow(AgentId(7), "Row seven"), selected = true)
        val scene = OffscreenScene.create(width = 216, height = 310) {
            rememberComposeSessionGroupsRenderer().Panel(
                buildList {
                    add(SessionGroupRow.Header(path, "project", "directory", expanded, false))
                    if (expanded) {
                        add(entry)
                        add(SessionGroupRow.Limit(path, if (showAll) null else 13))
                    }
                    add(SessionGroupRow.Header(other, "project", "two", false, false))
                    add(SessionGroupRow.Header(null, "No directory", null, false, false))
                },
                title = "Sessions",
                showArchived = archived,
                showArchivedLabel = "Show archived",
                showScheduled = scheduled,
                onShowArchived = { archived = it },
                onShowScheduled = { scheduled = it },
                onNewSession = { events += "new-global" to null },
                onToggleGroup = { if (it.cwd == path) expanded = !expanded },
                onNewInGroup = { events += "new" to it.cwd },
                onLimit = { if (it.cwd == path) showAll = !showAll },
                onOpen = { events += "open" to it.cwd },
                onContextMenu = { _, _ -> error("Primary click must not open a context menu") },
                onToggleEnvironment = {},
                onNewInEnvironment = {},
                onToggleTaskEnvironment = {}, onIdleLimit = {}, onRetry = {}, onCollapse = null,
            )
        }
        try {
            scene.settle { scene.hasDescription("New session in No directory") }
            assertTrue(scene.hasText("directory") && scene.hasText("two"))
            assertFalse(scene.hasText("Show archived"))
            assertTrue(scene.isSelected("Row seven"))
            scene.requestFocus(scene.control("Row seven"))
            scene.settle { scene.isFocused("Row seven") }
            assertTrue(scene.isSelected("Row seven"))
            assertTrue(events.isEmpty(), "Focusing the selected row does not open it")
            val panelOptions = "Sessions options"
            val panelArchive = "Show archived"
            scene.clickDescription(panelOptions)
            scene.settle { scene.overlayTextFocused(panelArchive) }
            assertEquals(ToggleableState.Off, scene.archiveToggleState(panelArchive))
            scene.key(Key.Enter)
            scene.settle { !scene.hasText(panelArchive) && scene.isFocused(panelOptions) }
            assertTrue(archived)
            assertFalse(scheduled)
            scene.clickDescription(panelOptions)
            scene.settle { scene.overlayTextFocused(panelArchive) }
            assertEquals(ToggleableState.On, scene.archiveToggleState(panelArchive))
            scene.escape()
            scene.settle { !scene.hasText(panelArchive) }
            assertTrue(archived)

            assertFalse(scene.hasDescription("Refresh sessions"))
            assertFalse(scene.hasDescription("Collapse Sessions"))
            scene.clickDescription("New session")
            scene.settle("global New action") { events.lastOrNull() == ("new-global" to null) }
            val directoryNew = scene.control("New session in $path")
            assertTrue(directoryNew.boundsInWindow.width > 0 && directoryNew.boundsInWindow.right <= 216f)
            // An exact semantics action avoids the standing hover popup in this narrow raster scene.
            assertTrue(assertNotNull(directoryNew.config.getOrNull(SemanticsActions.OnClick)?.action)())
            scene.settle("directory New action") { events.lastOrNull() == ("new" to path) }
            scene.clickDescription("New session in No directory")
            scene.settle("unassigned directory New action") { events.lastOrNull() == ("new" to null) }
            scene.clickDescription("Row seven")
            scene.settle("directory row open") { events.lastOrNull() == ("open" to path) }
            assertEquals(listOf("new-global" to null, "new" to path, "new" to null, "open" to path), events)
            assertTrue(scene.hasText("Sessions"))
            scene.click("Show more (13)")
            scene.settle { scene.hasText("Show less") }
            scene.click("Show less")
            scene.settle { scene.hasText("Show more (13)") }

            val anchor = scene.control(panelOptions).boundsInWindow
            scene.clickDescription(panelOptions)
            scene.settle { scene.overlayTextFocused("Show archived") }
            val menuItemBounds = scene.text("Show scheduled").boundsInWindow
            assertTrue(menuItemBounds.top >= anchor.bottom && menuItemBounds.right <= 216f)
            assertEquals(ToggleableState.Off, scene.archiveToggleState("Show scheduled"))
            scene.click("Show scheduled")
            scene.settle { !scene.hasText("Show archived") }
            assertTrue(archived && scheduled)

            scene.clickDescription(path)
            scene.settle { !scene.hasText("Row seven") }
        } finally { scene.close() }
    } }

    test("collapsed and expanded groups keep accessible running indicators without duplicate spinners") { offscreenTest {
        var envExpanded by mutableStateOf(false)
        var expanded by mutableStateOf(false)
        val scene = OffscreenScene.create(width = 210, height = 240) {
            rememberComposeSessionGroupsRenderer().Panel(
                buildList {
                    add(SessionGroupRow.EnvironmentHeader("env-run", "Mac", EnvironmentStatus.Online, envExpanded, true, 1, hasError = true))
                    if (envExpanded) {
                        add(SessionGroupRow.Header("/running", "running", null, expanded, true, environmentId = "env-run", environmentLabel = "Mac", hasError = true))
                        if (expanded) {
                            add(SessionGroupRow.Entry("/running", catalogFixtureRow(AgentId(3), "Working", running = true, hasError = true), false, environmentId = "env-run"))
                        }
                    }
                },
                "Sessions", false, "Show archived", false, {}, {}, {}, { expanded = !expanded }, {}, {}, {}, { _, _ -> },
                { envExpanded = !envExpanded }, {}, {}, {}, {}, null,
            )
        }
        try {
            fun indicators() = scene.nodes().count {
                it.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo) == ProgressBarRangeInfo.Indeterminate
            }
            scene.settle(waitForIdle = false) { scene.hasText("Mac") && indicators() == 1 && scene.hasText("Error") }
            val collapsedTitleLeft = scene.text("Mac").boundsInWindow.left
            assertEquals("Collapsed; Running; Error", scene.control("Mac").config.getOrNull(SemanticsProperties.StateDescription))
            scene.clickDescription("Mac")
            scene.settle(waitForIdle = false) { scene.hasDescription("/running") && indicators() == 1 }
            assertEquals(collapsedTitleLeft, scene.text("Mac").boundsInWindow.left, "Running indicator must not shift the device title")
            assertEquals("Expanded; Running; Error", scene.control("Mac").config.getOrNull(SemanticsProperties.StateDescription))
            assertEquals("Collapsed; Running; Error", scene.control("/running").config.getOrNull(SemanticsProperties.StateDescription))
            scene.clickDescription("/running")
            scene.settle(waitForIdle = false) { scene.hasText("Working") && indicators() == 1 }
            assertEquals("Expanded; Running; Error", scene.control("/running").config.getOrNull(SemanticsProperties.StateDescription))
            assertEquals("Running; Error", scene.control("Working").config.getOrNull(SemanticsProperties.StateDescription))
        } finally { scene.close() }
    } }

    test("one expanded directory virtualizes 1501 rows and exact context targets survive neither change nor reuse") {
        offscreenTest {
            val header = SessionGroupRow.Header("/bulk", "bulk", null, true, false)
            val timestamp = Instant.parse("2026-10-20T01:02:03Z")
            val entries = List(1501) { index ->
                SessionGroupRow.Entry(
                    header.cwd, catalogFixtureRow(
                        AgentId(index), "Bulk row $index",
                        createdAt = timestamp.takeIf { index == 1500 },
                        updatedAt = timestamp.takeIf { index == 1500 },
                        archived = index == 1500,
                    ),
                    selected = false,
                )
            }
            var last by mutableStateOf(entries.last())
            var menu by mutableStateOf<Pair<SessionGroupRow.Entry, SessionCatalogMenuOrigin>?>(null)
            var pendingDelete by mutableStateOf<SessionDeleteViewModel?>(null)
            val commands = mutableListOf<Pair<String, AgentId>>()
            val scene = OffscreenScene.create(width = 320, height = 270) {
                val renderer = rememberComposeSessionGroupsRenderer()
                renderer.Panel(
                    listOf(header) + entries.dropLast(1) + last,
                    "Sessions", false, "Show archived", false, {}, {}, {}, {}, {}, {},
                    onOpen = { commands += "open" to it.entry.rootAgentId },
                    onContextMenu = { row, origin -> menu = row to origin },
                    onToggleEnvironment = {},
                    onNewInEnvironment = {},
                    onToggleTaskEnvironment = {}, onIdleLimit = {}, onRetry = {}, onCollapse = null,
                )
                menu?.let { request ->
                    fun dismiss() { if (menu === request) menu = null }
                    val (row, origin) = request
                    renderer.ContextMenu(
                        row, origin, ::dismiss,
                        onRename = { dismiss(); commands += "rename" to row.entry.rootAgentId },
                        onSetArchived = { id, archived -> dismiss(); commands += (if (archived) "archive" else "unarchive") to id },
                        onSetCompletion = null,
                        deleteEnabled = !row.entry.running,
                        onCopyId = null,
                        copyIdLabel = "Copy session ID",
                        onDelete = {
                            dismiss()
                            pendingDelete = createSessionDeleteViewModel(row.entry.rootAgentId, row.entry.name) {
                                commands += "delete" to it
                                true
                            }
                        },
                    )
                }
                pendingDelete?.let { child ->
                    rememberComposeApplicationPopupRenderer { false }.Delete(child, { throw it }) { pendingDelete = null }
                }
            }
            try {
                scene.settle { scene.hasText("Bulk row 0") }
                assertFalse(scene.hasText("Bulk row 1500"))
                assertTrue(scene.composedGroupEntries() in 1..12)
                val scroll = scene.nodes().mapNotNull { it.config.getOrNull(SemanticsActions.ScrollToIndex)?.action }.single()
                assertTrue(scroll(1501))
                scene.settle { scene.hasText("Bulk row 1500") }
                assertFalse(scene.hasText("Bulk row 0"))
                assertTrue(scene.composedGroupEntries() in 1..12)

                scene.contextDescription("Bulk row 1500")
                scene.settle { scene.overlayTextFocused("Rename") }
                val formatted = formatPopupTimestamp(timestamp, TimeZone.currentSystemDefault())
                assertTrue(scene.hasText("Session #1500"))
                assertTrue(scene.hasText("Status: Archived"))
                assertTrue(scene.hasText("Created at: $formatted"))
                assertTrue(scene.hasText("Updated at: $formatted"))
                assertTrue(scene.hasText("Unarchive"))
                assertFalse(scene.hasText("Reopen") || scene.hasText("Complete as successful") || scene.hasText("Fork"))
                val menuTexts = scene.nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }
                assertTrue(menuTexts.none { '\u00B7' in it }, "Catalog menu must not render U+00B7: $menuTexts")
                scene.key(Key.Enter)
                scene.settle { !scene.hasText("Rename") && scene.isFocused("Bulk row 1500") }
                val lastRef = AgentId(1500)
                assertEquals(listOf("rename" to lastRef), commands)

                scene.key(Key.F10, shift = true)
                scene.settle { scene.overlayTextFocused("Rename") }
                scene.click("Unarchive")
                scene.settle { !scene.hasText("Rename") && scene.isFocused("Bulk row 1500") }
                val expected = listOf("rename" to lastRef, "unarchive" to lastRef)
                assertEquals(expected, commands)
                scene.key(Key.F10, shift = true)
                scene.settle { scene.overlayTextFocused("Rename") }
                val stale = scene.controlText("Unarchive").config[SemanticsActions.OnClick].action!!
                last = last.copy(entry = last.entry.copy(name = "Replacement", rootAgentId = AgentId(9000)))
                scene.settle { !scene.hasText("Rename") && scene.isFocused("New session") }
                stale()
                assertEquals(expected, commands)

                scene.contextDescription("Replacement")
                scene.settle { scene.overlayTextFocused("Rename") }
                scene.click("Delete")
                scene.settle { scene.hasText("Delete Replacement?") && scene.overlayTextFocused("Cancel") }
                assertEquals(AgentId(9000), pendingDelete?.rootAgentId)
                scene.click("Cancel")
                scene.settle { !scene.hasText("Delete Replacement?") }
                assertEquals(expected, commands)
            } finally { scene.close() }
        }
    }

    test("three-level env-path-session renders distinct environment headers, directory rows, and + targets") {
        offscreenTest {
            val sharedPath = "/workspace/app"
            val createdInEnvs = mutableListOf<String>()
            val toggledEnvs = mutableListOf<String>()
            val createdInGroups = mutableListOf<SessionGroupKey>()
            val toggledGroups = mutableListOf<SessionGroupKey>()
            val rows = listOf(
                SessionGroupRow.EnvironmentHeader(
                    environmentId = "local",
                    title = "local",
                    status = EnvironmentStatus.Online,
                    expanded = true,
                    hasRunning = false,
                    directoryCount = 1,
                ),
                SessionGroupRow.Header(
                    cwd = sharedPath,
                    title = "app",
                    subtitle = null,
                    expanded = true,
                    hasRunning = false,
                    environmentId = "local",
                    environmentLabel = "local",
                    environmentStatus = EnvironmentStatus.Online,
                ),
                SessionGroupRow.Entry(
                    cwd = sharedPath,
                    entry = catalogFixtureRow(AgentId(101), "Local build", environmentId = "local"),
                    selected = false,
                    environmentId = "local",
                ),
                SessionGroupRow.EnvironmentHeader(
                    environmentId = "macbook",
                    title = "MacBook Pro",
                    status = EnvironmentStatus.Offline,
                    expanded = true,
                    hasRunning = false,
                    directoryCount = 1,
                ),
                SessionGroupRow.Header(
                    cwd = sharedPath,
                    title = "app",
                    subtitle = null,
                    expanded = true,
                    hasRunning = false,
                    environmentId = "macbook",
                    environmentLabel = "MacBook Pro",
                    environmentStatus = EnvironmentStatus.Offline,
                ),
                SessionGroupRow.Entry(
                    cwd = sharedPath,
                    entry = catalogFixtureRow(AgentId(202), "Mac iOS test", environmentId = "macbook"),
                    selected = true,
                    environmentId = "macbook",
                ),
            )
            val scene = OffscreenScene.create(width = 280, height = 420) {
                rememberComposeSessionGroupsRenderer().Panel(
                    rows = rows,
                    title = "Sessions",
                    showArchived = false,
                    showArchivedLabel = "Show archived",
                    showScheduled = false,
                    onShowArchived = {},
                    onShowScheduled = {},
                    onNewSession = {},
                    onToggleGroup = { toggledGroups += it },
                    onNewInGroup = { createdInGroups += it },
                    onLimit = {},
                    onOpen = {},
                    onContextMenu = { _, _ -> },
                    onToggleEnvironment = { toggledEnvs += it },
                    onNewInEnvironment = { createdInEnvs += it },
                    onToggleTaskEnvironment = {}, onIdleLimit = {}, onRetry = {}, onCollapse = null,
                )
            }
            try {
                scene.settle {
                    scene.hasText("Local build") &&
                        scene.hasText("Mac iOS test") &&
                        scene.hasText("local") &&
                        scene.hasText("MacBook Pro") &&
                        scene.hasText("(offline)")
                }
                assertEquals(
                    "Expanded; Offline",
                    scene.control("MacBook Pro").config.getOrNull(SemanticsProperties.StateDescription),
                )
                val macDirectoryControl = scene.nodes().single {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(sharedPath) == true &&
                        it.config.getOrNull(SemanticsProperties.StateDescription) == "Expanded; Offline"
                }
                val localHeader = scene.control("local").boundsInWindow
                val macHeader = scene.control("MacBook Pro").boundsInWindow
                val macDirectory = macDirectoryControl.boundsInWindow
                assertEquals(localHeader.left, macHeader.left)
                assertEquals(
                    scene.text("local").boundsInWindow.left,
                    scene.text("MacBook Pro").boundsInWindow.left,
                    "Device titles must start at the same x even when their lengths and statuses differ",
                )
                assertTrue(macHeader.left < macDirectory.left)
                assertTrue(macDirectory.left < scene.control("Mac iOS test").boundsInWindow.left)
                scene.clickDescription("New session in local")
                scene.clickDescription("New session in $sharedPath")
                assertTrue(scene.nodes().single {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)
                        ?.contains("New session in $sharedPath (environment offline)") == true
                }.config.getOrNull(SemanticsProperties.Disabled) != null)
                assertEquals(listOf("local"), createdInEnvs)
                assertEquals(
                    listOf(SessionGroupKey(environmentId = "local", cwd = sharedPath)),
                    createdInGroups,
                )
                scene.clickDescription("MacBook Pro")
                assertTrue(macDirectoryControl.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
                assertEquals(listOf("macbook"), toggledEnvs)
                assertEquals(listOf(SessionGroupKey(environmentId = "macbook", cwd = sharedPath)), toggledGroups)
            } finally { scene.close() }
        }
    }

    test("tasks status-environment-entry rows keep same env independent across statuses, avoid duplicate spinners, and show folder-only secondary line") {
        offscreenTest {
            var macRunningExpanded by mutableStateOf(false)
            val toggledTaskEnvs = mutableListOf<TaskEnvironmentKey>()
            val scene = OffscreenScene.create(width = 280, height = 420) {
                rememberComposeSessionGroupsRenderer().Panel(
                    rows = buildList {
                        add(SessionGroupRow.TaskHeader(TaskSessionStatus.Running, "Running", count = 2))
                        add(
                            SessionGroupRow.TaskEnvironmentHeader(
                                status = TaskSessionStatus.Running,
                                environmentId = "macbook",
                                title = "MacBook Pro",
                                environmentStatus = EnvironmentStatus.Online,
                                expanded = macRunningExpanded,
                                hasRunning = true,
                                taskCount = 1,
                            ),
                        )
                        if (macRunningExpanded) {
                            add(
                                SessionGroupRow.Entry(
                                    cwd = "/Users/dev/BuildKodex",
                                    entry = catalogFixtureRow(AgentId(301), "Mac build", environmentId = "macbook", running = true)
                                        .copy(cwd = "/Users/dev/BuildKodex"),
                                    selected = false,
                                    environmentId = "macbook",
                                    taskStatus = TaskSessionStatus.Running,
                                ),
                            )
                        }
                        add(
                            SessionGroupRow.TaskEnvironmentHeader(
                                status = TaskSessionStatus.Running,
                                environmentId = "old-box",
                                title = "Old Box",
                                environmentStatus = EnvironmentStatus.Revoked,
                                expanded = true,
                                hasRunning = false,
                                taskCount = 1,
                            ),
                        )
                        add(
                            SessionGroupRow.Entry(
                                cwd = "/srv/BuildKodex",
                                entry = catalogFixtureRow(AgentId(302), "Revoked build", environmentId = "old-box")
                                    .copy(cwd = "/srv/BuildKodex"),
                                selected = false,
                                environmentId = "old-box",
                                taskStatus = TaskSessionStatus.Running,
                            ),
                        )
                        add(SessionGroupRow.TaskHeader(TaskSessionStatus.Idle, "Idle", count = 1))
                        add(
                            SessionGroupRow.TaskEnvironmentHeader(
                                status = TaskSessionStatus.Idle,
                                environmentId = "macbook",
                                title = "MacBook Pro",
                                environmentStatus = EnvironmentStatus.Online,
                                expanded = true,
                                hasRunning = false,
                                taskCount = 1,
                            ),
                        )
                        add(
                            SessionGroupRow.Entry(
                                cwd = "/Users/dev/stream",
                                entry = catalogFixtureRow(AgentId(303), "Mac idle", environmentId = "macbook")
                                    .copy(cwd = "/Users/dev/stream"),
                                selected = true,
                                environmentId = "macbook",
                                taskStatus = TaskSessionStatus.Idle,
                            ),
                        )
                    },
                    title = "Tasks",
                    showArchived = false,
                    showArchivedLabel = "Show archived",
                    showScheduled = false,
                    onShowArchived = {},
                    onShowScheduled = {},
                    onNewSession = null,
                    onToggleGroup = {},
                    onNewInGroup = {},
                    onLimit = {},
                    onOpen = {},
                    onContextMenu = { _, _ -> },
                    onToggleEnvironment = {},
                    onNewInEnvironment = {},
                    onToggleTaskEnvironment = {
                        toggledTaskEnvs += it
                        if (it == TaskEnvironmentKey(TaskSessionStatus.Running, "macbook")) {
                            macRunningExpanded = !macRunningExpanded
                        }
                    },
                    onIdleLimit = {}, onRetry = {}, onCollapse = null,
                )
            }
            try {
                fun spinners() = scene.nodes().count {
                    it.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo) == ProgressBarRangeInfo.Indeterminate
                }
                scene.settle(waitForIdle = false) {
                    scene.hasText("MacBook Pro") && scene.hasText("(revoked)") && scene.hasText("Mac idle") && spinners() == 1
                }
                assertEquals(
                    "Collapsed; Running",
                    scene.control("MacBook Pro (Running)").config.getOrNull(SemanticsProperties.StateDescription),
                )
                assertEquals(
                    "Expanded; Revoked",
                    scene.control("Old Box (Running)").config.getOrNull(SemanticsProperties.StateDescription),
                )
                assertEquals(
                    "Expanded",
                    scene.control("MacBook Pro (Idle)").config.getOrNull(SemanticsProperties.StateDescription),
                )
                val envHeaderLeft = scene.control("MacBook Pro (Idle)").boundsInWindow.left
                val taskRowLeft = scene.control("Mac idle").boundsInWindow.left
                assertTrue(envHeaderLeft < taskRowLeft, "Task row should indent under its environment header")
                val macIdleRowTexts = scene.control("Mac idle").collectDescendantTexts()
                assertTrue("stream" in macIdleRowTexts, "$macIdleRowTexts")
                assertFalse("MacBook Pro" in macIdleRowTexts, "$macIdleRowTexts")

                scene.clickDescription("MacBook Pro (Running)")
                scene.settle(waitForIdle = false) { scene.hasText("Mac build") && spinners() == 1 }
                scene.clickDescription("MacBook Pro (Idle)")
                assertEquals(
                    listOf(
                        TaskEnvironmentKey(TaskSessionStatus.Running, "macbook"),
                        TaskEnvironmentKey(TaskSessionStatus.Idle, "macbook"),
                    ),
                    toggledTaskEnvs,
                )
            } finally { scene.close() }
        }
    }
}

internal fun androidx.compose.ui.semantics.SemanticsNode.collectDescendantTexts(): List<String> = buildList {
    fun visit(node: androidx.compose.ui.semantics.SemanticsNode) {
        node.config.getOrNull(SemanticsProperties.Text)?.forEach { add(it.text) }
        node.children.forEach(::visit)
    }
    visit(this@collectDescendantTexts)
}

internal fun catalogFixtureRow(
    id: AgentId, name: String, environmentId: String = "", archived: Boolean = false,
    running: Boolean = false, updatedAt: Instant? = null, createdAt: Instant? = null,
    hasError: Boolean = false, completionStatus: AgentCompletionOutcome? = null,
    isChild: Boolean = false, hasPendingAsk: Boolean = false, awaitingEvent: Boolean = false,
    lifecycle: SessionLifecycle? = if (isChild) null else if (archived) SessionLifecycle.Archived(Instant.DISTANT_PAST) else SessionLifecycle.Active,
) = SessionCatalogRow(
    rootAgentId = id,
    name = name,
    cwd = null,
    environmentId = environmentId,
    lifecycle = lifecycle,
    running = running,
    hasPendingAsk = hasPendingAsk,
    awaitingEvent = awaitingEvent,
    hasError = hasError,
    offline = false,
    updatedAt = updatedAt,
    createdAt = createdAt,
    completionStatus = completionStatus,
    isChild = isChild,
)

private fun OffscreenScene.control(label: String) = nodes().single {
    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
}

private fun OffscreenScene.controlText(label: String) = nodes().single {
    it.config.getOrNull(SemanticsActions.OnClick) != null &&
        it.children.any { child ->
            child.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true
        }
}

private fun OffscreenScene.isFocused(label: String) =
    control(label).config.getOrNull(SemanticsProperties.Focused) == true

private fun OffscreenScene.isSelected(label: String) =
    control(label).config.getOrNull(SemanticsProperties.Selected) == true

private fun OffscreenScene.archiveToggleState(label: String = "Show archived") =
    controlText(label).config.getOrNull(SemanticsProperties.ToggleableState)

private fun OffscreenScene.composedGroupEntries() = nodes().count {
    it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("session-catalog-row-") == true
}
