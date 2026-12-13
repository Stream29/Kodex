package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.pathpicker.createDirectoryPickerViewModel
import io.github.stream29.kodex.app.pathpicker.contract.*
import io.github.stream29.kodex.rpc.models.BackendChildDirectory
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.app.workingdirectory.createWorkingDirectoryViewModel
import io.github.stream29.kodex.app.workingdirectory.createWorkspaceDirectoryViewModel
import io.github.stream29.kodex.app.workingdirectory.contract.WorkingDirectoryDependencies
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.compose.rememberComposeDirectoryPickerRenderer
import io.github.stream29.kodex.cli.pathpicker.*
import io.github.stream29.kodex.cli.workingdirectory.WorkingDirectoryContent
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlin.test.*

val offscreenDirectoryPickerTest by testSuite {
    test("real picker confirms while loading and lazily navigates and filters a large directory without I/O") { offscreenTest {
        val browser = DirectoryBrowserFixture()
        browser.gate = CompletableDeferred()
        val owner = CoroutineScope(currentCoroutineContext() + Job(currentCoroutineContext()[Job]))
        val picker = realPicker(browser, owner)
        val visible = MutableStateFlow(true)
        val selected = mutableListOf<String>()
        var dismissals = 0
        val scene = OffscreenScene.create {
            if (visible.collectAsState().value) DirectoryPickerContent(
                picker, rememberComposeDirectoryPickerRenderer(),
                onDismissRequest = { dismissals++; visible.value = false }, onDirectorySelected = { selected += it },
                closeOnDispose = false,
            ) else UiText("closed")
        }
        try {
            scene.settle { scene.hasText("Loading directories…") }
            assertFalse(scene.hasText(".."))
            scene.click("Select")
            scene.settle { selected.size == 1 }
            assertEquals(listOf("/fixture"), selected)
            browser.gate?.complete(Unit)
            scene.settle { scene.hasText("row0000/") }
            assertFalse(scene.hasText("row0999/"))
            assertTrue(scene.directoryRowCount() in 1..12)
            val scroll = scene.nodes().mapNotNull { it.config.getOrNull(SemanticsActions.ScrollToIndex)?.action }.single()
            assertTrue(scroll(500))
            scene.settle { scene.hasText("row0499/") }
            assertFalse(scene.hasText("row0000/"))
            assertTrue(scene.directoryRowCount() in 1..12)
            scene.click("row0499/")
            scene.settle { scene.hasText("No child directories") && scene.hasText("/fixture/row0499") }
            assertEquals(1, selected.size)
            scene.click("..")
            scene.settle { scene.hasText("row0000/") }
            scene.editDirectoryFilter("row0999")
            scene.settle { scene.hasText("row0999/") && !scene.hasText("row0000/") }
            scene.escape()
            scene.settle { picker.state.value.filterQuery.isEmpty() && scene.hasText("row0000/") }
            assertEquals(0, dismissals)
            scene.escape()
            scene.settle { scene.hasText("closed") }
            assertEquals(1, dismissals)
            assertEquals(0, picker.closeCalls)
            assertTrue(owner.coroutineContext.job.isActive)
            scene.frame()
        } finally {
            scene.close()
            if (picker.closeCalls == 0) picker.close()
            owner.coroutineContext.job.cancelAndJoin()
        }
    } }
    val directory = "/fixture"
    val branches = listOf(
        DirectoryPickerState(loadState = fixtureReady(directory)) to "No child directories",
        DirectoryPickerState("missing", fixtureReady(directory, listOf("alpha"))) to "No matching directories",
        DirectoryPickerState(loadState = DirectoryPickerLoadState.Failed(1, directory, DirectoryPickerFailure.HomeDirectoryUnavailable)) to
            "Cannot resolve ~ because the user home directory was not found.",
        DirectoryPickerState(loadState = DirectoryPickerLoadState.Failed(1, directory, DirectoryPickerFailure.NotDirectory(directory))) to
            "Not a directory: /fixture",
        DirectoryPickerState(loadState = DirectoryPickerLoadState.Failed(1, directory, DirectoryPickerFailure.FileSystem("Safe failure"))) to "Safe failure",
    )
    test("shared picker empty and failure branches remain dismissible and close an owned child once") { offscreenTest {
        val picker = ControlledPicker(branches.first().first)
        var dismissals = 0
        var expectedRetries = 0
        val scene = OffscreenScene.create {
            DirectoryPickerContent(picker, rememberComposeDirectoryPickerRenderer(), { dismissals++ }, {})
        }
        try {
            for ((index, branch) in branches.withIndex()) {
                picker.state.value = branch.first
                scene.settle { scene.hasText(branch.second) }
                assertTrue(scene.hasText("/fixture"))
                assertTrue(scene.hasText("Select"))
                if (branch.first.loadState is DirectoryPickerLoadState.Failed) {
                    scene.click("Retry")
                    expectedRetries++
                    assertEquals(expectedRetries, picker.retries)
                }
                scene.click("Cancel")
                assertEquals(index + 1, dismissals)
            }
            scene.frame()
        } finally { scene.close() }
        assertEquals(1, picker.closeCalls)
    } }
    test("outside click dismisses rather than clearing a nonempty filter and releases the back handler") { offscreenTest {
        val picker = ControlledPicker(DirectoryPickerState(
            "alpha", fixtureReady(directory, listOf("alpha")),
        ))
        val visible = MutableStateFlow(true)
        var dismissals = 0
        val scene = OffscreenScene.create {
            if (visible.collectAsState().value) DirectoryPickerContent(
                picker, rememberComposeDirectoryPickerRenderer(), { dismissals++; visible.value = false }, {},
            ) else UiText("closed")
        }
        try {
            scene.settle { scene.hasText("alpha/") }
            scene.scene.sendPointerEvent(PointerEventType.Press, Offset(1f, 1f), buttons = PointerButtons(isPrimaryPressed = true), button = PointerButton.Primary)
            scene.scene.sendPointerEvent(PointerEventType.Release, Offset(1f, 1f), buttons = PointerButtons(), button = PointerButton.Primary)
            scene.settle { scene.hasText("closed") }
            assertEquals("alpha", picker.state.value.filterQuery)
            assertEquals(1, picker.closeCalls)
            scene.escape()
            scene.settle { true }
            assertEquals(1, dismissals)
        } finally { scene.close() }
    } }
    test("captured typeahead and Escape callbacks use the latest filter without waiting for recomposition") { offscreenTest {
        val picker = ControlledPicker(DirectoryPickerState(loadState = fixtureReady(directory)))
        var letter: ((String) -> Unit)? = null
        var backspace: (() -> Boolean)? = null
        var escape: (() -> Unit)? = null
        var dismissals = 0
        val scene = OffscreenScene.create {
            val graphical = rememberComposeDirectoryPickerRenderer()
            val capturing = object : DirectoryPickerRenderer by graphical {
                @Composable override fun Dialog(
                    presentation: DirectoryPickerPresentation, onDismiss: () -> Unit, onEscape: () -> Unit, onConfirm: () -> Unit,
                    onNavigateUp: () -> Unit, onFilter: (String) -> Unit, onFilterLetter: (String) -> Unit, onBackspace: () -> Boolean,
                ) {
                    letter = onFilterLetter; backspace = onBackspace; escape = onEscape
                    graphical.Dialog(presentation, onDismiss, onEscape, onConfirm, onNavigateUp, onFilter, onFilterLetter, onBackspace)
                }
            }
            DirectoryPickerContent(picker, capturing, { dismissals++ }, {})
        }
        try {
            scene.settle { scene.hasText("No child directories") }
            assertNotNull(letter)("a")
            assertNotNull(letter)("b")
            assertTrue(assertNotNull(backspace)())
            assertEquals("a", picker.state.value.filterQuery)
            assertNotNull(escape)()
            assertEquals("", picker.state.value.filterQuery)
            assertNotNull(escape)()
            assertEquals(1, dismissals)
        } finally { scene.close() }
    } }
    for (complete in listOf(false, true)) {
        test("working-directory selection retains exact owner and closes the borrowed picker once complete=$complete") { offscreenTest {
            val owner = CoroutineScope(currentCoroutineContext() + Job(currentCoroutineContext()[Job]))
            val picker = realPicker(DirectoryBrowserFixture(), owner)
            val gate = CompletableDeferred<Unit>()
            val selections = mutableListOf<String>()
            var cancelled = 0
            val working = createWorkingDirectoryViewModel(picker, WorkingDirectoryDependencies {
                selections += it
                if (!complete) try { gate.await() } catch (failure: CancellationException) { cancelled++; throw failure }
            })
            val visible = MutableStateFlow(true)
            var selectedCallbacks = 0
            val scene = OffscreenScene.create {
                if (visible.collectAsState().value) WorkingDirectoryContent(
                    working, rememberComposeDirectoryPickerRenderer(), { visible.value = false },
                    onSelected = { selectedCallbacks++; visible.value = false },
                ) else UiText("closed")
            }
            try {
                scene.settle { scene.hasText("row0000/") }
                scene.click("Select")
                scene.settle { selections.size == 1 }
                if (!complete) visible.value = false
                scene.settle { scene.hasText("closed") }
                if (!complete) withTimeout(5_000) { while (cancelled == 0) delay(1) }
                assertEquals(listOf("/fixture"), selections)
                assertEquals(if (complete) 1 else 0, selectedCallbacks)
                assertEquals(if (complete) 0 else 1, cancelled)
                assertEquals(1, picker.closeCalls)
                assertFalse(working.isActive)
                assertTrue(owner.coroutineContext.job.isActive)
            } finally {
                scene.close()
                working.close()
                owner.coroutineContext.job.cancelAndJoin()
            }
        } }
    }
    test("speed search letter keys filter and focus first match, guard no-match Enter, and double-Enter opens then selects") { offscreenTest {
        val owner = CoroutineScope(currentCoroutineContext() + Job(currentCoroutineContext()[Job]))
        val browser = object : DirectoryPickerBrowser {
            override suspend fun validate(directory: String): DirectoryValidationResult =
                DirectoryValidationResult.Directory(directory)
            override suspend fun load(directory: String): DirectoryListResult {
                val names = when (directory) {
                    "/fixture" -> listOf("app", "build", "checklist", "gradle", "kanban", "shared-context", "v1.2-beta")
                    "/fixture/checklist" -> listOf("architecture", "ui-compact")
                    else -> emptyList()
                }
                val ready = fixtureReady(directory, names)
                return DirectoryListResult.Directories(
                    directory = directory,
                    parentDirectory = ready.parentDirectory,
                    children = ready.children.map { child -> BackendChildDirectory(child, ready.childNames[child] ?: child) },
                )
            }
        }
        val picker = CountingPicker(createDirectoryPickerViewModel("/fixture", object : DirectoryPickerDependencies {
            override val browser = browser
        }, owner))
        val selected = mutableListOf<String>()
        var dismissals = 0
        val scene = OffscreenScene.create(width = 560, height = 420) {
            DirectoryPickerContent(
                picker,
                rememberComposeDirectoryPickerRenderer(),
                onDismissRequest = { dismissals++ },
                onDirectorySelected = { selected += it },
            )
        }
        try {
            scene.settle { scene.hasText("checklist/") && scene.hasText("Filter: type letters") }
            // Verify Plan B top bar layout geometry: Select sits to the right of /fixture and above ..
            val pathBounds = scene.text("/fixture").boundsInWindow
            val selectBounds = scene.text("Select").boundsInWindow
            val parentRowBounds = scene.text("..").boundsInWindow
            val cancelBounds = scene.text("Cancel").boundsInWindow
            assertTrue(selectBounds.left > pathBounds.right, "Select button should be to the right of path box")
            assertTrue(selectBounds.bottom <= parentRowBounds.top, "Top bar should be above directory list")
            assertTrue(cancelBounds.top >= parentRowBounds.bottom, "Cancel button should be below directory list")
            assertTrue(cancelBounds.left > pathBounds.center.x, "Cancel should be right-aligned")
            assertFalse(scene.nodes().any {
                it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { text -> text.text.startsWith("Enter: open") }
            })
            for (key in listOf(Key.One, Key.Period, Key.Two, Key.Minus)) scene.key(key)
            scene.settle { scene.hasText("Filter: 1.2-") && scene.hasText("v1.2-beta/") && !scene.hasText("app/") }
            scene.escape()
            scene.settle { scene.hasText("Filter: type letters") }

            // Type 'c', 'h' -> filters to checklist/ and moves focus to first matching directory
            scene.key(Key.C)
            scene.key(Key.H)
            scene.settle {
                scene.hasText("Filter: ch") &&
                    scene.hasText("1 match") &&
                    scene.hasText("checklist/") &&
                    !scene.hasText("app/")
            }

            // Type 'z' -> 0 matches, focuses No matching directories row and blocks accidental Enter confirm
            scene.key(Key.Z)
            scene.settle {
                scene.hasText("Filter: chz") &&
                    scene.hasText("0 matches") &&
                    scene.overlayTextFocused("No matching directories")
            }
            scene.key(Key.Enter)
            scene.settle { scene.hasText("No matching directories") }
            assertEquals(emptyList(), selected, "Pressing Enter on No matching directories must not confirm parent directory")

            // Backspace restores 'ch' filter and focus on checklist/
            scene.key(Key.Backspace)
            scene.settle {
                scene.hasText("Filter: ch") &&
                    scene.hasText("checklist/")
            }

            // First Enter opens /fixture/checklist, clears filter, and restores focus to Select
            scene.key(Key.Enter)
            scene.settle {
                scene.hasText("/fixture/checklist") &&
                    scene.hasText("Filter: type letters") &&
                    scene.hasText("architecture/")
            }
            assertEquals(emptyList(), selected, "First Enter on filtered match navigates into directory without confirming")

            // Second Enter confirms /fixture/checklist via focused Select button
            scene.key(Key.Enter)
            scene.settle { selected.size == 1 }
            assertEquals(listOf("/fixture/checklist"), selected)
            assertEquals(0, dismissals)
        } finally {
            scene.close()
            if (picker.closeCalls == 0) picker.close()
            owner.coroutineContext.job.cancelAndJoin()
        }
    } }

    test("single-environment picker names the directory without an environment dropdown") { offscreenTest {
        val remoteDirectory = "/Users/stream/ACodeSpace"
        val picker = object : DirectoryPickerViewModel by ControlledPicker(
            DirectoryPickerState(loadState = fixtureReady(remoteDirectory, listOf("Kodex"))),
        ) {
            override val environmentId: String = "macbook"
            override val environmentLabel: String = "MacBook Pro"
        }
        val scene = OffscreenScene.create(width = 480, height = 380) {
            DirectoryPickerContent(
                viewModel = picker,
                renderer = rememberComposeDirectoryPickerRenderer(),
                onDismissRequest = {},
                onDirectorySelected = {},
            )
        }
        try {
            scene.settle {
                scene.hasText("Select directory") &&
                    scene.hasText("MacBook Pro:$remoteDirectory") &&
                    scene.hasText("Kodex/")
            }
            assertFalse(scene.hasText("Environment"))
            assertFalse(scene.hasText("macbook:$remoteDirectory"))
        } finally { scene.close() }
    } }

    test("first-row environment dropdown switches hosts without confirming or dismissing the picker") { offscreenTest {
        val environment = MutableStateFlow("local")
        val choices = mutableListOf<String>()
        var confirmations = 0
        var escapes = 0
        var dismissals = 0
        val scene = OffscreenScene.create(width = 480, height = 420) {
            val local = environment.collectAsState().value == "local"
            rememberComposeDirectoryPickerRenderer().Dialog(
                DirectoryPickerPresentation(
                    title = "Select workspace", directory = if (local) "Local:~/workspace" else "Remote:D:\\Work",
                    listingIdentity = environment.value, filter = "", rows = emptyList(),
                    selectLabel = "Select", cancelLabel = "Cancel",
                    environmentLabel = if (local) "Local" else "Remote",
                    environmentChoices = listOf(
                        DirectoryPickerEnvironmentOption("local", "Local", local, true),
                        DirectoryPickerEnvironmentOption("remote", "Remote", !local, true),
                        DirectoryPickerEnvironmentOption("offline", "Offline", false, false),
                    ),
                    onChooseEnvironment = { choices += it; environment.value = it },
                    selectionEnabled = !local,
                ),
                onDismiss = { dismissals++ }, onEscape = { escapes++ }, onConfirm = { confirmations++ },
                onNavigateUp = {}, onFilter = {}, onFilterLetter = {}, onBackspace = { false },
            )
        }
        try {
            scene.settle { scene.hasDescription("Target environment: Local") && scene.hasText("Select workspace") }
            assertTrue(scene.text("Select workspace").boundsInWindow.bottom < scene.text("Environment").boundsInWindow.top)
            assertTrue(scene.text("Environment").boundsInWindow.bottom < scene.text("Directory").boundsInWindow.top)
            assertFalse(scene.hasText("Remote"))
            scene.click("Select")
            assertEquals(0, confirmations)

            scene.clickDescription("Target environment: Local")
            scene.settle { scene.hasText("Offline") }
            scene.click("Offline")
            assertTrue(choices.isEmpty())
            scene.escape()
            scene.settle { !scene.hasText("Offline") }
            assertEquals(0, escapes)

            scene.clickDescription("Target environment: Local")
            scene.settle { scene.hasText("Remote") }
            scene.click("Remote")
            scene.settle {
                scene.hasDescription("Target environment: Remote") && scene.hasText("Remote:D:\\Work") && !scene.hasText("Offline")
            }
            assertEquals(listOf("remote"), choices)
            assertEquals(0, confirmations)
            assertEquals(0, dismissals)
            scene.click("Select")
            assertEquals(1, confirmations)
        } finally { scene.close() }
    } }

    test("an offline workspace opens the online environment list and switches directly to the target host home") { offscreenTest {
        val offlineId = "env-internal-offline"
        val onlineId = "env-internal-online"
        val offline = EnvironmentDescriptor(
            EnvironmentId(offlineId), "Portable", OsPlatform.Macos, "", EnvironmentCapabilities(), EnvironmentStatus.Offline,
        )
        val online = EnvironmentDescriptor(
            EnvironmentId(onlineId), "", OsPlatform.Linux, "Build host", EnvironmentCapabilities(), EnvironmentStatus.Online,
        )
        val inventory = MutableStateFlow(listOf(offline, online))
        val opened = mutableListOf<Pair<String, String>>()
        val selected = mutableListOf<Pair<String, String>>()
        val failed = ControlledPicker(DirectoryPickerState(
            loadState = DirectoryPickerLoadState.Failed(1, "/lost", DirectoryPickerFailure.FileSystem("raw daemon error: $offlineId")),
        ))
        val target = ControlledPicker(DirectoryPickerState(loadState = fixtureReady("/home/build", listOf("project"))))
        val vm = createWorkspaceDirectoryViewModel(offlineId, "/lost", inventory, true, { path, id ->
            opened += id to path
            if (id == offlineId) failed else target
        }) { id, path -> selected += id to path }
        val scene = OffscreenScene.create(width = 480, height = 420) {
            WorkingDirectoryContent(vm, rememberComposeDirectoryPickerRenderer(), {})
        }
        try {
            scene.settle { scene.hasText("Online environments") && scene.hasText("Build host") }
            assertTrue(scene.hasText("Select workspace"))
            assertTrue(scene.hasText("/lost"))
            assertFalse(scene.hasText("Portable:/lost"))
            assertTrue(scene.hasText("Offline"))
            assertTrue(scene.hasText("Linux"))
            assertFalse(scene.hasText("Unable to read directory"))
            assertFalse(scene.hasText("raw daemon error: $offlineId"))
            assertFalse(scene.hasDescription("Directory filter"))
            scene.click("Select")
            assertTrue(selected.isEmpty())

            inventory.value = listOf(online)
            scene.settle { scene.hasText("/lost") && scene.hasText("Unavailable") }
            assertFalse(scene.hasDescription("Target environment: $offlineId"))
            scene.click("Build host")
            scene.settle { scene.hasText("/home/build") && scene.hasText("project/") }
            assertEquals(listOf(offlineId to "/lost", onlineId to "~"), opened)
            assertEquals(1, failed.closeCalls)
            assertFalse(scene.hasText("Online environments"))
            assertTrue(selected.isEmpty())
            scene.click("Select")
            scene.settle { selected.isNotEmpty() }
            assertEquals(listOf(onlineId to "/home/build"), selected)
        } finally { scene.close(); vm.close() }
    } }
}

private fun OffscreenScene.editDirectoryFilter(value: String) {
    val edit = nodes().mapNotNull { it.config.getOrNull(SemanticsActions.SetText)?.action }.single()
    assertTrue(edit(AnnotatedString(value)))
}

private fun OffscreenScene.directoryRowCount(): Int = nodes().flatMap {
    it.config.getOrNull(SemanticsProperties.Text).orEmpty()
}.count { it.text.startsWith("row") && it.text.endsWith("/") }

private fun realPicker(browser: DirectoryBrowserFixture, owner: CoroutineScope): CountingPicker =
    CountingPicker(createDirectoryPickerViewModel("/fixture", object : DirectoryPickerDependencies {
        override val browser = browser
    }, owner))

private class CountingPicker(private val delegate: DirectoryPickerViewModel) : DirectoryPickerViewModel by delegate {
    var closeCalls = 0
    var retries = 0
    override fun close() { closeCalls++; delegate.close() }
}

private class DirectoryBrowserFixture : DirectoryPickerBrowser {
    var gate: CompletableDeferred<Unit>? = null
    override suspend fun validate(directory: String): DirectoryValidationResult = DirectoryValidationResult.Directory(directory)
    override suspend fun load(directory: String): DirectoryListResult {
        gate?.await()
        val ready = fixtureReady(directory, if (directory == "/fixture") List(1_000) { "row${it.toString().padStart(4, '0')}" } else emptyList())
        return DirectoryListResult.Directories(
            directory = directory,
            parentDirectory = ready.parentDirectory,
            children = ready.children.map { child -> BackendChildDirectory(child, ready.childNames[child] ?: child) },
        )
    }
}

private fun fixtureReady(directory: String, names: List<String> = emptyList()): DirectoryPickerLoadState.Ready {
    val children = names.associate { "$directory/$it" to it }
    val parent = if (directory == "/fixture") "/" else "/fixture"
    return DirectoryPickerLoadState.Ready(1, directory, directory, children.keys.toList(), parent, children)
}

private class ControlledPicker(initial: DirectoryPickerState) : DirectoryPickerViewModel {
    var retries = 0
    override val state = MutableStateFlow(initial)
    private val output = Channel<DirectoryPickerEffect>(Channel.BUFFERED)
    override val effects = output.receiveAsFlow()
    var closeCalls = 0
    override fun navigateTo(directory: String) = Unit
    override fun navigateUp() = Unit
    override fun retry() { retries++ }
    override fun updateFilter(query: String) { state.value = state.value.copy(filterQuery = query) }
    override fun clearFilter() { updateFilter("") }
    override fun confirm() { output.trySend(DirectoryPickerEffect.DirectorySelected(state.value.currentDirectory)) }
    override fun close() { closeCalls++; output.close() }
}
