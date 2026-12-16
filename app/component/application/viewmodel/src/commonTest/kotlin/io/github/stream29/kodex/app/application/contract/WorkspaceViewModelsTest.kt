@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.app.application.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class WorkspaceViewModelsTest {
    @Test
    fun lazyDirectoryStateIsCachedByDeviceAndRootAndKeepsServerMetadata() = runTest {
        val calls = mutableListOf<Triple<String, String, String?>>()
        var offline = true
        val tree = WorkspaceFilesViewModelImpl(backgroundScope, FakeWorkspaceFilesPort(
            list = { environmentId, directory, workingDirectory ->
                calls += Triple(environmentId, directory, workingDirectory)
                if (directory == "/repo/docs" && offline) error("Device offline")
                if (directory == "/repo" && environmentId == "a") {
                    WorkspaceDirectoryPage(
                        directory, "/",
                        listOf(
                            directoryEntry("docs", "/repo/docs"),
                            directoryEntry("blocked", "/repo/blocked").copy(readable = false, isSymlink = true),
                        ),
                        truncated = true, totalCount = 890,
                    )
                } else emptyPage(directory)
            },
        ))
        val local = WorkspaceFilesLocation("a", "Desk", "/repo")
        val remote = WorkspaceFilesLocation("b", "Laptop", "/repo")

        tree.selectLocation(local)
        assertEquals(WorkspaceDirectoryState.Loading, tree.directory("/repo"))
        runCurrent()
        val root = assertIs<WorkspaceDirectoryState.Loaded>(tree.directory("/repo")).page
        assertTrue(root.truncated)
        assertEquals("/", root.parentPath)
        assertEquals(890, root.totalCount)
        assertTrue(root.entries.last().isSymlink)
        assertEquals(listOf(Triple<String, String, String?>("a", "/repo", null)), calls)

        tree.toggleDirectory("/repo/blocked")
        tree.toggleDirectory("/repo/unknown")
        runCurrent()
        assertTrue(tree.state.value.expanded.isEmpty())
        assertEquals(1, calls.size)
        tree.toggleDirectory("/repo/docs")
        runCurrent()
        assertTrue("Device offline" in assertIs<WorkspaceDirectoryState.Failed>(tree.directory("/repo/docs")).message)
        offline = false
        tree.refreshDirectory("/repo/docs")
        runCurrent()
        val docs = assertIs<WorkspaceDirectoryState.Loaded>(tree.directory("/repo/docs"))
        tree.toggleDirectory("/repo/docs")
        tree.toggleDirectory("/repo/docs")

        tree.selectLocation(remote)
        runCurrent()
        assertTrue(tree.state.value.expanded.isEmpty())
        assertNull(tree.directory("/repo/docs"))
        tree.selectLocation(local)
        runCurrent()
        assertEquals(setOf("/repo/docs"), tree.state.value.expanded)
        assertSame(docs, tree.directory("/repo/docs"))
        assertEquals(
            listOf(
                Triple<String, String, String?>("a", "/repo", null),
                Triple<String, String, String?>("a", "/repo/docs", null),
                Triple<String, String, String?>("a", "/repo/docs", null),
                Triple<String, String, String?>("b", "/repo", null),
            ),
            calls,
        )
    }

    @Test
    fun replacementListingsIgnoreLateResultsFromRootSwitchAndSameDirectoryRefresh() = runTest {
        val first = CompletableDeferred<WorkspaceDirectoryPage>()
        val second = CompletableDeferred<WorkspaceDirectoryPage>()
        var localReads = 0
        val tree = WorkspaceFilesViewModelImpl(backgroundScope, FakeWorkspaceFilesPort(
            list = { environmentId, directory, _ ->
                if (environmentId == "a") when (++localReads) {
                    1 -> withContext(NonCancellable) { first.await() }
                    2 -> withContext(NonCancellable) { second.await() }
                    else -> emptyPage(directory).copy(totalCount = 3)
                } else emptyPage(directory).copy(totalCount = 9)
            },
        ))
        val local = WorkspaceFilesLocation("a", "Desk", "/repo")
        val remote = WorkspaceFilesLocation("b", "Laptop", "/repo")
        try {
            tree.selectLocation(local)
            runCurrent()
            tree.selectLocation(remote)
            runCurrent()
            assertEquals(9, assertIs<WorkspaceDirectoryState.Loaded>(tree.directory("/repo")).page.totalCount)
            tree.selectLocation(local)
            runCurrent()
            tree.refreshDirectory("/repo")
            runCurrent()
            assertEquals(3, assertIs<WorkspaceDirectoryState.Loaded>(tree.directory("/repo")).page.totalCount)

            second.complete(emptyPage("/repo").copy(totalCount = 2))
            first.complete(emptyPage("/repo").copy(totalCount = 1))
            runCurrent()
            assertEquals(3, assertIs<WorkspaceDirectoryState.Loaded>(tree.directory("/repo")).page.totalCount)
        } finally {
            first.cancel()
            second.cancel()
        }
    }

    @Test
    fun refreshRootRefreshesVisibleExpandedSubdirectoriesEvictsCollapsedCacheAndReloadsNestedOnReexpand() = runTest {
        var version = 1
        val calls = mutableListOf<String>()
        val tree = WorkspaceFilesViewModelImpl(backgroundScope, FakeWorkspaceFilesPort(
            list = { _, directory, _ ->
                calls += directory
                when (directory) {
                    "/repo-link" -> WorkspaceDirectoryPage(
                        "/repo", "/",
                        listOf(
                            directoryEntry("docs", "/repo/docs"),
                            directoryEntry("src", "/repo/src"),
                        ),
                        truncated = false, totalCount = 2,
                    )
                    "/repo/docs" -> WorkspaceDirectoryPage(
                        "/repo/docs", "/repo",
                        listOf(
                            directoryEntry("api", "/repo/docs/api"),
                            WorkspaceEntry("guide-v$version.md", "/repo/docs/guide-v$version.md", WorkspaceEntryKind.File, 10, false, true),
                        ),
                        truncated = false, totalCount = 2,
                    )
                    "/repo/docs/api" -> WorkspaceDirectoryPage(
                        "/repo/docs/api", "/repo/docs",
                        listOf(WorkspaceEntry("spec-v$version.md", "/repo/docs/api/spec-v$version.md", WorkspaceEntryKind.File, 10, false, true)),
                        truncated = false, totalCount = 1,
                    )
                    "/repo/src" -> WorkspaceDirectoryPage(
                        "/repo/src", "/repo",
                        listOf(
                            directoryEntry("nested", "/repo/src/nested"),
                            WorkspaceEntry("main-v$version.kt", "/repo/src/main-v$version.kt", WorkspaceEntryKind.File, 10, false, true),
                        ),
                        truncated = false, totalCount = 2,
                    )
                    "/repo/src/nested" -> WorkspaceDirectoryPage(
                        "/repo/src/nested", "/repo/src",
                        listOf(WorkspaceEntry("deep-v$version.kt", "/repo/src/nested/deep-v$version.kt", WorkspaceEntryKind.File, 10, false, true)),
                        truncated = false, totalCount = 1,
                    )
                    else -> emptyPage(directory)
                }
            },
        ))

        tree.selectLocation(WorkspaceFilesLocation("a", "Desk", "/repo-link"))
        runCurrent()
        tree.toggleDirectory("/repo/docs")
        runCurrent()
        tree.toggleDirectory("/repo/docs/api")
        runCurrent()
        tree.toggleDirectory("/repo/src")
        runCurrent()
        tree.toggleDirectory("/repo/src/nested")
        runCurrent()
        // Collapse /repo/src while keeping /repo/src/nested in expanded.
        tree.toggleDirectory("/repo/src")
        calls.clear()

        version = 2
        tree.refreshDirectory("/repo-link")
        runCurrent()

        assertEquals(listOf("/repo-link", "/repo/docs", "/repo/docs/api"), calls)
        assertEquals(
            listOf("api", "guide-v2.md"),
            assertIs<WorkspaceDirectoryState.Loaded>(tree.directory("/repo/docs")).page.entries.map { it.name },
        )
        assertEquals(
            listOf("spec-v2.md"),
            assertIs<WorkspaceDirectoryState.Loaded>(tree.directory("/repo/docs/api")).page.entries.map { it.name },
        )
        assertNull(tree.directory("/repo/src"))
        assertNull(tree.directory("/repo/src/nested"))

        calls.clear()
        tree.toggleDirectory("/repo/src")
        runCurrent()
        assertEquals(listOf("/repo/src", "/repo/src/nested"), calls)
        assertEquals(
            listOf("nested", "main-v2.kt"),
            assertIs<WorkspaceDirectoryState.Loaded>(tree.directory("/repo/src")).page.entries.map { it.name },
        )
        assertEquals(
            listOf("deep-v2.kt"),
            assertIs<WorkspaceDirectoryState.Loaded>(tree.directory("/repo/src/nested")).page.entries.map { it.name },
        )
    }

    @Test
    fun overlappingRefreshWhileRootLoadingStillReloadsExpandedSubdirectory() = runTest {
        val firstRoot = CompletableDeferred<WorkspaceDirectoryPage>()
        var rootCalls = 0
        var docsVersion = 1
        val tree = WorkspaceFilesViewModelImpl(backgroundScope, FakeWorkspaceFilesPort(
            list = { _, directory, _ ->
                when (directory) {
                    "/repo" -> when (++rootCalls) {
                        1 -> WorkspaceDirectoryPage("/repo", "/", listOf(directoryEntry("docs", "/repo/docs")), false, 1)
                        2 -> withContext(NonCancellable) { firstRoot.await() }
                        else -> WorkspaceDirectoryPage("/repo", "/", listOf(directoryEntry("docs", "/repo/docs")), false, 1)
                    }
                    "/repo/docs" -> WorkspaceDirectoryPage(
                        "/repo/docs", "/repo",
                        listOf(WorkspaceEntry("v$docsVersion.md", "/repo/docs/v$docsVersion.md", WorkspaceEntryKind.File, 4, false, true)),
                        false, 1,
                    )
                    else -> emptyPage(directory)
                }
            },
        ))
        try {
            tree.selectLocation(WorkspaceFilesLocation("a", "Desk", "/repo"))
            runCurrent()
            tree.toggleDirectory("/repo/docs")
            runCurrent()
            assertEquals(
                listOf("v1.md"),
                assertIs<WorkspaceDirectoryState.Loaded>(tree.directory("/repo/docs")).page.entries.map { it.name },
            )

            docsVersion = 2
            tree.refreshDirectory("/repo")
            runCurrent()
            // Root is still loading; a second refresh must still end up reloading /repo/docs.
            docsVersion = 3
            tree.refreshDirectory("/repo")
            runCurrent()
            assertEquals(
                listOf("v3.md"),
                assertIs<WorkspaceDirectoryState.Loaded>(tree.directory("/repo/docs")).page.entries.map { it.name },
            )
            firstRoot.complete(WorkspaceDirectoryPage("/repo", "/", listOf(directoryEntry("docs", "/repo/docs")), false, 1))
            runCurrent()
            assertEquals(
                listOf("v3.md"),
                assertIs<WorkspaceDirectoryState.Loaded>(tree.directory("/repo/docs")).page.entries.map { it.name },
            )
        } finally {
            firstRoot.cancel()
        }
    }

    @Test
    fun modeFollowsCanonicalDocumentAcrossAliasesAndReviewButNotAcrossDevices() = runTest {
        val canonical = "/repo/docs/guide.md"
        val preview = WorkspacePreviewViewModelImpl(backgroundScope, FakeWorkspaceFilesPort(
            read = { _, _, _ -> document(canonical) },
        ))
        preview.openFile("a", "Desk", "/repo", "/repo/guide-link.md")
        runCurrent()
        assertEquals(DocumentPreviewMode.Render, preview.file().documentMode)
        preview.setMode(DocumentPreviewMode.Raw)
        assertEquals(DocumentPreviewMode.Raw, preview.file().documentMode)
        assertEquals(1L, preview.activationRequests.value)

        val patches = mutableListOf(WorkspaceReviewPatch("first", emptyList()), WorkspaceReviewPatch("second", emptyList()))
        preview.openReview(AgentId(9), "Original session", "Desk", "Turn 4", patches)
        patches.clear()
        preview.selectReviewPatch(1)
        preview.selectReviewPatch(9)
        val review = assertIs<WorkspacePreviewState.Review>(preview.state.value)
        assertEquals(AgentId(9), review.sourceAgentId)
        assertEquals("Turn 4", review.turnLabel)
        assertEquals("second", review.patches[review.selectedIndex].path)

        preview.openFile("a", "Desk", "/repo", canonical)
        runCurrent()
        assertEquals(DocumentPreviewMode.Raw, preview.file().documentMode)
        preview.openFile("b", "Laptop", "/repo", canonical)
        runCurrent()
        assertEquals(DocumentPreviewMode.Render, preview.file().documentMode)
        assertEquals(4L, preview.activationRequests.value)
    }

    @Test
    fun latePreviewLoadAndDeviceOpenCannotReplaceNewContent() = runTest {
        val slowRead = CompletableDeferred<WorkspaceFilePayload>()
        val slowOpen = CompletableDeferred<WorkspaceOpenLocalResult>()
        val opens = mutableListOf<Triple<String, String, String?>>()
        val preview = WorkspacePreviewViewModelImpl(backgroundScope, FakeWorkspaceFilesPort(
            read = { _, path, _ ->
                when (path) {
                    "/repo/slow.md" -> withContext(NonCancellable) { slowRead.await() }
                    "/repo/page.html" -> html(path)
                    else -> document(path)
                }
            },
            open = { environmentId, path, workingDirectory ->
                opens += Triple(environmentId, path, workingDirectory)
                withContext(NonCancellable) { slowOpen.await() }
            },
        ))
        try {
            preview.openFile("a", "Desk", "/repo", "/repo/slow.md")
            runCurrent()
            preview.openFile("b", "Laptop", "/repo", "/repo/page.html")
            runCurrent()
            val bundle = assertIs<WorkspaceHtmlBundleState.Loaded>(preview.file().htmlBundleState)
            preview.toggleExpanded()
            assertTrue(preview.file().expandedInApp)
            preview.toggleExpanded()
            assertFalse(preview.file().expandedInApp)
            assertSame(bundle, preview.file().htmlBundleState)
            preview.openHtmlLocally()
            preview.openHtmlLocally()
            runCurrent()
            assertEquals(WorkspaceOpenLocalState.Opening, preview.file().openLocalState)
            assertEquals(listOf(Triple<String, String, String?>("b", "/repo/page.html", null)), opens)

            preview.openReview(AgentId(17), "Original", "Laptop", "Turn 11", listOf(WorkspaceReviewPatch("file", emptyList())))
            val originalReview = assertIs<WorkspacePreviewState.Review>(preview.state.value)
            slowRead.complete(document("/repo/slow.md"))
            slowOpen.complete(WorkspaceOpenLocalResult(started = true, message = "Accepted"))
            runCurrent()
            assertSame(originalReview, preview.state.value)
        } finally {
            slowRead.cancel()
            slowOpen.cancel()
        }
    }

    @Test
    fun failureDiagnosticsAndNonPreviewableContentStayInTheSlot() = runTest {
        var error = true
        val preview = WorkspacePreviewViewModelImpl(backgroundScope, FakeWorkspaceFilesPort(
            read = { _, path, _ ->
                if (error) throw IllegalStateException("Unable to read", IllegalArgumentException("Permission denied"))
                WorkspaceFilePayload(path, null, WorkspaceFileKind.TooLarge, 8_000_000, reason = "Size limit exceeded")
            },
        ))
        preview.openFile("a", "Desk", "/repo", "/repo/big")
        runCurrent()
        val failure = assertIs<WorkspaceFileLoadState.Failed>(preview.file().loadState)
        assertTrue("Unable to read" in failure.message && "Permission denied" in failure.message)
        error = false
        preview.retryFile()
        runCurrent()
        val loaded = assertIs<WorkspaceFileLoadState.Loaded>(preview.file().loadState).payload
        assertEquals(WorkspaceFileKind.TooLarge, loaded.kind)
        assertEquals(8_000_000L, loaded.sizeBytes)
        assertEquals("Size limit exceeded", loaded.reason)
        assertEquals(1L, preview.activationRequests.value)
    }

    @Test
    fun htmlCanExposeOpenRejectionAndTransportFailureWithoutChangingFileContent() = runTest {
        var offline = false
        val preview = WorkspacePreviewViewModelImpl(backgroundScope, FakeWorkspaceFilesPort(
            read = { _, path, _ -> html(path) },
            open = { _, _, _ ->
                if (offline) error("Device offline")
                WorkspaceOpenLocalResult(started = false, message = "No desktop session")
            },
        ))
        preview.openFile("b", "Laptop", "/repo", "/repo/page.html")
        runCurrent()
        preview.setMode(DocumentPreviewMode.Raw)
        val content = preview.file().loadState
        preview.openHtmlLocally()
        runCurrent()
        val rejected = assertIs<WorkspaceOpenLocalState.Finished>(preview.file().openLocalState)
        assertFalse(rejected.result.started)
        assertEquals("No desktop session", rejected.result.message)
        offline = true
        preview.openHtmlLocally()
        runCurrent()
        val failed = assertIs<WorkspaceOpenLocalState.Failed>(preview.file().openLocalState)
        assertTrue("Device offline" in failed.message)
        assertSame(content, preview.file().loadState)
        assertEquals(DocumentPreviewMode.Raw, preview.file().documentMode)
    }

    @Test
    fun retryFileRefreshesLoadedDocumentPreservingModeAndRebundlingHtmlWithoutReactivating() = runTest {
        var markdownVersion = 1
        var htmlVersion = 1
        val preview = WorkspacePreviewViewModelImpl(backgroundScope, FakeWorkspaceFilesPort(
            read = { _, path, _ ->
                when (path) {
                    "/repo/notes.md" -> WorkspaceFilePayload(
                        path, "text/markdown", WorkspaceFileKind.Markdown, 10,
                        textContent = "# Version $markdownVersion",
                    )
                    "/repo/page.html" -> WorkspaceFilePayload(
                        path, "text/html", WorkspaceFileKind.Html, 20,
                        textContent = "<p>HTML v$htmlVersion</p>",
                    )
                    else -> error("Unexpected read: $path")
                }
            },
        ))

        preview.openFile("a", "Desk", "/repo", "/repo/notes.md")
        runCurrent()
        preview.setMode(DocumentPreviewMode.Raw)
        assertEquals("# Version 1", assertIs<WorkspaceFileLoadState.Loaded>(preview.file().loadState).payload.textContent)
        assertEquals(1L, preview.activationRequests.value)

        markdownVersion = 2
        preview.retryFile()
        assertEquals(WorkspaceFileLoadState.Loading, preview.file().loadState)
        runCurrent()
        assertEquals("# Version 2", assertIs<WorkspaceFileLoadState.Loaded>(preview.file().loadState).payload.textContent)
        assertEquals(DocumentPreviewMode.Raw, preview.file().documentMode)
        assertEquals(1L, preview.activationRequests.value)

        preview.openFile("a", "Desk", "/repo", "/repo/page.html")
        runCurrent()
        val firstBundle = assertIs<WorkspaceHtmlBundleState.Loaded>(preview.file().htmlBundleState).bundle
        assertTrue("HTML v1" in firstBundle.srcdoc)
        assertEquals(2L, preview.activationRequests.value)

        htmlVersion = 2
        preview.retryFile()
        runCurrent()
        val refreshedBundle = assertIs<WorkspaceHtmlBundleState.Loaded>(preview.file().htmlBundleState).bundle
        assertTrue("HTML v2" in refreshedBundle.srcdoc)
        assertEquals(2L, preview.activationRequests.value)
    }

    private fun WorkspaceFilesViewModel.directory(path: String) = state.value.directories[path]
    private fun WorkspacePreviewViewModel.file() = assertIs<WorkspacePreviewState.File>(state.value)

    private fun directoryEntry(name: String, path: String) =
        WorkspaceEntry(name, path, WorkspaceEntryKind.Directory, null, isSymlink = false, readable = true)

    private fun document(path: String) =
        WorkspaceFilePayload(path, "text/markdown", WorkspaceFileKind.Markdown, 4, textContent = "# Hi")
}

internal class FakeWorkspaceFilesPort(
    private val list: suspend (String, String, String?) -> WorkspaceDirectoryPage = { _, path, _ -> emptyPage(path) },
    private val read: suspend (String, String, String?) -> WorkspaceFilePayload = { _, path, _ -> html(path) },
    private val open: suspend (String, String, String?) -> WorkspaceOpenLocalResult = { _, _, _ -> error("Unexpected open") },
    private val write: suspend (String, String, String, ByteArray, String) -> WorkspaceFileWriteResult =
        { _, _, _, _, _ -> error("Unexpected file write") },
) : WorkspaceFilesPort {
    override suspend fun listEntries(environmentId: String, directory: String, workingDirectory: String?, maxEntries: Int) =
        list(environmentId, directory, workingDirectory)

    override suspend fun readFile(environmentId: String, path: String, workingDirectory: String?, maxBytes: Long?) =
        read(environmentId, path, workingDirectory)

    override suspend fun writeText(
        environmentId: String, canonicalPath: String, expectedSha256: String, bytes: ByteArray, submittedSha256: String,
    ): WorkspaceFileWriteResult = write(environmentId, canonicalPath, expectedSha256, bytes, submittedSha256)
    override suspend fun openLocally(environmentId: String, path: String, workingDirectory: String?) =
        open(environmentId, path, workingDirectory)
}

private fun emptyPage(path: String) = WorkspaceDirectoryPage(path, null, emptyList(), false, 0)
private fun html(path: String) =
    WorkspaceFilePayload(path, "text/html", WorkspaceFileKind.Html, 10, textContent = "<p>Doc</p>")
