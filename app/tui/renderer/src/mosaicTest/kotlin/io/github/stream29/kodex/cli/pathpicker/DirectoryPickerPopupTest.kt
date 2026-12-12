package io.github.stream29.kodex.cli.pathpicker

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jakewharton.mosaic.layout.background
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.KeyboardEvent
import com.jakewharton.mosaic.terminal.AnsiLevel
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.terminal.Terminal
import com.jakewharton.mosaic.testing.TestMosaic
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Box
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerBrowser
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerDependencies
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerEffect
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerFailure
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerLoadState
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerState
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerViewModel
import io.github.stream29.kodex.app.pathpicker.createDirectoryPickerViewModel
import io.github.stream29.kodex.cli.components.TuiPopupHost
import io.github.stream29.kodex.cli.components.TuiTheme
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.rpc.models.BackendChildDirectory
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.files.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val directoryPickerPopupTest by testSuite {
    test("typeahead commands read the current filter across consecutive keys before another snapshot") {
        val directory = Path("/fixture")
        val viewModel = ControlledDirectoryPickerViewModel(directory)
        val alpha = Path(directory, "alpha").toString()
        val zulu = Path(directory, "zulu").toString()
        viewModel.state.value = DirectoryPickerState(loadState = DirectoryPickerLoadState.Ready(
            1, directory.toString(), directory.toString(), listOf(alpha, zulu),
            directory.parent?.toString(), mapOf(alpha to "alpha", zulu to "zulu"),
        ))
        runMosaicTest {
            setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    Box {
                        TuiPopupHost(Modifier.width(80).height(24)) {
                            DirectoryPickerContent(viewModel, MosaicDirectoryPickerRenderer(this), {}, {})
                        }
                    }
                }
            }
            awaitSnapshotContaining("[alpha/]")
            sendKeyEvent(KeyboardEvent(codepoint = 'a'.code))
            sendKeyEvent(KeyboardEvent(codepoint = 'b'.code))
            sendKeyEvent(KeyboardEvent(codepoint = 127))
            val filtered = awaitSnapshotContaining("Filter: a")
            assertEquals("a", viewModel.state.value.filterQuery)
            assertTrue("[alpha/]" in filtered, filtered)
            assertFalse("[zulu/]" in filtered, filtered)
        }
    }

    test("select has initial focus even while directory contents load") {
        val directory = Path("/tmp/directory-picker-default-focus")
        val viewModel = ControlledDirectoryPickerViewModel(directory)
        var dismissed = false
        var selected: String? = null

        runMosaicTest {
            setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    Box {
                        TuiPopupHost(modifier = Modifier.width(80).height(24)) {
                            DirectoryPickerContent(
                                viewModel = viewModel,
                                renderer = MosaicDirectoryPickerRenderer(this),
                                onDismissRequest = { dismissed = true },
                                onDirectorySelected = { selected = it },
                            )
                        }
                    }
                }
            }

            awaitSnapshotContaining("Loading directories")
            sendKeyEvent(KeyboardEvent(codepoint = 13))
            awaitSnapshotUntil { selected != null || dismissed }
        }

        assertEquals(directory.toString(), selected)
        assertFalse(dismissed)
    }

    test("renders child directories and confirms the current resolved directory") {
        val root = Path("/fixture/popup")
        val directory = Path(root, "workspace")
        val viewModels = DirectoryPickerViewModels()
        try {
            val viewModel = viewModels.create(directory, setOf(root, directory, Path(directory, "child")))
            var expanded by mutableStateOf(true)
            var selected: String? = null

            runMosaicTest {
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                        Box {
                            TuiPopupHost(modifier = Modifier.width(80).height(24)) {
                                if (expanded) {
                                    DirectoryPickerContent(
                                        viewModel = viewModel,
                                        renderer = MosaicDirectoryPickerRenderer(this),
                                        onDismissRequest = { expanded = false },
                                        onDirectorySelected = { path ->
                                            selected = path
                                            expanded = false
                                        },
                                    )
                                }
                            }
                        }
                    }
                }

                val snapshot = awaitSnapshotContaining("[child/]")
                assertTrue("[Up]" !in snapshot, snapshot)
                assertTrue("[Select]" in snapshot, snapshot)
                assertTrue("[..]" in snapshot, snapshot)
                assertTrue(snapshot.indexOf("[Select]") < snapshot.indexOf("[..]"), snapshot)
                assertTrue(snapshot.indexOf("[..]") < snapshot.indexOf("[child/]"), snapshot)
                assertTrue(snapshot.indexOf("[child/]") < snapshot.indexOf("[Cancel]"), snapshot)
                sendMouseEvent(MouseEvent(8, 5, MouseEvent.Type.Press, MouseEvent.Button.Left))
                awaitSnapshot()
                sendMouseEvent(MouseEvent(8, 5, MouseEvent.Type.Release))
                awaitSnapshotUntil { selected != null }
            }

            assertEquals(directory.toString(), selected)
            assertFalse(expanded)
        } finally {
            viewModels.close()
        }
    }

    test("mouse button 8 navigates to the parent and clears the filter") {
        val root = Path("/fixture/button8")
        val directory = Path(root, "workspace")
        val viewModels = DirectoryPickerViewModels()
        try {
            val viewModel = viewModels.create(
                directory,
                setOf(root, directory, Path(directory, "needle"), Path(root, "sibling")),
            )

            runMosaicTest {
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                        Box {
                            TuiPopupHost(modifier = Modifier.width(80).height(24)) {
                                DirectoryPickerContent(
                                    viewModel = viewModel,
                                    renderer = MosaicDirectoryPickerRenderer(this),
                                    onDismissRequest = {},
                                    onDirectorySelected = {},
                                )
                            }
                        }
                    }
                }

                awaitSnapshotContaining("[needle/]")
                sendKeyEvent(KeyboardEvent(codepoint = 'n'.code))
                awaitSnapshotContaining("Filter: n")
                sendMouseEvent(
                    MouseEvent(
                        x = 40,
                        y = 12,
                        type = MouseEvent.Type.Press,
                        button = MouseEvent.Button.Button8,
                    ),
                )
                val parent = awaitSnapshotContaining("[workspace/]")
                assertTrue("[sibling/]" in parent, parent)
                assertTrue("Filter: type letters" in parent, parent)
            }
        } finally {
            viewModels.close()
        }
    }

    test("filtering then pressing enter twice opens the first match and selects it") {
        val root = Path("/fixture/filter")
        val matchingDirectory = Path(root, "ACodeSpace")
        val beta = Path(root, "beta")
        val viewModels = DirectoryPickerViewModels()
        try {
            val viewModel = viewModels.create(
                root,
                setOf(
                    root,
                    matchingDirectory,
                    Path(matchingDirectory, "inside-acode"),
                    beta,
                    Path(beta, "inside-beta"),
                    Path(root, "zulu"),
                ),
            )
            var selected: String? = null

            runMosaicTest {
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                        Box {
                            TuiPopupHost(modifier = Modifier.width(80).height(24)) {
                                DirectoryPickerContent(
                                    viewModel = viewModel,
                                    renderer = MosaicDirectoryPickerRenderer(this),
                                    onDismissRequest = {},
                                    onDirectorySelected = { directory -> selected = directory },
                                )
                            }
                        }
                    }
                }

                awaitSnapshotContaining("[zulu/]")
                sendKeyEvent(KeyboardEvent(codepoint = 'a'.code))
                awaitSnapshotContaining("Filter: a")
                sendKeyEvent(KeyboardEvent(codepoint = 'c'.code))
                awaitSnapshotContaining("Filter: ac")
                sendKeyEvent(KeyboardEvent(codepoint = 'o'.code))
                val filtered = awaitSnapshotContaining("Filter: aco")
                assertTrue("[ACodeSpace/]" in filtered, filtered)
                assertTrue("[beta/]" !in filtered, filtered)
                assertTrue("[zulu/]" !in filtered, filtered)
                awaitSnapshot()

                sendKeyEvent(KeyboardEvent(codepoint = 13))
                val opened = awaitSnapshotContaining("[inside-acode/]")
                assertTrue("[inside-beta/]" !in opened, opened)
                assertTrue("Filter: type letters" in opened, opened)

                sendKeyEvent(KeyboardEvent(codepoint = 13))
                awaitSnapshotUntil { selected != null }
            }

            assertEquals(matchingDirectory.toString(), selected)
        } finally {
            viewModels.close()
        }
    }

    test("punctuation filters, no-match Enter cannot select, and Escape clears before dismissing") {
        val root = Path("/fixture/escape")
        val viewModels = DirectoryPickerViewModels()
        try {
            val viewModel = viewModels.create(root, setOf(root, Path(root, "alpha"), Path(root, "beta-1.2")))
            var expanded by mutableStateOf(true)
            var selected: String? = null

            runMosaicTest {
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                        Box {
                            TuiPopupHost(modifier = Modifier.width(80).height(24)) {
                                if (expanded) {
                                    DirectoryPickerContent(
                                        viewModel = viewModel,
                                        renderer = MosaicDirectoryPickerRenderer(this),
                                        onDismissRequest = { expanded = false },
                                        onDirectorySelected = { selected = it },
                                    )
                                }
                            }
                        }
                    }
                }

                awaitSnapshotContaining("[beta-1.2/]")
                for (character in "-1.2") sendKeyEvent(KeyboardEvent(codepoint = character.code))
                awaitSnapshotContaining("Filter: -1.2")
                sendKeyEvent(KeyboardEvent(codepoint = 27))
                awaitSnapshotContaining("[alpha/]")
                sendKeyEvent(KeyboardEvent(codepoint = 'z'.code))
                awaitSnapshotContaining("No matching directories")
                sendKeyEvent(KeyboardEvent(codepoint = 13))
                sendKeyEvent(KeyboardEvent(codepoint = 127))
                val restored = awaitSnapshotContaining("[alpha/]")
                assertTrue("Filter: type letters" in restored, restored)
                assertEquals(null, selected)

                sendKeyEvent(KeyboardEvent(codepoint = 'b'.code))
                awaitSnapshotContaining("Filter: b")
                sendKeyEvent(KeyboardEvent(codepoint = 27))
                val cleared = awaitSnapshotContaining("[alpha/]")
                assertTrue(expanded)
                assertTrue("Filter: type letters" in cleared, cleared)

                sendKeyEvent(KeyboardEvent(codepoint = 27))
                awaitSnapshot()
            }

            assertFalse(expanded)
        } finally {
            viewModels.close()
        }
    }

    test("single-environment picker displays the public workspace path, not the internal ID") {
        val remoteDir = Path("/Users/stream/ACodeSpace")
        val viewModel = object : DirectoryPickerViewModel by ControlledDirectoryPickerViewModel(remoteDir) {
            override val environmentId: String = "macbook"
            override val environmentLabel: String = "MacBook Pro"
        }
        runMosaicTest {
            setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    Box {
                        TuiPopupHost(modifier = Modifier.width(80).height(24)) {
                            DirectoryPickerContent(
                                viewModel = viewModel,
                                renderer = MosaicDirectoryPickerRenderer(this),
                                onDismissRequest = {},
                                onDirectorySelected = {},
                            )
                        }
                    }
                }
            }
            val snapshot = awaitSnapshotContaining("MacBook Pro:/Users/stream/ACodeSpace")
            assertTrue("Select directory" in snapshot, snapshot)
            assertFalse("macbook:" in snapshot, snapshot)
        }
    }

    test("the first-row environment dropdown opens a clickable menu above the modal") {
        var environment by mutableStateOf("local")
        val choices = mutableListOf<String>()
        var confirmations = 0
        var dismissals = 0
        runMosaicTest {
            setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    Box {
                        TuiPopupHost(Modifier.width(80).height(24).background(TuiTheme.colorScheme.background)) {
                            val local = environment == "local"
                            MosaicDirectoryPickerRenderer(this).Dialog(
                                DirectoryPickerPresentation(
                                    title = "Select workspace",
                                    directory = if (local) "Local:~/workspace" else "Remote:D:\\Work",
                                    listingIdentity = environment,
                                    filter = "",
                                    rows = emptyList(),
                                    selectLabel = "Select",
                                    cancelLabel = "Cancel",
                                    environmentLabel = if (local) "Local" else "Remote",
                                    environmentChoices = listOf(
                                        DirectoryPickerEnvironmentOption("local", "Local", local, true),
                                        DirectoryPickerEnvironmentOption("remote", "Remote", !local, true),
                                    ),
                                    onChooseEnvironment = { choices += it; environment = it },
                                    selectionEnabled = !local,
                                ),
                                onDismiss = { dismissals++ }, onEscape = { dismissals++ },
                                onConfirm = { confirmations++ }, onNavigateUp = {}, onFilter = {},
                                onFilterLetter = {}, onBackspace = { false },
                            )
                        }
                    }
                }
            }
            val initial = awaitSnapshotContaining("[Local ▾]")
            assertTrue(initial.indexOf("Select workspace") < initial.indexOf("Environment"), initial)
            assertTrue(initial.lines().any { "Environment" in it && "[Local ▾]" in it }, initial)
            assertTrue(initial.indexOf("[Local ▾]") < initial.indexOf("Directory"), initial)
            assertTrue(initial.lines().any { "Local:~/workspace" in it && "[Select]" in it }, initial)
            clickPickerText(initial, "[Select]")
            clickPickerText(initial, "[Local ▾]")
            val open = awaitSnapshotContaining("[Remote]")
            assertEquals(0, confirmations)
            clickPickerText(open, "[Remote]")
            val switched = awaitSnapshotContaining("[Remote ▾]")
            assertTrue("Remote:D:\\Work" in switched, switched)
            assertEquals(listOf("remote"), choices)
            assertEquals(0, dismissals)

            clickPickerText(switched, "[Select]")
            awaitSnapshotUntil { confirmations != 0 }
            assertEquals(1, confirmations)
        }
    }

    test("unavailable workspace replaces directory errors with directly selectable online environments") {
        val old = object : DirectoryPickerViewModel by ControlledDirectoryPickerViewModel(Path("/offline")) {
            override val environmentId = "env-internal-only"
            override val state = MutableStateFlow(DirectoryPickerState(
                loadState = DirectoryPickerLoadState.Failed(
                    1, "/offline", DirectoryPickerFailure.FileSystem("Raw filesystem failure"),
                ),
            ))
        }
        val online = ControlledDirectoryPickerViewModel(Path("/home/build"))
        var recovered by mutableStateOf(false)
        val choices = mutableListOf<String>()
        val selected = mutableListOf<String>()
        runMosaicTest {
            setContentAndSnapshot {
                TuiPopupHost(Modifier.width(80).height(24)) {
                    DirectoryPickerContent(
                        if (recovered) online else old,
                        MosaicDirectoryPickerRenderer(this),
                        onDismissRequest = { error("Switching hosts must not dismiss") },
                        onDirectorySelected = { selected += it },
                        environmentLabel = if (recovered) "Build host" else null,
                        workspace = DirectoryPickerWorkspacePresentation(
                            choices = listOf(
                                DirectoryPickerEnvironmentOption(
                                    "env-build-host", "Build host", recovered, true, "Linux", EnvironmentStatus.Online,
                                ),
                                DirectoryPickerEnvironmentOption(
                                    "env-revoked", "Spare", false, false, "macOS", EnvironmentStatus.Revoked,
                                ),
                            ),
                            onChooseEnvironment = { choices += it; recovered = true },
                            selectionEnabled = recovered,
                            error = null,
                            currentEnvironmentUnavailable = !recovered,
                            currentEnvironmentStatusLabel = if (recovered) null else "Unavailable",
                        ),
                    )
                }
            }
            val initial = awaitSnapshotContaining("[Build host (Linux)]")
            assertTrue("Select workspace" in initial, initial)
            assertTrue("/offline" in initial, initial)
            assertFalse("Unknown:/offline" in initial, initial)
            assertTrue("Unavailable" in initial, initial)
            assertTrue("Online environments" in initial, initial)
            for (hidden in listOf("env-internal-only", "Raw filesystem failure", "Unable to read directory", "Filter:", "Spare")) {
                assertFalse(hidden in initial, initial)
            }
            clickPickerText(initial, "[Select]")
            assertTrue(selected.isEmpty())
            clickPickerText(initial, "[Build host (Linux)]")
            val switched = awaitSnapshotContaining("/home/build")
            assertFalse("Online environments" in switched, switched)
            assertEquals(listOf("env-build-host"), choices)
            assertTrue(selected.isEmpty())
            clickPickerText(switched, "[Select]")
            awaitSnapshotUntil { selected.isNotEmpty() }
            assertEquals(listOf("/home/build"), selected)
        }
    }

    test("environments stay reachable in a narrow picker; disabled choices and Escape do not commit") {
        val picker = ControlledDirectoryPickerViewModel(Path("/workspace"))
        val selected = mutableListOf<String>()
        var commits = 0
        runMosaicTest {
            state.size.value = Terminal.Size(28, 18)
            setContentAndSnapshot {
                TuiPopupHost(Modifier.width(28).height(18)) {
                    DirectoryPickerContent(
                        picker, MosaicDirectoryPickerRenderer(this), {}, environmentLabel = "Local",
                        workspace = DirectoryPickerWorkspacePresentation(
                            choices = listOf(
                                DirectoryPickerEnvironmentOption("local", "Local", selected = true, enabled = true),
                                DirectoryPickerEnvironmentOption("remote", "Remote", selected = false, enabled = true),
                                DirectoryPickerEnvironmentOption(
                                    "offline", "Spare", selected = false, enabled = false, status = EnvironmentStatus.Offline,
                                ),
                            ),
                            onChooseEnvironment = { selected += it },
                            selectionEnabled = true,
                            error = null,
                        ),
                        onDirectorySelected = { commits++ },
                    )
                }
            }
            clickPickerText(awaitSnapshotContaining("[Local ▾]"), "[Local ▾]")
            val menu = awaitSnapshotContaining("Spare (Offline)")
            clickPickerText(menu, "Spare (Offline)")
            withTimeoutOrNull(150) { awaitSnapshot() }
            assertTrue(selected.isEmpty())
            val current = draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
            if ("Spare (Offline)" !in current) {
                clickPickerText(current, "[Local ▾]")
                awaitSnapshotContaining("Spare (Offline)")
            }
            sendKeyEvent(KeyboardEvent(codepoint = 27))
            val reopened = awaitPickerSnapshot { "[Local ▾]" in it && "Spare (Offline)" !in it }
            assertEquals(0, commits)
            clickPickerText(reopened, "[Local ▾]")
            val remote = awaitSnapshotContaining("Remote")
            clickPickerText(remote, "Remote")
            awaitSnapshotUntil { selected.isNotEmpty() }
            assertEquals(listOf("remote"), selected)
            assertEquals(0, commits)
        }
    }
}

private class DirectoryPickerViewModels {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    fun create(initialDirectory: Path, directories: Set<Path>): DirectoryPickerViewModel =
        createDirectoryPickerViewModel(
            initialDirectory.toString(),
            object : DirectoryPickerDependencies {
                override val browser: DirectoryPickerBrowser = InMemoryDirectoryPickerBrowser(directories)
            },
            scope,
        )

    fun close() {
        scope.cancel()
    }
}

private class InMemoryDirectoryPickerBrowser(
    private val directories: Set<Path>,
) : DirectoryPickerBrowser {
    override suspend fun validate(directory: String): DirectoryValidationResult {
        val path = Path(directory)
        return if (path in directories) {
            DirectoryValidationResult.Directory(path.toString())
        } else {
            DirectoryValidationResult.Failure(DirectoryQueryFailure.NotDirectory, path.parent?.toString())
        }
    }

    override suspend fun load(directory: String): DirectoryListResult {
        val path = Path(directory)
        if (path !in directories) {
            return DirectoryListResult.Failure(DirectoryQueryFailure.NotDirectory, path.parent?.toString())
        }
        val children = directories
            .filter { it.parent == path }
            .sortedWith(compareBy<Path> { it.name.lowercase() }.thenBy(Path::toString))
        return DirectoryListResult.Directories(
            path.toString(),
            path.parent?.toString(),
            children.map { BackendChildDirectory(it.toString(), it.name) },
        )
    }
}

private class ControlledDirectoryPickerViewModel(
    private val directory: Path,
) : DirectoryPickerViewModel {
    override val state = MutableStateFlow(
        DirectoryPickerState(
            loadState = DirectoryPickerLoadState.Loading(
                requestId = 1,
                requestedDirectory = directory.toString(),
            ),
        ),
    )
    private val effectChannel = Channel<DirectoryPickerEffect>(Channel.BUFFERED)
    override val effects = effectChannel.receiveAsFlow()

    override fun navigateTo(directory: String) {}
    override fun navigateUp() {}
    override fun updateFilter(query: String) { state.value = state.value.copy(filterQuery = query) }
    override fun clearFilter() { updateFilter("") }
    override fun retry() {}
    override fun confirm() {
        effectChannel.trySend(DirectoryPickerEffect.DirectorySelected(directory.toString()))
    }
    override fun close() {
        effectChannel.close()
    }
}

private suspend fun TestMosaic<String>.awaitSnapshotContaining(expected: String): String {
    var latest = ""
    repeat(10) {
        latest = try {
            awaitSnapshot()
        } catch (_: TimeoutCancellationException) {
            return@repeat
        }
        if (expected in latest) return latest
    }
    assertTrue(expected in latest, latest)
    return latest
}

private suspend fun TestMosaic<String>.awaitSnapshotUntil(predicate: () -> Boolean): String {
    var latest = ""
    repeat(10) {
        latest = try {
            awaitSnapshot()
        } catch (_: TimeoutCancellationException) {
            return@repeat
        }
        if (predicate()) return latest
    }
    assertTrue(predicate(), latest)
    return latest
}

private suspend fun TestMosaic<String>.awaitPickerSnapshot(predicate: (String) -> Boolean): String {
    var latest = ""
    repeat(10) {
        latest = withTimeoutOrNull(200) { awaitSnapshot() }
            ?: draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
        if (predicate(latest)) return latest
    }
    error("Expected picker state not rendered:\n$latest")
}

private fun TestMosaic<String>.clickPickerText(snapshot: String, text: String) {
    val lines = snapshot.lines()
    val row = lines.indexOfFirst { text in it }
    assertTrue(row >= 0, snapshot)
    val column = lines[row].indexOf(text) + 1
    sendMouseEvent(MouseEvent(column, row, MouseEvent.Type.Press, MouseEvent.Button.Left))
    sendMouseEvent(MouseEvent(column, row, MouseEvent.Type.Release))
}
