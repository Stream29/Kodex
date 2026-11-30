package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.runtime.*
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.DefaultSessionCatalogViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.*
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.compose.rememberComposeSessionCatalogRenderer
import io.github.stream29.kodex.app.ui.compose.rememberComposeSessionGroupsRenderer
import io.github.stream29.kodex.cli.components.formatPopupTimestamp
import io.github.stream29.kodex.cli.sessioncatalog.*
import kotlinx.coroutines.*
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.test.*
import kotlin.time.Instant

val offscreenSessionCatalogTest by testSuite {
    test("sidebar row formats the updated timestamp without raw ISO nanoseconds") { offscreenTest {
        val timestamp = Instant.parse("2026-10-20T01:02:03.123456789Z")
        val zone = TimeZone.currentSystemDefault()
        val entry = SessionCatalogEntry(AgentId(7), "Sidebar session", updatedAt = timestamp)
        val scene = OffscreenScene.create(width = 480, height = 240) {
            rememberComposeSessionGroupsRenderer().Panel(
                listOf(SessionGroupRow.Entry(cwd = null, entry = entry, selected = false)),
                false, {},
                {}, {}, {}, {}, {}, {}, onOpen = {}, onContextMenu = { _, _ -> },
            )
        }
        try {
            scene.settle { scene.hasText("Sidebar session") }
            assertTrue(scene.hasText("Updated: ${formatPopupTimestamp(timestamp, zone)}"))
            assertFalse(scene.hasText("Updated: ${timestamp.toLocalDateTime(zone)}"))
        } finally { scene.close() }
    } }

    test("catalog directions naturally reach lazy rows and open their exact keyboard menu") { offscreenTest {
        val ports = CatalogPorts().apply { entries = List(40) { SessionCatalogEntry(AgentId(it), "Natural row $it") } }
        withCatalogFixture(ports) { vm ->
            val scene = OffscreenScene.create(width = 480, height = 360) {
                SessionCatalogContent(vm, rememberComposeSessionCatalogRenderer(), { throw it })
            }
            fun focusedRow() = scene.nodes().firstOrNull {
                it.config.getOrNull(SemanticsProperties.Focused) == true &&
                    it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("session-catalog-row-") == true
            }
            try {
                scene.settle { scene.hasText("Natural row 0") }
                repeat(3) { if (focusedRow() == null) { scene.key(Key.Tab); scene.advance() } }
                scene.settle { focusedRow() != null }
                for (index in 1..24) {
                    scene.key(Key.DirectionDown)
                    scene.settle("catalog natural row $index") {
                        focusedRow()?.config?.getOrNull(SemanticsProperties.TestTag) == "session-catalog-row-$index"
                    }
                }
                scene.key(Key.Menu)
                scene.settle { scene.hasText("Index: 24") }
                scene.escape()
                scene.settle { !scene.hasText("Index: 24") }
            } finally { scene.close() }
        }
    } }

    test("compact short catalog keeps full names status close and keyboard actions reachable") { offscreenTest {
        val name = "完整长会话 " + "narrow ".repeat(24)
        val ports = CatalogPorts().apply {
            entries = listOf(SessionCatalogEntry(AgentId(7), name, running = true,
                updatedAt = Instant.parse("2026-10-20T01:02:03Z")))
        }
        withCatalogFixture(ports) { vm ->
            val scene = OffscreenScene.create(width = 320, height = 240) {
                SessionCatalogContent(vm, rememberComposeSessionCatalogRenderer(), { throw it })
                OutlinedButton({}, Modifier.semantics { contentDescription = "Original catalog row" }) {
                    Column {
                        Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("Running")
                        Text("Updated: 2026-10-20T01:02:03")
                    }
                }
            }
            try {
                scene.settle { scene.hasDescription("Open menu for session 7") }
                assertFalse(scene.hasDescription("Actions for session 7"))
                val primary = scene.nodes().single {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(name) == true
                }
                assertEquals("Running", primary.config.getOrNull(SemanticsProperties.StateDescription))
                val original = scene.nodes().single {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Original catalog row") == true
                }
                assertTrue(primary.boundsInRoot.height < original.boundsInRoot.height)
                val close = scene.text("Close").boundsInWindow
                assertTrue(close.top >= 0 && close.bottom <= 240)
                assertTrue(assertNotNull(primary.config.getOrNull(SemanticsActions.RequestFocus)?.action).invoke())
                scene.key(Key.Menu)
                scene.settle { scene.hasText("Index: 7") && scene.hasText("Archive") }
                assertTrue(scene.hasText(name))
                scene.escape()
                scene.settle { !scene.hasText("Index: 7") && scene.nodes().any {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(name) == true &&
                        it.config.getOrNull(SemanticsProperties.Focused) == true
                } }
                scene.key(Key.F10, shift = true)
                scene.settle { scene.hasText("Archive") && scene.nodes().any {
                    it.config.getOrNull(SemanticsProperties.Focused) == true &&
                        it.children.any { child -> child.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "Archive" } == true }
                } }
                scene.escape()
                scene.settle { !scene.hasText("Archive") }
                scene.openCatalogMenuAccessible(7)
                scene.settle { scene.overlayTextFocused("Archive") && scene.hasText("Delete") }
                assertFalse(scene.hasText("Fork"))
                scene.key(Key.Tab)
                scene.settle { scene.overlayTextFocused("Delete") }
                scene.key(Key.Enter)
                scene.settle { vm.deleteTarget.value?.viewModel?.rootAgentId == AgentId(7) && scene.overlayTextFocused("Cancel") }
                assertFalse(ports.calls.contains("delete:7"))
                assertTrue(ports.opened.isEmpty())
                scene.frame()
            } finally { scene.close() }
        }
    } }

    test("catalog mounts once and renders a bounded lazy viewport rather than an empty loading result") { offscreenTest {
        val ports = CatalogPorts().apply {
            entries = List(1_000) { SessionCatalogEntry(AgentId(it), "row${it.toString().padStart(4, '0')}") }
            loadGate = CompletableDeferred()
        }
        withCatalogFixture(ports) { vm ->
            val redraw = mutableStateOf(0)
            val scene = OffscreenScene.create {
                UiText("draw=${redraw.value}")
                SessionCatalogContent(vm, rememberComposeSessionCatalogRenderer(), { throw it })
            }
            try {
                scene.settle { scene.hasText("Loading sessions…") }
                assertFalse(scene.hasText("No persisted sessions"))
                assertEquals(listOf("load:false"), ports.calls)
                redraw.value++
                scene.settle { scene.hasText("draw=1") }
                assertEquals(listOf("load:false"), ports.calls)
                ports.loadGate!!.complete(Unit)
                scene.settle { scene.hasText("row0000") }
                assertFalse(scene.hasText("row0999"))
                scene.assertCatalogViewportBounded()
                val scroll = scene.nodes().mapNotNull { it.config.getOrNull(SemanticsActions.ScrollToIndex)?.action }.single()
                assertTrue(scroll(999))
                scene.settle { scene.hasText("row0999") }
                assertFalse(scene.hasText("row0000"))
                scene.assertCatalogViewportBounded()
                scene.frame()
            } finally { scene.close() }
            ports.loadGate = null
            ports.entries = emptyList()
            val empty = OffscreenScene.create { SessionCatalogContent(vm, rememberComposeSessionCatalogRenderer(), { throw it }) }
            try { empty.settle { empty.hasText("No persisted sessions") }; empty.frame() } finally { empty.close() }
            assertEquals(listOf("load:false", "load:false"), ports.calls)
        }
    } }

    test("catalog menus archive and unarchive without opening; primary open dismisses only after completion") { offscreenTest {
        val ports = CatalogPorts()
        withCatalogFixture(ports) { vm ->
            val visible = mutableStateOf(true)
            ports.onDismiss = { visible.value = false }
            val scene = OffscreenScene.create {
                if (visible.value) SessionCatalogContent(vm, rememberComposeSessionCatalogRenderer(), { throw it })
                else UiText("closed")
            }
            try {
                scene.settle { scene.hasText("first") }
                assertFalse(scene.hasText("archived"))
                scene.clickDescription("Show archived")
                scene.settle { scene.hasText("archived") }
                scene.contextDescription("first")
                scene.settle { scene.hasText("Index: 7") && scene.hasText("Archive") }
                assertTrue(scene.nodes().any {
                    it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text.startsWith("Created at:") } == true
                })
                assertFalse(scene.nodes().any {
                    it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text.startsWith("Updated at:") } == true
                })
                assertTrue(scene.hasText("Delete"))
                assertFalse(scene.hasText("Fork"))
                scene.click("Archive")
                scene.settle {
                    vm.state.value.sessions.any { it.rootAgentId == AgentId(7) && it.archived } &&
                        scene.hasText("first") && !scene.hasText("Index: 7")
                }
                assertTrue(ports.opened.isEmpty())
                assertEquals(0, ports.dismissals)
                scene.openCatalogMenu(8)
                scene.settle { scene.hasText("Unarchive") }
                assertTrue(scene.hasText("Delete"))
                assertFalse(scene.hasText("Fork"))
                scene.click("Unarchive")
                scene.settle {
                    vm.state.value.sessions.any { it.rootAgentId == AgentId(8) && !it.archived } && !scene.hasText("Unarchive")
                }
                ports.openGate = CompletableDeferred()
                scene.click("archived")
                scene.settle { ports.opened == listOf(AgentId(8)) }
                assertEquals(0, ports.dismissals)
                ports.openGate!!.complete(Unit)
                scene.settle { scene.hasText("closed") }
                assertEquals(1, ports.dismissals)
                assertEquals(listOf("load:false", "load:true", "archive:7", "load:true", "unarchive:8", "load:true"), ports.calls)
            } finally { scene.close() }
        }
    } }

    test("delayed old menu actions cannot clear a newer menu or act after the captured row changed") { offscreenTest {
        val ports = CatalogPorts().apply { entries = entries.map { it.copy(archived = false) } }
        withCatalogFixture(ports) { vm ->
            var captured: CapturedCatalogMenu? = null
            val scene = OffscreenScene.create {
                val graphical = rememberComposeSessionCatalogRenderer()
                val renderer = object : SessionCatalogRenderer by graphical {
                    @Composable
                    override fun ContextMenu(
                        entry: SessionCatalogEntry, origin: SessionCatalogMenuOrigin, onDismiss: () -> Unit,
                        onArchive: () -> Unit, onUnarchive: () -> Unit, onDelete: () -> Unit,
                    ) {
                        captured = CapturedCatalogMenu(onDismiss, onArchive, onUnarchive, onDelete)
                        graphical.ContextMenu(entry, origin, onDismiss, onArchive, onUnarchive, onDelete)
                    }
                }
                SessionCatalogContent(vm, renderer, { throw it })
            }
            try {
                scene.settle { scene.hasText("first") && scene.hasText("archived") }
                scene.openCatalogMenu(7)
                scene.settle { scene.hasText("Index: 7") }
                val old = assertNotNull(captured)
                scene.escape()
                scene.settle { !scene.hasText("Index: 7") }
                scene.openCatalogMenu(8)
                scene.settle { scene.hasText("Index: 8") }
                val next = assertNotNull(captured)
                old.dismiss(); old.archive(); old.unarchive(); old.delete()
                scene.settle { scene.hasText("Index: 8") && scene.nodes().any {
                    it.config.getOrNull(SemanticsProperties.Focused) == true &&
                        it.children.any { child -> child.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "Archive" } == true }
                } }
                assertEquals(listOf("load:false"), ports.calls)
                assertNull(vm.deleteTarget.value)
                ports.entries = ports.entries.map { if (it.rootAgentId == AgentId(8)) it.copy(name = "replacement") else it }
                vm.refresh()
                scene.settle { scene.hasText("replacement") && !scene.hasText("Index: 8") && scene.nodes().any {
                    it.config.getOrNull(SemanticsProperties.Focused) == true &&
                        it.children.any { child -> child.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "Close" } == true }
                } }
                next.archive(); next.unarchive(); next.delete()
                scene.settle { scene.hasText("replacement") }
                assertEquals(listOf("load:false", "load:false"), ports.calls)
                assertNull(vm.deleteTarget.value)
            } finally { scene.close() }
        }
    } }

    for (deleted in listOf(false, true)) {
        test("real Delete modal keeps the exact child and never substitutes its target result=$deleted") { offscreenTest {
            val ports = CatalogPorts().apply { deleteResult = deleted }
            withCatalogFixture(ports) { vm ->
                val visible = mutableStateOf(true)
                val scene = OffscreenScene.create {
                    if (visible.value) SessionCatalogContent(vm, rememberComposeSessionCatalogRenderer(), { throw it }) else UiText("closed")
                }
                try {
                    scene.settle { scene.hasText("first") }
                    scene.openCatalogMenu(7)
                    scene.settle { scene.hasText("Delete") && scene.hasText("Index: 7") }
                    scene.click("Delete")
                    scene.settle { scene.hasText("Delete first?") && scene.overlayTextFocused("Cancel") }
                    val handle = assertNotNull(vm.deleteTarget.value)
                    scene.key(Key.Tab)
                    scene.settle { scene.overlayTextFocused("Delete") }
                    scene.key(Key.Enter)
                    scene.settle { ports.calls.contains("delete:7") && vm.state.value is SessionCatalogState.Loaded }
                    if (deleted) {
                        scene.settle { vm.deleteTarget.value == null && scene.hasText("No persisted sessions") }
                    } else {
                        assertSame(handle, vm.deleteTarget.value)
                        assertTrue(handle.viewModel.isActive)
                        scene.click("Cancel")
                        scene.settle { vm.deleteTarget.value == null && !scene.hasText("Delete first?") }
                    }
                    assertFalse(handle.viewModel.isActive)
                    assertEquals(listOf("load:false", "delete:7", "load:false"), ports.calls)
                    assertTrue(ports.opened.isEmpty())
                    assertEquals(0, ports.dismissals)
                    if (!deleted) {
                        val next = assertNotNull(vm.requestDelete(vm.state.value.sessions.first()))
                        scene.settle { scene.hasText("Delete first?") }
                        vm.dismissDelete(handle)
                        assertSame(next, vm.deleteTarget.value)
                        visible.value = false
                        scene.settle { scene.hasText("closed") && vm.deleteTarget.value == null }
                        assertFalse(next.viewModel.isActive)
                    }
                } finally { scene.close() }
                vm.refresh()
                assertEquals("load:false", ports.calls.last())
            }
        } }
    }

    for (archive in listOf(false, true)) {
        val action = if (archive) "archive" else "open"
        test("unmount cancels only the $action caller without replaying or closing the catalog") { offscreenTest {
            val ports = CatalogPorts().apply { if (archive) archiveGate = CompletableDeferred() else openGate = CompletableDeferred() }
            withCatalogFixture(ports) { vm ->
                val visible = mutableStateOf(true)
                val failures = mutableListOf<Throwable>()
                val scene = OffscreenScene.create {
                    if (visible.value) SessionCatalogContent(vm, rememberComposeSessionCatalogRenderer(), failures::add) else UiText("closed")
                }
                try {
                    scene.settle { scene.hasText("first") }
                    if (archive) {
                        scene.openCatalogMenu(7)
                        scene.settle { scene.hasText("Archive") }
                        scene.click("Archive")
                    } else scene.click("first")
                    scene.settle { if (archive) ports.calls.contains("archive:7") else ports.opened == listOf(AgentId(7)) }
                    visible.value = false
                    scene.settle { scene.hasText("closed") && ports.cancellations == 1 }
                    ports.archiveGate?.complete(Unit); ports.openGate?.complete(Unit)
                    vm.refresh()
                    assertTrue(failures.isEmpty())
                    assertEquals(0, ports.dismissals)
                    assertEquals(if (archive) 1 else 0, ports.calls.count { it == "archive:7" })
                    assertEquals(if (archive) emptyList() else listOf(AgentId(7)), ports.opened)
                    assertFalse(vm.state.value.sessions.single().archived)
                } finally { scene.close() }
            }
        } }
    }

    test("ordinary open failure is reported once and leaves the loaded popup intact") { offscreenTest {
        val failure = IllegalStateException("registry failure")
        val ports = CatalogPorts().apply { openFailure = failure }
        withCatalogFixture(ports) { vm ->
            val failures = mutableListOf<Throwable>()
            val scene = OffscreenScene.create { SessionCatalogContent(vm, rememberComposeSessionCatalogRenderer(), failures::add) }
            try {
                scene.settle { scene.hasText("first") }
                scene.click("first")
                scene.settle { failures.size == 1 }
                assertSame(failure, generateSequence(failures.single()) { it.cause }.last())
                assertEquals(0, ports.dismissals)
                assertTrue(scene.hasText("first"))
                assertFalse(scene.hasText("No persisted sessions"))
            } finally { scene.close() }
        }
    } }

    test("catalog popup rows and context menu display bound environmentId badge") { offscreenTest {
        val ports = CatalogPorts().apply {
            entries = listOf(
                SessionCatalogEntry(AgentId(31), "Cloud session", environmentId = "local"),
                SessionCatalogEntry(AgentId(32), "Mac daemon session", environmentId = "macbook"),
            )
        }
        withCatalogFixture(ports) { vm ->
            val scene = OffscreenScene.create(width = 520, height = 360) {
                SessionCatalogContent(vm, rememberComposeSessionCatalogRenderer(), { throw it })
            }
            try {
                scene.settle {
                    scene.hasText("Cloud session") &&
                        scene.hasText("env: local") &&
                        scene.hasText("Mac daemon session") &&
                        scene.hasText("env: macbook")
                }
                scene.openCatalogMenu(32)
                scene.settle {
                    scene.hasText("Index: 32") && scene.hasText("Environment: macbook")
                }
                scene.escape()
                scene.settle { !scene.hasText("Index: 32") }
            } finally { scene.close() }
        }
    } }
}

private data class CapturedCatalogMenu(
    val dismiss: () -> Unit, val archive: () -> Unit, val unarchive: () -> Unit, val delete: () -> Unit,
)

private suspend fun withCatalogFixture(ports: CatalogPorts, block: suspend (SessionCatalogViewModel) -> Unit) {
    val owner = CoroutineScope(currentCoroutineContext() + Job(currentCoroutineContext()[Job]))
    val vm = DefaultSessionCatalogViewModel(owner, ports, ports)
    try { block(vm) } finally { vm.close(); owner.coroutineContext.job.cancelAndJoin() }
}

private fun OffscreenScene.catalogRows(): Int = nodes().flatMap {
    it.config.getOrNull(SemanticsProperties.Text).orEmpty()
}.count { it.text.startsWith("row") }

private fun OffscreenScene.assertCatalogViewportBounded() {
    val rowHeight = nodes().filter {
        it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("session-catalog-row-") == true
    }.maxOf { it.boundsInRoot.height }
    assertTrue(rowHeight > 0)
    assertTrue(catalogRows() in 1..((480f / rowHeight).toInt() + 2), "Only the 480dp viewport and boundary rows may be composed.")
}

private fun OffscreenScene.openCatalogMenu(index: Int) {
    val row = nodes().single { it.config.getOrNull(SemanticsProperties.TestTag) == "session-catalog-row-$index" }
    assertTrue(assertNotNull(row.config.getOrNull(SemanticsActions.RequestFocus)?.action).invoke())
    key(Key.Menu)
}

private fun OffscreenScene.openCatalogMenuAccessible(index: Int) {
    val action = nodes().single {
        it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Open menu for session $index") == true
    }
    assertTrue(assertNotNull(action.config.getOrNull(SemanticsActions.OnClick)?.action).invoke())
}

private class CatalogPorts : SessionCatalogDependencies, SessionCatalogInteractions {
    var entries = listOf(
        SessionCatalogEntry(AgentId(7), "first", createdAt = Instant.parse("2026-10-20T01:02:03Z")),
        SessionCatalogEntry(AgentId(8), "archived", archived = true),
    )
    val calls = mutableListOf<String>()
    val opened = mutableListOf<AgentId>()
    var dismissals = 0
    var cancellations = 0
    var onDismiss: () -> Unit = {}
    var loadGate: CompletableDeferred<Unit>? = null
    var archiveGate: CompletableDeferred<Unit>? = null
    var openGate: CompletableDeferred<Unit>? = null
    var openFailure: Throwable? = null
    var deleteResult = true
    override suspend fun load(showArchived: Boolean): List<SessionCatalogEntry> {
        calls += "load:$showArchived"
        loadGate?.await()
        return entries.filter { showArchived || !it.archived }
    }
    override suspend fun archive(rootAgentId: AgentId) {
        calls += "archive:$rootAgentId"
        try { archiveGate?.await() } catch (failure: CancellationException) { cancellations++; throw failure }
        entries = entries.map { if (it.rootAgentId == rootAgentId) it.copy(archived = true) else it }
    }
    override suspend fun unarchive(rootAgentId: AgentId) {
        calls += "unarchive:$rootAgentId"
        entries = entries.map { if (it.rootAgentId == rootAgentId) it.copy(archived = false) else it }
    }
    override suspend fun delete(rootAgentId: AgentId): Boolean {
        calls += "delete:$rootAgentId"
        if (deleteResult) entries = entries.filterNot { it.rootAgentId == rootAgentId }
        return deleteResult
    }
    override suspend fun openSession(rootAgentId: AgentId) {
        opened += rootAgentId
        openFailure?.let { throw it }
        try { openGate?.await() } catch (failure: CancellationException) { cancellations++; throw failure }
    }
    override fun dismissPopup() { dismissals++; onDismiss() }
}
