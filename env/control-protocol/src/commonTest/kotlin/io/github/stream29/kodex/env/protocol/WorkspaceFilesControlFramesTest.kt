package io.github.stream29.kodex.env.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WorkspaceFilesControlFramesTest {
    @Test
    fun workspaceOperationsRoundTripWithDefaults() {
        val root = "C:\\Work"
        val operations = listOf(
            "list_workspace_entries" to EnvironmentOperation.ListWorkspaceEntries(root, root),
            "read_workspace_file" to EnvironmentOperation.ReadWorkspaceFile(root, "$root\\file.html"),
            "open_workspace_file_locally" to EnvironmentOperation.OpenWorkspaceFileLocally(root, "$root\\file.html"),
        )
        assertEquals(500, EnvironmentOperation.ListWorkspaceEntries(root, root).maxEntries)
        assertEquals(2_097_152L, EnvironmentOperation.ReadWorkspaceFile(root, root).maxBytes)
        operations.forEach { (tag, operation) ->
            assertRoundTrip(tag, EnvironmentControlFrame.DispatchCall(callId, generation, operation = operation))
        }
    }

    @Test
    fun workspaceResultsRoundTripThroughCallResult() {
        val results = listOf(
            "workspace_directory_listing" to EnvironmentOperationResult.WorkspaceDirectoryListing(
                "/work", "/work", listOf(
                    WorkspaceEntryMetadata("docs", "/work/docs", WorkspaceEntryKind.Directory),
                    WorkspaceEntryMetadata("a.txt", "/work/a.txt", WorkspaceEntryKind.File, sizeBytes = 2L),
                    WorkspaceEntryMetadata("link", "/work/link", WorkspaceEntryKind.Other, isSymlink = true, readable = false),
                ), truncated = true, totalCount = 8,
            ),
            "workspace_file_content" to EnvironmentOperationResult.WorkspaceFileContent(
                "/work/a.png", "image/png", WorkspaceFilePreviewKind.Image, 3L,
                dataBase64 = "AQID", imageWidth = 1, imageHeight = 2,
            ),
            "workspace_file_content" to EnvironmentOperationResult.WorkspaceFileContent(
                "/work/a.svg", "image/svg+xml", WorkspaceFilePreviewKind.Text, 6L, textContent = "<svg/>",
            ),
            "local_file_opened" to EnvironmentOperationResult.LocalFileOpened(false, "No graphical desktop session."),
            "local_file_opened" to EnvironmentOperationResult.LocalFileOpened(true),
        )
        results.forEach { (tag, result) ->
            assertRoundTrip(
                tag,
                EnvironmentControlFrame.CallResult(callId, generation, EnvironmentCallOutcome.Succeeded(result)),
            )
        }
    }

    private fun assertRoundTrip(tag: String, frame: EnvironmentControlFrame) {
        val serializer = EnvironmentControlFrame.serializer()
        val json = EnvironmentControlJson.encodeToString(serializer, frame)
        assertTrue("\"frame_type\":\"$tag\"" in json)
        assertEquals(frame, EnvironmentControlJson.decodeFromString(serializer, json))
    }

    private val callId = ExecutionCallId("workspace-call")
    private val generation = ConnectionGeneration(6L)
}
