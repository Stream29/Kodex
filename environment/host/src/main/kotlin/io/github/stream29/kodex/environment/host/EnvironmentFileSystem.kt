package io.github.stream29.kodex.environment.host

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileWriteOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.FileKind
import io.github.stream29.kodex.env.protocol.FileWriteCondition
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.EnvironmentDirectoryPage
import io.github.stream29.kodex.rpc.models.EnvironmentEntriesQuery
import io.github.stream29.kodex.rpc.models.EnvironmentEntriesResult
import io.github.stream29.kodex.rpc.models.EnvironmentFileOpenLocalResult
import io.github.stream29.kodex.rpc.models.EnvironmentFileQuery
import io.ktor.utils.io.ByteReadChannel

/**
 * Session-scoped remote execution gateway strictly bound to one [environmentId].
 *
 * Routes all side-effecting tool, filesystem, directory, context-discovery, and environment hook
 * operations exclusively through [EnvironmentChannel] to the bound Environment Agent.
 * Explicitly refuses to fall back to the Cloud host's local filesystem or shell.
 */
public class EnvironmentFileSystem(
    public val hub: EnvironmentChannel,
    public val environmentId: EnvironmentId,
    public val agentId: AgentId? = null,
    public val invocationId: String? = null,
) {
    public companion object {
        public fun bind(hub: EnvironmentChannel?, rawId: String): EnvironmentFileSystem {
            val id = try {
                EnvironmentId(rawId)
            } catch (failure: IllegalArgumentException) {
                throw EnvironmentRejected.InvalidId(failure)
            }
            if (hub == null) throw EnvironmentRejected.Offline()
            return EnvironmentFileSystem(hub, id)
        }

        public suspend fun validateDirectory(
            hub: EnvironmentChannel?, environmentId: String, query: DirectoryQuery, requireAbsoluteOrHome: Boolean = false,
            expectedGeneration: ConnectionGeneration? = null,
        ): DirectoryValidationResult {
            if (query.path.isBlank() || '\u0000' in query.path) {
                return DirectoryValidationResult.Failure(
                    DirectoryQueryFailure.InvalidPath,
                    details = "Directory path must not be blank or contain a NUL character.",
                )
            }
            if (hub == null) return DirectoryValidationResult.Failure(DirectoryQueryFailure.EnvironmentOffline)
            val id = try {
                EnvironmentId(environmentId)
            } catch (failure: IllegalArgumentException) {
                return DirectoryValidationResult.Failure(DirectoryQueryFailure.UnknownEnvironment, details = hub.diagnostics.describe(failure))
            }
            return EnvironmentFileSystem(hub, id).validateDirectory(query, requireAbsoluteOrHome, expectedGeneration)
        }

        public suspend fun listEntries(
            hub: EnvironmentChannel?, environmentId: String, query: EnvironmentEntriesQuery, isCurrent: () -> Boolean,
        ): EnvironmentEntriesResult {
            val operation = if (query.directoriesOnly) {
                val validated = validateDirectory(
                    hub, environmentId, DirectoryQuery(query.directory, query.workingDirectory.orEmpty()), requireAbsoluteOrHome = false,
                )
                if (validated is DirectoryValidationResult.Failure) return validated
                if (!isCurrent()) return DirectoryValidationResult.Failure(
                    DirectoryQueryFailure.EnvironmentOffline,
                    details = "Environment connection hub changed after validating the directory.",
                )
                EnvironmentOperation.ListDirectory(
                    (validated as DirectoryValidationResult.Directory).path, directoriesOnly = true, maxEntries = query.maxEntries,
                )
            } else EnvironmentOperation.ListDirectory(query.directory, query.workingDirectory, maxEntries = query.maxEntries)
            val result = bind(hub, environmentId).listDirectory(operation)
            if (query.directoriesOnly && result is RemoteExecutionResult.Failure) {
                return DirectoryValidationResult.Failure(result.directoryFailure(), details = result.agentFacingMessage)
            }
            val listing = result.requireValue()
            return EnvironmentDirectoryPage(
                directory = listing.canonicalPath,
                parentPath = listing.parentPath,
                entries = listing.entries,
                truncated = listing.truncated,
                totalCount = listing.totalCount,
            )
        }
    }

    public suspend fun openFileLocally(query: EnvironmentFileQuery): EnvironmentFileOpenLocalResult {
        val opened = openFileLocally(
            EnvironmentOperation.OpenFileLocally(query.path, query.workingDirectory),
        ).requireValue(sideEffecting = true)
        return EnvironmentFileOpenLocalResult(opened.started, opened.message)
    }

    private suspend fun validateDirectory(
        query: DirectoryQuery,
        requireAbsoluteOrHome: Boolean = false,
        expectedGeneration: ConnectionGeneration? = null,
    ): DirectoryValidationResult {
        val descriptor = hub.inventory.bindEnvironment(currentUser(), environmentId)
        descriptor.directoryAvailabilityFailure()?.let { return DirectoryValidationResult.Failure(it) }
        val targetPath = resolveRemoteQueryPath(query, checkNotNull(descriptor).osPlatform, requireAbsoluteOrHome)
            ?: return DirectoryValidationResult.Failure(
                DirectoryQueryFailure.InvalidLaunchBase,
                details = if (requireAbsoluteOrHome) "Changing environments requires an absolute or home-relative path."
                else "The directory path could not be resolved against the daemon's launch base.",
            )
        if (expectedGeneration != null && descriptor.connectionGeneration != expectedGeneration) {
            return DirectoryValidationResult.Failure(DirectoryQueryFailure.EnvironmentOffline)
        }
        val result = dispatchTyped<EnvironmentOperationResult.FileStat>(
            EnvironmentOperation.StatFile(targetPath), expectedGeneration = expectedGeneration,
        )
        return when (result) {
            is RemoteExecutionResult.Success -> {
                val validated = result.value
                val canonical = validated.canonicalPath
                if (validated.exists && validated.kind == FileKind.Directory && validated.readable) {
                    DirectoryValidationResult.Directory(canonical)
                } else {
                    DirectoryValidationResult.Failure(
                        reason = DirectoryQueryFailure.NotDirectory,
                        parentDirectory = validated.nearestExistingAncestor,
                        details = when {
                            !validated.exists -> "Path does not exist."
                            validated.kind != FileKind.Directory -> "Path is not a directory."
                            else -> "Directory is not readable."
                        },
                    )
                }
            }
            is RemoteExecutionResult.Failure ->
                DirectoryValidationResult.Failure(result.directoryFailure(), details = result.agentFacingMessage)
        }
    }

    public suspend fun spawnTerminal(
        operation: EnvironmentOperation.SpawnTerminal,
    ): RemoteExecutionResult<EnvironmentOperationResult.SpawnTerminalStarted> = dispatchTyped(operation)

    public suspend fun writeTerminal(
        operation: EnvironmentOperation.WriteTerminal,
    ): RemoteExecutionResult<EnvironmentOperationResult.WriteTerminalAccepted> = dispatchTyped(operation)

    public suspend fun killTerminal(
        operation: EnvironmentOperation.KillTerminal,
    ): RemoteExecutionResult<EnvironmentOperationResult.KillTerminalAccepted> = dispatchTyped(operation)

    public suspend fun runOneShot(
        operation: EnvironmentOperation.RunOneShotCommand,
    ): RemoteExecutionResult<EnvironmentOperationResult.OneShotCommandOutput> = dispatchTyped(operation)

    public suspend fun applyPatch(
        operation: EnvironmentOperation.ApplyPatch,
        expectedGeneration: ConnectionGeneration? = null,
    ): RemoteExecutionResult<EnvironmentOperationResult.PatchApplied> =
        dispatchTyped(operation, expectedGeneration = expectedGeneration)

    public suspend fun stat(
        operation: EnvironmentOperation.StatFile,
    ): RemoteExecutionResult<EnvironmentOperationResult.FileStat> = dispatchTyped(operation)

    public suspend fun listDirectory(
        operation: EnvironmentOperation.ListDirectory,
    ): RemoteExecutionResult<EnvironmentOperationResult.DirectoryEntries> = dispatchTyped(operation)

    public suspend fun createDirectory(
        operation: EnvironmentOperation.CreateDirectory,
    ): RemoteExecutionResult<EnvironmentOperationResult.FileStat> = dispatchTyped(operation)

    public suspend fun moveFile(
        operation: EnvironmentOperation.MoveFile,
    ): RemoteExecutionResult<EnvironmentOperationResult.FileStat> = dispatchTyped(operation)

    public suspend fun deleteFile(
        operation: EnvironmentOperation.DeleteFile,
    ): RemoteExecutionResult<EnvironmentOperationResult.FileDeleted> = dispatchTyped(operation)

    public suspend fun openFileLocally(
        operation: EnvironmentOperation.OpenFileLocally,
    ): RemoteExecutionResult<EnvironmentOperationResult.LocalFileOpened> = dispatchTyped(operation)

    /**
     * Streams provisional bytes into [sink], which may use its buffer only until it returns.
     * Commit the result only after this function returns [EnvironmentOperationResult.FileReadOutcome.Completed].
     */
    public suspend fun readFileStream(
        path: String,
        workingDirectory: String? = null,
        offset: Long = 0,
        length: Long? = null,
        maxBytes: Long? = null,
        ifMatchSha256: String? = null,
        sink: suspend (buffer: ByteArray, size: Int) -> Unit,
    ): RemoteExecutionResult<EnvironmentOperationResult.FileReadOutcome> =
        openReadFileStream(path, workingDirectory, offset, length, maxBytes, ifMatchSha256, null, sink)

    private suspend fun openReadFileStream(
        path: String,
        workingDirectory: String?,
        offset: Long,
        length: Long?,
        maxBytes: Long?,
        ifMatchSha256: String?,
        expectedGeneration: ConnectionGeneration?,
        sink: suspend (buffer: ByteArray, size: Int) -> Unit,
    ): RemoteExecutionResult<EnvironmentOperationResult.FileReadOutcome> {
        require(offset >= 0 && (length == null || length >= 0)) { "Invalid file read range." }
        return hub.fileTransfers.openReadStream(
            environmentId = environmentId,
            maxBytes = listOfNotNull(length, maxBytes).minOrNull(),
            dispatch = { slot ->
                dispatchTyped<EnvironmentOperationResult.FileReadOutcome>(
                    EnvironmentOperation.ReadFile(path, workingDirectory, slot.transferId, offset, length, maxBytes, ifMatchSha256),
                    callId = slot.callId,
                    expectedGeneration = expectedGeneration,
                )
            },
            sink = sink,
            expectedGeneration = expectedGeneration,
        )
    }

    public suspend fun readFile(
        path: String,
        maxBytes: Long,
        workingDirectory: String? = null,
        offset: Long = 0,
        length: Long? = null,
        ifMatchSha256: String? = null,
        expectedGeneration: ConnectionGeneration? = null,
    ): RemoteExecutionResult<RemoteFileBytes> = hub.fileTransfers.readBytesBounded(maxBytes) { sink ->
        openReadFileStream(path, workingDirectory, offset, length, maxBytes, ifMatchSha256, expectedGeneration, sink)
    }

    /**
     * [source] is opened only once the authenticated daemon requests a body; this call owns it.
     * Supply [contentLength] when known. [maxBytes] is a cap, not proof of a complete download.
     */
    public suspend fun writeFileStream(
        path: String,
        condition: FileWriteCondition,
        workingDirectory: String? = null,
        createParents: Boolean = false,
        maxBytes: Long? = null,
        contentLength: Long? = null,
        source: suspend () -> ByteReadChannel,
    ): RemoteExecutionResult<EnvironmentOperationResult.FileWriteOutcome> = hub.fileTransfers.openWriteStream(
        environmentId = environmentId,
        maxBytes = maxBytes,
        contentLength = contentLength,
        dispatch = { slot ->
            dispatchTyped<EnvironmentOperationResult.FileWriteOutcome>(
                EnvironmentOperation.WriteFile(path, workingDirectory, slot.transferId, condition, createParents, maxBytes),
                slot.callId,
            )
        },
        source = source,
    )

    public suspend fun writeFile(
        path: String,
        bytes: ByteArray,
        condition: FileWriteCondition,
        workingDirectory: String? = null,
        createParents: Boolean = false,
        maxBytes: Long = bytes.size.toLong(),
    ): RemoteExecutionResult<EnvironmentOperationResult.FileWriteOutcome> = hub.fileTransfers.writeBytes(bytes, maxBytes) { source ->
        writeFileStream(path, condition, workingDirectory, createParents, maxBytes, bytes.size.toLong(), source)
    }

    public suspend fun scanContext(
        operation: EnvironmentOperation.ScanEnvironmentContext,
        expectedGeneration: ConnectionGeneration? = null,
    ): RemoteExecutionResult<EnvironmentOperationResult.EnvironmentContextScanned> {
        val result = dispatchTyped<EnvironmentOperationResult.EnvironmentContextScanned>(
            operation,
            expectedGeneration = expectedGeneration,
        )
        if (result !is RemoteExecutionResult.Success) return result
        val scanned = result.value
        val customOnly = operation.workingDirectory == null
        val validMode = customOnly == (scanned.canonicalWorkingDirectory == null) &&
            (scanned.canonicalWorkingDirectory == null) == (scanned.workingDirectoryStatus == null)
        val validFiles = scanned.files.all { file ->
            val index = file.customRootIndex
            if (index == null) {
                !customOnly
            } else {
                file.scope == "user" &&
                    index in operation.sources.customSources.indices &&
                    operation.sources.customSources[index].enabled
            }
        }
        if (validMode && validFiles) return result
        val invalid = RemoteCallState.FailedToolError(
            message = "Environment '${environmentId.value}' returned an invalid context scan response for the request.",
            code = "INVALID_CONTEXT_SCAN_RESPONSE",
        )
        return RemoteExecutionResult.Failure(
            state = invalid,
            environmentId = environmentId,
            agentFacingMessage = formatRemoteCallFailureForAgent(environmentId, invalid),
        )
    }

    public suspend fun invokeHook(
        operation: EnvironmentOperation.InvokeEnvironmentHook,
    ): RemoteExecutionResult<EnvironmentOperationResult.HookInvoked> = dispatchTyped(operation)

    private suspend inline fun <reified T : EnvironmentOperationResult> dispatchTyped(
        operation: EnvironmentOperation,
        callId: ExecutionCallId? = null,
        expectedGeneration: ConnectionGeneration? = null,
    ): RemoteExecutionResult<T> {
        val state = hub.dispatchCall(
            environmentId = environmentId,
            operation = operation,
            agentId = agentId,
            callId = callId,
            invocationId = invocationId,
            expectedGeneration = expectedGeneration,
        )
        return when (state) {
            is RemoteCallState.Succeeded -> {
                val typed = state.result as? T
                if (typed != null) {
                    RemoteExecutionResult.Success(typed)
                } else {
                    val mismatch = RemoteCallState.FailedToolError(
                        message = "Environment '${environmentId.value}' returned unexpected result type " +
                            "${state.result::class.simpleName} for ${operation::class.simpleName}.",
                        code = "RESULT_TYPE_MISMATCH",
                    )
                    RemoteExecutionResult.Failure(
                        state = mismatch,
                        environmentId = environmentId,
                        agentFacingMessage = formatRemoteCallFailureForAgent(environmentId, mismatch),
                    )
                }
            }
            else -> RemoteExecutionResult.Failure(
                state = state,
                environmentId = environmentId,
                agentFacingMessage = formatRemoteCallFailureForAgent(environmentId, state),
            )
        }
    }
}

private fun EnvironmentDescriptor?.directoryAvailabilityFailure(): DirectoryQueryFailure? = when (this?.status) {
    null -> DirectoryQueryFailure.UnknownEnvironment
    EnvironmentStatus.Online -> null
    EnvironmentStatus.Offline -> DirectoryQueryFailure.EnvironmentOffline
    EnvironmentStatus.Revoked -> DirectoryQueryFailure.EnvironmentRevoked
}

internal fun RemoteExecutionResult.Failure.directoryFailure(): DirectoryQueryFailure = when (val failure = state) {
    is RemoteCallState.FailedNotDispatched ->
        if (failure.reason == NotDispatchedReason.EnvironmentOffline) DirectoryQueryFailure.EnvironmentOffline
        else DirectoryQueryFailure.FileSystem
    is RemoteCallState.FailedDisconnectedUnknownOutcome ->
        if (failure.reason == DisconnectReason.EnvironmentRevoked) DirectoryQueryFailure.EnvironmentRevoked
        else DirectoryQueryFailure.EnvironmentOffline
    else -> DirectoryQueryFailure.FileSystem
}

internal fun resolveRemoteQueryPath(
    query: DirectoryQuery,
    platform: OsPlatform,
    requireAbsoluteOrHome: Boolean,
): String? {
    val raw = query.path
    val base = query.launchBaseDirectory
    val windows = platform == OsPlatform.Windows
    if (raw == "~" || raw.startsWith("~/") || (windows && raw.startsWith("~\\")) || isAbsolutePathForPlatform(raw, platform)) return raw
    if (requireAbsoluteOrHome) return null
    if (base.isEmpty()) return raw
    if (!isAbsolutePathForPlatform(base, platform) || '\u0000' in base) return null
    if (!windows) return "${base.trimEnd('/')}/$raw"
    // Avoid inheriting an unrelated drive's current working directory on the daemon.
    if (raw.getOrNull(1) == ':' || raw.firstOrNull() in listOf('/', '\\')) return null
    return "${base.trimEnd('/', '\\')}\\$raw"
}

public fun isAbsolutePathForPlatform(path: String, platform: OsPlatform): Boolean = when (platform) {
    OsPlatform.Windows ->
        path.startsWith("\\\\") || path.startsWith("//") ||
            (path.length >= 3 && path[0].isLetter() && path[1] == ':' && path[2] in "/\\")
    OsPlatform.Linux, OsPlatform.Macos -> path.startsWith("/")
}

public fun <T> RemoteExecutionResult<T>.requireValue(sideEffecting: Boolean = false): T =
    when (this) {
        is RemoteExecutionResult.Success -> value
        is RemoteExecutionResult.Failure -> throw EnvironmentRejected.Value(this, sideEffecting)
    }

public fun RemoteExecutionResult<FileWriteOutcome>.requireConditionalWrite(): FileWriteOutcome =
    when (this) {
        is RemoteExecutionResult.Success -> value
        is RemoteExecutionResult.Failure -> throw EnvironmentRejected.ConditionalWrite(this)
    }
