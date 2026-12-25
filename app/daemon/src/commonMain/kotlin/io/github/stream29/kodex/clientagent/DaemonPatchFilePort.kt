package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.tool.applypatch.PatchFilePort
import io.github.stream29.kodex.tool.applypatch.PatchFileSnapshot
import io.github.stream29.kodex.tool.applypatch.PatchMoveRelation
import io.github.stream29.kodex.tool.applypatch.PatchPublicationPlan
import io.github.stream29.kodex.tool.applypatch.ResolvedPatchPath
import io.github.stream29.kodex.tool.applypatch.publishStaged
import io.github.stream29.kodex.utils.applypatch.ApplyPatchException
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.readBytes
import kotlinx.io.files.Path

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
            publishStaged(
                plan = plan,
                fileSystem = fileSystem,
                selectPublishPath = { write ->
                    val publishPath = if (write.isExistingSymlinkTarget) {
                        requireNotNull(write.target.contentPath) {
                            "Existing symlink target is missing content path: ${write.target.displayPath}"
                        }
                    } else {
                        write.target.entryPath
                    }
                    if (fileSystem.isDescriptor(publishPath)) descriptorRejected()
                    publishPath
                },
                prepareParentDirectory = { parent ->
                    if (pathResolver.contextMetadataOrNull(parent) == null) {
                        fileSystem.createDirectories(parent)
                    }
                    fileSystem.resolve(parent)
                },
                copyFileMode = { write, tempPath ->
                    val modeSource = write.modeSourcePath
                    if (modeSource != null && fileSystem === SystemCoroutineFileSystem) {
                        copyWorkspaceFileMode(modeSource, tempPath)
                    }
                },
                moveConflictReason = { relation ->
                    "entries became aliased or indistinguishable before publication ($relation)."
                },
            )
        }
    }
}
