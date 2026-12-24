package io.github.stream29.kodex.tool.applypatch

import io.github.stream29.kodex.utils.applypatch.AddFileHunk
import io.github.stream29.kodex.utils.applypatch.ApplyPatchException
import io.github.stream29.kodex.utils.applypatch.DeleteFileHunk
import io.github.stream29.kodex.utils.applypatch.Patch
import io.github.stream29.kodex.utils.applypatch.PatchApplyResult
import io.github.stream29.kodex.utils.applypatch.UpdateFileChunk
import io.github.stream29.kodex.utils.applypatch.UpdateFileHunk
import io.github.stream29.kodex.utils.applypatch.findLineSequence
import io.github.stream29.kodex.utils.applypatch.toAffectedPaths
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.writeBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

public actual suspend fun Patch.applyWith(port: PatchFilePort): PatchApplyResult {
    val plan = planWith(port)
    port.publish(plan)
    return PatchApplyResult(affectedPaths = toAffectedPaths())
}

private sealed interface VirtualEntry {
    val resolved: ResolvedPatchPath

    data class Present(
        override val resolved: ResolvedPatchPath,
        val content: String,
        val modeSourcePath: Path?,
        val isExistingSymlinkTarget: Boolean,
        val requiredParentDirectories: List<Path>,
    ) : VirtualEntry

    data class Deleted(
        override val resolved: ResolvedPatchPath,
    ) : VirtualEntry
}

private data class ResolvedSourceState(
    val content: String,
    val modeSourcePath: Path?,
    val isExistingSymlinkTarget: Boolean,
    val baseline: PatchFileSnapshot?,
)

internal suspend fun Patch.planWith(port: PatchFilePort): PatchPublicationPlan {
    if (hunks.isEmpty()) {
        throw ApplyPatchException("No files were modified.")
    }

    val virtual = linkedMapOf<Path, VirtualEntry>()
    val baselines = linkedMapOf<Path, PatchFileSnapshot>()
    val distinctMoves = mutableListOf<PatchPlannedMove>()

    suspend fun ensureBaseline(target: ResolvedPatchPath): PatchFileSnapshot {
        baselines[target.entryPath]?.let { return it }
        val snapshot = port.inspect(target)
        baselines[target.entryPath] = snapshot
        return snapshot
    }

    suspend fun ensureNoVirtualAliasConflict(
        candidate: ResolvedPatchPath,
        candidateSnapshot: PatchFileSnapshot,
        ignoredEntryPath: Path? = null,
    ) {
        for ((existingPath, existingEntry) in virtual) {
            if (existingPath == candidate.entryPath || existingPath == ignoredEntryPath) continue
            val relation = port.classifyMove(
                source = existingEntry.resolved,
                sourceSnapshot = baselines[existingPath],
                destination = candidate,
                destinationSnapshot = candidateSnapshot,
            )
            if (relation == PatchMoveRelation.AmbiguousOrUnsupportedAlias) {
                throw ApplyPatchException(
                    "Conflicting alias or case-variant paths in patch: " +
                        "'${existingEntry.resolved.displayPath}' and '${candidate.displayPath}'.",
                )
            }
        }
    }

    fun deletedEntries(): Set<Path> =
        virtual.entries.mapNotNullTo(linkedSetOf()) { (path, entry) ->
            if (entry is VirtualEntry.Deleted) path else null
        }

    fun ensureNoVirtualHierarchyConflict(target: ResolvedPatchPath) {
        var ancestor = target.entryPath.parent
        while (ancestor != null) {
            if (virtual[ancestor] is VirtualEntry.Present) {
                throw ApplyPatchException(
                    "Cannot create parent directory for '${target.displayPath}': " +
                        "ancestor '$ancestor' is a regular file in this patch.",
                )
            }
            ancestor = ancestor.parent
        }
        for ((existingPath, existingEntry) in virtual) {
            if (existingEntry is VirtualEntry.Present && isStrictAncestorPath(target.entryPath, existingPath)) {
                throw ApplyPatchException("Path is a directory in this patch: ${target.displayPath}")
            }
        }
    }

    hunks.forEach { hunk ->
        when (hunk) {
            is AddFileHunk -> {
                val target = port.resolve(hunk.path)
                val existingVirtual = virtual[target.entryPath]
                val baseline = ensureBaseline(target)
                if (existingVirtual == null) {
                    ensureNoVirtualAliasConflict(target, baseline)
                    if (baseline.exists && !baseline.isRegularFile) {
                        throw ApplyPatchException("Path is not a regular file: ${hunk.path}")
                    }
                }
                ensureNoVirtualHierarchyConflict(target)
                val requiredParents = port.validateParentDirectories(target, deletedEntries())
                val (modeSource, existingSymlinkTarget) = when (existingVirtual) {
                    is VirtualEntry.Present -> existingVirtual.modeSourcePath to existingVirtual.isExistingSymlinkTarget
                    is VirtualEntry.Deleted -> null to false
                    null -> if (baseline.exists) {
                        (baseline.resolved.contentPath ?: baseline.resolved.entryPath) to
                            (baseline.resolved.entryIsSymlink && baseline.resolved.contentPath != null)
                    } else {
                        null to false
                    }
                }
                virtual[target.entryPath] = VirtualEntry.Present(
                    resolved = target,
                    content = hunk.contents,
                    modeSourcePath = modeSource,
                    isExistingSymlinkTarget = existingSymlinkTarget,
                    requiredParentDirectories = requiredParents,
                )
            }

            is DeleteFileHunk -> {
                val target = port.resolve(hunk.path)
                when (virtual[target.entryPath]) {
                    is VirtualEntry.Deleted -> {
                        throw ApplyPatchException("File does not exist: ${hunk.path}")
                    }
                    is VirtualEntry.Present -> {
                        virtual[target.entryPath] = VirtualEntry.Deleted(target)
                    }
                    null -> {
                        val baseline = ensureBaseline(target)
                        ensureNoVirtualAliasConflict(target, baseline)
                        if (!baseline.exists) {
                            throw ApplyPatchException("File does not exist: ${hunk.path}")
                        }
                        if (!baseline.isRegularFile) {
                            throw ApplyPatchException("Path is not a regular file: ${hunk.path}")
                        }
                        virtual[target.entryPath] = VirtualEntry.Deleted(target)
                    }
                }
            }

            is UpdateFileHunk -> {
                val source = port.resolve(hunk.path)
                val existingSource = virtual[source.entryPath]
                val sourceState = when (existingSource) {
                    is VirtualEntry.Deleted -> {
                        throw ApplyPatchException("File does not exist: ${hunk.path}")
                    }
                    is VirtualEntry.Present -> {
                        ResolvedSourceState(
                            content = existingSource.content,
                            modeSourcePath = existingSource.modeSourcePath,
                            isExistingSymlinkTarget = existingSource.isExistingSymlinkTarget,
                            baseline = baselines[source.entryPath],
                        )
                    }
                    null -> {
                        val baseline = ensureBaseline(source)
                        ensureNoVirtualAliasConflict(source, baseline)
                        if (!baseline.exists) {
                            throw ApplyPatchException("File does not exist: ${hunk.path}")
                        }
                        if (!baseline.isRegularFile) {
                            throw ApplyPatchException("Path is not a regular file: ${hunk.path}")
                        }
                        val read = port.readRegularFile(source)
                        val updatedBaseline = baseline.copy(readContent = read)
                        baselines[source.entryPath] = updatedBaseline
                        ResolvedSourceState(
                            content = read,
                            modeSourcePath = baseline.resolved.contentPath ?: baseline.resolved.entryPath,
                            isExistingSymlinkTarget = baseline.resolved.entryIsSymlink && baseline.resolved.contentPath != null,
                            baseline = updatedBaseline,
                        )
                    }
                }

                val newContent = deriveNewContent(hunk.path, sourceState.content, hunk.chunks)
                val movePath = hunk.movePath
                if (movePath == null) {
                    val existingParents = existingSource?.requiredParentDirectories.orEmpty()
                    virtual[source.entryPath] = VirtualEntry.Present(
                        resolved = existingSource?.resolved ?: source,
                        content = newContent,
                        modeSourcePath = sourceState.modeSourcePath,
                        isExistingSymlinkTarget = sourceState.isExistingSymlinkTarget,
                        requiredParentDirectories = existingParents,
                    )
                } else {
                    val destination = port.resolve(movePath)
                    val destBaseline = ensureBaseline(destination)
                    val relation = port.classifyMove(
                        source = source,
                        sourceSnapshot = sourceState.baseline,
                        destination = destination,
                        destinationSnapshot = destBaseline,
                    )
                    when (relation) {
                        PatchMoveRelation.SameEntry -> {
                            val existingParents = existingSource?.requiredParentDirectories.orEmpty()
                            virtual[source.entryPath] = VirtualEntry.Present(
                                resolved = existingSource?.resolved ?: source,
                                content = newContent,
                                modeSourcePath = sourceState.modeSourcePath,
                                isExistingSymlinkTarget = sourceState.isExistingSymlinkTarget,
                                requiredParentDirectories = existingParents,
                            )
                        }

                        PatchMoveRelation.AmbiguousOrUnsupportedAlias -> {
                            throw ApplyPatchException(
                                "Cannot move '${hunk.path}' to '$movePath': " +
                                    "destination aliases or collides with source directory entry.",
                            )
                        }

                        PatchMoveRelation.DistinctEntries -> {
                            val existingDest = virtual[destination.entryPath]
                            if (existingDest == null) {
                                ensureNoVirtualAliasConflict(
                                    candidate = destination,
                                    candidateSnapshot = destBaseline,
                                    ignoredEntryPath = source.entryPath,
                                )
                                if (destBaseline.exists && !destBaseline.isRegularFile) {
                                    throw ApplyPatchException("Path is not a regular file: $movePath")
                                }
                            }
                            virtual[source.entryPath] = VirtualEntry.Deleted(source)
                            ensureNoVirtualHierarchyConflict(destination)
                            val requiredParents = port.validateParentDirectories(destination, deletedEntries())
                            val destSymlinkTarget = when (existingDest) {
                                is VirtualEntry.Present -> existingDest.isExistingSymlinkTarget
                                is VirtualEntry.Deleted -> false
                                null -> destBaseline.exists &&
                                    destBaseline.resolved.entryIsSymlink &&
                                    destBaseline.resolved.contentPath != null
                            }
                            virtual[destination.entryPath] = VirtualEntry.Present(
                                resolved = destination,
                                content = newContent,
                                modeSourcePath = sourceState.modeSourcePath,
                                isExistingSymlinkTarget = destSymlinkTarget,
                                requiredParentDirectories = requiredParents,
                            )
                            distinctMoves += PatchPlannedMove(source = source, destination = destination)
                        }
                    }
                }
            }
        }
    }

    val writes = mutableListOf<PatchPlannedWrite>()
    val deletes = mutableListOf<PatchPlannedDelete>()
    for ((entryPath, entry) in virtual) {
        when (entry) {
            is VirtualEntry.Present -> {
                writes += PatchPlannedWrite(
                    target = entry.resolved,
                    content = entry.content,
                    modeSourcePath = entry.modeSourcePath,
                    isExistingSymlinkTarget = entry.isExistingSymlinkTarget,
                    requiredParentDirectories = entry.requiredParentDirectories,
                )
            }
            is VirtualEntry.Deleted -> {
                if (baselines[entryPath]?.exists == true) {
                    deletes += PatchPlannedDelete(target = entry.resolved)
                }
            }
        }
    }

    return PatchPublicationPlan(
        writes = writes,
        deletes = deletes,
        baselines = baselines.values.toList(),
        distinctMoves = distinctMoves,
    )
}

internal fun isStrictAncestorPath(ancestor: Path, candidate: Path): Boolean {
    var cursor = candidate.parent
    while (cursor != null) {
        if (cursor == ancestor) return true
        cursor = cursor.parent
    }
    return false
}

@OptIn(ExperimentalUuidApi::class)
public actual suspend fun PatchFilePort.publishStaged(
    plan: PatchPublicationPlan,
    fileSystem: CoroutineFileSystem,
    selectPublishPath: suspend (PatchPlannedWrite) -> Path,
    prepareParentDirectory: suspend (Path) -> Path,
    copyFileMode: suspend (PatchPlannedWrite, Path) -> Unit,
    moveConflictReason: (PatchMoveRelation) -> String,
) {
    val rechecked = linkedMapOf<Path, PatchFileSnapshot>()
    for (baseline in plan.baselines) {
        val freshResolved = resolve(baseline.resolved.displayPath)
        val freshSnapshot = inspect(freshResolved)
        if (
            freshResolved.entryPath != baseline.resolved.entryPath ||
            freshResolved.contentPath != baseline.resolved.contentPath ||
            freshResolved.entryIsSymlink != baseline.resolved.entryIsSymlink ||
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
                    moveConflictReason(relation),
            )
        }
    }

    val (blockingAncestorDeletes, postWriteDeletes) = plan.deletes.partition { delete ->
        plan.writes.any { write -> isStrictAncestorPath(delete.target.entryPath, write.target.entryPath) }
    }
    val (blockedWrites, unblockedWrites) = plan.writes.partition { write ->
        blockingAncestorDeletes.any { delete ->
            isStrictAncestorPath(delete.target.entryPath, write.target.entryPath)
        }
    }

    class StagedWrite(
        val planned: PatchPlannedWrite,
        val publishPath: Path,
        val tempPath: Path,
    ) {
        var owned: Boolean = false
        var published: Boolean = false
    }

    val staged = mutableListOf<StagedWrite>()
    val completedDeletes = mutableListOf<PatchPlannedDelete>()
    var primaryFailure: Throwable? = null

    suspend fun stageWrite(write: PatchPlannedWrite) {
        currentCoroutineContext().ensureActive()
        val publishPath = selectPublishPath(write)
        val parent = publishPath.parent ?: Path(".")
        val resolvedParent = prepareParentDirectory(parent)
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
        copyFileMode(write, tempPath)
    }

    try {
        for (write in unblockedWrites) {
            stageWrite(write)
        }
        for (delete in blockingAncestorDeletes) {
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) {
                fileSystem.delete(delete.target.entryPath, mustExist = true)
                completedDeletes += delete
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
            }
        }
        for (delete in postWriteDeletes) {
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) {
                fileSystem.delete(delete.target.entryPath, mustExist = true)
                completedDeletes += delete
            }
        }
    } catch (failure: Throwable) {
        val publishedWrites = staged.filter { it.published }
        val reported = if (
            failure !is CancellationException &&
            (publishedWrites.isNotEmpty() || completedDeletes.isNotEmpty())
        ) {
            val remainingWrites = plan.writes
                .filter { write ->
                    staged.none { it.published && it.planned.target.entryPath == write.target.entryPath }
                }
                .map { it.target.displayPath }
            val remainingDeletes = plan.deletes
                .filter { delete ->
                    completedDeletes.none { it.target.entryPath == delete.target.entryPath }
                }
                .map { it.target.displayPath }
            ApplyPatchException(
                buildString {
                    append("Partial patch publication failure: ")
                    append(failure.message ?: failure::class.simpleName ?: "I/O error")
                    append(". Published writes: ")
                    append(
                        if (publishedWrites.isEmpty()) {
                            "none"
                        } else {
                            publishedWrites.joinToString(", ") { it.planned.target.displayPath }
                        },
                    )
                    append("; completed deletes: ")
                    append(
                        if (completedDeletes.isEmpty()) {
                            "none"
                        } else {
                            completedDeletes.joinToString(", ") { it.target.displayPath }
                        },
                    )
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

internal class CoroutineFileSystemPatchFilePort(
    private val root: Path,
    private val fileSystem: CoroutineFileSystem,
) : PatchFilePort {
    override suspend fun resolve(rawPath: String): ResolvedPatchPath {
        val candidate = Path(rawPath)
        val rawResolved = if (candidate.isAbsolute) candidate else Path(root, rawPath)
        val name = rawResolved.name
        val entryPath = if (name.isEmpty() || name == "." || name == "..") {
            rawResolved
        } else {
            val parent = rawResolved.parent
            if (parent != null && fileSystem.metadataOrNull(parent)?.isDirectory == true) {
                Path(fileSystem.resolve(parent), name)
            } else {
                rawResolved
            }
        }
        val contentPath = if (fileSystem.metadataOrNull(entryPath)?.isRegularFile == true) {
            fileSystem.resolve(entryPath)
        } else {
            null
        }
        return ResolvedPatchPath(
            displayPath = rawPath,
            entryPath = entryPath,
            contentPath = contentPath,
            entryIsSymlink = contentPath != null && contentPath != entryPath,
        )
    }

    override suspend fun inspect(target: ResolvedPatchPath): PatchFileSnapshot {
        val metadata = fileSystem.metadataOrNull(target.entryPath)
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
        val metadata = fileSystem.metadataOrNull(target.entryPath)
            ?: throw ApplyPatchException("File does not exist: ${target.displayPath}")
        if (!metadata.isRegularFile) {
            throw ApplyPatchException("Path is not a regular file: ${target.displayPath}")
        }
        return fileSystem.readString(target.entryPath)
    }

    override suspend fun validateParentDirectories(
        target: ResolvedPatchPath,
        deletedEntries: Set<Path>,
    ): List<Path> {
        val missing = mutableListOf<Path>()
        var cursor = target.entryPath.parent
        while (cursor != null) {
            if (cursor in deletedEntries) {
                missing += cursor
                cursor = cursor.parent
                continue
            }
            val metadata = fileSystem.metadataOrNull(cursor)
            if (metadata == null) {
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
        if (
            (destContent != null && destContent == source.entryPath) ||
            (sourceContent != null && sourceContent == destination.entryPath) ||
            (sourceContent != null && destContent != null && sourceContent == destContent) ||
            (sourceSnapshot?.fingerprint?.fileKey != null &&
                sourceSnapshot.fingerprint.fileKey == destinationSnapshot?.fingerprint?.fileKey)
        ) {
            return PatchMoveRelation.AmbiguousOrUnsupportedAlias
        }
        return PatchMoveRelation.DistinctEntries
    }

    override suspend fun publish(plan: PatchPublicationPlan) {
        publishStaged(
            plan = plan,
            fileSystem = fileSystem,
            selectPublishPath = { write ->
                if (write.isExistingSymlinkTarget && write.target.contentPath != null) {
                    write.target.contentPath
                } else {
                    write.target.entryPath
                }
            },
            prepareParentDirectory = { parent ->
                if (fileSystem.metadataOrNull(parent) == null) {
                    fileSystem.createDirectories(parent)
                }
                fileSystem.resolve(parent)
            },
            copyFileMode = { _, _ -> },
            moveConflictReason = { "entries became aliased before publication." },
        )
    }
}

internal fun deriveNewContent(path: String, originalContent: String, chunks: List<UpdateFileChunk>): String {
    if (chunks.isEmpty()) {
        return originalContent
    }

    val parsed = parseSourceFile(originalContent)
    val replacements = computeReplacements(path, parsed.lines.map { it.text }, chunks)
    val newLines = applyReplacements(parsed.lines, replacements, parsed.replacementEnding)
    return buildString {
        newLines.forEach { line ->
            append(line.text)
            append(line.ending ?: parsed.replacementEnding)
        }
    }
}

private fun computeReplacements(
    path: String,
    originalLines: List<String>,
    chunks: List<UpdateFileChunk>,
): List<Replacement> {
    val replacements = mutableListOf<Replacement>()
    var lineIndex = 0

    chunks.forEach { chunk ->
        chunk.changeContext?.let { context ->
            val contextIndex = findLineSequence(
                lines = originalLines,
                targetLines = listOf(context),
                startIndex = lineIndex,
                anchorAtEnd = false,
            )
                ?: throw ApplyPatchException("Failed to find context '$context' in $path")
            lineIndex = contextIndex + 1
        }

        if (chunk.oldLines.isEmpty()) {
            replacements += Replacement(
                startIndex = originalLines.size,
                oldLength = 0,
                newLines = chunk.newLines,
            )
            return@forEach
        }

        var oldLines = chunk.oldLines
        var newLines = chunk.newLines
        var found = findLineSequence(
            lines = originalLines,
            targetLines = oldLines,
            startIndex = lineIndex,
            anchorAtEnd = chunk.isEndOfFile,
        )

        if (found == null && oldLines.lastOrNull() == "") {
            oldLines = oldLines.dropLast(1)
            if (newLines.lastOrNull() == "") {
                newLines = newLines.dropLast(1)
            }
            found = findLineSequence(
                lines = originalLines,
                targetLines = oldLines,
                startIndex = lineIndex,
                anchorAtEnd = chunk.isEndOfFile,
            )
        }

        val startIndex = found ?: throw ApplyPatchException(
            "Failed to find expected lines in $path:\n${chunk.oldLines.joinToString("\n")}",
        )
        replacements += Replacement(
            startIndex = startIndex,
            oldLength = oldLines.size,
            newLines = newLines,
        )
        lineIndex = startIndex + oldLines.size
    }

    return replacements.sortedBy { it.startIndex }
}

private data class Replacement(
    val startIndex: Int,
    val oldLength: Int,
    val newLines: List<String>,
)

private data class SourceLine(
    val text: String,
    val ending: String?,
)

private data class ParsedSourceFile(
    val lines: List<SourceLine>,
    val replacementEnding: String,
)

private fun parseSourceFile(content: String): ParsedSourceFile {
    if (content.isEmpty()) {
        return ParsedSourceFile(lines = emptyList(), replacementEnding = "\n")
    }
    val lines = mutableListOf<SourceLine>()
    var hasCrlf = false
    var hasLf = false
    var lineStart = 0
    for (index in content.indices) {
        if (content[index] != '\n') continue
        if (index > lineStart && content[index - 1] == '\r') {
            lines += SourceLine(
                text = content.substring(lineStart, index - 1),
                ending = "\r\n",
            )
            hasCrlf = true
        } else {
            lines += SourceLine(
                text = content.substring(lineStart, index),
                ending = "\n",
            )
            hasLf = true
        }
        lineStart = index + 1
    }
    if (lineStart < content.length) {
        lines += SourceLine(
            text = content.substring(lineStart),
            ending = null,
        )
    }
    val replacementEnding = if (hasCrlf && !hasLf) "\r\n" else "\n"
    return ParsedSourceFile(lines = lines, replacementEnding = replacementEnding)
}

private fun applyReplacements(
    originalLines: List<SourceLine>,
    replacements: List<Replacement>,
    replacementEnding: String,
): List<SourceLine> {
    val lines = originalLines.toMutableList()
    replacements.asReversed().forEach { replacement ->
        repeat(replacement.oldLength) {
            if (replacement.startIndex < lines.size) {
                lines.removeAt(replacement.startIndex)
            }
        }
        replacement.newLines.forEachIndexed { offset, line ->
            lines.add(replacement.startIndex + offset, SourceLine(line, replacementEnding))
        }
    }
    return lines
}
