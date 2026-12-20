package io.github.stream29.kodex.app.application.contract

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.rpc.models.EnvironmentDirectoryPage
import io.github.stream29.kodex.rpc.models.EnvironmentEntry
import io.github.stream29.kodex.rpc.models.EnvironmentEntryKind
import io.github.stream29.kodex.rpc.models.EnvironmentFileOpenLocalResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

val environmentFilesFoldsPersistenceTest by testSuite {
    test("restores only verified readable recorded paths, silently skips missing/inaccessible dirs, and never auto-expands unrecorded subtrees") {
        val job = SupervisorJob()
        val scope = CoroutineScope(coroutineContext + job)
        try {
            val pages = mapOf(
                "/repo" to dirPage(
                    "/repo",
                    listOf(
                        dirEntry("src", "/repo/src", readable = true),
                        dirEntry("unreadable", "/repo/unreadable", readable = false),
                        dirEntry("denied", "/repo/denied", readable = true),
                        dirEntry("unrecorded", "/repo/unrecorded", readable = true),
                        fileEntry("README.md", "/repo/README.md"),
                    ),
                ),
                "/repo/src" to dirPage(
                    "/repo/src",
                    listOf(
                        dirEntry("main", "/repo/src/main", readable = true),
                        dirEntry("other", "/repo/src/other", readable = true),
                    ),
                ),
                "/repo/src/main" to dirPage("/repo/src/main", emptyList()),
                "/repo/unrecorded" to dirPage("/repo/unrecorded", emptyList()),
                "/repo/src/other" to dirPage("/repo/src/other", emptyList()),
            )
            val port = FakeTreePort(pages = pages, failPaths = setOf("/repo/denied"))
            val rootKey = assertNotNull(normalizeEnvironmentFilesRootKey("env-1", "/repo/"))
            assertEquals(EnvironmentFilesRootKey("env-1", "/repo"), rootKey)

            val files = EnvironmentFilesViewModelImpl(
                scope = scope,
                port = port,
                initialExpandedByRoot = mapOf(
                    rootKey to listOf(
                        "/repo/src",
                        "/repo/src/main",
                        "/repo/deleted",
                        "/repo/deleted/sub",
                        "/repo/unreadable",
                        "/repo/denied",
                        "/repo/README.md",
                        "/outside/dir",
                    ),
                ),
            )
            val preview = EnvironmentPreviewViewModelImpl(scope, port)

            files.selectLocation(EnvironmentFilesLocation("env-1", "Local", "/repo"))
            files.state.first { "/repo/src/main" in it.expanded }
            delay(50)

            assertEquals(setOf("/repo/src", "/repo/src/main"), files.state.value.expanded)
            assertFalse("/repo/deleted" in files.state.value.directories)
            assertFalse("/repo/unreadable" in files.state.value.directories)
            assertFalse("/repo/denied" in files.state.value.directories)
            assertFalse("/repo/unrecorded" in files.state.value.directories)
            assertFalse("/repo/src/other" in files.state.value.directories)
            assertNull(files.localExpandedPersistence.value)

            // File tree restore must NEVER auto-open a preview file or create edit state.
            assertEquals(EnvironmentPreviewState.Empty, preview.state.value)
            assertEquals(0, port.readFileCalls)
        } finally {
            scope.cancel()
            job.join()
        }
    }

    test("bounds persisted expanded paths to 64 per normalized root, respects onlyIfUntouched, and never persists edit drafts") {
        val job = SupervisorJob()
        val scope = CoroutineScope(coroutineContext + job)
        try {
            val childEntries = (1..70).map { idx -> dirEntry("d$idx", "/repo/d$idx", readable = true) }
            val pages = buildMap {
                put("/repo", dirPage("/repo", childEntries))
                for (idx in 1..70) {
                    put("/repo/d$idx", dirPage("/repo/d$idx", emptyList()))
                }
            }
            val port = FakeTreePort(pages = pages)
            val files = EnvironmentFilesViewModelImpl(scope, port)
            val preview = EnvironmentPreviewViewModelImpl(scope, port)

            files.selectLocation(EnvironmentFilesLocation("env-1", "Local", "/repo"))
            files.state.first { files.state.value.directories["/repo"] is EnvironmentDirectoryState.Loaded }

            for (idx in 1..70) {
                files.toggleDirectory("/repo/d$idx")
            }

            val rootKey = EnvironmentFilesRootKey("env-1", "/repo")
            val persisted = assertNotNull(files.localExpandedPersistence.value)
            val savedPaths = assertNotNull(persisted[rootKey])
            assertEquals(MaxPersistedEnvironmentFileExpandedPaths, savedPaths.size)
            assertEquals((1..64).map { "/repo/d$it" }, savedPaths)

            // Late restore with onlyIfUntouched = true must NOT overwrite user's toggles.
            files.restoreExpandedDirectories(
                mapOf(rootKey to listOf("/repo/d70")),
                onlyIfUntouched = true,
            )
            delay(40)
            assertTrue("/repo/d1" in files.state.value.expanded)

            // Unsaved file edit draftText remains purely in memory and never enters file-tree persistence.
            preview.openFile(EnvironmentFileLocation("env-1", "/repo/note.txt"), htmlBundleRoot = "/repo")
            val loadedFile = assertIs<EnvironmentPreviewState.File>(
                preview.state.first { it is EnvironmentPreviewState.File && it.loadState is EnvironmentFileLoadState.Loaded },
            )
            preview.beginEdit()
            preview.updateDraft(assertNotNull(loadedFile.identity), "unsaved draft body")
            assertEquals(
                "unsaved draft body",
                assertIs<EnvironmentPreviewState.File>(preview.state.value).editSession?.draftText,
            )
            assertEquals(savedPaths, files.localExpandedPersistence.value?.get(rootKey))
        } finally {
            scope.cancel()
            job.join()
        }
    }
}

private fun dirEntry(name: String, path: String, readable: Boolean): EnvironmentEntry =
    EnvironmentEntry(name = name, path = path, kind = EnvironmentEntryKind.Directory, readable = readable)

private fun fileEntry(name: String, path: String): EnvironmentEntry =
    EnvironmentEntry(name = name, path = path, kind = EnvironmentEntryKind.File, sizeBytes = 10L, readable = true)

private fun dirPage(directory: String, entries: List<EnvironmentEntry>): EnvironmentDirectoryPage =
    EnvironmentDirectoryPage(
        directory = directory,
        parentPath = null,
        entries = entries,
        truncated = false,
        totalCount = entries.size,
    )

private class FakeTreePort(
    private val pages: Map<String, EnvironmentDirectoryPage>,
    private val failPaths: Set<String> = emptySet(),
) : EnvironmentFilesPort {
    var readFileCalls: Int = 0
        private set

    override suspend fun listEntries(
        environmentId: String,
        directory: String,
        workingDirectory: String?,
        maxEntries: Int,
    ): EnvironmentDirectoryPage {
        if (directory in failPaths) error("Permission denied: $directory")
        return pages[directory] ?: error("Directory not found: $directory")
    }

    override suspend fun read(
        location: EnvironmentFileLocation,
        maxBytes: Long?,
        condition: FileReadCondition,
    ): EnvironmentFileRead {
        readFileCalls++
        val content = "initial content"
        return EnvironmentFileRead.Content(
            EnvironmentFilePayload(
                canonicalPath = location.path,
                mimeType = "text/plain",
                kind = EnvironmentFileKind.Text,
                sizeBytes = content.encodeToByteArray().size.toLong(),
                textContent = content,
                contentSha256 = content.encodeToByteArray().environmentSha256(),
            ),
        )
    }

    override suspend fun writeText(
        environmentId: String,
        canonicalPath: String,
        expectedSha256: String,
        bytes: ByteArray,
        submittedSha256: String,
    ): EnvironmentFileWriteResult = error("Unused")

    override suspend fun openLocally(
        environmentId: String,
        path: String,
        workingDirectory: String?,
    ): EnvironmentFileOpenLocalResult = error("Unused")
}
