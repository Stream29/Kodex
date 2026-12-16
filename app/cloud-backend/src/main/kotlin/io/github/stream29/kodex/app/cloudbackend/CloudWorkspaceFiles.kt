package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileWriteOutcome
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.protocol.FileKind
import io.github.stream29.kodex.rpc.models.WorkspaceEntriesQuery
import io.github.stream29.kodex.rpc.models.WorkspaceEntriesResult
import io.github.stream29.kodex.rpc.models.WorkspaceEntry
import io.github.stream29.kodex.rpc.models.WorkspaceEntryKind
import io.github.stream29.kodex.rpc.models.WorkspaceFileOpenLocalResult
import io.github.stream29.kodex.rpc.models.WorkspaceFileQuery
import io.github.stream29.kodex.rpc.server.BackendWorkspaceFiles

internal class CloudWorkspaceFiles(
    private val currentHub: () -> EnvironmentConnectionHub?,
) : BackendWorkspaceFiles {
    override suspend fun listWorkspaceEntries(query: WorkspaceEntriesQuery): WorkspaceEntriesResult {
        val listing = gateway(query.environmentId).listDirectory(
            EnvironmentOperation.ListDirectory(query.directory, query.workingDirectory, maxEntries = query.maxEntries),
        ).requireValue()
        return WorkspaceEntriesResult(
            directory = listing.canonicalPath,
            parentPath = listing.parentPath,
            entries = listing.entries.map {
                WorkspaceEntry(
                    name = it.name,
                    path = it.path,
                    kind = when (it.kind) {
                        FileKind.Directory -> WorkspaceEntryKind.Directory
                        FileKind.File -> WorkspaceEntryKind.File
                        FileKind.Other -> WorkspaceEntryKind.Other
                    },
                    sizeBytes = it.sizeBytes,
                    isSymlink = it.isSymlink,
                    readable = it.readable,
                )
            },
            truncated = listing.truncated,
            totalCount = listing.totalCount,
        )
    }

    override suspend fun openWorkspaceFileLocally(query: WorkspaceFileQuery): WorkspaceFileOpenLocalResult {
        val opened = gateway(query.environmentId).openFileLocally(
            EnvironmentOperation.OpenFileLocally(query.path, query.workingDirectory),
        ).requireValue(sideEffecting = true)
        return WorkspaceFileOpenLocalResult(opened.started, opened.message)
    }

    fun gateway(rawId: String): RemoteEnvironmentExecutionGateway {
        val id = try {
            EnvironmentId(rawId)
        } catch (failure: IllegalArgumentException) {
            rejectBusiness(BusinessErrorCode.INVALID_REQUEST, "Invalid workspace environment ID.", cause = failure)
        }
        val hub = currentHub() ?: rejectBusiness(BusinessErrorCode.UNAVAILABLE, "Workspace environment is offline.")
        return RemoteEnvironmentExecutionGateway(hub, id)
    }
}

internal fun <T> RemoteExecutionResult<T>.requireValue(sideEffecting: Boolean = false): T =
    when (this) {
        is RemoteExecutionResult.Success -> value
        is RemoteExecutionResult.Failure -> {
            val code = when (val terminal = state) {
                is RemoteCallState.FailedToolError -> when (terminal.code) {
                    "RESULT_TYPE_MISMATCH", "FILE_TRANSFER_FAILED" -> BusinessErrorCode.INTERNAL
                    "FILE_TRANSFER_TIMEOUT" -> BusinessErrorCode.DEADLINE_EXCEEDED
                    else -> BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY
                }
                else -> BusinessErrorCode.UNAVAILABLE
            }
            val effect = if (sideEffecting && state.sideEffectsPossible) BusinessEffect.Unknown else BusinessEffect.NotApplied
            throw BusinessRejected(code, effect, message = agentFacingMessage)
        }
    }

internal fun RemoteExecutionResult<FileWriteOutcome>.requireConditionalWrite(): FileWriteOutcome =
    when (this) {
        is RemoteExecutionResult.Success -> value
        is RemoteExecutionResult.Failure -> {
            val (code, effect) = when (val terminal = state) {
                is RemoteCallState.FailedNotDispatched -> BusinessErrorCode.UNAVAILABLE to BusinessEffect.NotApplied
                is RemoteCallState.FailedToolError -> when (terminal.code) {
                    "FILE_WRITE_PATH_REJECTED" -> BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY to BusinessEffect.NotApplied
                    "FILE_TRANSFER_LIMIT_EXCEEDED" -> BusinessErrorCode.REQUEST_TOO_LARGE to BusinessEffect.NotApplied
                    "FILE_TRANSFER_TIMEOUT" -> BusinessErrorCode.DEADLINE_EXCEEDED to BusinessEffect.Unknown
                    else -> BusinessErrorCode.UNAVAILABLE to BusinessEffect.Unknown
                }
                else -> BusinessErrorCode.UNAVAILABLE to BusinessEffect.Unknown
            }
            throw BusinessRejected(code, effect, message = agentFacingMessage)
        }
    }
