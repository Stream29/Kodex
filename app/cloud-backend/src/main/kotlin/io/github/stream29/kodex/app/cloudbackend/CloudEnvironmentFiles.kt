package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileWriteOutcome
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.protocol.FileKind
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.EnvironmentDirectoryPage
import io.github.stream29.kodex.rpc.models.EnvironmentEntriesQuery
import io.github.stream29.kodex.rpc.models.EnvironmentEntriesResult
import io.github.stream29.kodex.rpc.models.EnvironmentEntry
import io.github.stream29.kodex.rpc.models.EnvironmentEntryKind
import io.github.stream29.kodex.rpc.models.EnvironmentFileOpenLocalResult
import io.github.stream29.kodex.rpc.models.EnvironmentFileQuery
import io.github.stream29.kodex.rpc.server.BackendEnvironmentFiles

internal class CloudEnvironmentFiles(
    private val currentHub: () -> EnvironmentConnectionHub?,
) : BackendEnvironmentFiles {
    override suspend fun listEnvironmentEntries(environmentId: String, query: EnvironmentEntriesQuery): EnvironmentEntriesResult {
        val hub = currentHub()
        val operation = if (query.directoriesOnly) {
            val validated = validateEnvironmentDirectory(
                hub, environmentId, DirectoryQuery(query.directory, query.workingDirectory.orEmpty()), requireAbsoluteOrHome = false,
            )
            if (validated is DirectoryValidationResult.Failure) return validated
            if (hub == null || currentHub() !== hub) return DirectoryValidationResult.Failure(
                DirectoryQueryFailure.EnvironmentOffline,
                details = "Environment connection hub changed after validating the directory.",
            )
            EnvironmentOperation.ListDirectory(
                (validated as DirectoryValidationResult.Directory).path, directoriesOnly = true, maxEntries = query.maxEntries,
            )
        } else EnvironmentOperation.ListDirectory(query.directory, query.workingDirectory, maxEntries = query.maxEntries)
        val result = gateway(environmentId, hub).listDirectory(operation)
        if (query.directoriesOnly && result is RemoteExecutionResult.Failure) {
            return DirectoryValidationResult.Failure(result.directoryFailure(), details = result.agentFacingMessage)
        }
        val listing = result.requireValue()
        return EnvironmentDirectoryPage(
            directory = listing.canonicalPath,
            parentPath = listing.parentPath,
            entries = listing.entries.map {
                EnvironmentEntry(
                    name = it.name,
                    path = it.path,
                    kind = when (it.kind) {
                        FileKind.Directory -> EnvironmentEntryKind.Directory
                        FileKind.File -> EnvironmentEntryKind.File
                        FileKind.Other -> EnvironmentEntryKind.Other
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

    override suspend fun openEnvironmentFileLocally(environmentId: String, query: EnvironmentFileQuery): EnvironmentFileOpenLocalResult {
        val opened = gateway(environmentId).openFileLocally(
            EnvironmentOperation.OpenFileLocally(query.path, query.workingDirectory),
        ).requireValue(sideEffecting = true)
        return EnvironmentFileOpenLocalResult(opened.started, opened.message)
    }

    fun gateway(rawId: String, hub: EnvironmentConnectionHub? = currentHub()): RemoteEnvironmentExecutionGateway {
        val id = try {
            EnvironmentId(rawId)
        } catch (failure: IllegalArgumentException) {
            rejectBusiness(BusinessErrorCode.INVALID_REQUEST, "Invalid environment ID.", cause = failure)
        }
        if (hub == null) rejectBusiness(BusinessErrorCode.UNAVAILABLE, "Environment is offline.")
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
