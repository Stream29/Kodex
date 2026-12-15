package io.github.stream29.kodex.app.ui.compose

import androidx.compose.runtime.*
import androidx.compose.ui.unit.dp
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.application.contract.*
import io.github.stream29.kodex.app.webrenderersmoke.OffscreenScene
import io.github.stream29.kodex.app.webrenderersmoke.offscreenTest
import io.github.stream29.kodex.cli.settings.SettingsHostCapabilities
import kotlin.test.*

val workspaceFilesPaneTest by testSuite {
    test("Files expands one directory, retries it in place, and opens a file on the selected device") { offscreenTest {
        val root = "/project-link"
        val canonicalRoot = "/project"
        val directory = "$canonicalRoot/doc"
        val file = WorkspaceEntry("readme.md", "$directory/readme.md", WorkspaceEntryKind.File, 100, false, true)
        val location = WorkspaceFilesLocation("remote", "Remote", root)
        val rootPage = WorkspaceDirectoryPage(
            canonicalRoot, "/", listOf(WorkspaceEntry("doc", directory, WorkspaceEntryKind.Directory, null, false, true)),
            truncated = true, totalCount = 17,
        )
        var state by mutableStateOf(WorkspaceFilesState(
            location = location,
            directories = mapOf(root to WorkspaceDirectoryState.Loaded(rootPage)),
        ))
        var toggled: String? = null
        var retried: String? = null
        var opened: WorkspaceFileTarget? = null

        OffscreenScene.create(width = 300, height = 450) {
            CompositionLocalProvider(LocalGraphicalHostCapabilities provides SettingsHostCapabilities(directoryBrowsing = true)) {
                WorkspaceFilesPane(
                    state = state, selectedFile = null, environmentStatus = null,
                    onBrowse = {}, onCollapse = {}, controlInset = 0.dp,
                    onToggleDirectory = { path -> toggled = path },
                    onRefreshDirectory = { path -> retried = path },
                    onOpenFile = { target -> opened = target },
                )
            }
        }.use { scene ->
            scene.settle("tree root and truncation") { scene.hasText("Showing 1 of 17 entries") }
            assertFalse(scene.hasText("readme.md"))
            scene.clickDescription("Refresh files")
            assertEquals(root, retried)
            retried = null
            scene.click("doc")
            assertEquals(directory, toggled)
            state = state.copy(
                expanded = setOf(directory),
                directories = state.directories + (directory to WorkspaceDirectoryState.Failed("Device is offline.")),
            )
            scene.settle("directory failure") { scene.hasText("Device is offline.") }
            scene.click("Retry")
            assertEquals(directory, retried)

            state = state.copy(directories = state.directories + (directory to WorkspaceDirectoryState.Loaded(
                WorkspaceDirectoryPage(directory, canonicalRoot, listOf(file), truncated = false, totalCount = 1),
            )))
            scene.settle("directory children") { scene.hasText(file.name) }
            scene.click(file.name)
            assertEquals(WorkspaceFileTarget(location.environmentId, location.environmentName, canonicalRoot, file.path), opened)
        }
    } }
}
