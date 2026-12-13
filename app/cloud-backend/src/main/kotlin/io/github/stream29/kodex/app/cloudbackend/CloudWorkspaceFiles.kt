package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.protocol.FileKind
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileReadOutcome
import io.github.stream29.kodex.rpc.models.WorkspaceEntriesQuery
import io.github.stream29.kodex.rpc.models.WorkspaceEntriesResult
import io.github.stream29.kodex.rpc.models.WorkspaceEntry
import io.github.stream29.kodex.rpc.models.WorkspaceEntryKind
import io.github.stream29.kodex.rpc.models.WorkspaceFileOpenLocalResult
import io.github.stream29.kodex.rpc.models.WorkspaceFileQuery
import io.github.stream29.kodex.rpc.models.WorkspaceFileReadResult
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

    override suspend fun readWorkspaceFile(query: WorkspaceFileQuery): WorkspaceFileReadResult {
        if (query.maxBytes <= 0) rejectBusiness(BusinessErrorCode.INVALID_REQUEST, "Preview byte limit must be positive.")
        val limit = minOf(query.maxBytes, WorkspacePreviewMaxBytes)
        val file = gateway(query.environmentId).readFileBytes(query.path, limit, query.workingDirectory).requireValue()
        return when (val outcome = file.outcome) {
            is FileReadOutcome.Completed ->
                workspaceFilePreview(outcome.stat.canonicalPath, checkNotNull(file.bytes), outcome.sha256, limit)
            is FileReadOutcome.TooLarge -> workspaceFileTooLarge(
                outcome.stat.canonicalPath, checkNotNull(outcome.stat.sizeBytes), limit,
            )
            is FileReadOutcome.RevisionMismatch ->
                rejectBusiness(BusinessErrorCode.INTERNAL, "Daemon rejected an unconditional file read.")
        }
    }

    override suspend fun openWorkspaceFileLocally(query: WorkspaceFileQuery): WorkspaceFileOpenLocalResult {
        val opened = gateway(query.environmentId).openFileLocally(
            EnvironmentOperation.OpenFileLocally(query.path, query.workingDirectory),
        ).requireValue(sideEffecting = true)
        return WorkspaceFileOpenLocalResult(opened.started, opened.message)
    }

    private fun gateway(rawId: String): RemoteEnvironmentExecutionGateway {
        val id = try {
            EnvironmentId(rawId)
        } catch (failure: IllegalArgumentException) {
            rejectBusiness(BusinessErrorCode.INVALID_REQUEST, "Invalid workspace environment ID.", cause = failure)
        }
        val hub = currentHub() ?: rejectBusiness(BusinessErrorCode.UNAVAILABLE, "Workspace environment is offline.")
        return RemoteEnvironmentExecutionGateway(hub, id)
    }
}

private fun <T> RemoteExecutionResult<T>.requireValue(sideEffecting: Boolean = false): T =
    when (this) {
        is RemoteExecutionResult.Success -> value
        is RemoteExecutionResult.Failure -> {
            val code = when (val terminal = state) {
                is RemoteCallState.FailedToolError -> when (terminal.code) {
                    "RESULT_TYPE_MISMATCH" -> BusinessErrorCode.INTERNAL
                    "CONCURRENCY_LIMIT_REACHED" -> BusinessErrorCode.BUSY
                    else -> BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY
                }
                else -> BusinessErrorCode.UNAVAILABLE
            }
            val effect = if (sideEffecting && state.sideEffectsPossible) BusinessEffect.Unknown else BusinessEffect.NotApplied
            throw BusinessRejected(code, effect, message = agentFacingMessage)
        }
    }
