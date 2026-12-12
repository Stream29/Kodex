package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.protocol.WorkspaceEntryKind as DaemonEntryKind
import io.github.stream29.kodex.env.protocol.WorkspaceFilePreviewKind
import io.github.stream29.kodex.rpc.models.WorkspaceEntriesQuery
import io.github.stream29.kodex.rpc.models.WorkspaceEntriesResult
import io.github.stream29.kodex.rpc.models.WorkspaceEntry
import io.github.stream29.kodex.rpc.models.WorkspaceEntryKind
import io.github.stream29.kodex.rpc.models.WorkspaceFileKind
import io.github.stream29.kodex.rpc.models.WorkspaceFileOpenLocalResult
import io.github.stream29.kodex.rpc.models.WorkspaceFileQuery
import io.github.stream29.kodex.rpc.models.WorkspaceFileReadResult
import io.github.stream29.kodex.rpc.server.BackendWorkspaceFiles

internal class CloudWorkspaceFiles(
    private val currentHub: () -> EnvironmentConnectionHub?,
) : BackendWorkspaceFiles {
    override suspend fun listWorkspaceEntries(query: WorkspaceEntriesQuery): WorkspaceEntriesResult {
        val listing = gateway(query.environmentId).listWorkspaceEntries(
            EnvironmentOperation.ListWorkspaceEntries(query.rootDirectory, query.directory, query.maxEntries),
        ).requireValue()
        return WorkspaceEntriesResult(
            rootDirectory = listing.rootDirectory,
            directory = listing.directory,
            entries = listing.entries.map {
                WorkspaceEntry(
                    name = it.name,
                    path = it.path,
                    kind = when (it.kind) {
                        DaemonEntryKind.Directory -> WorkspaceEntryKind.Directory
                        DaemonEntryKind.File -> WorkspaceEntryKind.File
                        DaemonEntryKind.Other -> WorkspaceEntryKind.Other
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
        val file = gateway(query.environmentId).readWorkspaceFile(
            EnvironmentOperation.ReadWorkspaceFile(query.rootDirectory, query.path, query.maxBytes),
        ).requireValue()
        return WorkspaceFileReadResult(
            canonicalPath = file.canonicalPath,
            mimeType = file.mimeType,
            kind = when (file.kind) {
                WorkspaceFilePreviewKind.Text -> WorkspaceFileKind.Text
                WorkspaceFilePreviewKind.Markdown -> WorkspaceFileKind.Markdown
                WorkspaceFilePreviewKind.Html -> WorkspaceFileKind.Html
                WorkspaceFilePreviewKind.Image -> WorkspaceFileKind.Image
                WorkspaceFilePreviewKind.TooLarge -> WorkspaceFileKind.TooLarge
                WorkspaceFilePreviewKind.UnsupportedBinary -> WorkspaceFileKind.UnsupportedBinary
            },
            sizeBytes = file.sizeBytes,
            textContent = file.textContent,
            dataBase64 = file.dataBase64,
            imageWidth = file.imageWidth,
            imageHeight = file.imageHeight,
            reason = file.reason,
        )
    }

    override suspend fun openWorkspaceFileLocally(query: WorkspaceFileQuery): WorkspaceFileOpenLocalResult {
        val opened = gateway(query.environmentId).openWorkspaceFileLocally(
            EnvironmentOperation.OpenWorkspaceFileLocally(query.rootDirectory, query.path),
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

private fun <T : EnvironmentOperationResult> RemoteExecutionResult<T>.requireValue(sideEffecting: Boolean = false): T =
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
