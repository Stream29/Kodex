package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.DirectoryEntries
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileDeleted
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileReadOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileStat
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileWriteOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.LocalFileOpened
import io.github.stream29.kodex.env.protocol.FileKind
import io.github.stream29.kodex.env.protocol.FileReadError
import io.github.stream29.kodex.env.protocol.FileWriteCondition
import io.github.stream29.kodex.env.protocol.FileWriteConflictReason
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.rpc.models.EnvironmentEntry
import io.github.stream29.kodex.rpc.models.EnvironmentEntryKind
import io.github.stream29.kodex.utils.kotlinxiocoroutines.FileFingerprint
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.IOException
import kotlinx.io.files.FileMetadata
import kotlinx.io.files.Path
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

internal class ClientAgentFileOperations(
    private val resolver: ClientAgentPathResolver,
    private val transferClient: () -> ClientAgentFileTransferClient,
    private val openFile: suspend (Path) -> LocalFileOpened = { openFileOnHost(resolver.osPlatform, it) },
) {
    private val fs = resolver.fileSystem

    suspend fun stat(operation: EnvironmentOperation.StatFile): FileStat {
        val path = resolver.resolveEntry(operation.path, operation.workingDirectory)
        val result = stat(path, operation.includeSha256)
        if (!result.exists || result.kind != FileKind.Directory || result.readable) return result
        val parent = unreadableDirectoryParent(path.logical) ?: return result
        return result.copy(nearestExistingAncestor = parent)
    }

    private fun unreadableDirectoryParent(logical: String): String? {
        val platform = resolver.osPlatform
        if (!isLogicalAbsolute(logical, platform)) return null
        if (platform == OsPlatform.Windows) {
            // resolveEntry preserves Windows ".." segments and the two UNC root components.
            val parts = logical.split('\\')
            if (".." in parts) return null
            if (logical.startsWith("\\\\")) {
                if (parts.size < 5 || parts[2] == "." || parts[3] == ".") return null
                if (parts[2].any { it in "?:*" } || parts[3].any { it in "?:*" }) return null
            } else if (logical.startsWith('\\')) return null
        }
        return parentLogicalPath(logical, platform)
    }

    suspend fun list(operation: EnvironmentOperation.ListDirectory): DirectoryEntries {
        require(operation.maxEntries >= 0) { "maxEntries must not be negative." }
        val requested = resolver.resolveEntry(operation.path, operation.workingDirectory)
        require(metadata(requested)?.isDirectory == true) { "Path is not a directory: ${requested.logical}" }
        val directory = fs.resolve(requested.physical)
        val logical = resolver.physicalAsLogical(directory)
        val entries = fs.list(directory).mapNotNull { child ->
            currentCoroutineContext().ensureActive()
            val childMetadata = if (fs.isDescriptor(child)) null else resolver.contextMetadataOrNull(child)
            val kind = kindOf(
                childMetadata,
                directory = EnvironmentEntryKind.Directory,
                file = EnvironmentEntryKind.File,
                other = EnvironmentEntryKind.Other,
            )
            if (operation.directoriesOnly && kind != EnvironmentEntryKind.Directory) return@mapNotNull null
            EnvironmentEntry(
                name = child.name,
                path = joinLogical(logical, child.name, resolver.osPlatform),
                kind = kind,
                sizeBytes = childMetadata?.size?.takeIf { kind == EnvironmentEntryKind.File },
                isSymlink = isSymlink(child),
                readable = childMetadata != null && kind != EnvironmentEntryKind.Other &&
                    isReadable(child, kind == EnvironmentEntryKind.Directory),
            )
        }.sortedWith(
            compareBy<EnvironmentEntry> { it.kind != EnvironmentEntryKind.Directory }
                .thenBy { it.name.lowercase() }.thenBy { it.name },
        )
        return DirectoryEntries(
            canonicalPath = logical,
            parentPath = parentLogicalPath(logical, resolver.osPlatform),
            entries = entries.take(operation.maxEntries),
            truncated = entries.size > operation.maxEntries,
            totalCount = entries.size,
        )
    }

    suspend fun read(operation: EnvironmentOperation.ReadFile): FileReadOutcome {
        val requestedLength = operation.length
        val maxBytes = operation.maxBytes
        require(operation.offset >= 0) { "offset must not be negative." }
        require(requestedLength == null || requestedLength >= 0) { "length must not be negative." }
        require(maxBytes == null || maxBytes >= 0) { "maxBytes must not be negative." }
        val requested = resolver.resolveEntry(operation.path, operation.workingDirectory)
        if (fs.isDescriptor(requested.physical)) descriptorRejected()
        val before = observe(requested, ObservationPurpose.ReadPreflight).stat
        val size = before.requireReadableFile()
        if (maxBytes != null && size > maxBytes) return FileReadOutcome.TooLarge(before)
        val file = requested.physical
        val verified = if (operation.ifMatchSha256 != null) {
            val hash = fs.fileSha256(file, beforeRead = true)
            val actual = before.copy(sha256 = hash)
            if (!hash.equals(operation.ifMatchSha256, ignoreCase = true)) return FileReadOutcome.RevisionMismatch(actual)
            check(before == observe(requested, ObservationPurpose.ReadPreflight).stat) {
                "File changed during read preflight: ${requested.logical}"
            }
            actual
        } else {
            before
        }
        val available = (size - operation.offset).coerceAtLeast(0)
        val length = minOf(requestedLength ?: available, available)
        val result = fs.useRegular(file, beforeRead = true) { source ->
            transferClient().put(operation.transferId, source, operation.offset, length)
        }
        val after = stat(requested)
        check(before == after) { "File changed during transfer: ${requested.logical}" }
        val wholeFile = operation.offset == 0L && length == size
        check(!wholeFile || verified.sha256 == null || verified.sha256 == result.sha256) {
            "File revision changed during transfer: ${requested.logical}"
        }
        return FileReadOutcome.Completed(
            stat = if (wholeFile) verified.copy(sha256 = result.sha256) else verified,
            bytesTransferred = result.bytes,
            sha256 = result.sha256,
        )
    }

    @OptIn(ExperimentalUuidApi::class)
    suspend fun write(operation: EnvironmentOperation.WriteFile): FileWriteOutcome {
        val maxBytes = operation.maxBytes
        require(maxBytes == null || maxBytes >= 0) { "maxBytes must not be negative." }
        val condition = operation.condition
        val strict = condition as? FileWriteCondition.IfCanonicalMatch
        val classifyPathRejection = strict != null || (condition is FileWriteCondition.IfMatch && !operation.createParents)
        val requested = writePathPreflight(classifyPathRejection) {
            require(strict == null || (operation.workingDirectory == null && !operation.createParents)) {
                "Canonical writes require no working directory or parent creation."
            }
            resolver.resolveEntry(operation.path, operation.workingDirectory)
        }
        val verified = writePathPreflight(classifyPathRejection) {
            if (strict != null) {
                canonicalDestination(requested, operation.path, strict) { return it }
            } else {
                writeConflict(requested, condition)?.let { return it }
                null
            }
        }
        val requestedParent = writePathPreflight(classifyPathRejection) {
            requireNotNull(requested.physical.parent) { "Path has no parent: ${requested.logical}" }
        }
        if (operation.createParents) fs.createDirectories(requestedParent)
        val destination = verified ?: writePathPreflight(classifyPathRejection) {
            val requestedEntry = Path(fs.resolve(requestedParent), requested.physical.name)
            if (condition != FileWriteCondition.CreateNew && metadata(requested) != null) {
                fs.resolve(requestedEntry)
            } else {
                requestedEntry
            }
        }
        val target = ResolvedEnvironmentPath(destination, resolver.physicalAsLogical(destination))
        val pathKey = lockKey(destination)
        val transfer = transferClient()
        if (condition == FileWriteCondition.CreateNew) {
            return FilePublicationLocks.withPaths(pathKey) {
                writeConflict(target, condition)?.let { return@withPaths it }
                val output = OwnedFile(destination)
                withUnpublishedCleanup(output) {
                    val result = try {
                        download(transfer, operation, output)
                    } catch (failure: Exception) {
                        if (failure is CancellationException || output.owned) throw failure
                        return@withUnpublishedCleanup writeConflict(target, condition) ?: throw failure
                    }
                    output.published = true
                    written(target, result)
                }
            }
        }
        val parent = requireNotNull(destination.parent) { "Path has no parent: ${requested.logical}" }
        val output = OwnedFile(Path(parent, ".${destination.name}.${Uuid.random()}.tmp"))
        return withUnpublishedCleanup(output) {
            val result = download(transfer, operation, output)
            FilePublicationLocks.withPaths(pathKey) {
                if (strict != null) {
                    canonicalDestination(requested, operation.path, strict, destination) { return@withPaths it }
                } else if (condition is FileWriteCondition.IfMatch) {
                    writeConflict(requested, condition)?.let { return@withPaths it }
                    if (lockKey(fs.resolve(requested.physical)) != pathKey) {
                        return@withPaths FileWriteOutcome.Conflict(
                            FileWriteConflictReason.RevisionMismatch,
                            stat(requested, includeSha256 = true),
                        )
                    }
                }
                currentCoroutineContext().ensureActive()
                // Record the commit even if cancellation races the blocking rename.
                withContext(NonCancellable) {
                    fs.atomicMove(output.path, destination)
                    output.published = true
                    written(target, result)
                }
            }
        }
    }

    private inline fun <T> writePathPreflight(classify: Boolean, block: () -> T): T = try {
        block()
    } catch (failure: Exception) {
        if (!classify || (failure !is IllegalArgumentException && failure !is IOException)) throw failure
        throw ClientAgentToolException("FILE_WRITE_PATH_REJECTED", "Write target path was rejected before transfer.", failure)
    }

    suspend fun createDirectory(operation: EnvironmentOperation.CreateDirectory): FileStat {
        val target = resolver.resolveEntry(operation.path, operation.workingDirectory)
        if (!operation.createParents && metadata(target)?.isDirectory != true) {
            val parent = requireNotNull(target.physical.parent) { "Path has no parent: ${target.logical}" }
            require(resolver.contextMetadataOrNull(parent)?.isDirectory == true) { "Parent directory does not exist: $parent" }
        }
        fs.createDirectories(target.physical)
        return stat(target)
    }

    suspend fun move(operation: EnvironmentOperation.MoveFile): FileStat {
        val source = resolver.canonicalEntry(operation.sourcePath, operation.workingDirectory)
        val destination = resolver.canonicalEntry(operation.destinationPath, operation.workingDirectory)
        return FilePublicationLocks.withPaths(lockKey(source.physical), lockKey(destination.physical)) {
            require(existsAsEntry(source)) { "Move source does not exist: ${source.logical}" }
            if (source.physical != destination.physical) {
                require(operation.overwrite || !existsAsEntry(destination)) { "Move destination already exists: ${destination.logical}" }
                fs.atomicMove(source.physical, destination.physical)
            }
            stat(destination)
        }
    }

    suspend fun delete(operation: EnvironmentOperation.DeleteFile): FileDeleted {
        val target = resolver.canonicalEntry(operation.path, operation.workingDirectory)
        return FilePublicationLocks.withPaths(lockKey(target.physical)) {
            if (!existsAsEntry(target)) {
                require(!operation.mustExist) { "Path does not exist: ${target.logical}" }
                return@withPaths FileDeleted(false)
            }
            if (operation.recursive) deleteTree(target.physical) else fs.delete(target.physical)
            FileDeleted(true)
        }
    }

    suspend fun open(operation: EnvironmentOperation.OpenFileLocally): LocalFileOpened {
        val requested = resolver.resolveEntry(operation.path, operation.workingDirectory)
        stat(requested).requireReadableFile()
        return openFile(fs.resolve(requested.physical))
    }

    private suspend fun deleteTree(path: Path) {
        currentCoroutineContext().ensureActive()
        if (!isSymlink(path) && resolver.contextMetadataOrNull(path)?.isDirectory == true) {
            for (child in fs.list(path)) deleteTree(child)
        }
        fs.delete(path)
    }

    private suspend fun isSymlink(path: Path): Boolean =
        fs === SystemCoroutineFileSystem && isWorkspaceSymlink(path)

    private suspend fun isReadable(path: Path, directory: Boolean): Boolean =
        if (fs === SystemCoroutineFileSystem) isWorkspaceReadable(path, directory) else true

    private suspend fun metadata(path: ResolvedEnvironmentPath, beforeRead: Boolean = false): FileMetadata? =
        resolver.contextMetadataOrNull(path.physical, beforeRead)

    private suspend fun existsAsEntry(path: ResolvedEnvironmentPath): Boolean =
        isSymlink(path.physical) || metadata(path) != null

    private class FileObservation(val stat: FileStat, val canonical: Path, val fingerprint: FileFingerprint?) {
        val consistentSize: Boolean get() = fingerprint != null && fingerprint.size == stat.sizeBytes
    }

    private enum class ObservationPurpose {
        Plain,
        WithSha256,
        CanonicalWriteCheck,
        ReadPreflight,
    }

    private suspend fun stat(path: ResolvedEnvironmentPath, includeSha256: Boolean = false): FileStat =
        observe(path, if (includeSha256) ObservationPurpose.WithSha256 else ObservationPurpose.Plain).stat

    private suspend fun observe(
        path: ResolvedEnvironmentPath,
        purpose: ObservationPurpose,
    ): FileObservation {
        val beforeRead = purpose == ObservationPurpose.ReadPreflight
        val requireRegular = purpose != ObservationPurpose.Plain
        val includeSha256 = purpose == ObservationPurpose.WithSha256
        val isSymlink = isSymlink(path.physical)
        val descriptor = fs.isDescriptor(path.physical)
        if (descriptor && requireRegular) descriptorRejected()
        val metadata = if (descriptor) FileMetadata(false, false, 0L) else metadata(path, beforeRead)
        val kind = kindOf(metadata, directory = FileKind.Directory, file = FileKind.File, other = FileKind.Other)
        val exists = metadata != null || isSymlink
        if (beforeRead) {
            if (!exists) throw ClientAgentToolException(FileReadError.NotFound, "File not found: ${path.logical}")
            if (kind != FileKind.File) specialFileRejected(beforeRead = true)
        } else if (requireRegular && metadata != null && kind != FileKind.File) {
            specialFileRejected()
        }
        val canonical = if (kind != FileKind.Other) fs.resolve(path.physical) else path.physical
        val readable = kind != FileKind.Other && isReadable(canonical, kind == FileKind.Directory)
        val fingerprint = if (kind == FileKind.Other) null else fs.fingerprintOrNull(canonical)
        val stat = FileStat(
            exists = exists,
            canonicalPath = if (metadata == null) path.logical else resolver.physicalAsLogical(canonical),
            kind = kind,
            sizeBytes = metadata?.size?.takeIf { kind == FileKind.File },
            lastModifiedNanos = fingerprint?.lastModifiedAtNanoseconds,
            fileKey = fingerprint?.fileKey,
            isSymlink = isSymlink,
            readable = readable,
            sha256 = if (includeSha256 && kind == FileKind.File) fs.fileSha256(path.physical) else null,
            nearestExistingAncestor = if (metadata == null && !isSymlink) resolver.nearestExistingDirectory(path) else null,
        )
        return FileObservation(stat, canonical, fingerprint)
    }

    private suspend inline fun canonicalDestination(
        requested: ResolvedEnvironmentPath,
        expectedPath: String,
        condition: FileWriteCondition.IfCanonicalMatch,
        destination: Path? = null,
        reject: (FileWriteOutcome.Conflict) -> Nothing,
    ): Path {
        val before = observe(requested, ObservationPurpose.CanonicalWriteCheck)
        if (!before.stat.exists) reject(FileWriteOutcome.Conflict(FileWriteConflictReason.NotFound, null))
        if (before.stat.kind != FileKind.File) {
            reject(FileWriteOutcome.Conflict(FileWriteConflictReason.RevisionMismatch, before.stat))
        }
        // Re-observe through the request, not the resolved path used to read the bytes.
        val hash = if (before.consistentSize) fs.fileSha256(before.canonical) else null
        val after = observe(requested, ObservationPurpose.CanonicalWriteCheck)
        if (!after.stat.exists) reject(FileWriteOutcome.Conflict(FileWriteConflictReason.NotFound, null))
        if (hash == null || !after.consistentSize || before.fingerprint != after.fingerprint ||
            before.canonical != after.canonical || before.stat != after.stat
        ) {
            val actual = after.stat.takeIf { it.kind != FileKind.File || after.consistentSize }
            reject(FileWriteOutcome.Conflict(FileWriteConflictReason.RevisionMismatch, actual))
        }
        if (after.stat.canonicalPath != expectedPath || (destination != null && after.canonical != destination) ||
            !hash.equals(condition.expectedSha256, ignoreCase = true)
        ) {
            reject(FileWriteOutcome.Conflict(FileWriteConflictReason.RevisionMismatch, after.stat.copy(sha256 = hash)))
        }
        return after.canonical
    }

    private suspend fun writeConflict(target: ResolvedEnvironmentPath, condition: FileWriteCondition): FileWriteOutcome.Conflict? =
        when (condition) {
            is FileWriteCondition.IfCanonicalMatch -> error("Canonical writes require the original request path.")
            FileWriteCondition.Overwrite -> null
            FileWriteCondition.CreateNew -> if (existsAsEntry(target)) {
                FileWriteOutcome.Conflict(FileWriteConflictReason.AlreadyExists, stat(target))
            } else null
            is FileWriteCondition.IfMatch -> {
                val actual = stat(target, includeSha256 = true)
                when {
                    !actual.exists -> FileWriteOutcome.Conflict(FileWriteConflictReason.NotFound, null)
                    actual.sha256 == null || !actual.sha256.equals(condition.expectedSha256, ignoreCase = true) ->
                        FileWriteOutcome.Conflict(FileWriteConflictReason.RevisionMismatch, actual)
                    else -> null
                }
            }
        }

    private class OwnedFile(val path: Path) {
        var owned = false
        var published = false
    }

    private suspend fun download(
        transfer: ClientAgentFileTransferClient,
        operation: EnvironmentOperation.WriteFile,
        output: OwnedFile,
    ): FileTransferDigest {
        val caller = currentCoroutineContext()
        caller.ensureActive()
        // Keep acquisition non-cancellable until ownership is recorded, but not the HTTP transfer.
        return withContext(NonCancellable) {
            fs.useSink(output.path, mustCreate = true) { sink ->
                output.owned = true
                withContext(caller) {
                    try {
                        transfer.get(operation.transferId, sink, operation.maxBytes)
                    } catch (failure: Exception) {
                        // A cancelled transport can report an I/O error, and a broken response
                        // can cancel its own channel without cancelling the dispatched call.
                        caller.ensureActive()
                        if (failure is CancellationException) {
                            throw IllegalStateException("File download interrupted", failure)
                        }
                        throw failure
                    }
                }
            }
        }
    }

    private suspend fun <T> withUnpublishedCleanup(output: OwnedFile, block: suspend () -> T): T {
        var primaryFailure: Throwable? = null
        try {
            return block()
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            if (output.owned && !output.published) {
                try {
                    withContext(NonCancellable) { fs.delete(output.path, mustExist = false) }
                } catch (cleanupFailure: Exception) {
                    if (primaryFailure == null) throw cleanupFailure
                    primaryFailure.addSuppressed(cleanupFailure)
                }
            }
        }
    }

    private suspend fun written(target: ResolvedEnvironmentPath, result: FileTransferDigest): FileWriteOutcome.Written =
        FileWriteOutcome.Written(stat(target).copy(sha256 = result.sha256), result.bytes, result.sha256)
}

private fun FileStat.requireReadableFile(): Long {
    if (exists && kind != FileKind.File) specialFileRejected()
    require(kind == FileKind.File && readable) { "Path is not a readable regular file: $canonicalPath" }
    return checkNotNull(sizeBytes)
}

private fun <K : Enum<K>> kindOf(metadata: FileMetadata?, directory: K, file: K, other: K): K = when {
    metadata?.isDirectory == true -> directory
    metadata?.isRegularFile == true -> file
    else -> other
}

internal fun lockKey(path: Path): String =
    if (currentOsPlatform() == OsPlatform.Windows) path.toString().lowercase() else path.toString()

/**
 * Global per-path mutexes shared across in-process `WriteFile`, `MoveFile`, `DeleteFile`, and
 * `ApplyPatch` publication on matching lock keys without retaining unused keys. External
 * cross-process modifications are detected separately via lock-time baseline re-verification.
 */
internal object FilePublicationLocks {
    private class Lock(val mutex: Mutex = Mutex(), var users: Int = 0)
    private val registry = Mutex()
    private val locks = mutableMapOf<String, Lock>()

    suspend fun <T> withPaths(vararg keys: String, block: suspend () -> T): T {
        val ordered = keys.distinct().sorted()
        val acquired = registry.withLock { ordered.map { locks.getOrPut(it, ::Lock).also { lock -> lock.users++ } } }
        suspend fun next(index: Int): T =
            if (index == acquired.size) block() else acquired[index].mutex.withLock { next(index + 1) }
        try {
            return next(0)
        } finally {
            withContext(NonCancellable) {
                registry.withLock {
                    ordered.zip(acquired).forEach { (key, lock) ->
                        if (--lock.users == 0) locks.remove(key)
                    }
                }
            }
        }
    }
}

internal expect suspend fun isWorkspaceSymlink(path: Path): Boolean
internal expect suspend fun isWorkspaceReadable(path: Path, directory: Boolean): Boolean
internal expect suspend fun copyWorkspaceFileMode(source: Path, destination: Path)
internal expect suspend fun launchWorkspaceFile(path: Path): LocalFileOpened

internal suspend fun openFileOnHost(
    osPlatform: OsPlatform,
    path: Path,
    environment: (String) -> String? = ::environmentVariable,
    launcher: suspend (Path) -> LocalFileOpened = ::launchWorkspaceFile,
): LocalFileOpened {
    if (osPlatform == OsPlatform.Linux && environment("DISPLAY").isNullOrBlank() &&
        environment("WAYLAND_DISPLAY").isNullOrBlank()
    ) {
        return LocalFileOpened(false, "No graphical desktop session (DISPLAY and WAYLAND_DISPLAY are unset).")
    }
    return launcher(path)
}
