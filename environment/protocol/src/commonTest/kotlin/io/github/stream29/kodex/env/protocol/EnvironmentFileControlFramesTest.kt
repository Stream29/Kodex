package io.github.stream29.kodex.env.protocol

import io.github.stream29.kodex.rpc.models.EnvironmentEntry
import io.github.stream29.kodex.rpc.models.EnvironmentEntryKind
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class EnvironmentFileControlFramesTest {
    @Test
    fun fileOperationsRoundTripThroughDispatchCall() {
        val cwd = "C:\\Work"
        val operations = listOf(
            "stat_file" to EnvironmentOperation.StatFile("file.html", cwd, includeSha256 = true),
            "list_directory" to EnvironmentOperation.ListDirectory(),
            "list_directory" to EnvironmentOperation.ListDirectory("docs", cwd, directoriesOnly = true, maxEntries = 20),
            "read_file" to EnvironmentOperation.ReadFile(
                "file.html", cwd, "read-id", offset = 1L, length = 2L, maxBytes = 100L, ifMatchSha256 = hash,
            ),
            "write_file" to EnvironmentOperation.WriteFile(
                "file.html", cwd, "write-id", FileWriteCondition.CreateNew, createParents = true, maxBytes = 100L,
            ),
            "write_file" to EnvironmentOperation.WriteFile(
                path = "file.html", transferId = "overwrite-id", condition = FileWriteCondition.Overwrite,
            ),
            "write_file" to EnvironmentOperation.WriteFile(
                "file.html", cwd, "cas-id", FileWriteCondition.IfMatch(hash),
            ),
            "create_directory" to EnvironmentOperation.CreateDirectory("docs"),
            "move_file" to EnvironmentOperation.MoveFile("file.html", "docs\\file.html", cwd, overwrite = true),
            "delete_file" to EnvironmentOperation.DeleteFile("docs", cwd, recursive = true, mustExist = false),
            "open_file_locally" to EnvironmentOperation.OpenFileLocally("file.html", cwd),
        )
        for ((tag, operation) in operations) {
            val payload = roundTrip(EnvironmentControlFrame.DispatchCall(callId, generation, operation = operation))
                .getValue("operation").jsonObject
            assertEquals(JsonPrimitive(tag), payload["frame_type"])
            assertFalse("rootDirectory" in payload)
            assertFalse("dataBase64" in payload)
        }
    }

    @Test
    fun fileResultsRoundTripThroughCallResult() {
        val stat = EnvironmentOperationResult.FileStat(
            exists = true, canonicalPath = "/work/file.html", kind = FileKind.File, sizeBytes = 3L,
            lastModifiedNanos = 1_765_000_000_000_000_000L, fileKey = "opaque-key",
            isSymlink = false, readable = true, sha256 = hash,
        )
        val missing = EnvironmentOperationResult.FileStat(
            exists = false, canonicalPath = "/work/missing", kind = FileKind.Other,
            isSymlink = false, readable = false, nearestExistingAncestor = "/work",
        )
        val results = listOf(
            "file_stat" to stat,
            "file_stat" to missing,
            "directory_entries" to EnvironmentOperationResult.DirectoryEntries(
                "/work", "/", listOf(
                    EnvironmentEntry("docs", "/work/docs", EnvironmentEntryKind.Directory),
                    EnvironmentEntry("file.html", "/work/file.html", EnvironmentEntryKind.File, sizeBytes = 3L),
                    EnvironmentEntry("link", "/work/link", EnvironmentEntryKind.Other, isSymlink = true, readable = false),
                ), truncated = true, totalCount = 8,
            ),
            "file_read_completed" to EnvironmentOperationResult.FileReadOutcome.Completed(stat, 3L, hash),
            "file_read_too_large" to EnvironmentOperationResult.FileReadOutcome.TooLarge(stat),
            "file_read_revision_mismatch" to EnvironmentOperationResult.FileReadOutcome.RevisionMismatch(stat),
            "file_write_written" to EnvironmentOperationResult.FileWriteOutcome.Written(stat, 3L, hash),
            "file_write_conflict" to EnvironmentOperationResult.FileWriteOutcome.Conflict(FileWriteConflictReason.AlreadyExists, stat),
            "file_write_conflict" to EnvironmentOperationResult.FileWriteOutcome.Conflict(FileWriteConflictReason.NotFound, null),
            "file_write_conflict" to EnvironmentOperationResult.FileWriteOutcome.Conflict(FileWriteConflictReason.RevisionMismatch, stat),
            "file_deleted" to EnvironmentOperationResult.FileDeleted(existed = true),
            "local_file_opened" to EnvironmentOperationResult.LocalFileOpened(false, "No graphical desktop session."),
            "local_file_opened" to EnvironmentOperationResult.LocalFileOpened(true),
        )
        for ((tag, result) in results) {
            val frame = EnvironmentControlFrame.CallResult(callId, generation, EnvironmentCallOutcome.Succeeded(result))
            val payload = roundTrip(frame).getValue("outcome").jsonObject.getValue("result").jsonObject
            assertEquals(JsonPrimitive(tag), payload["frame_type"])
            assertFalse("dataBase64" in payload)
            assertFalse("textContent" in payload)
        }
    }

    private fun roundTrip(frame: EnvironmentControlFrame): JsonObject {
        val serializer = EnvironmentControlFrame.serializer()
        val json = EnvironmentControlJson
        val wire = json.encodeToString(serializer, frame)
        assertEquals(frame, json.decodeFromString(serializer, wire))
        return json.parseToJsonElement(wire).jsonObject
    }

    private val callId = ExecutionCallId("file-call")
    private val generation = ConnectionGeneration(6L)
    private val hash = "a".repeat(64)
}
