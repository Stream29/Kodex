package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.tool.applypatch.PatchFilePort
import io.github.stream29.kodex.tool.applypatch.PatchFileSnapshot
import io.github.stream29.kodex.tool.applypatch.PatchMoveRelation
import io.github.stream29.kodex.tool.applypatch.PatchPlannedWrite
import io.github.stream29.kodex.tool.applypatch.PatchPublicationPlan
import io.github.stream29.kodex.tool.applypatch.ResolvedPatchPath
import io.github.stream29.kodex.utils.applypatch.ApplyPatchException
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.readBytes
import io.github.stream29.kodex.utils.kotlinxiocoroutines.writeBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

internal class DaemonPatchFilePort(
    private val pathResolver: ClientAgentPathResolver,
    private val workingDirectoryLogical: String?,
) : PatchFilePort {
    private val fileSystem: CoroutineFileSystem = pathResolver.fileSystem

    override suspend fun resolve(rawPath: String): ResolvedPatchPath {
        val entry = pathResolver.canonicalEntry(rawPath, workingDirectoryLogical)
        if (fileSystem.isDescriptor(entry.physical)) descriptorRejected()
        val entryIsSymlink = fileSystem === SystemCoroutineFileSystem && isWorkspaceSymlink(entry.physical)
        val metadata = pathResolver.contextMetadataOrNull(entry.physical)
        val contentPath = if (metadata?.isRegularFile == true) {
            fileSystem.resolve(entry.physical)
        } else {
            null
        }
        return ResolvedPatchPath(
            displayPath = rawPath,
            entryPath = entry.physical,
            contentPath = contentPath,
            entryIsSymlink = entryIsSymlink,
        )
    }

    override suspend fun inspect(target: ResolvedPatchPath): PatchFileSnapshot {
        if (fileSystem.isDescriptor(target.entryPath)) descriptorRejected()
        val metadata = pathResolver.contextMetadataOrNull(target.entryPath)
        val isRegular = metadata?.isRegularFile == true
        val fingerprint = if (isRegular) {
            fileSystem.fingerprintOrNull(target.contentPath ?: target.entryPath)
        } else {
            null
        }
        return PatchFileSnapshot(
            resolved = target,
            exists = metadata != null,
            isRegularFile = isRegular,
            fingerprint = fingerprint,
        )
    }

    override suspend fun readRegularFile(target: ResolvedPatchPath): String {
        if (fileSystem.isDescriptor(target.entryPath)) descriptorRejected()
        val metadata = pathResolver.contextMetadataOrNull(target.entryPath)
            ?: throw ApplyPatchException("File does not exist: ${target.displayPath}")
        if (!metadata.isRegularFile) {
            throw ApplyPatchException("Path is not a regular file: ${target.displayPath}")
        }
        return fileSystem.useRegular(target.entryPath) { it.readBytes().decodeToString() }
    }

    override suspend fun validateParentDirectories(
        target: ResolvedPatchPath,
        deletedEntries: Set<Path>,
    ): List<Path> {
        val missing = mutableListOf<Path>()
        var cursor = target.entryPath.parent
        while (cursor != null) {
            if (fileSystem.isDescriptor(cursor)) descriptorRejected()
            if (cursor in deletedEntries) {
                missing += cursor
                cursor = cursor.parent
                continue
            }
            val metadata = pathResolver.contextMetadataOrNull(cursor)
            if (metadata == null) {
                if (fileSystem === SystemCoroutineFileSystem && isWorkspaceSymlink(cursor)) {
                    throw ApplyPatchException(
                        "Cannot create parent directory for '${target.displayPath}': " +
                            "ancestor '$cursor' is a dangling symbolic link.",
                    )
                }
                missing += cursor
                cursor = cursor.parent
                continue
            }
            if (!metadata.isDirectory) {
                throw ApplyPatchException(
                    "Cannot create parent directory for '${target.displayPath}': ancestor '$cursor' is not a directory.",
                )
            }
            break
        }
        return missing.asReversed()
    }

    override suspend fun classifyMove(
        source: ResolvedPatchPath,
        sourceSnapshot: PatchFileSnapshot?,
        destination: ResolvedPatchPath,
        destinationSnapshot: PatchFileSnapshot?,
    ): PatchMoveRelation {
        if (source.entryPath == destination.entryPath) return PatchMoveRelation.SameEntry
        val sourceContent = source.contentPath
        val destContent = destination.contentPath
        val sourceFileKey = sourceSnapshot?.fingerprint?.fileKey
        val destFileKey = destinationSnapshot?.fingerprint?.fileKey
        if (
            (destContent != null && (destContent == source.entryPath || (sourceContent != null && destContent == sourceContent))) ||
            (sourceContent != null && sourceContent == destination.entryPath) ||
            (pathResolver.osPlatform != OsPlatform.Linux &&
                source.entryPath.toString().equals(destination.entryPath.toString(), ignoreCase = true)) ||
            (sourceFileKey != null && sourceFileKey == destFileKey)
        ) {
            return PatchMoveRelation.AmbiguousOrUnsupportedAlias
        }
        return PatchMoveRelation.DistinctEntries
    }

    @OptIn(ExperimentalUuidApi::class)
    override suspend fun publish(plan: PatchPublicationPlan) {
        val lockKeys = buildSet {
            plan.baselines.forEach { snapshot ->
                add(lockKey(snapshot.resolved.entryPath))
                snapshot.resolved.contentPath?.let { add(lockKey(it)) }
            }
            plan.writes.forEach { write ->
                add(lockKey(write.target.entryPath))
                write.target.contentPath?.let { add(lockKey(it)) }
            }
            plan.deletes.forEach { delete ->
                add(lockKey(delete.target.entryPath))
                delete.target.contentPath?.let { add(lockKey(it)) }
            }
        }.toTypedArray()

        FilePublicationLocks.withPaths(*lockKeys) {
            val rechecked = linkedMapOf<Path, PatchFileSnapshot>()
            for (baseline in plan.baselines) {
                val freshResolved = resolve(baseline.resolved.displayPath)
                val freshSnapshot = inspect(freshResolved)
                if (
                    freshResolved.entryPath != baseline.resolved.entryPath ||
                    freshResolved.entryIsSymlink != baseline.resolved.entryIsSymlink ||
                    freshResolved.contentPath != baseline.resolved.contentPath ||
                    freshSnapshot.exists != baseline.exists ||
                    freshSnapshot.isRegularFile != baseline.isRegularFile ||
                    freshSnapshot.fingerprint != baseline.fingerprint
                ) {
                    throw ApplyPatchException(
                        "File changed concurrently before patch publication: ${baseline.resolved.displayPath}",
                    )
                }
                if (baseline.readContent != null && readRegularFile(freshResolved) != baseline.readContent) {
                    throw ApplyPatchException(
                        "File content changed concurrently before patch publication: ${baseline.resolved.displayPath}",
                    )
                }
                rechecked[baseline.resolved.entryPath] = freshSnapshot
            }

            val deletedEntries = plan.deletes.mapTo(linkedSetOf()) { it.target.entryPath }
            for (write in plan.writes) {
                if (write.target.entryPath !in rechecked) {
                    val freshResolved = resolve(write.target.displayPath)
                    val freshSnapshot = inspect(freshResolved)
                    if (freshSnapshot.exists) {
                        throw ApplyPatchException(
                            "File appeared concurrently before patch publication: ${write.target.displayPath}",
                        )
                    }
                    rechecked[write.target.entryPath] = freshSnapshot
                }
                validateParentDirectories(write.target, deletedEntries)
            }

            for (move in plan.distinctMoves) {
                val srcSnap = rechecked[move.source.entryPath]
                val dstSnap = rechecked[move.destination.entryPath]
                val relation = classifyMove(
                    source = srcSnap?.resolved ?: move.source,
                    sourceSnapshot = srcSnap,
                    destination = dstSnap?.resolved ?: move.destination,
                    destinationSnapshot = dstSnap,
                )
                if (relation != PatchMoveRelation.DistinctEntries) {
                    throw ApplyPatchException(
                        "Cannot move '${move.source.displayPath}' to '${move.destination.displayPath}': " +
                            "entries became aliased or indistinguishable before publication ($relation).",
                    )
                }
            }

            val blockingAncestorDeletes = plan.deletes.filter { delete ->
                plan.writes.any { write -> isStrictAncestor(delete.target.entryPath, write.target.entryPath) }
            }
            val blockingDeletePaths = blockingAncestorDeletes.mapTo(linkedSetOf()) { it.target.entryPath }
            val postWriteDeletes = plan.deletes.filter { it.target.entryPath !in blockingDeletePaths }
            val blockedWrites = plan.writes.filter { write ->
                blockingAncestorDeletes.any { delete -> isStrictAncestor(delete.target.entryPath, write.target.entryPath) }
            }
            val blockedWritePaths = blockedWrites.mapTo(linkedSetOf()) { it.target.entryPath }
            val unblockedWrites = plan.writes.filter { it.target.entryPath !in blockedWritePaths }

            class StagedWrite(
                val planned: PatchPlannedWrite,
                val publishPath: Path,
                val tempPath: Path,
            ) {
                var owned: Boolean = false
                var published: Boolean = false
            }

            val staged = mutableListOf<StagedWrite>()
            val publishedWritePaths = linkedSetOf<Path>()
            val publishedWriteDisplays = mutableListOf<String>()
            val completedDeletePaths = linkedSetOf<Path>()
            val completedDeleteDisplays = mutableListOf<String>()
            var primaryFailure: Throwable? = null

            suspend fun stageWrite(write: PatchPlannedWrite) {
                currentCoroutineContext().ensureActive()
                val publishPath = if (write.isExistingSymlinkTarget) {
                    requireNotNull(write.target.contentPath) {
                        "Existing symlink target is missing content path: ${write.target.displayPath}"
                    }
                } else {
                    write.target.entryPath
                }
                if (fileSystem.isDescriptor(publishPath)) descriptorRejected()
                val parent = publishPath.parent ?: Path(".")
                if (pathResolver.contextMetadataOrNull(parent) == null) {
                    fileSystem.createDirectories(parent)
                }
                val resolvedParent = fileSystem.resolve(parent)
                val tempPath = Path(resolvedParent, ".${publishPath.name}.${Uuid.random()}.tmp")
                val entry = StagedWrite(write, publishPath, tempPath)
                staged += entry
                val caller = currentCoroutineContext()
                caller.ensureActive()
                withContext(NonCancellable) {
                    fileSystem.useSink(tempPath, append = false, mustCreate = true) { sink ->
                        entry.owned = true
                        withContext(caller) {
                            sink.writeBytes(write.content.encodeToByteArray())
                            sink.flush()
                        }
                    }
                }
                val modeSource = write.modeSourcePath
                if (modeSource != null && fileSystem === SystemCoroutineFileSystem) {
                    copyWorkspaceFileMode(modeSource, tempPath)
                }
            }

            try {
                for (write in unblockedWrites) {
                    stageWrite(write)
                }
                for (delete in blockingAncestorDeletes) {
                    currentCoroutineContext().ensureActive()
                    withContext(NonCancellable) {
                        fileSystem.delete(delete.target.entryPath, mustExist = true)
                        completedDeletePaths += delete.target.entryPath
                        completedDeleteDisplays += delete.target.displayPath
                    }
                }
                for (write in blockedWrites) {
                    stageWrite(write)
                }
                for (item in staged) {
                    currentCoroutineContext().ensureActive()
                    withContext(NonCancellable) {
                        fileSystem.atomicMove(item.tempPath, item.publishPath)
                        item.published = true
                        publishedWritePaths += item.planned.target.entryPath
                        publishedWriteDisplays += item.planned.target.displayPath
                    }
                }
                for (delete in postWriteDeletes) {
                    currentCoroutineContext().ensureActive()
                    withContext(NonCancellable) {
                        fileSystem.delete(delete.target.entryPath, mustExist = true)
                        completedDeletePaths += delete.target.entryPath
                        completedDeleteDisplays += delete.target.displayPath
                    }
                }
            } catch (failure: Throwable) {
                val reported = if (
                    failure !is CancellationException &&
                    (publishedWriteDisplays.isNotEmpty() || completedDeleteDisplays.isNotEmpty())
                ) {
                    val remainingWrites = plan.writes
                        .filter { it.target.entryPath !in publishedWritePaths }
                        .map { it.target.displayPath }
                    val remainingDeletes = plan.deletes
                        .filter { it.target.entryPath !in completedDeletePaths }
                        .map { it.target.displayPath }
                    ApplyPatchException(
                        buildString {
                            append("Partial patch publication failure: ")
                            append(failure.message ?: failure::class.simpleName ?: "I/O error")
                            append(". Published writes: ")
                            append(if (publishedWriteDisplays.isEmpty()) "none" else publishedWriteDisplays.joinToString(", "))
                            append("; completed deletes: ")
                            append(if (completedDeleteDisplays.isEmpty()) "none" else completedDeleteDisplays.joinToString(", "))
                            append("; remaining/unconfirmed writes: ")
                            append(if (remainingWrites.isEmpty()) "none" else remainingWrites.joinToString(", "))
                            append("; remaining/unconfirmed deletes: ")
                            append(if (remainingDeletes.isEmpty()) "none" else remainingDeletes.joinToString(", "))
                            append(".")
                        },
                    ).apply { addSuppressed(failure) }
                } else {
                    failure
                }
                primaryFailure = reported
                throw reported
            } finally {
                var cleanupError: Throwable? = null
                withContext(NonCancellable) {
                    for (item in staged) {
                        if (item.owned && !item.published) {
                            try {
                                fileSystem.delete(item.tempPath, mustExist = false)
                            } catch (failure: Throwable) {
                                val primary = primaryFailure
                                if (primary != null) {
                                    if (failure !== primary) primary.addSuppressed(failure)
                                } else if (cleanupError == null) {
                                    cleanupError = failure
                                } else if (failure !== cleanupError) {
                                    cleanupError.addSuppressed(failure)
                                }
                            }
                        }
                    }
                }
                if (primaryFailure == null && cleanupError != null) {
                    throw cleanupError
                }
            }
        }
    }
}

private fun isStrictAncestor(ancestor: Path, candidate: Path): Boolean {
    var cursor = candidate.parent
    while (cursor != null) {
        if (cursor == ancestor) return true
        cursor = cursor.parent
    }
    return false
}
